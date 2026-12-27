package com.vitalink.printer.server;

import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Tier;
import com.vitalink.printer.Wire;
import com.vitalink.printer.compat.Compat;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/** Transient viewing grants and short, server-validated work leases. */
public final class Helpers {
    private Helpers() {}

    private static boolean open(Job job, ServerPlayer owner) {
        return owner != null && job.authorized(owner) && job.tier != Tier.CREATIVE && !job.quarantine
            && job.active() && job.prepaid && (job.stage == Job.Stage.ACTIVE || job.stage == Job.Stage.QUEUED || job.stage == Job.Stage.COMMIT)
            && !job.phase.equals("COMPLETED") && !job.phase.equals("REMOVED");
    }

    static boolean allowed(Job job, ServerPlayer owner, ServerPlayer viewer) {
        int range = JobConfig.SHARE_RANGE.get();
        return open(job, owner) && !viewer.getUUID().equals(owner.getUUID()) && viewer.isAlive() && !viewer.isSpectator()
            && viewer.level() == owner.level() && job.area.distanceToSqr(viewer.getEyePosition()) <= range * range
            && Compat.sameTeam(owner, viewer);
    }

    static Blueprint preview(Job job, ServerPlayer viewer) {
        if (!job.watchers.contains(viewer.getUUID()) || job.preview == null || job.preview.isCompletedExceptionally()) return null;
        var owner = viewer.getServer().getPlayerList().getPlayer(job.owner);
        return allowed(job, owner, viewer) ? job.preview.getNow(null) : null;
    }

    private static void revoke(Job job, UUID id, ServerPlayer viewer) {
        job.helpers.remove(id);
        if (viewer != null)
            Wire.send(viewer, new Wire.State(job.id, "", "", job.dimension.location().toString(), job.anchor,
                job.rotation, job.mirror, job.tier, "REMOVED", 0, 0, "", List.of(), true, "", 0, false));
    }

    static void broadcast(Job job, ServerPlayer owner, int tick) {
        var players = owner.getServer().getPlayerList();
        boolean active = open(job, owner);
        job.watchers.removeIf(id -> {
            var viewer = players.getPlayer(id);
            if (active && viewer != null && allowed(job, owner, viewer)) {
                job.send(viewer, tick, false);
                return false;
            }
            revoke(job, id, viewer);
            return true;
        });
        if (!active) clear(job);
    }

    private static void clear(Job job) {
        job.helpers.clear();
        job.maidAim.clear();
        job.preview = null;

    }

    static void refresh(MinecraftServer server, JobBook book) {
        var players = server.getPlayerList();
        int tick = server.getTickCount();
        for (Job job : book.work) {
            var owner = players.getPlayer(job.owner);
            if (!open(job, owner)) {
                for (var id : job.watchers) revoke(job, id, players.getPlayer(id));
                job.watchers.clear();
                clear(job);
                continue;
            }
            job.watchers.removeIf(id -> {
                var viewer = players.getPlayer(id);
                if (viewer != null && allowed(job, owner, viewer)) return false;
                revoke(job, id, viewer);
                return true;
            });
            boolean wanted = false;
            for (var viewer : players.getPlayers()) {
                if (job.watchers.contains(viewer.getUUID()) || !allowed(job, owner, viewer)) continue;
                wanted = true;
                if (job.preview == null && tick >= job.retryPreview) job.preview = SharedPreview.create(job.original);
                if (job.preview == null || !job.preview.isDone()) break;
                if (job.preview.isCompletedExceptionally()) {
                    job.preview = null;
                    job.retryPreview = tick + 200;
                    break;
                }
                job.watchers.add(viewer.getUUID());
                job.send(viewer, tick, false);
            }
            if (!wanted && job.watchers.isEmpty()) job.preview = null;
        }
    }

    static void releaseOthers(JobBook book, Job job, UUID actor) {
        for (Job other : book.work) {
            if (other == job) continue;
            if (other.owner.equals(actor)) other.aimingUntil = 0;
            if (other.helpers.remove(actor) != null) {
                other.maidAim.remove(actor);
                other.lastSent = -1;
            }
        }
    }

