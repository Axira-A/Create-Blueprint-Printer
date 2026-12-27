package com.vitalink.printer;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;

import java.util.Set;

/** Data-only Create codecs. Source stacks, inventories, capabilities and actions never reach a BE. */
final class CreateSettings {
    private CreateSettings() {}

    private static final Set<String> CHUTE = Set.of("Item", "Pull", "Push", "BottomAirFlowDistance", "ItemPosition");
    private static final Set<String> BASIN = Set.of("InputItems", "OutputItems", "InputTanks", "OutputTanks", "FluidOverflow");
    private static final Set<String> PACKAGER = Set.of("Active", "AnimationInward", "AnimationTicks", "HeldBox",
        "InsertedBox", "LastSummary", "QueuedExitingPackages", "SignAddress");
    private static final Set<String> SWITCH = Set.of("CurrentAmount", "CurrentMinAmount", "CurrentMaxAmount", "PoweredAfterDelay");
    private static final Set<String> FILTER_COMPONENTS = Set.of("create:filter_items", "create:filter_items_respect_nbt",
        "create:filter_items_blacklist");

    static boolean read(String id, String key, CompoundTag raw, CompoundTag out) {
        if (key.equals("HasAttachedComputer") || key.equals("Ticks")) return true;
        switch (id) {
            case "smart_chute", "chute" -> { return CHUTE.contains(key); }
            case "basin" -> {
                if (key.equals("DisabledSpoutput")) {
                    var list = raw.getList(key, Tag.TAG_STRING);
                    if (list.size() > 4) throw new IllegalArgumentException("工作盆出口数无效");
                    ListTag disabled = new ListTag();
                    for (int i = 0; i < list.size(); i++) {
                        var side = net.minecraft.core.Direction.valueOf(list.getString(i));
                        if (side.getAxis().isHorizontal()) disabled.add(StringTag.valueOf(side.name()));
                    }
                    if (!disabled.isEmpty()) out.put(key, disabled);
                    return true;
                }
                if (key.equals("PreferredSpoutput")) {
                    out.putString(key, net.minecraft.core.Direction.valueOf(raw.getString(key)).name());
                    return true;
                }
                return BASIN.contains(key);
            }
            case "packager", "repackager" -> { return PACKAGER.contains(key); }
            case "item_vault" -> { return key.equals("StorageType"); }
            case "depot" -> { return key.equals("OutputBuffer") || key.equals("HeldItem"); }
            case "display_board" -> {
                return key.equals("XSize") || key.equals("YSize") ||
                    key.startsWith("Display") && key.substring(7).chars().allMatch(Character::isDigit);
            }
            case "display_link" -> {
                switch (key) {
                    case "TargetOffset" -> {
                        var target = NbtUtils.readBlockPos(raw, key).orElseThrow();
                        if (!target.closerThan(BlockPos.ZERO, 257)) throw new IllegalArgumentException("显示链接目标越界");
                        out.put(key, NbtUtils.writeBlockPos(target));
                    }
                    case "TargetLine" -> {
                        int line = raw.getInt(key);
                        if (line < 0 || line >= 256) throw new IllegalArgumentException("显示行越界");
                        out.putInt(key, line);
                    }
                    case "Source" -> {
                        CompoundTag source = raw.getCompound(key);
                        ResourceLocation type = ResourceLocation.parse(source.getString("Id"));
                        if (!type.getNamespace().equals("create")) return false;
                        CompoundTag safe = new CompoundTag();
                        safe.putString("Id", type.toString());
                        for (String field : source.getAllKeys()) {
                            switch (field) {
                                case "Label" -> safe.putString(field, plain(source.getString(field)));
                                case "Mode" -> {
                                    int mode = source.getInt(field);
                                    if (mode < 0 || mode > 16) throw new IllegalArgumentException("显示模式无效");
                                    safe.putInt(field, mode);
                                }
                                case "Id" -> {}
                                default -> BlockConfig.unresolved(out, "Source." + field);
                            }
                        }
                        out.put(key, safe);
                    }
                    default -> { return false; }
                }
                return true;
            }
            case "stockpile_switch" -> {
                if (key.equals("InStacks") || key.equals("Inverted")) out.putBoolean(key, raw.getBoolean(key));
                else if (key.equals("OnAboveAmount") || key.equals("OffBelowAmount")) {
                    float value = raw.getFloat(key);
                    if (!Float.isFinite(value) || value < 0 || value > Integer.MAX_VALUE)
                        throw new IllegalArgumentException("阈值无效");
                    out.putFloat(key, value);
                } else return SWITCH.contains(key);
                return true;
            }
            case "package_frogport" -> {
                if (key.equals("AcceptsPackages")) out.putBoolean(key, raw.getBoolean(key));
                else if (key.equals("AddressFilter")) out.putString(key, plain(raw.getString(key)));
                else if (key.equals("PlacedYaw") && Float.isFinite(raw.getFloat(key)))
                    out.putFloat(key, raw.getFloat(key) % 360);
                else return false;
                return true;
            }
            case "water_wheel", "large_water_wheel" -> {
                if (key.equals("FlowScore")) return true;
                if (!key.equals("Material")) return false;
                var name = ResourceLocation.parse(raw.getCompound(key).getString("Name"));
                var block = BuiltInRegistries.BLOCK.getOptional(name).orElseThrow();
                if (block.defaultBlockState().hasBlockEntity() || block.asItem() == Items.AIR)
                    throw new IllegalArgumentException("水车材料无效");
                out.put(key, NbtUtils.writeBlockState(block.defaultBlockState()));
                return true;
            }
            default -> { }
        }
        return false;
    }

