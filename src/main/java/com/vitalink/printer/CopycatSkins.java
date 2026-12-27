package com.vitalink.printer;

import com.simibubi.create.content.contraptions.StructureTransform;
import com.simibubi.create.content.decoration.copycat.CopycatBlock;
import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.vitalink.printer.Blueprint.Cell;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.neoforged.fml.ModList;

import java.io.IOException;
import java.util.*;

/**
 * The material is a BlockState, never a saved inventory. Reconstruct the actual stack
 * from the registry on both import and replacement. Multipart copycats share an item
 * only within one block entity, independently of texture orientation and CT.
 */
public final class CopycatSkins {
    private static final boolean PLUS = ModList.get() != null && ModList.get().isLoaded("copycats");
    private static final String BASE = "create:copycat_base";
    private static final String DATA = "material_data";
    private static final ResourceLocation GLASS_PIPE = ResourceLocation.fromNamespaceAndPath("copycats","copycat_glass_fluid_pipe");
    private static final ResourceLocation PIPE = ResourceLocation.fromNamespaceAndPath("copycats","copycat_fluid_pipe");
    static final String DEFAULT = "default";
    record Coat(BlockState state, boolean ct) {}
    private CopycatSkins() {}

    public static boolean isCopycat(BlockState state) {
        return state.getBlock() instanceof CopycatBlock || PLUS && Plus.copycat(state.getBlock());
    }

    static boolean multi(BlockState state) {
        return PLUS && Plus.multi(state.getBlock());
    }

    private static Set<String> slots(BlockState state) {
        return multi(state) ? Plus.slots(state) : Set.of(DEFAULT);
    }

    static boolean key(String key) {
        return key.equals("Material") || key.equals("Item") || key.equals("EnableCT") || key.equals(DATA);
    }

    private static BlockState resolve(CompoundTag material) {
        if (material.isEmpty() || BASE.equals(material.getString("Name"))) return Blocks.AIR.defaultBlockState();
        var props = material.getCompound("Properties");
        var values = new HashMap<String,String>();
        for (String key : props.getAllKeys()) values.put(key, props.getString(key));
        try {
            var state = Blueprint.resolve(material.getString("Name"), values);
            var block = state.getBlock();
            if (state.hasBlockEntity() || !state.getFluidState().isEmpty() || isCopycat(state)
                    || Replacements.restricted(block) || !(block.asItem() instanceof BlockItem item)
                    || item.getBlock() != block)
                throw new IllegalArgumentException("不可用的伪装材料 " + material.getString("Name"));
            return state;
        } catch (IOException error) {
            throw new IllegalArgumentException(error.getMessage());
        }
    }

    static Map<String,Coat> coats(BlockState state, CompoundTag tag) {
        if (!isCopycat(state)) return Map.of();
        var result = new LinkedHashMap<String,Coat>();
        boolean multi = multi(state);
        for (String key : slots(state)) {
            var entry = multi ? tag.getCompound(DATA).getCompound(key) : tag;
            var material = resolve(entry.getCompound(multi ? "material" : "Material"));
            String ct = multi ? "enableCT" : "EnableCT";
            result.put(key, new Coat(material, !entry.contains(ct) || entry.getBoolean(ct)));
        }
        return result;
    }

    /** Only visual information is ever sent to observers. No consumed items or BE data. */
    public static CompoundTag visual(BlockState state, CompoundTag tag) {
        var out = new CompoundTag();
        if (!isCopycat(state) || tag.isEmpty()) return out;
        var coats = coats(state, tag);
        write(state, coats, out, false);
        return out;
    }

    public static Map<String,BlockState> materials(BlockState state, CompoundTag tag) {
        if (tag.isEmpty() || !isCopycat(state)) return Map.of();
        var materials = new LinkedHashMap<String,BlockState>();
        coats(state, tag).forEach((key, coat) -> {
            if (!coat.state().isAir()) materials.put(key, coat.state());
        });
        return materials;
    }

