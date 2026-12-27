package com.vitalink.printer;

import com.google.gson.JsonParser;
import com.simibubi.create.content.kinetics.belt.BeltBlock;
import com.vitalink.printer.api.PrinterBlockAdapter;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Locale;
import java.util.Set;

/** Worker-safe extraction. Never pass the input compound into a BlockEntity, item or component codec. */
public final class BlockConfig {
    public static final String REJECT = "PrinterRejected";
    private static final Set<String> METADATA = Set.of("id", "x", "y", "z", "keepPacked",
        "Items", "Inventory", "LootTable", "LootTableSeed", "Lock", "Owner", "OwnerUUID",
        "components", "neoforge:attachments", "NeoForgeData", "ForgeData", "ForgeCaps",
        "RecipesUsed", "BurnTime", "CookTime", "CookTimeTotal", "TransferCooldown", "LastUpdate");
    private static final Set<String> CREATE_RUNTIME = Set.of("Speed", "Source", "Network", "NeedsSpeedUpdate",
        "Sequence", "Controller", "IsController", "Length", "Index", "Covered", "Powered", "State", "Timer",
        "HeldItem", "Overflow", "Tank", "TankContent", "Fluid", "Luminosity", "Size", "Height", "Width",
        "LastKnownPos", "LastKnownPosition", "Uninitialized", "Attached", "UpdateConnectivity",
        "MovementProgress", "TargetPointIndex", "Phase", "Progress", "Running", "Finished", "ProcessingTicks",
        "Basin", "Input", "Output", "LastInput", "LastOutput", "RenderStack", "Flow", "ForceFluidLevel",
        "RedstoneLocked", "SpeedUpdate", "Pressure", "WaterLevel", "AdvancementOwner", "ChangeTimer",
        "GroupedItems", "CountDown");

    // Add-on values are candidates only. The server must also see them in
    // Create's safe export both before and after an isolated round trip.
    public static final String NATIVE = "PrinterNativeCandidates";
    private static final Set<String> TOGGLES = Set.of("Inverted", "InStacks", "ExactMatch", "MatchNbt", "UpTo",
        "RoundRobin", "RespectNBT", "Whitelist", "Blacklist", "UseRedstone", "ShowLabel");
    private static final Set<String> MODES = Set.of("Mode", "SelectionMode", "InputMode", "OutputMode",
        "FilterMode", "TransferMode", "RedstoneMode", "ComparatorMode", "SortMode", "WorkMode");
    private static final Set<String> ENUMS = Set.of("NONE", "DEFAULT", "INPUT", "OUTPUT", "BOTH", "DISABLED",
        "PULSE", "HIGH", "LOW", "ALWAYS", "NEVER", "IGNORE", "ROUND_ROBIN", "FORCED_ROUND_ROBIN",
        "PREFER_FIRST", "WHITELIST", "BLACKLIST", "EXACT", "NORMAL", "INVERTED");

    /** Names only. Used to notice edits even when the new value is outside the import allowlist. */
    public static boolean controlKey(String key) {
        return TOGGLES.contains(key) || MODES.contains(key) || key.equals("FilterAmount") || key.equals("ScrollValue");
    }

    public static boolean candidate(String key, Tag value) {
        if (TOGGLES.contains(key)) return value instanceof ByteTag b && (b.getAsByte()==0 || b.getAsByte()==1);
        if (key.equals("FilterAmount") || key.equals("ScrollValue"))
            return value instanceof IntTag n && n.getAsInt() >= 0 && n.getAsInt() <= 64;
        if (!MODES.contains(key)) return false;
        if (value instanceof StringTag s) return ENUMS.contains(s.getAsString().toUpperCase(Locale.ROOT));
        return (value instanceof IntTag || value instanceof ByteTag) &&
            ((NumericTag)value).getAsInt() >= 0 && ((NumericTag)value).getAsInt() <= 8;
    }

    public static final String UNRESOLVED = "PrinterUnresolved";
    public static void unresolved(CompoundTag out, String key) {
        String list = out.getString(UNRESOLVED);
        if (list.length() > 256) return;
        out.putString(UNRESOLVED, (list.isEmpty() ? "" : list + ", ") + Blueprint.safeName(key));
    }

    public static CompoundTag applicable(CompoundTag tag) {
        if (!tag.contains(UNRESOLVED) && !tag.contains(NATIVE)) return tag;
        CompoundTag result = tag.copy();
        result.remove(UNRESOLVED);
        result.remove(NATIVE);
        return result;
    }
    private BlockConfig() {}

