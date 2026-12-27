package com.vitalink.printer.api;

import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.vitalink.printer.Blueprint.Cell;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** Trusted, code-only extension for block configuration. Register once during common setup.
 * The only worker callback is readConfig. It must validate each selected field and return
 * fresh, bounded data. Never accept inventories, credentials, entity payloads or commands.
 * All mutations are restricted to the already permission-checked cell. */
public interface PrinterBlockAdapter {
    static void register(Block block, PrinterBlockAdapter adapter) {
        if (Registry.ADAPTERS.putIfAbsent(block, Objects.requireNonNull(adapter)) != null)
            throw new IllegalStateException("Duplicate printer adapter for " + block);
    }

    static PrinterBlockAdapter find(Block block) { return Registry.ADAPTERS.get(block); }

    default CompoundTag readConfig(BlockState state, CompoundTag input) { return new CompoundTag(); }
    default CompoundTag transform(CompoundTag safe, Rotation rotation, Mirror mirror) { return safe; }
    default ItemRequirement requirements(Cell cell, Level level, ItemRequirement base) { return base; }
    default void placed(ServerLevel level, Cell target) {}
    /** Called after the surrounding structure is complete, and during bounded
     * repair attempts. Must be idempotent, never add inventory contents. */
    default void initialized(ServerLevel level, Cell target, int attempt) {}
    /** Null means every relevant setting is present. Otherwise name the settings. */
    default String difference(ServerLevel level, Cell target) {
        return matches(level, target) ? null : "设备设置";
    }
    /** Only paid accessories proven absent may be returned after a degraded placement. */
    default ItemRequirement uninstalled(ServerLevel level, Cell target) { return ItemRequirement.NONE; }
    default boolean matches(ServerLevel level, Cell target) { return true; }
    default boolean canRemove(ServerLevel level, Cell target) { return true; }

    final class Registry {
        private Registry() {}
        private static final Map<Block, PrinterBlockAdapter> ADAPTERS = new ConcurrentHashMap<>();
    }
}
