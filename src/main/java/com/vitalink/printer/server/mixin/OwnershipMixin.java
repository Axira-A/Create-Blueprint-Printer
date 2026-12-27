package com.vitalink.printer.server.mixin;

import com.vitalink.printer.server.ServerJobs;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Observe the common write path, including moves, explosions and direct mod writes. */
@Mixin(LevelChunk.class)
abstract class OwnershipMixin {
    @Inject(method = "setBlockState", at = @At("RETURN"))
    private void printer$changed(BlockPos pos, BlockState next, boolean moving, CallbackInfoReturnable<BlockState> result) {
        BlockState old = result.getReturnValue();
        if (old != null && ((LevelChunk)(Object)this).getLevel() instanceof ServerLevel level)
            ServerJobs.changed(level, pos, old, next, moving);
    }
}