    static void read(BlockState state, CompoundTag raw, CompoundTag out) {
        var coats = coats(state, raw);
        boolean multi = multi(state);
        for (var e : coats.entrySet()) {
            var item = multi ? raw.getCompound(DATA).getCompound(e.getKey()).getCompound("consumedItem")
                    : raw.getCompound("Item");
            if (item.isEmpty()) continue; // Shared slot, or a schematic without its receipt. Rebill below.
            var actual = e.getValue().state().getBlock().asItem();
            if (!BuiltInRegistries.ITEM.getKey(actual).toString().equals(item.getString("id"))
                    || item.contains("count") && item.getInt("count") != 1
                    || item.contains("Count") && item.getInt("Count") != 1)
                throw new IllegalArgumentException("伪装材料与实际消耗不符");
        }
        write(state, coats, out, true);
    }

    static void write(BlockState state, Map<String,Coat> coats, CompoundTag out, boolean receipt) {
        boolean multi = multi(state);
        var paid = new HashSet<Item>();
        var data = new CompoundTag();
        for (var entry : coats.entrySet()) {
            var coat = entry.getValue();
            var material = coat.state();
            if (material.isAir() && coat.ct()) continue;
            var part = multi ? new CompoundTag() : out;
            if (!material.isAir()) {
                part.put(multi ? "material" : "Material", NbtUtils.writeBlockState(material));
                var item = material.getBlock().asItem();
                if (receipt) {
                    var stack = new CompoundTag();
                    if (paid.add(item)) {
                        stack.putString("id", BuiltInRegistries.ITEM.getKey(item).toString());
                        stack.putInt("count", 1);
                    }
                    part.put(multi ? "consumedItem" : "Item", stack);
                }
            } else if (multi) {
                var base = new CompoundTag();
                base.putString("Name", BASE);
                part.put("material", base);
                if (receipt) part.put("consumedItem",new CompoundTag());
            }
            if (PLUS) part.putBoolean(multi ? "enableCT" : "EnableCT", coat.ct());
            if (multi) data.put(entry.getKey(), part);
        }
        if (!data.isEmpty()) out.put(DATA, data);
    }

    static BlockState accepted(Level level, BlockState body, String part, Block material) {
        if (!(material.asItem() instanceof BlockItem item) || item.getBlock() != material
                || isCopycat(material.defaultBlockState()) || material.defaultBlockState().hasBlockEntity()
                || Replacements.restricted(material)) return null;
        var stack = new ItemStack(item);
        var result = body.getBlock() instanceof CopycatBlock block
                ? block.getAcceptedBlockState(level, BlockPos.ZERO, stack, null)
                : PLUS ? Plus.accepted(level, body, part, stack) : null;
        return result != null && result.is(material) && result.getFluidState().isEmpty() ? result : null;
    }

    /** Wrenching a copycat pipe changes its window, not its inventory item. Its
     * inherited Create recipe would otherwise bill an ordinary copper pipe. */
    static Block billedBody(Block block) {
        return PLUS && GLASS_PIPE.equals(BuiltInRegistries.BLOCK.getKey(block))
                ? BuiltInRegistries.BLOCK.getOptional(PIPE).orElseThrow() : block;
    }

