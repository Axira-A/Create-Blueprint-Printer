package com.vitalink.printer.compat;

import com.github.tartaricacid.touhoulittlemaid.api.ILittleMaid;
import com.github.tartaricacid.touhoulittlemaid.api.LittleMaidExtension;
import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.task.TaskManager;
import com.mojang.datafixers.util.Pair;
import com.vitalink.printer.Printer;
import com.vitalink.printer.Tier;
import com.vitalink.printer.server.Helpers;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.BlockPosTracker;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** Discovered by Touhou Little Maid only when that mod is present. */
@LittleMaidExtension
public final class MaidExtension implements ILittleMaid {
    static final ResourceLocation PRINTING = Printer.id("printing");

    @Override public void addMaidTask(TaskManager manager) { manager.add(new PrintTask()); }

    @Nullable
    static IItemHandler inventory(LivingEntity entity) {
        // getAvailableInv(false) also exposes both hands, including the printer.
        return entity instanceof EntityMaid maid ? maid.getAvailableBackpackInv() : null;
    }

    static boolean ownedBy(ServerPlayer owner, LivingEntity actor) {
        // TLM resolves getOwner() through the server's online player list.
        return actor instanceof EntityMaid maid && maid.isTame()
                && owner.getUUID().equals(maid.getOwnerUUID()) && maid.getOwner() == owner;
    }

    private static final class PrintTask implements IMaidTask {
        @Override public ResourceLocation getUid() { return PRINTING; }
        @Override public ItemStack getIcon() { return Printer.DEVICES.get(Tier.BASIC).get().getDefaultInstance(); }
        @Override @Nullable public SoundEvent getAmbientSound(EntityMaid maid) { return null; }
        @Override public boolean enableLookAndRandomWalk(EntityMaid maid) { return false; }

        @Override public List<Pair<String, Predicate<EntityMaid>>> getConditionDescription(EntityMaid maid) {
            return List.of(Pair.of("has_printer", actor -> Tier.of(actor.getMainHandItem()) != null));
        }

        @Override public List<Pair<Integer, BehaviorControl<? super EntityMaid>>> createBrainTasks(EntityMaid maid) {
            // The maid brain appends its own behaviors to this list.
            List<Pair<Integer, BehaviorControl<? super EntityMaid>>> tasks = new ArrayList<>();
            tasks.add(Pair.of(5, new PrintBehavior()));
            return tasks;
        }
    }

    /** Per-maid brain state, with no static references to players, levels or work orders. */
    private static final class PrintBehavior extends Behavior<EntityMaid> {
        private long searchAt, pulseAt;
        private BlockPosTracker focus;
        private WalkTarget path;

        PrintBehavior() {
            super(Map.of(MemoryModuleType.LOOK_TARGET, MemoryStatus.REGISTERED,
                    MemoryModuleType.WALK_TARGET, MemoryStatus.REGISTERED));
        }

        @Nullable
        private ServerPlayer operator(EntityMaid maid) {
            if (!maid.isAlive() || !maid.isTame() || maid.isMaidInSittingPose() || maid.isPassenger()
                    || maid.isSleeping() || maid.guiOpening || maid.isUsingItem()
                    || !maid.getBrain().isActive(Activity.WORK) || !PRINTING.equals(maid.getTask().getUid())
                    || Tier.of(maid.getMainHandItem()) == null) return null;
            if (!(maid.getOwner() instanceof ServerPlayer owner) || !owner.isAlive() || owner.isSpectator()
                    || owner.level() != maid.level() || !owner.getUUID().equals(maid.getOwnerUUID())) return null;
            return owner;
        }

        @Override protected boolean checkExtraStartConditions(ServerLevel level, EntityMaid maid) {
            return level.getGameTime() >= searchAt && operator(maid) != null;
        }

        @Override protected boolean timedOut(long time) { return false; }

        @Override protected boolean canStillUse(ServerLevel level, EntityMaid maid, long time) {
            return operator(maid) != null && (focus != null || time >= searchAt);
        }

        @Override protected void tick(ServerLevel level, EntityMaid maid, long time) {
            ServerPlayer owner = operator(maid);
            if (owner == null) return;
            if (time >= searchAt) {
                searchAt = time + 20;
                BlockPos aim = Helpers.target(owner, maid);
                if (aim == null || !level.isLoaded(aim)) {
                    clear(maid);
                    return;
                }
                if (focus == null || !focus.currentBlockPosition().equals(aim)) {
                    clear(maid);
                    focus = new BlockPosTracker(aim.immutable());
                }
            }
            if (focus == null) return;
            BlockPos aim = focus.currentBlockPosition();
            if (!level.isLoaded(aim)) {
                clear(maid);
                return;
            }
            var brain = maid.getBrain();
            var target = Vec3.atCenterOf(aim);
            brain.setMemory(MemoryModuleType.LOOK_TARGET, focus);
            maid.getLookControl().setLookAt(target.x, target.y, target.z, 30f, 30f);
            double range = Tier.of(maid.getMainHandItem()).range();
            if (maid.getEyePosition().distanceToSqr(target) <= range * range && Helpers.assist(owner, maid, aim)) {
                stopWalking(maid);
                if (time >= pulseAt) {
                    maid.swing(InteractionHand.MAIN_HAND);
                    MaidPulse.send(maid, aim);
                    pulseAt = time + 8;
                }
            } else if (time == searchAt - 20 && maid.isWithinRestriction(aim)
                    && !brain.hasMemoryValue(MemoryModuleType.WALK_TARGET)
                    && maid.distanceToSqr(target) > 16) {
                // Leave a small gap to the projected face and let the normal navigator handle obstacles.
                path = new WalkTarget(focus, .65f, 3);
                brain.setMemory(MemoryModuleType.WALK_TARGET, path);
            }
        }

        private void stopWalking(EntityMaid maid) {
            var brain = maid.getBrain();
            if (path != null && brain.getMemory(MemoryModuleType.WALK_TARGET).orElse(null) == path)
                brain.eraseMemory(MemoryModuleType.WALK_TARGET);
            path = null;
        }

        private void clear(EntityMaid maid) {
            stopWalking(maid);
            var brain = maid.getBrain();
            if (focus != null && brain.getMemory(MemoryModuleType.LOOK_TARGET).orElse(null) == focus)
                brain.eraseMemory(MemoryModuleType.LOOK_TARGET);
            focus = null;
            pulseAt = 0;
        }

        @Override protected void stop(ServerLevel level, EntityMaid maid, long time) {
            clear(maid);
        }
    }
}