    static CompoundTag extract(BlockState state, CompoundTag raw, CompoundTag empty) {
        if (raw.isEmpty()) return empty;
        var adapter = PrinterBlockAdapter.find(state.getBlock());
        CompoundTag safe = new CompoundTag();
        try {
            if (raw.sizeInBytes() > 256 * 1024) throw new IllegalArgumentException("配置数据过大");
            if (adapter != null) safe = adapter.readConfig(state, raw);
            else readBuiltin(state, raw, safe);
            // A flight computer may carry dozens of separately validated thruster offsets.
            // sizeInBytes measures heap usage, not the encoded size. A bounded
            // 128-entry list can occupy ~140 KiB while encoding to < 32 KiB.
            // Keep the global 4 MiB configuration budget and 256 KiB source cap.
            if (safe.sizeInBytes() > 16*1024) {
                var fields=safe.copy();
                if (BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString().equals("create_flight_control:flight_control_computer")
                        && fields.getList("linkedThrusters",Tag.TAG_COMPOUND).size()<=128) fields.remove("linkedThrusters");
                if (fields.sizeInBytes()>16*1024 || safe.sizeInBytes()>192*1024)
                    throw new IllegalArgumentException("安全配置超过可用上限");
            }
            return safe.isEmpty() ? empty : safe.copy();
        } catch (RuntimeException invalid) {
            String reason = invalid.getMessage();
            safe = new CompoundTag();
            safe.putString(REJECT, reason == null ? "无效配置" : reason.substring(0, Math.min(120, reason.length())));
            return safe;
        }
    }

    private static void readBuiltin(BlockState state, CompoundTag raw, CompoundTag out) {
        Block block = state.getBlock();
        var id = BuiltInRegistries.BLOCK.getKey(block);
        boolean create = id.getNamespace().equals("create");
        boolean copycat = CopycatSkins.isCopycat(state);
        if (copycat) CopycatSkins.read(state, raw, out);
        for (String key : raw.getAllKeys()) {
            // Repacked schematics preserve diagnostic labels only. This field never enters a BE.
            if (key.equals(UNRESOLVED) && raw.get(key) instanceof StringTag text) {
                String label = text.getAsString().replaceAll("[\\p{Cntrl}§]", "_");
                out.putString(UNRESOLVED,label.substring(0,Math.min(384,label.length())));
                continue;
            }
            if (EquipmentSettings.read(id,key,raw,out)) continue;
            if (id.getNamespace().equals("createaddition") && key.equals("nodes")
                    && !raw.getList(key,Tag.TAG_COMPOUND).isEmpty()) {
                unresolved(out,"连接器线缆（请手动重接，未扣除线材）");
                continue;
            }
            if (create && key.equals("ExtensionLength") && !raw.getBoolean("Running")
                    && (id.getPath().equals("sticky_mechanical_piston")||id.getPath().equals("mechanical_piston")))
                continue; // recomputed by Create from the poles when the next contraption is assembled
            if (create && CreateSettings.read(id.getPath(), key, raw, out)) continue;
            if (METADATA.contains(key) || key.equals("CookingTimes") || key.equals("CookingTotalTimes")
                    || create && CREATE_RUNTIME.contains(key) && !(key.equals("Source") && id.getPath().equals("display_link"))) continue;
            if (copycat && (CopycatSkins.key(key) || CREATE_RUNTIME.contains(key)
                    || key.equals("cltCurrentInterval")
                    // Pipe open ends and flow carry a live world reference, never a saved setting.
                    || id.getPath().endsWith("fluid_pipe") && net.minecraft.core.Direction.byName(key) != null)) continue;
            Tag value = raw.get(key);
            if (block instanceof SignBlock) {
                if (key.equals("front_text") || key.equals("back_text")) {
                    out.put(key, text(raw.getCompound(key)));
                    continue;
                }
                if (key.equals("is_waxed")) {
                    out.putBoolean(key, raw.getBoolean(key));
                    continue;
                }
            }
            if (block instanceof AbstractBannerBlock && key.equals("patterns")) {
                var layers = raw.getList(key, Tag.TAG_COMPOUND);
                if (layers.size() > 20) throw new IllegalArgumentException("旗帜图案过多");
                ListTag result = new ListTag();
                for (int i = 0; i < layers.size(); i++) {
                    CompoundTag pattern = new CompoundTag();
                    pattern.putString("pattern", ResourceLocation.parse(layers.getCompound(i).getString("pattern")).toString());
                    pattern.putString("color", color(layers.getCompound(i).getString("color")));
                    result.add(pattern);
                }
                if (!result.isEmpty()) out.put(key, result);
                continue;
            }
            if (create) {
                if (key.equals("ConnectedInput") && id.getPath().equals("mechanical_crafter")) {
                    var input = raw.getCompound(key);
                    var data = input.getList("Data", Tag.TAG_COMPOUND);
                    boolean controller = input.getBoolean("Controller");
                    if (data.isEmpty() || data.size() > 64 || !controller && data.size() != 1)
                        throw new IllegalArgumentException("动力合成器输入组大小无效");
                    var entries = new ListTag();
                    for (int i = 0; i < data.size(); i++) {
                        CompoundTag offset = new CompoundTag();
                        for (String name : new String[]{"X","Y","Z"}) {
                            var part = data.getCompound(i);
                            if (!part.contains(name, Tag.TAG_INT) || Math.abs((long)part.getInt(name)) > 63)
                                throw new IllegalArgumentException("输入组坐标无效");
                            offset.putInt(name, part.getInt(name));
                        }
                        entries.add(offset);
                    }
                    var linked = new CompoundTag();
                    linked.putBoolean("Controller", controller);
                    linked.put("Data", entries);
                    out.put(key, linked);
                    continue;
                }
                if (key.equals("Casing") && block instanceof BeltBlock) {
                    String casing = raw.getString(key).toUpperCase(Locale.ROOT);
                    if (!Set.of("NONE","BRASS","ANDESITE").contains(casing)) throw new IllegalArgumentException("传送带外壳无效");
                    out.putString(key, casing);
                    continue;
                }
                if (key.equals("Mode") && id.getPath().equals("deployer")
                        && Set.of("PUNCH","USE").contains(raw.getString(key))) {
                    out.putString(key, raw.getString(key));
                    continue;
                }
                if (key.equals("ScrollValue") && value instanceof IntTag) {
                    out.putInt(key, raw.getInt(key));
                    continue;
                }
                if (key.equals("InteractionPoints") && id.getPath().equals("mechanical_arm")) {
                    ListTag points = raw.getList(key, Tag.TAG_COMPOUND);
                    if (points.size() > 64) throw new IllegalArgumentException("机械臂端点过多");
                    ListTag filtered = new ListTag();
                    for (int i = 0; i < points.size(); i++) {
                        var point = points.getCompound(i);
                        var pos = NbtUtils.readBlockPos(point, "Pos").orElseThrow();
                        if (pos.distSqr(net.minecraft.core.BlockPos.ZERO) > 256 * 256
                                || !Set.of("TAKE","DEPOSIT").contains(point.getString("Mode")))
                            throw new IllegalArgumentException("机械臂端点无效");
                        CompoundTag copy = new CompoundTag();
                        copy.put("Pos", NbtUtils.writeBlockPos(pos));
                        copy.putString("Mode", point.getString("Mode"));
                        copy.putString("Type", ResourceLocation.parse(point.getString("Type")).toString());
                        filtered.add(copy);
                    }
                    if (!filtered.isEmpty()) out.put(key, filtered);
                    continue;
                }
                if (key.equals("Filter") && value instanceof CompoundTag filter && !filter.isEmpty()) {
                    try { out.put(key, CreateSettings.filter(filter, false)); }
                    catch (IllegalArgumentException unsupported) { unresolved(out, "Filter"); }
                    continue;
                }
                if (key.equals("FilterAmount") && raw.getInt(key) >= 0 && raw.getInt(key) <= 64) {
                    out.putInt(key, raw.getInt(key));
                    continue;
                }
                if (key.equals("UpTo")) {
                    out.putBoolean(key, raw.getBoolean(key));
                    continue;
                }
            }
            if (!create && !id.getNamespace().equals("minecraft") && state.hasBlockEntity()) {
                if (candidate(key,value)) {
                    if (!out.contains(NATIVE)) out.put(NATIVE,new CompoundTag());
                    out.getCompound(NATIVE).put(key,value.copy());
                    continue;
                }
                // A saved off switch or mode zero can still differ from a machine's defaults.
                if (controlKey(key) || key.endsWith("Mode")) {
                    unresolved(out,key);
                    continue;
                }
            }
            if (value instanceof CompoundTag c && c.isEmpty() || value instanceof ListTag l && l.isEmpty()
                    || value instanceof NumericTag n && n.getAsDouble() == 0 || value instanceof StringTag s && s.getAsString().isEmpty())
                continue;
            unresolved(out, key);
        }
    }

