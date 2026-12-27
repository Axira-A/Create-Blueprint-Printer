package com.vitalink.printer.server;

import com.vitalink.printer.Tier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/** Transactional, dependency-ordered construction and reverse-order compensation.
 * Each mutable cell has exactly one unit, one claim and at most one receipt.
 * Passes are incremental. A failed verification schedules just that unit. */
final class Construction {
    private Construction() {}

    static boolean step(Scheduler scheduler, Job job, ServerPlayer player) {
        if (job.stage != Job.Stage.COMMIT && job.stage != Job.Stage.DEMOLISH || scheduler.writes <= 0) return false;
        boolean removing = job.stage == Job.Stage.DEMOLISH;
        var plan = job.plan;
        var level = player.serverLevel();
        var book = scheduler.book;
        if (removing && !job.undo && job.checked < plan.units.size()) {
            // A normal building demolition is all-or-pause. A cancellation must
            // instead preserve edited cells and continue compensating other cells.
            for (int n = 0; n < 64 && job.checked < plan.units.size() && System.nanoTime() < scheduler.deadline; n++) {
                if (job.valid.get(job.checked)) {
                    // A world ledger can be newer than this chunk after an interrupted save.
                    // Never adopt a same-type replacement whose terrain receipt was invalidated.
                    if (!ownsUnit(job, level, job.checked)) {
                        book.invalidate(job,job.checked++);
                        continue;
                    }
                    String reason = WorldWork.verify(player, MachineSettings.removal(job,job.checked), true, false);
                    if (reason != null) return scheduler.blocked(job, reason);
                }
                job.checked++;
            }
            return true;
        }

        boolean filling = !removing && !job.holes.isEmpty();
        int index = removing ? job.valid.previousSetBit(job.cursor - 1) : filling ? job.holes.nextSetBit(0) : job.cursor;
        if (removing && index < 0) {
            scheduler.finish(job, player);
            return true;
        }
        if (!removing && index >= plan.units.size()) return verify(scheduler, job, player);
        if (!removing && index >= plan.firstArm && job.readyControllers < plan.generated.size()) {
            String blocked = WorldWork.ensureController(player,plan,job.readyControllers);
            if (blocked != null) return scheduler.blocked(job,blocked);
            job.readyControllers++;
            scheduler.writes--;
            return true;
        }
        var unit = removing ? MachineSettings.removal(job,index) : plan.units.get(index);
        if (unit.weight() > scheduler.writes || unit.entities() > scheduler.entities) return false;
        if (job.physical!=null) {
            if (!removing) {
                String problem=job.physical.verify(player,unit.cells(),true);
                if (problem!=null) {
                    if (WorldWork.temporary(problem)) return scheduler.blocked(job,problem);
                    throw new IllegalArgumentException(problem);
                }
            }
            if (!job.physical.ready(level,unit.cells(),removing))
                return scheduler.blocked(job,"等待物理结构加载");
        }
        for (var cell : unit.cells()) if (!level.isLoaded(cell.pos()))
            return scheduler.blocked(job, "等待区块加载 " + cell.pos().toShortString());

        if (removing && (job.undo ? !untouched(book, job, index, level) : !ownsUnit(job, level, index)))
            return skip(book, job, index);
        String reason = WorldWork.verify(player, unit, removing, true);
        if (reason != null) {
            if (reason.contains("等待区块加载") || reason.contains("等待玩家或生物")) return scheduler.blocked(job, reason);
            if (job.undo) return skip(book, job, index);
            if (removing || reason.contains("目标位置已占用") && (job.blockedSince < 0 || scheduler.tick - job.blockedSince < 200))
                return scheduler.blocked(job, reason);
            throw new IllegalStateException(reason);
        }
        if (removing && !job.valid.get(index)) return true;
        job.blockedSince = -1;
        job.set(job.undo ? "UNDO" : removing ? "DEMOLISHING" : "COMMITTING", job.undo ? "正在撤回" : removing ? "正在拆除" : "正在施工");
        scheduler.writes -= unit.weight();
        scheduler.entities -= unit.entities();
        if (book.journal != null) book.journal.first(job.id, job.owner, "WRITE");
        if (removing) {
            var cost = job.cost(index);
            book.invalidate(job, index);
            try {
                WorldWork.apply(level, unit, true);
            } catch (RuntimeException | LinkageError ex) {
                // A removal callback may have changed only part of a compound.
                // Never mint a refund for that unit or re-run its callback.
                JobBook.LOG.warn("Unconfirmed removal {} unit {}", job.id, index, ex);
                job.missingOnUndo += unit.weight();
                job.cursor = index;
                return true;
            }
            SiteReceipts.removed(level,job,index,cost);
            if (job.tier != Tier.CREATIVE) job.payments.dismantle(job.owner, index, cost,
                job.uninstalled.containsKey(index) ? job.uninstalled.get(index) : java.util.Map.of());
            job.cursor = index;
        } else {
            try {
                WorldWork.apply(level, unit, false);
            } catch (RuntimeException | LinkageError failure) {
                // If cleanup could not prove the whole unit is absent, reserve
                // its cost instead of refunding a still-present structure.
                if (unit.cells().stream().anyMatch(c -> !level.getBlockState(c.pos()).isAir())) {
                    if (filling) job.holes.clear(index);
                    else {
                        debit(job,index);
                        job.cursor++;
                    }
                }
                throw failure;
            }
            if (filling) job.holes.clear(index);
            else {
                debit(job,index);
                job.cursor++;
            }
            book.register(job,index);
            SiteReceipts.placed(level,job,index);
            if (job.physical!=null) job.physical.placed(level,unit.cells());
            MachineSettings.remember(level,job,index);
            if (job.holes.isEmpty() && job.cursor == plan.units.size()) {
                job.retry = scheduler.tick + 2;
                job.settleUntil = scheduler.tick + 5;
            }
        }
        if (scheduler.tick - job.estimateTick >= 5) {
            int delta = Math.abs(job.cursor - job.estimateCursor);
            int left = removing ? job.cursor : plan.units.size() - job.cursor;
            if (delta > 0) job.remainingMillis = (long)Math.ceil(scheduler.tickMillis() * (scheduler.tick - job.estimateTick) * left / delta);
            job.estimateTick = scheduler.tick;
            job.estimateCursor = job.cursor;
        }
        book.setDirty();
        return true;
    }

