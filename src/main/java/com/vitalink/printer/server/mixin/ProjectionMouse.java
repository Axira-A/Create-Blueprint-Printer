package com.vitalink.printer.server.mixin;

import com.vitalink.printer.client.Client;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

/** Consume calibrated deltas, leaving the vanilla cursor reset and normal input lifecycle intact. */
@Mixin(MouseHandler.class)
abstract class ProjectionMouse {
    @ModifyArgs(method="turnPlayer",at=@At(value="INVOKE",target="Lnet/minecraft/client/player/LocalPlayer;turn(DD)V"))
    private void printer$rotate(Args args) {
        if(Client.rotateProjection(args.get(0),args.get(1))){
            args.set(0,0d);
            args.set(1,0d);
        }
    }
}
