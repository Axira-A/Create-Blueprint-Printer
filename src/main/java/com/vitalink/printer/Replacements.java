package com.vitalink.printer;

import com.vitalink.printer.Blueprint.Cell;
import com.vitalink.printer.CopycatSkins.Coat;
import com.vitalink.printer.api.PrinterBlockAdapter;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.*;

import java.io.IOException;
import java.util.*;

/**
 * Authoritative replacement rules. A row refers to the actual source cells, never an
 * item id supplied by the client. Test every distinct state before offering a target.
 */
public final class Replacements {
    private Replacements() {}
    private enum Shape { BLOCK, PILLAR, DOOR, TRAPDOOR, STAIR, SLAB, WALL, FENCE, GATE, PANE,
        LADDER, BUTTON, PLATE, WEIGHTED_PLATE, CARPET, CANDLE, LEAVES, FLOWER, TALL_FLOWER, SAPLING,
        GLAZED, TORCH, BED, CORAL, WALL_CORAL }
    private record Signature(Block body, Map<String,Block> parts) {}
    public record Skin(String part, Block block, int count) {}

    /** A group stores only int cell offsets and distinct block states, not a second blueprint. */
    public static final class Group {
        private final Signature key;
        private final Shape shape;
        private final String source;
        private final Set<BlockState> states = Collections.newSetFromMap(new IdentityHashMap<>());
        private final IntArrayList indices = new IntArrayList();
        private List<Skin> skins;
        private int count;
        private int frames;
        private Group(Signature key, Shape shape, String source) {
            this.key = key;
            this.shape = shape;
            this.source = source;
        }

        public Block body() { return CopycatSkins.billedBody(key.body()); }
        public int count() { return count; }
        public boolean copycat() { return CopycatSkins.isCopycat(body().defaultBlockState()); }
        public boolean replaceable() { return shape != null; }
        public List<Skin> skins() { return skins; }

        private void finish() {
            var paid = new HashSet<Block>();
            var result = new ArrayList<Skin>();
            key.parts().forEach((part,block) -> {
                // A door's upper skin lives in a second BE. Other slots on the same BE
                // share a single consumed stack for each distinct material.
                int n = block != Blocks.AIR && (splitDoor() || paid.add(block)) ? frames : 0;
                result.add(new Skin(part,block,n));
            });
            skins = List.copyOf(result);
        }