    static void debit(Job job, int index) {
        if (job.tier == Tier.CREATIVE) return;
        var cost = job.plan.units.get(index).recipe().cost();
        job.payments.commit(index, cost);
        job.escrow.mergeAll(cost, -1);
    }

    private static boolean skip(JobBook book, Job job, int index) {
        job.missingOnUndo += job.plan.units.get(index).weight();
        book.invalidate(job, index);
        job.cursor = index;
        return true;
    }

    private static boolean ownsUnit(Job job, ServerLevel level, int index) {
        if (!job.witnessed) return true;
        for (var cell : job.plan.units.get(index).cells()) {
            if (level.isLoaded(cell.pos()) && !SiteReceipts.owns(level,job,cell.pos())) return false;
        }
        return true;
    }

    private static boolean untouched(JobBook book, Job job, int index, ServerLevel level) {
        var unit = job.plan.units.get(index);
        for (var cell : unit.cells()) {
            var owner = book.find(level, cell.pos());
            if (owner == null || owner.job() != job || owner.index() != index
                || !SiteReceipts.owns(level,job,cell.pos()) || !MachineSettings.unchanged(level,job,cell)
                || !WorldWork.isTransientShape(cell.state(), level.getBlockState(cell.pos()))) return false;
        }
        return true;
    }

    private static boolean verify(Scheduler scheduler, Job job, ServerPlayer player) {
        var level = player.serverLevel();
        var plan = job.plan;
        // Machine and connection pass. Consume the same global write and block
        // entity budgets as initial placement, including on repair passes.
        int count = job.attempt == 0 ? plan.units.size() : job.repair.size();
        if (job.prepared < count) {
            for (int n = 0; n < 64 && job.prepared < count && System.nanoTime() < scheduler.deadline; n++) {
                int i = job.attempt == 0 ? job.prepared : job.repair.getInt(job.prepared);
                if (!job.valid.get(i)) throw changed(job, i);
                var unit = plan.units.get(i);
                if (unit.weight() > scheduler.writes || unit.entities() > scheduler.entities) return n != 0;
                for (var cell : unit.cells()) if (!level.isLoaded(cell.pos()))
                    return scheduler.blocked(job, "等待区块加载 " + cell.pos().toShortString());
                MachineSettings.initialize(level,job,i);
                job.prepared++;
                scheduler.writes -= unit.weight();
                scheduler.entities -= unit.entities();
            }
            if (job.prepared == count) job.retry = Math.max(job.settleUntil, scheduler.tick + 2);
            return true;
        }

        if (job.verifiedControllers < plan.generated.size()) {
            String blocked = WorldWork.ensureController(player,plan,job.verifiedControllers);
            if (blocked != null) return scheduler.blocked(job,blocked);
            scheduler.writes--;
            job.verifiedControllers++;
            return true;
        }

        // Compact the failed indices in place. An entire building is verified
        // just once. Subsequent passes only visit the failing units.
        for (int n = 0; n < 64 && job.verified < count && System.nanoTime() < scheduler.deadline; n++) {
            int i = job.attempt == 0 ? job.verified : job.repair.getInt(job.verified);
            if (!job.valid.get(i)) throw changed(job, i);
            var unit = plan.units.get(i);
            for (var cell : unit.cells()) if (!level.isLoaded(cell.pos()))
                return scheduler.blocked(job, "等待区块加载 " + cell.pos().toShortString());
            String error = WorldWork.verifyPlaced(level, unit);
            if (error != null) {
                if (job.attempt >= 2) {
                    if (!MachineSettings.describe(job, i, level)) throw new IllegalStateException(error);
                    MachineSettings.creditAbsent(job, i, level);
                } else if (job.attempt == 0) job.repair.add(i);
                else job.repair.set(job.repairs++, i);
            }
            job.verified++;
        }
        if (job.verified < count) return true;
        if (job.attempt > 0) job.repair.size(job.repairs);
        if (!job.repair.isEmpty()) {
            job.attempt++;
            job.verified = job.prepared = job.repairs = 0;
            job.retry = scheduler.tick + job.attempt * 3;
            return true;
        }
        if (!job.issues.isEmpty()) {
            job.decision = true;
            job.set("CONFIG", job.issues.size() + " 处设置未还原，请选择继续或撤回");
            job.send(player, scheduler.tick, true);
            scheduler.book.setDirty();
            return false;
        }
        scheduler.finish(job, player);
        return true;
    }

    private static IllegalStateException changed(Job job, int i) {
        return new IllegalStateException("施工期间方块发生变化 " + job.plan.units.get(i).cells().getFirst().pos().toShortString());
    }
}