    private static String plain(String value) {
        if (value.length() > 256 || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("配置文本无效");
        return value;
    }

    private static final String MODE = "create:attribute_filter_whitelist_mode";
    private static final String ATTRIBUTES = "create:attribute_filter_matched_attributes";
    private static final String ADDRESS = "create:package_address";
    private static final Set<String> NO_VALUE = Set.of("placeable", "consumable", "fluid_container",
        "enchanted", "max_enchanted", "renamed", "damaged", "badly_damaged", "not_stackable", "equipable",
        "furnace_fuel", "washable", "hauntable", "crushable", "smeltable", "smokable", "blastable", "compostable");

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("过滤器包含无法验证的设置");
    }

    private static ListTag entries(CompoundTag data, String name, int max) {
        if (!data.contains(name)) return new ListTag();
        require(data.get(name) instanceof ListTag);
        var list = (ListTag) data.get(name);
        require(list.size() <= max && (list.isEmpty() || list.getElementType() == Tag.TAG_COMPOUND));
        return list;
    }

    // The attribute dispatch registry also contains third-party codecs. Permit only
    // Create's named, data-only forms, never an arbitrary codec supplied by an upload.
    private static CompoundTag attribute(CompoundTag entry) {
        require(entry.size() == 2 && entry.contains("inverted", Tag.TAG_BYTE));
        var data = entry.getCompound("attribute");
        var type = ResourceLocation.tryParse(data.getString("type"));
        require(type != null && type.getNamespace().equals("create"));
        String key = type.getPath();
        if (NO_VALUE.contains(key)) require(data.size() == 2 && data.get("value") instanceof CompoundTag unit && unit.isEmpty());
        else {
            require(data.size() == 2);
            if (key.equals("book_copy"))
                require(data.contains("value", Tag.TAG_INT) && data.getInt("value") >= 0 && data.getInt("value") <= 3);
            else {
                require(data.contains("value", Tag.TAG_STRING));
                String value = plain(data.getString("value"));
                var location = ResourceLocation.tryParse(value);
                require(switch (key) {
                    case "in_tag", "has_enchant" -> location != null;
                    case "in_item_group" -> location != null && BuiltInRegistries.CREATIVE_MODE_TAB.containsKey(location);
                    case "has_fluid" -> location != null && BuiltInRegistries.FLUID.containsKey(location);
                    case "added_by" -> !value.isEmpty() && ResourceLocation.isValidNamespace(value);
                    case "has_color" -> net.minecraft.world.item.DyeColor.byName(value, null) != null;
                    case "shulker_fill_level" -> Set.of("empty", "partial", "full").contains(value);
                    case "has_name", "book_author" -> true;
                    default -> false;
                });
            }
        }
        return entry.copy();
    }

