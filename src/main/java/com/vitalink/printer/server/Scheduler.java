package com.vitalink.printer.server;

import com.vitalink.printer.Tier;
import com.vitalink.printer.server.Job.Stage;
import com.vitalink.printer.server.Materials.Bag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

import java.util.*;

/** Fair, time-sliced server work. Only a validated hold advances logical work. */
final class Scheduler {
    final MinecraftServer server;
    final JobBook book;
    final int tick;
    int writes, entities;
    long deadline;

    Scheduler(MinecraftServer server, JobBook book) {
        this.server = server;
        this.book = book;
        tick = server.getTickCount();
    }

    /** Rebuild ownership before the first player can break and replace a block.
     * Never resume world mutation merely because a previous server stopped. */
    void restore() {
        for (Job job : book.jobs.values()) {
            try {
                ServerLevel level = Objects.requireNonNull(server.getLevel(job.dimension));
                while (!job.plan.compile(level, job.original, job.anchor, job.rotation, job.mirror,job.physical)) {}
                job.compiled = true;
                job.validateRestore();
                if (job.physical!=null && job.stage==Stage.COMMIT) job.physical.relock(level);
                if (job.stage == Stage.COMMIT || job.stage == Stage.QUEUED && job.escrow.equals(job.plan.need)) job.prepaid = true;
                boolean interrupted = book.journal != null && book.journal.interrupted(job.id);
                job.unclean = interrupted;
                if (interrupted && book.journal.witnessed(job.id) && job.prepaid &&
                        (job.stage==Stage.ACTIVE || job.stage==Stage.QUEUED || job.stage==Stage.COMMIT)) {
                    job.stage=Stage.COMMIT;
                    job.done=job.total();
                    job.witnessed=true;
                }
                job.reconcilingPrefix=job.witnessed && job.stage==Stage.COMMIT && !job.decision
                    && (interrupted || job.resume) && job.cursor<job.plan.units.size();
                job.scanAhead=job.cursor;
                job.quarantine = false;
                if (interrupted && job.stage != Stage.BUILDING && !job.decision) job.resume = true;
                for (int i = job.valid.nextSetBit(0); i >= 0; i = job.valid.nextSetBit(i + 1))
                    book.register(job, i);
                if (job.stage != Stage.BUILDING) {
                    job.reconciling = job.reconcilingPrefix || !job.valid.isEmpty() && (job.resume || interrupted);
                    if (book.local.waiting(job.id)) {
                        job.resume = true;
                        job.set("RECOVERING", LocalReceipts.WAITING);
                    } else if (job.reconciling) job.set("RECOVERING", "正在核对已放置的方块");
                    else if (job.decision || job.resume || job.reversed()) job.recovered("现场已保留，可续打或撤回");
                    else if (job.stage == Stage.CHECK) job.set("CHECK", "正在校验");
                    job.lastSent = -1;
                }
                if (job.migrated || interrupted) book.setDirty();
            } catch (RuntimeException | LinkageError ex) {
                if (job.stage == Stage.CHECK && job.escrow.isEmpty()) reject(job, ex);
                else isolate(job, ex);
            }
        }
        book.work.removeIf(j -> j.stage == Stage.BUILDING || j.quarantine);
    }

    void budget() {
        long mspt = server.getAverageTickTimeNanos() / 1_000_000;
        boolean paused = mspt >= JobConfig.PAUSE.get();
        int divisor = mspt >= JobConfig.SLOW.get() ? 2 : 1;
        writes = paused && tick % 4 != 0 ? 0 : JobConfig.WRITES.get();
        entities = JobConfig.ENTITIES.get();
        deadline = System.nanoTime() + (long)(JobConfig.MILLIS.get() * 1_000_000 / divisor);
    }

    void run() {
        if (book.work.isEmpty()) return;
        budget();
        int idle = 0;
        while (idle < book.work.size() && System.nanoTime() < deadline) {
            Job job = book.work.removeFirst();
            var player = server.getPlayerList().getPlayer(job.owner);
            boolean progress = false;
            try {
                progress = step(job, player);
            } catch (RuntimeException | LinkageError ex) {
                fail(job, player, ex);
            }
            if (!job.quarantine && job.stage != Stage.BUILDING && book.jobs.containsKey(job.id)) book.work.addLast(job);
            idle = progress ? 0 : idle + 1;
        }
    }