    static void hold(JobBook book, Job job, ServerPlayer player, int tick) {
        var id = player.getUUID();
        var tier = Tier.held(player);
        if (!job.active() || job.cancelStart >= 0 || job.stage != Job.Stage.ACTIVE || tier == null || !player.getAbilities().mayBuild) return;
        if (job.owner.equals(id)) {
            if (tier != job.tier || !job.nearby(player)) return;
            job.aimingUntil = tick + 6;
        } else {
            if (tier == Tier.CREATIVE || preview(job, player) == null) return;
            if (job.helpers.put(id, tick + 6) == null) job.lastSent = -1;
        }
        releaseOthers(book, job, id);
    }

    static List<LivingEntity> workers(Job job, ServerPlayer owner, int tick) {
        List<LivingEntity> workers = new ArrayList<>();
        if (job.aimingUntil >= tick && job.aimed(owner)) workers.add(owner);
        if (job.helpers.isEmpty()) return workers;
        job.helpers.entrySet().removeIf(entry -> {
            var id = entry.getKey();
            var actor = owner.serverLevel().getEntity(id);
            BlockPos aim = job.maidAim.get(id);
            if (entry.getValue() >= tick && actor instanceof LivingEntity living) {
                Tier tier = held(living);
                boolean valid = living instanceof ServerPlayer player
                    ? player.getAbilities().mayBuild && allowed(job, owner, player)
                    : aim != null && entry.getValue() == tick && open(job, owner) && Compat.ownedMaid(owner, living);
                if (valid && tier != null && tier != Tier.CREATIVE && job.aimed(living, tier, aim)) {
                    workers.add(living);
                    return false;
                }
            }
            job.maidAim.remove(id);
            job.lastSent = -1;
            return true;
        });
        return workers;
    }

    static Tier held(LivingEntity actor) {
        return actor instanceof ServerPlayer player ? Tier.held(player) : Tier.of(actor.getMainHandItem());
    }

    @Nullable
    public static BlockPos target(ServerPlayer owner, LivingEntity maid) {
        JobBook book = ServerJobs.current();
        Tier tier = held(maid);
        if (book == null || tier == null || tier == Tier.CREATIVE || !Compat.ownedMaid(owner, maid)) return null;
        BlockPos best = null;
        double score = Double.MAX_VALUE;
        int tick = owner.getServer().getTickCount();
        Vec3 eye = maid.getEyePosition();
        for (Job job : book.work) {
            if (job.stage != Job.Stage.ACTIVE || !open(job, owner) || !job.compiled || job.area.distanceToSqr(eye) > 128 * 128) continue;
            boolean preferred = job.aimingUntil >= tick && job.aimed(owner);
            int count = job.plan.units.size();
            // Bounded samples cover the full height even on very large projections.
            for (int i = 0; i < Math.min(96, count); i++) {
                int index = count <= 96 ? i : (int) ((i * (long) count / 96 + tick / 20) % count);
                BlockPos pos = job.plan.units.get(index).cells().getFirst().pos();
                if (job.physical!=null) pos=job.physical.project(pos);
                double distance = pos.distToCenterSqr(eye);
                if (distance > 128 * 128 || !maid.level().isLoaded(pos)) continue;
                double value = distance + (preferred ? 0 : 65536);
                if (value >= score) continue;
                if (distance <= (double)tier.range() * tier.range() && !job.aimed(maid, tier, pos)) continue;
                score = value;
                best = pos;
            }
        }
        return best;
    }

    public static boolean assist(ServerPlayer owner, LivingEntity maid, BlockPos aim) {
        JobBook book = ServerJobs.current();
        Tier tier = held(maid);
        if (book == null || maid instanceof ServerPlayer || !Compat.ownedMaid(owner, maid)
            || tier == null || tier == Tier.CREATIVE || Compat.maidInventory(maid) == null) return false;
        for (Job job : book.work) {
            if (job.stage != Job.Stage.ACTIVE || !open(job, owner) || job.physical==null && !job.plan.occupied.containsKey(aim.asLong())
                || !job.aimed(maid, tier, aim)) continue;
            UUID id = maid.getUUID();
            if (job.helpers.put(id, owner.getServer().getTickCount()) == null) {
                releaseOthers(book, job, id);
                job.lastSent = -1;
            }
            job.maidAim.put(id, aim);
            return true;
        }
        return false;
    }
}
