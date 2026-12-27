package com.vitalink.printer.server.mixin;

import com.vitalink.printer.server.WorldWork;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.material.Fluid;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
abstract class FluidTickMixin {
    @Inject(method = "tickFluid", at = @At("HEAD"), cancellable = true)
    private void printer$finishSourceGroup(BlockPos pos, Fluid fluid, CallbackInfo callback) {
        if (WorldWork.deferSource((ServerLevel)(Object)this, pos, fluid)) callback.cancel();
    }
}