    boolean step(Job job, ServerPlayer player) {
        boolean progress = false;
        if (job.cancelStart >= 0 && !Cancellation.valid(job, player, tick)) Cancellation.stop(job);
        if (player == null || !job.authorized(player)) {
            if (job.stage == Stage.ACTIVE && job.active()) {
                job.aimingUntil = 0;
                job.helpers.clear();
                job.maidAim.clear();
                job.activeWorkers = 0;
                job.set("PAUSED", "部署者暂时离线或不在当前维度");
            }
            return false;
        }
        // Keep the affected order read-only while a separately saved pack,
        // player or network might already have received (or retained) the stock.
        if (book.local.waiting(job.id)) {
            job.resume = true;
            job.set("RECOVERING", LocalReceipts.WAITING);
            if (job.lastSent < 0) job.send(player, tick, false);
            return false;
        }
        if (job.resume && "RECOVERING".equals(job.phase) && !job.reconciling)
            job.recovered("现场已保留，可续打或撤回");
        if (job.rejected) {
            job.send(player, tick, false);
            if (job.escrow.isEmpty() && job.live == 0) book.remove(job);
            return false;
        }
        if (job.cancelStart >= 0) {
            if (Cancellation.advance(this, job, player)) return false;
        } else if (job.reconciling && job.retry <= tick) {
            progress = reconcile(job, player.serverLevel());
        } else if (job.active()) {
            if (job.stage == Stage.ACTIVE) {
                if (job.lastLogic != tick) {
                    job.lastLogic = tick;
                    logic(job, player);
                }
            } else if (job.retry <= tick && (job.nearby(player) || job.stage != Stage.CHECK)) {
                progress = advance(job, player);
            }
        }
        int interval = job.cancelStart >= 0 ? 2 : JobConfig.SYNC.get();
        if (job.stage != Stage.BUILDING && book.jobs.containsKey(job.id)
            && (job.lastSent < 0 || (job.phase.equals("PRINTING") || job.phase.equals("DEMOLISHING")
                || job.phase.equals("UNDO") || job.phase.equals("COMMITTING") || job.cancelStart >= 0)
                && tick - job.lastSent >= interval)) job.send(player, tick, false);
        return progress;
    }

    private boolean reconcile(Job job, ServerLevel level) {
        int i = job.valid.nextSetBit(job.resumeCursor);
        for (int n = 0; i >= 0 && n < 64 && System.nanoTime() < deadline; n++) {
            for (var cell : job.plan.units.get(i).cells()) {
                if (!level.isLoaded(cell.pos())) {
                    job.retry = tick + 20;
                    job.set("RECOVERING", "等待区块加载 " + cell.pos().toShortString());
                    return false;
                }
                if (!SiteReceipts.owns(level,job,cell.pos()) || !WorldWork.isTransientShape(cell.state(),level.getBlockState(cell.pos()))) {
                    // Older terrain can lack a paid unit that is already in
                    // SavedData. Only an entirely empty, unmarked unit is a gap.
                    if (job.stage==Stage.COMMIT && job.witnessed && !job.decision &&
                            job.plan.units.get(i).cells().stream().allMatch(c -> level.isLoaded(c.pos())
                                && level.getBlockState(c.pos()).isAir() && !SiteReceipts.edited(level,job,c.pos())
                                && !SiteReceipts.owns(level,job,c.pos()))) job.holes.set(i);
                    book.invalidate(job, i);
                    break;
                }
            }
            job.resumeCursor = i + 1;
            i = job.valid.nextSetBit(job.resumeCursor);
        }
        if (i < 0) {
            if (job.reconcilingPrefix && !recoverAhead(job,level)) return job.retry<=tick;
            job.reconciling = false;
            job.recovered("已核对 " + job.live + " 格，现场已保留");
            book.setDirty();
        }
        return true;
    }

    /** Chunks can be newer than the job book, even non-contiguously. The
     * scan is read-only. Replay the receipt prefix only once and keep empty
     * gaps for an explicit resume or an unused-material refund. */
    private boolean recoverAhead(Job job, ServerLevel level) {
        int count=job.plan.units.size();
        int budget=64;
        while (job.scanAhead<count && budget-->0 && System.nanoTime()<deadline) {
            int i=job.scanAhead;
            var unit=job.plan.units.get(i);
            for (var c:unit.cells()) {
                if (!level.isLoaded(c.pos())) return blockedForRecovery(job,c.pos());
                if (SiteReceipts.owns(level,job,c.pos()) || SiteReceipts.edited(level,job,c.pos()))
                    job.aheadLimit=i;
            }
            job.scanAhead++;
        }
        if(job.scanAhead<count)return false;
        while (job.cursor<=job.aheadLimit && budget-->0 && System.nanoTime()<deadline) {
            int i=job.cursor;
            var unit=job.plan.units.get(i);
            boolean claimed=true, empty=true;
            for(var cell:unit.cells()) {
                var p=cell.pos();
                if (!level.isLoaded(p)) return blockedForRecovery(job,p);
                boolean owned=SiteReceipts.owns(level,job,p);
                if (!owned || book.find(level,p)!=null || !WorldWork.isTransientShape(cell.state(),level.getBlockState(p)))
                    claimed=false;
                if (owned || SiteReceipts.edited(level,job,p) || !level.getBlockState(p).isAir()) empty=false;
            }
            Construction.debit(job,i);
            if (claimed) book.register(job,i);
            else if (empty) job.holes.set(i);
            job.cursor++;
            job.resumeCursor=job.cursor;
            book.setDirty();
        }
        return job.cursor>job.aheadLimit;
    }