        private boolean splitDoor() {
            return body().defaultBlockState().hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF);
        }
    }

    public static boolean restricted(Block block) {
        return block instanceof GameMasterBlock || block == Blocks.BEDROCK || block == Blocks.STRUCTURE_VOID
            || block == Blocks.SPAWNER || block == Blocks.TRIAL_SPAWNER || block == Blocks.VAULT
            || block == Blocks.REINFORCED_DEEPSLATE || block == Blocks.END_PORTAL_FRAME
            || BuiltInRegistries.BLOCK.getKey(block).getPath().contains("creative");
    }

    private static Shape shape(Block block) {
        var state = block.defaultBlockState();
        var id = BuiltInRegistries.BLOCK.getKey(block);
        var path = id.getPath();
        if (block == Blocks.BARRIER || block == Blocks.LIGHT
                || restricted(block) && id.getNamespace().equals("minecraft")) return Shape.BLOCK;
        if (!(block.asItem() instanceof BlockItem item) || item.getBlock() != block
                || PrinterBlockAdapter.find(block) != null || restricted(block)) return null;
        if (CopycatSkins.isCopycat(state)) {
            return switch(path) {
                case "copycat_block" -> Shape.BLOCK;
                case "copycat_stairs" -> Shape.STAIR;
                case "copycat_slab" -> Shape.SLAB;
                case "copycat_door","copycat_iron_door" -> Shape.DOOR;
                case "copycat_trapdoor","copycat_iron_trapdoor" -> Shape.TRAPDOOR;
                case "copycat_fence" -> Shape.FENCE;
                case "copycat_fence_gate" -> Shape.GATE;
                case "copycat_ladder" -> Shape.LADDER;
                case "copycat_wall" -> Shape.WALL;
                case "copycat_pane" -> Shape.PANE;
                case "copycat_stone_button","copycat_wooden_button" -> Shape.BUTTON;
                case "copycat_stone_pressure_plate","copycat_wooden_pressure_plate" -> Shape.PLATE;
                case "copycat_heavy_weighted_pressure_plate","copycat_light_weighted_pressure_plate" -> Shape.WEIGHTED_PLATE;
                default -> null;
            };
        }
        if (block instanceof BedBlock) return Shape.BED;
        if (state.hasBlockEntity() || block instanceof EntityBlock) return null;
        if (block instanceof DoorBlock || state.is(BlockTags.DOORS)) return Shape.DOOR;
        if (block instanceof TrapDoorBlock || state.is(BlockTags.TRAPDOORS)) return Shape.TRAPDOOR;
        if (block instanceof StairBlock || state.is(BlockTags.STAIRS)) return Shape.STAIR;
        if (block instanceof SlabBlock || state.is(BlockTags.SLABS)) return Shape.SLAB;
        if (block instanceof WallBlock || state.is(BlockTags.WALLS)) return Shape.WALL;
        if (block instanceof FenceBlock || state.is(BlockTags.FENCES)) return Shape.FENCE;
        if (block instanceof FenceGateBlock || state.is(BlockTags.FENCE_GATES)) return Shape.GATE;
        if (block instanceof IronBarsBlock) return Shape.PANE;
        if (block instanceof LadderBlock) return Shape.LADDER;
        if (block instanceof ButtonBlock || state.is(BlockTags.BUTTONS)) return Shape.BUTTON;
        if (block instanceof WeightedPressurePlateBlock) return Shape.WEIGHTED_PLATE;
        if (block instanceof PressurePlateBlock) return Shape.PLATE;
        if (block instanceof CarpetBlock || state.is(BlockTags.WOOL_CARPETS)) return Shape.CARPET;
        if (block instanceof CandleBlock) return Shape.CANDLE;
        if (block instanceof LeavesBlock || state.is(BlockTags.LEAVES)) return Shape.LEAVES;
        if (block instanceof FlowerBlock || state.is(BlockTags.SMALL_FLOWERS)) return Shape.FLOWER;
        if (state.is(BlockTags.TALL_FLOWERS) && state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) return Shape.TALL_FLOWER;
        if (state.is(BlockTags.SAPLINGS)) return Shape.SAPLING;
        if (state.is(BlockTags.WALL_CORALS)) return Shape.WALL_CORAL;
        if (state.is(BlockTags.CORAL_PLANTS)) return Shape.CORAL;
        if (block instanceof GlazedTerracottaBlock) return Shape.GLAZED;
        if (block instanceof TorchBlock && !(block instanceof RedstoneTorchBlock)) return Shape.TORCH;
        if (block instanceof RotatedPillarBlock || state.is(BlockTags.LOGS)
                && state.hasProperty(BlockStateProperties.AXIS)) return Shape.PILLAR;
        // Only passive building cubes. Never infer "plain block" from a machine's outline.
        if (block instanceof LiquidBlock || block instanceof BaseFireBlock || block instanceof TntBlock
                || block == Blocks.REDSTONE_BLOCK || block instanceof FallingBlock && !(block instanceof ColoredFallingBlock)
                || block instanceof com.simibubi.create.api.schematic.requirement.SpecialBlockItemRequirement
                || state.isSignalSource() || !state.getProperties().isEmpty() || block.asItem() == Items.AIR)
            return null;
        if (!id.getNamespace().equals("minecraft") && block.getClass() != Block.class
                && !(block instanceof TransparentBlock) && !(block instanceof ColoredFallingBlock)
                && !state.is(BlockTags.WOOL) && !state.is(BlockTags.PLANKS) && !state.is(BlockTags.TERRACOTTA)
                && !path.endsWith("_bricks") && !path.endsWith("_tiles") && !path.endsWith("_planks")
                && !path.endsWith("_glass") && !path.endsWith("_stone")) return null;
        return state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) ? Shape.BLOCK : null;
    }

    private static boolean upper(BlockState state) {
        return state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER;
    }

    private static int bodyCost(Cell cell, Level level) {
        var state = cell.state();
        if (upper(state) || state.getBlock() instanceof BedBlock && state.getValue(BedBlock.PART) == BedPart.HEAD)
            return 0;
        var body = CopycatSkins.billedBody(state.getBlock());
        if (body.asItem() == Items.AIR) return 1;
        var bill = CopycatSkins.isCopycat(state) ? CopycatSkins.frame(state) : Blueprint.requirements(cell,level);
        int n = 0;
        if (!bill.isEmpty() && !bill.isInvalid())
            for (var piece : bill.getRequiredItems())
                if (piece.stack.is(body.asItem())) n += piece.stack.getCount();
        return n;
    }

    private static Map<String,Block> signature(Cell cell, Cell top) {
        if (!CopycatSkins.isCopycat(cell.state())) return Map.of();
        var parts = new LinkedHashMap<String,Block>();
        CopycatSkins.coats(cell.state(),cell.nbt()).forEach((slot,coat) ->
            parts.put(top == null ? slot : "lower",coat.state().getBlock()));
        if (top != null) CopycatSkins.coats(top.state(),top.nbt()).forEach((slot,coat) ->
            parts.put("upper",coat.state().getBlock()));
        return parts;
    }

    public static List<Group> groups(Blueprint bp, Level level) {
        var cells = bp.cells();
        var upperHalves = new Long2IntOpenHashMap();
        upperHalves.defaultReturnValue(-1);
        for (int i=0; i<cells.size(); i++) {
            var cell=cells.get(i);
            if (upper(cell.state())) upperHalves.put(cell.pos().asLong(),i);
        }
        var groups = new LinkedHashMap<Signature,Group>();
        var ordinary = new IdentityHashMap<Block,Group>();
        var shapes = new IdentityHashMap<Block,Shape>();
        var costs = new IdentityHashMap<BlockState,Integer>();
        for (int i=0; i<cells.size(); i++) {
            var cell=cells.get(i);
            var state=cell.state();
            var block=state.getBlock();
            if (upper(state)) continue;
            if (!shapes.containsKey(block)) shapes.put(block,shape(block));
            var shape = shapes.get(block);
            if (shape == null && !CopycatSkins.isCopycat(state) && !restricted(block)) continue;
            int top = state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                    ? upperHalves.get(cell.pos().above().asLong()) : -1;
            if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                    && (top < 0 || !cells.get(top).state().is(block))) continue;
            Group g = ordinary.get(block);
            if (g == null) {
                var key = new Signature(block,signature(cell,top == -1 ? null : cells.get(top)));
                g = groups.computeIfAbsent(key,k -> new Group(k,shape,bp.hash()));
                if (!CopycatSkins.isCopycat(state)) ordinary.put(block,g);
            }
            g.states.add(state);
            g.indices.add(i);
            g.frames++;
            var cost = costs.get(state);
            if (cost == null) {
                cost = bodyCost(cell,level);
                costs.put(state,cost);
            }
            g.count += cost;
            if (top != -1) {
                g.states.add(cells.get(top).state());
                g.indices.add(top);
            }
        }
        groups.values().forEach(Group::finish);
        return List.copyOf(groups.values());
    }

    /** Distinct material needed in this group after the change, including any shared slots. */
    public static int cost(Group g, String part, Block target) {
        if (part.isEmpty()) return g.count();
        return g.splitDoor() ? g.frames + previousCost(g,part,target) : g.frames;
    }

    public static int previousCost(Group g, String part, Block target) {
        int n = target == g.body() ? g.count() : 0;
        for (var skin : g.skins()) if (skin.block() == target) n += skin.count();
        return n;
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> p) {
        return p.getName(state.getValue(p));
    }

    private static <T extends Comparable<T>> BlockState set(BlockState state, Property<T> p, String text) {
        return state.setValue(p,p.getValue(text).orElseThrow(() -> new IllegalArgumentException("无法迁移属性 " + p.getName())));
    }

    private static BlockState migrate(BlockState old, BlockState next, boolean skin) {
        var source = old.getBlock();
        if (!skin && next.hasProperty(BlockStateProperties.SLAB_TYPE) && next.hasProperty(BlockStateProperties.AXIS)
                && !old.hasProperty(BlockStateProperties.AXIS)) next = next.setValue(BlockStateProperties.AXIS, Direction.Axis.Y);
        for (var prop : old.getProperties()) {
            String name = prop.getName();
            var replacement = next.getBlock().getStateDefinition().getProperty(name);
            if (replacement != null) {
                String text = value(old,prop);
                if (!skin || replacement.getValue(text).isPresent()) next = set(next,replacement,text);
            } else if (!skin) {
                if (name.equals("ct") && CopycatSkins.isCopycat(old)) continue;
                if (next.getBlock() instanceof LadderBlock && CopycatSkins.isCopycat(old)
                        && (name.equals("rails") || name.equals("steps")) && value(old,prop).equals("true")) continue;
                if (prop == BlockStateProperties.WATERLOGGED) {
                    if (!old.getValue(BlockStateProperties.WATERLOGGED)) continue;
                } else if (prop == BlockStateProperties.AXIS && old.hasProperty(BlockStateProperties.SLAB_TYPE)
                        && old.getValue(BlockStateProperties.AXIS) == Direction.Axis.Y) continue;
                else if (source == Blocks.LIGHT || restricted(source)) continue;
                throw new IllegalArgumentException("目标无法保留 " + name);
            }
        }
        return next;
    }

    private static boolean applies(BlockState state,String part) {
        if (!state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) return true;
        return switch (part) {
            case "upper" -> upper(state);
            case "lower" -> !upper(state);
            default -> true;
        };
    }

    private static String slot(BlockState state, String part) {
        return state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) ? CopycatSkins.DEFAULT : part;
    }

    public static boolean candidate(Level level, Group g, String part, Block target) {
        if (target == null || !(target.asItem() instanceof BlockItem item) || item.getBlock() != target) return false;
        try {
            if (part.isEmpty()) {
                if (!g.replaceable() || target == g.body() || g.shape != shape(target)) return false;
                for (var state : g.states) {
                    var next = migrate(state,target.defaultBlockState(),false);
                    // A target with missing source states (e.g. a custom stair with no
                    // half, or a slab without a type) cannot represent the whole row.
                    if (next.getFluidState() != state.getFluidState()
                            || next.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                                != state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) return false;
                }
            } else {
                if (!g.copycat() || !g.key.parts().containsKey(part) || g.key.parts().get(part) == target) return false;
                for (var state : g.states) if (applies(state,part)
                        && CopycatSkins.accepted(level,state,slot(state,part),target) == null) return false;
            }
            return true;
        } catch (RuntimeException | LinkageError unsupported) {
            return false;
        }
    }

    private static Coat replace(Level level, BlockState state, String slot, Coat original, Block target) {
        var accepted = CopycatSkins.accepted(level,state,slot,target);
        if (accepted == null) throw new IllegalArgumentException("伪装方块不接受此材质");
        return new Coat(migrate(original.state(),accepted,true), original.ct());
    }

    private static Cell change(Level level, Cell original, String part, Block target, Block material, CompoundTag empty) {
        var source = original.state();
        boolean frame = part.isEmpty();
        if (!frame && !applies(source,part)) return original;
        var state = frame ? migrate(source,target.defaultBlockState(),false) : source;
        if (!CopycatSkins.isCopycat(state)) return new Cell(original.pos(),state,empty);
        var before = CopycatSkins.coats(source,original.nbt());
        var after = CopycatSkins.coats(state,empty);
        after.replaceAll((key,blank) -> {
            var coat = before.getOrDefault(key,blank);
            if (!frame && slot(source,part).equals(key)) return replace(level,state,key,coat,target);
            if (frame && material != null && material != Blocks.AIR) return replace(level,state,key,coat,material);
            if (!coat.state().isAir() && CopycatSkins.accepted(level,state,key,coat.state().getBlock()) == null)
                throw new IllegalArgumentException("伪装材料无法用于新方块");
            return coat;
        });
        var tag = frame ? new CompoundTag() : original.nbt().copy();
        tag.getAllKeys().removeIf(CopycatSkins::key);
        CopycatSkins.write(state,after,tag,true);
        return new Cell(original.pos(),state,tag.isEmpty() ? empty : tag);
    }

    /** On success the new compressed file is a normal, independently reloadable job.
     * The original UI selection and the source file on disk remain untouched. */
    public static Blueprint apply(Level level, Blueprint bp, Group g, String part, Block target, Block material)
            throws IOException {
        try {
            return prepare(level,bp,g,part,target,material).call();
        } catch (IOException | RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("蓝图重建失败",failure);
        }
    }

    /** Finish all access to the level and mutable mod APIs on the server thread.
     * The returned task only encodes immutable state and configuration data. */
    public static java.util.concurrent.Callable<Blueprint> prepare(Level level, Blueprint bp, Group g,
            String part, Block target, Block material) {
        if (!g.source.equals(bp.hash()) || !candidate(level,g,part,target))
            throw new IllegalArgumentException("材料清单已更新或方块形态不兼容");
        var cells = new ArrayList<>(bp.cells());
        var empty = new CompoundTag();
        var templates = new IdentityHashMap<BlockState,Cell>();
        for (int k=0; k<g.indices.size(); k++) {
            int index = g.indices.getInt(k);
            Cell source = bp.cells().get(index);
            if (!source.state().is(g.key.body())) throw new IllegalArgumentException("原蓝图与材料清单不匹配");
            if (!source.nbt().isEmpty()) {
                cells.set(index,change(level,source,part,target,material,empty));
            } else {
                var template = templates.get(source.state());
                if (template == null) {
                    template = change(level,source,part,target,material,empty);
                    templates.put(source.state(),template);
                }
                cells.set(index,new Cell(source.pos(),template.state(),template.nbt()));
            }
        }
        return () -> ReplacementFile.write(bp,cells);
    }
}