    private static void attributeFilter(CompoundTag components, CompoundTag clean) {
        if (components.contains(MODE)) {
            var mode = components.getString(MODE);
            require(Set.of("whitelist_disj", "whitelist_conj", "blacklist").contains(mode));
            clean.putString(MODE, mode);
        }
        ListTag values = new ListTag();
        for (Tag entry : entries(components, ATTRIBUTES, 64)) values.add(attribute((CompoundTag) entry));
        if (components.contains(ATTRIBUTES)) clean.put(ATTRIBUTES, values);
    }

    private static void listFilter(CompoundTag components, CompoundTag clean) {
        for (String key : FILTER_COMPONENTS) {
            if (components.contains(key) && !key.equals("create:filter_items")) {
                require(components.contains(key, Tag.TAG_BYTE));
                clean.putBoolean(key, components.getBoolean(key));
            }
        }
        int mask = 0;
        ListTag result = new ListTag();
        for (Tag raw : entries(components, "create:filter_items", 18)) {
            var entry = (CompoundTag) raw;
            require(entry.size() == 2 && entry.contains("slot", Tag.TAG_ANY_NUMERIC));
            int index = entry.getInt("slot");
            require(index >= 0 && index < 18 && (mask & (1 << index)) == 0);
            mask |= 1 << index;
            var item = new CompoundTag();
            item.putInt("slot", index);
            item.put("item", filter(entry.getCompound("item"), true));
            result.add(item);
        }
        if (!result.isEmpty()) clean.put("create:filter_items", result);
    }

    static CompoundTag filter(CompoundTag input, boolean nested) {
        var id = ResourceLocation.tryParse(input.getString("id"));
        require(id != null && BuiltInRegistries.ITEM.getOptional(id).orElse(Items.AIR) != Items.AIR
            && Set.of("id", "count", "components").containsAll(input.getAllKeys())
            && (!input.contains("components") || input.contains("components", Tag.TAG_COMPOUND)));
        CompoundTag stack = new CompoundTag();
        stack.putString("id", id.toString());
        stack.putInt("count", 1);
        var components = input.getCompound("components");
        if (Blueprint.isPhysicalFilter(id.toString())) {
            require(!nested);
            var allowed = switch (id.getPath()) {
                case "attribute_filter" -> Set.of(MODE, ATTRIBUTES);
                case "package_filter" -> Set.of(ADDRESS);
                default -> FILTER_COMPONENTS;
            };
            for (String key : components.getAllKeys())
                require(allowed.contains(key) || key.equals("!minecraft:attribute_modifiers")
                    || key.equals("!minecraft:enchantments"));
            CompoundTag clean = new CompoundTag();
            switch (id.getPath()) {
                case "attribute_filter" -> attributeFilter(components, clean);
                case "package_filter" -> {
                    if (components.contains(ADDRESS)) {
                        require(components.contains(ADDRESS, Tag.TAG_STRING));
                        clean.putString(ADDRESS, plain(components.getString(ADDRESS)));
                    }
                }
                default -> listFilter(components, clean);
            }
            if (!clean.isEmpty()) stack.put("components", clean);
        } else require(components.isEmpty() && !(BuiltInRegistries.ITEM.get(id)
            instanceof com.simibubi.create.content.logistics.filter.FilterItem));
        return stack;
    }
}