    private boolean blockedForRecovery(Job job, net.minecraft.core.BlockPos pos) {
        job.retry=tick+20;
        job.set("RECOVERING","等待区块加载 "+pos.toShortString());
        return false;
    }

    void resume(Job job, ServerPlayer player) {
        if (!job.resume || book.local.waiting(job.id) || job.reconciling || job.decision || job.reversed() || job.quarantine || !job.nearby(player)
            || Tier.held(player) != job.tier) return;
        if ((job.stage == Stage.ACTIVE || job.stage == Stage.QUEUED) && !job.prepaid
                && !Order.pay(book, player, job)) {
            job.set("RESUME", "仍有材料缺口，补齐后续打");
            job.send(player, tick, true);
            return;
        }
        job.resume = false;
        job.checked = 0;
        job.retry = 0;
        switch (job.stage) {
            case CHECK -> job.set("CHECK", "正在校验");
            case ACTIVE -> job.set("PAUSED", "准备打印");
            case QUEUED -> job.set("QUEUED", "等待施工");
            case COMMIT -> job.set("COMMITTING", "正在续建");
            case DEMOLISH -> job.set(job.undo ? "UNDO" : "DEMOLISHING", "正在撤回");
            default -> { return; }
        }
        book.setDirty();
        job.send(player, tick, false);
    }

    /** There is deliberately no inventory scan in the printing hot path. */
    void logic(Job job, ServerPlayer player) {
        if (!job.prepaid || !job.active() || job.cancelStart >= 0) return;
        var workers = Helpers.workers(job, player, tick);
        if (job.activeWorkers != workers.size()) job.lastSent = -1;
        job.activeWorkers = workers.size();
        if (workers.isEmpty()) {
            if (job.phase.equals("PRINTING")) job.set("PAUSED", "打印已暂停");
            return;
        }
        if (job.tier == Tier.CREATIVE) {
            job.done = job.total();
            job.remainingMillis = 0;
        } else {
            long sum = 0;
            for (var actor : workers) sum += JobConfig.LIMITS.get(Helpers.held(actor)).speed().get();
            long cap = (long) JobConfig.LIMITS.get(job.tier).speed().get() * JobConfig.MULTIPLIER.get();
            int rate = (int)Math.min(Integer.MAX_VALUE, Math.min(cap, sum));
            long credit = job.credit + (long)rate;
            job.done += Math.min(job.total() - job.done, (int)(credit / 20));
            job.credit = (int)(credit % 20);
            job.smoothRate = job.smoothRate == 0 ? rate : job.smoothRate + (rate - job.smoothRate) * .18;
            double remaining = Math.max(0, (job.total() - job.done) * 20.0 - job.credit);
            job.remainingMillis = (long)Math.ceil(remaining * tickMillis() / job.smoothRate);
            job.set("PRINTING", "正在打印");
        }
        book.setDirty();
        if (job.done == job.total()) {
            job.stage = Stage.QUEUED;
            job.helpers.clear();
            job.maidAim.clear();
            job.aimingUntil = 0;
            job.activeWorkers = 0;
            job.checked = 0;
            job.set("QUEUED", "等待施工");
        }
    }

    double tickMillis() { return Math.max(50d, server.getAverageTickTimeNanos() / 1e6); }

