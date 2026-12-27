package com.vitalink.printer.server;

import com.vitalink.printer.Tier;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.util.EnumMap;
import java.util.Locale;

final class JobConfig {
    private static final ModConfigSpec.Builder B = new ModConfigSpec.Builder();
    static final ModConfigSpec.DoubleValue MILLIS = B.defineInRange("construction.msPerTick", 2.0, 0.1, 40);
    static final ModConfigSpec.IntValue WRITES = B.defineInRange("construction.writesPerTick", 512, 2, 8192);
    static final ModConfigSpec.IntValue ENTITIES = B.defineInRange("construction.blockEntitiesPerTick", 16, 2, 512);
    static final ModConfigSpec.IntValue SLOW = B.defineInRange("construction.slowAtMspt", 40, 1, 1000);
    static final ModConfigSpec.IntValue PAUSE = B.defineInRange("construction.pauseAtMspt", 50, 1, 1000);
    static final ModConfigSpec.IntValue SYNC = B.defineInRange("construction.syncIntervalTicks", 10, 2, 100);
    static final ModConfigSpec.IntValue MULTIPLIER = B.defineInRange("cooperation.maxSpeedMultiplier", 4, 1, 32);
    static final ModConfigSpec.IntValue SHARE_RANGE = B.defineInRange("cooperation.previewRange", 128, 8, 512);
    static final ModConfigSpec.BooleanValue NETWORK = B.define("materials.enableBeyondDimensions", true);
    static final ModConfigSpec.IntValue SOURCE = B.defineInRange("materials.defaultSource", 0, 0, 2);
    static final ModConfigSpec.IntValue KINDS = B.defineInRange("materials.maxKindsPerJob", 256, 1, 256);
    static final ModConfigSpec.IntValue CAPACITY = B.defineInRange("materials.softWarehouseLimit", 1024, 32, 65536);
    static final ModConfigSpec.IntValue GLOBAL = B.defineInRange("construction.maxActiveTasks", 128, 1, 1024);
    static final ModConfigSpec.IntValue TOTAL = B.defineInRange("construction.maxRegisteredBlocks", 4_000_000, 16384, 50_000_000);
    static final ModConfigSpec.IntValue TEMPLATE_MIB = B.defineInRange("construction.maxSavedBlueprintMiB", 128, 8, 1024);
    static final EnumMap<Tier, Limits> LIMITS = new EnumMap<>(Tier.class);
    static final ModConfigSpec SPEC;
    static {
        for (Tier t : Tier.values()) {
            B.push("tiers." + t.name().toLowerCase(Locale.ROOT));
            LIMITS.put(t, new Limits(B.defineInRange("blocksPerSecond", Math.max(1, t.speed()), 1, Integer.MAX_VALUE),
                B.defineInRange("maxBlocks", t.limit(), 1, Integer.MAX_VALUE),
                B.defineInRange("range", t.range(), 1, 512),
                B.defineInRange("activeJobs", t.jobs(), 1, 32)));
            B.pop(2);
        }
        SPEC = B.build();
    }

    record Limits(ModConfigSpec.IntValue speed, ModConfigSpec.IntValue blocks,
                  ModConfigSpec.IntValue range, ModConfigSpec.IntValue tasks) {}
}