    /** The upper half of a door has no second frame, but may carry a separate skin. */
    static ItemRequirement frame(BlockState state) {
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER)
            return ItemRequirement.NONE;
        var paid = billedBody(state.getBlock());
        if (paid != state.getBlock()) return new ItemRequirement(ItemRequirement.ItemUseType.CONSUME, paid.asItem());
        return ItemRequirement.of(state, null);
    }

    public static ItemRequirement requirements(Cell cell, Level level) {
        var body = frame(cell.state());
        var paid = new HashSet<Item>();
        for (var entry : materials(cell.state(), cell.nbt()).entrySet()) {
            var block = entry.getValue().getBlock();
            if (accepted(level, cell.state(), entry.getKey(), block) == null)
                throw new IllegalArgumentException("此伪装方块不接受材料 " + BuiltInRegistries.BLOCK.getKey(block));
            if (paid.add(block.asItem()))
                body = body.union(new ItemRequirement(ItemRequirement.ItemUseType.CONSUME, block.asItem()));
        }
        return body;
    }

    /** Copycats+ interprets the state passed to transformStorage as the ALREADY transformed state. */
    public static void transform(Level level, BlockState original, BlockState state, CompoundTag data,
                                 StructureTransform transform) {
        if (multi(state) && data.contains(DATA)) {
            Plus.transform(level, original, state, data, transform);
        } else if (data.contains("Material")) {
            var material = resolve(data.getCompound("Material"));
            if (!material.isAir()) data.put("Material", NbtUtils.writeBlockState(transform.apply(material)));
        }
    }

    /** Compare paid slots too. An empty expected slot cannot match a newly installed player item. */
    public static boolean intact(BlockState state, CompoundTag expected, CompoundTag actual) {
        if (!coats(state,expected).equals(coats(state,actual))) return false;
        if (!multi(state)) return expected.getCompound("Item").equals(actual.getCompound("Item"));
        var a = actual.getCompound(DATA);
        var b = expected.getCompound(DATA);
        for (String part : a.getAllKeys())
            if (!a.getCompound(part).getCompound("consumedItem").equals(b.getCompound(part).getCompound("consumedItem")))
                return false;
        for (String part : b.getAllKeys())
            if (!b.getCompound(part).getCompound("consumedItem").equals(a.getCompound(part).getCompound("consumedItem")))
                return false;
        return true;
    }

    // Keep all symbols from the optional jar out of the main class's verification path.
    private static final class Plus {
        static boolean copycat(Block block) {
            return block instanceof com.copycatsplus.copycats.foundation.copycat.ICopycatBlock;
        }
        static boolean multi(Block block) {
            return block instanceof com.copycatsplus.copycats.foundation.copycat.multistate.IMultiStateCopycatBlock;
        }
        static Set<String> slots(BlockState state) {
            var block = (com.copycatsplus.copycats.foundation.copycat.multistate.IMultiStateCopycatBlock)state.getBlock();
            var slots = new TreeSet<>(block.storageProperties());
            slots.removeIf(key -> !block.partExists(state,key));
            return slots;
        }
        static BlockState accepted(Level level,BlockState body,String part,ItemStack stack) {
            if (body.getBlock() instanceof com.copycatsplus.copycats.foundation.copycat.multistate.IMultiStateCopycatBlock multi)
                return multi.getAcceptedBlockState(part,level,BlockPos.ZERO,stack,null);
            return ((com.copycatsplus.copycats.foundation.copycat.ICopycatBlock)body.getBlock())
                    .getAcceptedBlockState(level,BlockPos.ZERO,stack,null);
        }
        static void transform(Level level, BlockState original, BlockState state, CompoundTag data,
                              StructureTransform transform) {
            var be = ((EntityBlock)state.getBlock()).newBlockEntity(BlockPos.ZERO,state);
            if (!(be instanceof com.copycatsplus.copycats.foundation.copycat.multistate.IMultiStateCopycatBlockEntity entity))
                throw new IllegalArgumentException("缺少多部位伪装方块实体");
            var storage = entity.getMaterialItemStorage();
            storage.deserialize(data.getCompound(DATA), level.registryAccess());
            entity.getBlock().transformStorage(state,entity,transform);
            var rotated = new LinkedHashMap<String,Coat>();
            for (String key : slots(state)) {
                var part = entity.getMaterialItemStorage().getMaterialItem(key);
                var skin = part.material();
                if (BASE.equals(BuiltInRegistries.BLOCK.getKey(skin.getBlock()).toString()))
                    skin = Blocks.AIR.defaultBlockState();
                rotated.put(key, new Coat(transform.apply(skin), part.enableCT()));
            }
            long before = coats(original, data).values().stream().filter(c -> !c.state().isAir()).count();
            if (before != rotated.values().stream().filter(c -> !c.state().isAir()).count())
                throw new IllegalArgumentException("伪装材料旋转后丢失部位");
            data.remove(DATA);
            write(state,rotated,data,true);
        }
    }
}
