package com.vitalink.printer.server.mixin;

import com.simibubi.create.foundation.blockEntity.behaviour.scrollValue.ScrollValueBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Create's NBT reader bypasses the clamp used by the interactive value box. */
@Mixin(value = ScrollValueBehaviour.class, remap = false)
public interface ScrollBounds {
    @Accessor("min") int printer$minimum();
    @Accessor("max") int printer$maximum();
}