    private static String color(String name) {
        DyeColor dye = DyeColor.byName(name, null);
        if (dye == null) throw new IllegalArgumentException("无效染料");
        return dye.getName();
    }

    private static CompoundTag text(CompoundTag input) {
        CompoundTag output = new CompoundTag();
        for (String key : new String[]{"messages", "filtered_messages"}) {
            if (!input.contains(key)) continue;
            ListTag lines = input.getList(key, Tag.TAG_STRING);
            if (lines.size() != 4) throw new IllegalArgumentException("告示牌格式无效");
            ListTag safe = new ListTag();
            for (int i = 0; i < 4; i++) {
                String json = lines.getString(i);
                if (json.length() > 1024) throw new IllegalArgumentException("告示牌文本过长");
                var parsed = JsonParser.parseString(json);
                if (parsed.isJsonObject() && parsed.getAsJsonObject().size() == 1 && parsed.getAsJsonObject().has("text"))
                    parsed = parsed.getAsJsonObject().get("text");
                if (!parsed.isJsonPrimitive() || !parsed.getAsJsonPrimitive().isString())
                    throw new IllegalArgumentException("只支持纯文本告示牌");
                safe.add(StringTag.valueOf(parsed.toString()));
            }
            output.put(key, safe);
        }
        if (input.contains("color")) output.putString("color", color(input.getString("color")));
        if (input.contains("has_glowing_text")) output.putBoolean("has_glowing_text", input.getBoolean("has_glowing_text"));
        return output;
    }
}
