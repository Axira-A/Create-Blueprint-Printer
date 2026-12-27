package com.vitalink.printer.server;

import com.vitalink.printer.Tier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

/** Server-clock hold. Replayed packets in one tick never advance the timer.
 * A final heartbeat at or after tick 40 is required, even within the lease. */
final class Cancellation {
    static final int HOLD_TICKS = 40;
    private Cancellation() {}

    private static ItemStack device(Job job, ServerPlayer player) {
        return Tier.of(player.getMainHandItem()) == job.tier ? player.getMainHandItem() : player.getOffhandItem();
    }

    private static boolean eligible(Job job, ServerPlayer player) {
        return player != null && job.active() && job.authorized(player) && job.prepaid
            && (job.stage == Job.Stage.ACTIVE || job.stage == Job.Stage.QUEUED || job.stage == Job.Stage.COMMIT)
            && job.aimed(player);
    }

    static boolean valid(Job job, ServerPlayer player, int tick) {
        return job.cancelStart >= 0 && tick - job.cancelLast <= 6 && eligible(job, player)
            && player.getInventory().selected == job.cancelSlot && device(job, player) == job.cancelDevice;
    }

    static void pulse(Job job, ServerPlayer player, int tick) {
        if (!job.owner.equals(player.getUUID())) return;
        if (job.cancelStart >= 0 && !valid(job, player, tick)) stop(job);
        if (!eligible(job, player)) return;
        if (job.cancelStart < 0) {
            job.priorPhase = job.phase;
            job.priorMessage = job.message;
            job.cancelStart = tick;
            job.cancelSlot = player.getInventory().selected;
            job.cancelDevice = device(job, player);
            job.aimingUntil = 0;
            job.activeWorkers = 0;
            job.set("CANCELLING", "正在取消打印");
        }
        job.cancelLast = tick;
    }

    static boolean advance(Scheduler scheduler, Job job, ServerPlayer player) {
        job.cancelTicks = Math.clamp(scheduler.tick - job.cancelStart, 0, HOLD_TICKS);
        if (job.cancelLast - job.cancelStart < HOLD_TICKS) return false;
        scheduler.cancel(job, player);
        return true;
    }

    static void stop(Job job) {
        if (job.cancelStart < 0) return;
        job.cancelStart = job.cancelLast = -1;
        job.cancelTicks = 0;
        job.cancelDevice = null;
        job.set(job.priorPhase, job.priorMessage);
    }
}