    boolean advance(Job job, ServerPlayer player) {
        var level = player.serverLevel();
        if (!job.compiled) {
            for (int n = 0; n < 128 && System.nanoTime() < deadline; n++) {
                if (job.plan.compile(level, job.original, job.anchor, job.rotation, job.mirror,job.physical)) {
                    job.compiled = true;
                    break;
                }
            }
            return true;
        }
        if (job.stage == Stage.CHECK || job.stage == Stage.QUEUED) {
            if (job.stage==Stage.CHECK && job.checked==0 && Quotes.restricted(job,player)) {
                job.set("SHORT","受限方块需要替换");
                job.send(player,tick,true);
                book.remove(job);
                return false;
            }
            if (job.stage == Stage.QUEUED && locked(job)) return false;
            int units = job.plan.units.size();
            int flows = job.plan.flowing.size();
            int checks = units + flows + job.plan.generated.size();
            for (int n = 0; n < 64 && job.checked < checks && System.nanoTime() < deadline; n++) {
                int other = job.checked - units;
                String reason;
                if (other<0) {
                    var unit=job.plan.units.get(job.checked);
                    reason=job.physical==null?WorldWork.verify(player,unit,false,false):job.physical.verify(player,unit.cells(),false);
                } else {
                    var cell=other<flows?job.plan.flowing.get(other):job.plan.generated.get(other-flows);
                    reason=job.physical==null?WorldWork.verifyFlow(player,cell):job.physical.verify(player,List.of(cell),false);
                }
                if (reason != null) {
                    if (job.stage == Stage.CHECK && !WorldWork.temporary(reason)) {
                        reject(job, new IllegalArgumentException(reason));
                        return false;
                    }
                    return blocked(job, reason);
                }
                job.checked++;
            }
            if (job.checked == checks) {
                job.blockedSince = -1;
                if (job.stage == Stage.CHECK) {
                    if (Tier.held(player) != job.tier) {
                        reject(job, new IllegalArgumentException("打印设备已切换"));
                        return false;
                    }
                    if (!Order.pay(book, player, job)) {
                        job.set("SHORT", "材料不足，补齐后重新确认");
                        job.send(player, tick, true);
                        book.remove(job);
                        return false;
                    }
                    job.stage = Stage.ACTIVE;
                    job.remainingMillis = job.tier == Tier.CREATIVE ? 0 : (long)Math.ceil(
                        job.total() * 20d * tickMillis() / JobConfig.LIMITS.get(job.tier).speed().get());
                    job.set("POSITIONED", "准备打印");
                } else {
                    job.payments.verify(job.escrow);
                    if (job.tier != Tier.CREATIVE && !job.escrow.equals(job.plan.need))
                        throw new IllegalStateException("Unfunded project");
                    if (book.journal != null) {
                        book.journal.beginning(job);
                        job.witnessed=true;
                    }
                    job.stage = Stage.COMMIT;
                    job.estimateTick = tick;
                    job.set("COMMITTING", "正在施工");
                }
                book.setDirty();
            }
            return true;
        }
        return Construction.step(this, job, player);
    }

    boolean locked(Job job) {
        for (Job other : book.work) {
            if (other == job || other.resume || other.stage != Stage.COMMIT && other.stage != Stage.DEMOLISH) continue;
            if (other.owner.equals(job.owner) || other.dimension.equals(job.dimension) && other.area.intersects(job.area)) return true;
        }
        return false;
    }

    boolean blocked(Job job, String reason) {
        if (job.blockedSince < 0) job.blockedSince = tick;
        job.set(switch (job.stage) {
            case CHECK -> "CHECK";
            case DEMOLISH -> job.undo ? "UNDO" : "DEMOLISHING";
            default -> "BLOCKED";
        }, reason);
        job.retry = tick + 20;
        return false;
    }

    void cancel(Job job, ServerPlayer player) {
        if (job.stage == Stage.BUILDING || job.quarantine || job.undo || job.reconciling || book.local.waiting(job.id)) return;
        Cancellation.stop(job);
        job.helpers.clear();
        job.maidAim.clear();
        job.activeWorkers = 0;
        job.aimingUntil = 0;
        job.resume = job.decision = false;
        job.retry = 0;
        if (job.stage == Stage.COMMIT && job.live > 0) {
            job.stage = Stage.DEMOLISH;
            job.undo = true;
            job.checked = 0;
            job.cursor = job.plan.units.size();
            job.set("UNDO", "正在撤回");
            job.send(player, tick, false);
            book.setDirty();
            return;
        }
        finish(job, player);
    }

    void finish(Job job, ServerPlayer player) {
        if (job.physical!=null) job.physical.finish(Objects.requireNonNull(server.getLevel(job.dimension)),
            job.stage==Stage.COMMIT && job.live>0 && job.cursor==job.plan.units.size());
        book.setDirty();
        // Only a split save can have paid holes between later written units.
        // They did not reach disk, so their original contribution is unused.
        if (job.tier!=Tier.CREATIVE) for(int i=job.holes.nextSetBit(0); i>=0; i=job.holes.nextSetBit(i+1))
            job.payments.dismantle(job.owner,i,job.cost(i));
        job.holes.clear();
        job.payments.returnUnused(job.owner, job.escrow);
        if (!job.refunds.isEmpty()) {
            job.payments.due.computeIfAbsent(job.owner, ignored -> new Bag()).mergeAll(job.refunds, 1);
            job.refunds.clear();
        }
        for (var entry : job.payments.due.entrySet()) {
            UUID id = entry.getKey();
            Bag due = entry.getValue();
            var advance = job.previouslyDelivered.get(id);
            if (advance != null) LocalReceipts.subtract(due,advance);
            if (due.isEmpty()) continue;
            var inventoryDelivery = new Bag();
            var networkDelivery = new NetworkReview.Delivery(false);
            var recipient = id.equals(job.owner) ? player : server.getPlayerList().getPlayer(id);
            var account = book.account(id);
            if (recipient != null && book.local.hasReceipts(id)) book.local.reconcile(book, recipient);
            if (book.journal != null) book.journal.record(job.id, id, "REFUND " + due.save(server.registryAccess()));
            boolean stored = false;
            for (var key : List.copyOf(due.keySet())) {
                if (recipient != null) {
                    if (key.liquid() && account.source != 1)
                        due.add(key, -networkDelivery.send(book,recipient,job.id,key,due.count(key),true));
                    if (due.count(key) > 0) {
                        long amount = Materials.inventory(recipient,key,due.count(key),false);
                        due.add(key,-amount);
                        inventoryDelivery.add(key,amount);
                    }
                    if (!key.liquid() && account.source != 1 && due.count(key) > 0)
                        due.add(key, -networkDelivery.send(book,recipient,job.id,key,due.count(key),true));
                }
                if (due.count(key) > 0) {
                    stored = true;
                    account.storage.add(key, due.remove(key));
                }
            }
            if (recipient != null) {
                LocalReceipts.record(book,recipient,job.id,LocalReceipts.Kind.REFUND,inventoryDelivery);
                networkDelivery.finish(book,recipient,job.id,LocalReceipts.Kind.REFUND);
            }
            if (book.journal != null) book.journal.record(job.id, id, "REFUND_ROUTED");
            if (stored && recipient != null) ServerJobs.notice(recipient, "未送达材料已进入个人回收仓");
        }
        job.payments.due.clear();
        job.settings.clear();
        job.settings.trim();
        job.repair.clear();
        job.repair.trim();
        job.installedFilters.clear();
        job.remainingMillis = 0;
        job.set(job.live > 0 ? "COMPLETED" : "REMOVED", job.live > 0 ? "已登记建筑" :
            job.missingOnUndo > 0 ? "已撤回，保留改动或受保护部分 " + job.missingOnUndo + " 格" : "任务已结束");
        job.send(player, tick, false);
        if (job.live > 0) {
            job.stage = Stage.BUILDING;
            job.set("BUILDING", "已登记建筑");
            book.work.remove(job);
        } else book.remove(job);
    }

    private void reject(Job job, Throwable failure) {
        job.rejected = true;
        job.set("REJECTED", Objects.toString(failure.getMessage(), "不兼容的建筑结构"));
        JobBook.LOG.warn("Rejected blueprint {}: {}", job.original.hash(), failure.toString());
    }

    void fail(Job job, ServerPlayer player, Throwable failure) {
        if (job.stage == Stage.CHECK && job.escrow.isEmpty()) {
            reject(job, failure);
            if (player != null) {
                job.send(player, tick, false);
                book.remove(job);
            }
        } else if (!job.undo && job.stage != Stage.DEMOLISH && job.stage != Stage.BUILDING && player != null) {
            JobBook.LOG.error("Rolling back failed construction {}", job.id, failure);
            ServerJobs.notice(player, Objects.toString(failure.getMessage(), "施工失败，正在撤回"));
            try { cancel(job, player); }
            catch (RuntimeException | LinkageError error) { isolate(job, error); }
        } else isolate(job, failure);
    }

    void isolate(Job job, Throwable ex) {
        JobBook.LOG.error("Unable to reconcile printer receipt {}", job.id, ex);
        job.quarantine = true;
        job.set("QUARANTINED", Objects.toString(ex.getMessage(), "账目异常"));
        book.setDirty();
        job.send(server.getPlayerList().getPlayer(job.owner), tick, false);
    }
}
