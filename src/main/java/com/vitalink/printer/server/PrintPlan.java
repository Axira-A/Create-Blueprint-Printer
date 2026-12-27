package com.vitalink.printer.server;

import com.simibubi.create.content.kinetics.belt.BeltBlock;
import com.simibubi.create.content.kinetics.belt.BeltPart;
import com.simibubi.create.content.kinetics.belt.item.BeltConnectorItem;
import com.simibubi.create.content.kinetics.waterwheel.LargeWaterWheelBlock;
import com.simibubi.create.content.kinetics.waterwheel.WaterWheelStructuralBlock;
import com.simibubi.create.content.kinetics.mechanicalArm.ArmBlockEntity;
import com.simibubi.create.content.kinetics.crafter.MechanicalCrafterBlock;
import com.simibubi.create.content.contraptions.StructureTransform;
import com.simibubi.create.content.schematics.SchematicPrinter;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Blueprint.Cell;
import com.vitalink.printer.api.PrinterBlockAdapter;
import com.vitalink.printer.server.Materials.Bag;
import com.vitalink.printer.server.Materials.Key;
import com.vitalink.printer.CopycatSkins;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.ChestType;

import java.util.*;

/** A sparse, deterministic plan. Compilation is sliced on the server thread, including block callbacks. */
final class PrintPlan extends AllocationQueue<Key> implements BlockGetter {
    record Unit(List<Cell> cells, Recipe<Key> recipe, int entities, boolean legacy) {
        Unit(List<Cell> cells, Recipe<Key> recipe, int entities) { this(cells, recipe, entities, false); }
        int weight() { return cells.size(); }
    }

    final SectionIndex<Cell> occupied = new SectionIndex<>();
    final List<Unit> units = new ArrayList<>();
    final List<Cell> generated = new ArrayList<>();
    final List<Direction> wheelSides = new ArrayList<>();
    int firstArm = Integer.MAX_VALUE;
    private int armLayer = Integer.MAX_VALUE;
    final LongOpenHashSet chunks = new LongOpenHashSet();
    final LongOpenHashSet controllers = new LongOpenHashSet();
    final List<Cell> flowing = new ArrayList<>();
    final Bag need = new Bag();
    private final boolean legacy;
    private final LongOpenHashSet groupedPositions = new LongOpenHashSet();
    private final LongOpenHashSet waiting = new LongOpenHashSet();
    private final LongOpenHashSet reached = new LongOpenHashSet();
    private final ArrayDeque<Cell> flood = new ArrayDeque<>();
    private StructureTransform transform;
    private int checkedFlows;
    long firstFluidTick = -1;

    PrintPlan() { this(false); }
    PrintPlan(boolean legacy) { this.legacy = legacy; }
    int printableTotal() { return grouped; }

    private final Map<BlockState, Recipe<Key>> plain = new IdentityHashMap<>();
    private final Map<Recipe<Key>, Recipe<Key>> palette = new HashMap<>();
    private final TreeMap<Integer, List<Unit>> layers = new TreeMap<>();
    private int cursor;
    private int grouped;
    private int minY, height;
    private PhysicalSite physical;

    @Override public BlockState getBlockState(BlockPos pos) {
        Cell cell = occupied.get(pos.asLong());
        return cell == null ? Blocks.AIR.defaultBlockState() : cell.state();
    }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public int getHeight() { return height; }
    @Override public int getMinBuildHeight() { return minY; }

    boolean compile(ServerLevel level, Blueprint original, BlockPos origin, Rotation rotation, Mirror mirror) {
        return compile(level,original,origin,rotation,mirror,null);
    }

    boolean compile(ServerLevel level, Blueprint original, BlockPos origin, Rotation rotation, Mirror mirror, PhysicalSite physical) {
        var cells = original.cells();
        int size = cells.size();
        if (cursor == 0) {
            if ((physical==null)!=(original.physical()==null)) throw new IllegalStateException("物理蓝图不能按静态结构施工");
            this.physical=physical;
            if(physical!=null) physical.bind(level);
            minY = origin.getY();
            height = original.size().getY();
            if (!legacy && (rotation != Rotation.NONE || mirror != Mirror.NONE))
                transform = new StructureTransform(BlockPos.ZERO, Direction.Axis.Y, rotation, mirror);
        }
        if (cursor < size) {
            Cell source = cells.get(cursor++);
            boolean local=physical!=null && !physical.ground(source.pos());
            Cell cell = local?new Cell(physical.map(source.pos()),source.state(),source.nbt()):Blueprint.transform(source, origin, rotation, mirror);
            try {
                cell = WorldWork.prepare(level, source, cell, local?null:transform, local?Rotation.NONE:rotation, mirror, legacy);
            } catch (RuntimeException error) {
                throw failure(cell, error);
            }
            if (level.isOutsideBuildHeight(cell.pos()) || !local && !level.getWorldBorder().isWithinBounds(cell.pos()))
                throw failure(cell, new IllegalArgumentException("位置超出世界边界"));
            if (occupied.put(cell.pos().asLong(), cell) != null)
                throw new IllegalArgumentException("蓝图包含重复坐标");
            if (!legacy && Blueprint.isFlowing(cell.state())) flowing.add(cell);
            return false;
        }
        if (cursor < size * 2) {
            BlockPos raw=cells.get(cursor++ - size).pos();
            BlockPos pos = physical!=null?physical.map(raw):net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.transform(
                raw, mirror, rotation, BlockPos.ZERO).offset(origin);
            Cell cell = Objects.requireNonNull(occupied.get(pos.asLong()));
            try {
                if (!legacy && Blueprint.isFlowing(cell.state())) return false;
                if (!flowing.isEmpty() && cell.state().getBlock() instanceof LiquidBlock) flood.add(cell);
                add(level, cell);
            } catch (RuntimeException error) {
                throw failure(cell, error);
            }
            return false;
        }
        if (!flood.isEmpty()) {
            traceFlow(flood.removeFirst(), level.dimensionType().ultraWarm());
            return false;
        }
        if (checkedFlows < flowing.size()) {
            Cell flow = flowing.get(checkedFlows++);
            if (!reached.contains(flow.pos().asLong()))
                throw failure(flow, new IllegalArgumentException("流动液体缺少可到达的源头"));
            return false;
        }
        if (!waiting.isEmpty())
            throw failure(occupied.get(waiting.iterator().nextLong()), new IllegalArgumentException("结构缺少主体或存在孤立部件"));
        if (grouped + flowing.size() != size || grouped == 0)
            throw new IllegalArgumentException("结构缺少主体或存在孤立部件");
        if (!layers.isEmpty()) {
            var layer = layers.pollFirstEntry();
            if (layer.getKey() == armLayer) firstArm = units.size();
            units.addAll(layer.getValue());
            return false;
        }
        plain.clear();
        palette.clear();
        reached.clear();
        groupedPositions.clear();
        if (physical!=null) physical.validate(this);
        return true;
    }

    private IllegalArgumentException failure(Cell cell, RuntimeException error) {
        var where=physical==null?cell.pos():physical.project(cell.pos());
        return new IllegalArgumentException(BuiltInRegistries.BLOCK.getKey(cell.state().getBlock())
            + " @ " + where.toShortString() + " · " + Objects.toString(error.getMessage(), "无法还原配置"), error);
    }

    /** Create marks a wheel controller as air. Reconstruct its footprint from two
     * real in-plan wheels, never from coordinates supplied by an arm. */
    boolean controllerAt(BlockPos p) {
        if (occupied.containsKey(p.asLong())) return false;
        if (controllers.contains(p.asLong())) return true;
        for (Direction direction : List.of(Direction.UP, Direction.SOUTH, Direction.EAST)) {
            var first = getBlockState(p.relative(direction));
            var other = getBlockState(p.relative(direction.getOpposite()));
            if (first.getBlock() instanceof com.simibubi.create.content.kinetics.crusher.CrushingWheelBlock
                    && other == first && direction.getAxis() != first.getValue(BlockStateProperties.AXIS)) {
                controllers.add(p.asLong());
                wheelSides.add(direction);
                generated.add(new Cell(p.immutable(), com.simibubi.create.AllBlocks.CRUSHING_WHEEL_CONTROLLER.getDefaultState(), new net.minecraft.nbt.CompoundTag()));
                return true;
            }
        }
        return false;
    }

    private void add(ServerLevel level, Cell cell) {
        if (!cell.nbt().isEmpty() && com.vitalink.printer.EquipmentSettings.handles(cell.state())) {
            com.vitalink.printer.EquipmentSettings.checkLinks(this,cell);
            com.vitalink.printer.FlightLinks.validate(cell,pos->occupied.get(pos.asLong()));
        }
        if (cell.state().getBlock() instanceof com.simibubi.create.content.kinetics.crusher.CrushingWheelBlock)
            for (Direction side : Direction.values()) controllerAt(cell.pos().relative(side));
        if (cell.nbt().contains("TargetOffset")) {
            BlockPos offset = NbtUtils.readBlockPos(cell.nbt(), "TargetOffset").orElseThrow();
            if (!occupied.containsKey(cell.pos().offset(offset).asLong()))
                throw new IllegalArgumentException("显示链接目标不在蓝图内");
        }
        if (cell.nbt().contains("InteractionPoints")) {
            var points = cell.nbt().getList("InteractionPoints", Tag.TAG_COMPOUND);
            for (int i = 0; i < points.size(); i++) {
                BlockPos offset = NbtUtils.readBlockPos(points.getCompound(i), "Pos").orElseThrow();
                var target = cell.pos().offset(offset);
                if ((!occupied.containsKey(target.asLong()) &&
                        !(points.getCompound(i).getString("Type").equals("create:crushing_wheels") && controllerAt(target)))
                        || !offset.closerThan(BlockPos.ZERO, ArmBlockEntity.getRange() + .5))
                    throw new IllegalArgumentException("机械臂端点在蓝图或工作范围外");
            }
        }
        List<Cell> structure = group(cell);
        if (structure.isEmpty()) {
            if (!legacy && !groupedPositions.contains(cell.pos().asLong())) waiting.add(cell.pos().asLong());
            return;
        }
        int entities = 0;
        for (Cell member : structure) {
            if (member.state().hasBlockEntity()) entities++;
            if (!legacy && structure.size() > 1 && !groupedPositions.add(member.pos().asLong()))
                throw new IllegalArgumentException("多个结构共用同一部件");
            if (!waiting.isEmpty()) waiting.remove(member.pos().asLong());
        }
        if (entities > JobConfig.ENTITIES.get() || structure.size() > JobConfig.WRITES.get())
            throw new IllegalArgumentException("不可分割的结构超过每刻施工预算");
        Recipe<Key> recipe = price(level, structure);
        int priority = SchematicPrinter.shouldDeferBlock(cell.state()) ? 1_000_000 : 0;
        if (!legacy && cell.state().getBlock() instanceof LiquidBlock) priority = 3_000_000;
        else if (!legacy && cell.nbt().contains("InteractionPoints")) {
            priority = 2_000_000;
            armLayer = Math.min(armLayer,priority + cell.pos().getY());
        }
        layers.computeIfAbsent(priority + cell.pos().getY(), ignored -> new ArrayList<>())
            .add(new Unit(structure, recipe, entities, legacy));
        groups.merge(recipe, 1, Integer::sum);
        chunks.add(net.minecraft.world.level.ChunkPos.asLong(structure.getFirst().pos()));
        need.mergeAll(recipe.cost(), 1);
        if (need.size() > JobConfig.KINDS.get()) throw new IllegalArgumentException("材料种类超限");
        grouped += structure.size();
    }

    /** A downstream liquid is a footprint dependency. It never earns a standalone refund. */
    private void traceFlow(Cell parent, boolean ultraWarm) {
        var fluid = parent.state().getFluidState();
        for (Direction dir : Direction.values()) {
            if (dir == Direction.UP) continue;
            var child = occupied.get(parent.pos().relative(dir).asLong());
            if (child == null || !Blueprint.isFlowing(child.state())) continue;
            var next = child.state().getFluidState();
            if (!fluid.getType().isSame(next.getType())) continue;
            if (next.hasProperty(FlowingFluid.FALLING)
                    && next.getValue(FlowingFluid.FALLING) != (dir == Direction.DOWN)) continue;
            if (dir != Direction.DOWN) {
                if (next.getAmount() >= fluid.getAmount()) continue;
                boolean water = fluid.getType().isSame(Fluids.WATER);
                boolean lava = fluid.getType().isSame(Fluids.LAVA);
                if (water || lava) {
                    int expected = fluid.getValue(FlowingFluid.FALLING) ? 7
                        : fluid.getAmount() - (lava && !ultraWarm ? 2 : 1);
                    if (next.getAmount() != expected) continue;
                }
            }
            if (reached.add(child.pos().asLong())) flood.addLast(child);
        }
    }

    private Recipe<Key> price(ServerLevel level, List<Cell> cells) {
        Cell first = cells.getFirst();
        boolean simple = cells.size() == 1 && !first.state().hasBlockEntity() && first.nbt().isEmpty()
            && PrinterBlockAdapter.find(first.state().getBlock()) == null;
        if (simple && plain.containsKey(first.state())) return plain.get(first.state());
        Bag cost = new Bag();
        // Create's printer normally filters the secondary half in its placement predicate.
        // Requesting both halves directly would charge twice. Belts uniquely bill every pulley.
        for (Cell member : cells) {
            if (member == first || first.state().getBlock() instanceof BeltBlock
                    || !legacy && (CopycatSkins.isCopycat(first.state()) || first.state().getBlock() instanceof ChestBlock
                        || first.state().getBlock() instanceof MechanicalCrafterBlock))
                cost.addRequirement(legacy ? Blueprint.legacyRequirements(member, level) : Blueprint.requirements(member, level));
            if (!legacy) {
                var fluid = Blueprint.fluidCost(member.state());
                if (!fluid.isEmpty()) cost.addFluid(fluid, fluid.getAmount());
            }
        }
        if (cost.isEmpty()) throw new IllegalArgumentException("无可验证材料 " + BuiltInRegistries.BLOCK.getKey(first.state().getBlock()));
        Recipe<Key> recipe = palette.computeIfAbsent(new Recipe<>(cost, cells.size()), x -> x);
        if (simple) plain.put(first.state(), recipe);
        return recipe;
    }

    private List<Cell> group(Cell cell) {
        BlockState state = cell.state();
        if (!legacy && state.is(Blocks.PISTON_HEAD)) return List.of();
        if (!legacy && (state.is(Blocks.PISTON) || state.is(Blocks.STICKY_PISTON))
                && state.getValue(BlockStateProperties.EXTENDED)) {
            var facing=state.getValue(BlockStateProperties.FACING);
            var head=occupied.get(cell.pos().relative(facing).asLong());
            if (head==null || !head.state().is(Blocks.PISTON_HEAD)
                    || head.state().getValue(BlockStateProperties.FACING)!=facing
                    || head.state().getValue(net.minecraft.world.level.block.piston.PistonHeadBlock.SHORT)
                    || state.is(Blocks.STICKY_PISTON)!=(head.state().getValue(net.minecraft.world.level.block.piston.PistonHeadBlock.TYPE)
                        ==net.minecraft.world.level.block.state.properties.PistonType.STICKY))
                throw new IllegalArgumentException("伸出活塞缺少匹配的活塞头");
            return List.of(cell,head);
        }
        if (physical!=null) {
            if (PhysicalSite.dock(state,true)) return List.of();
            if (PhysicalSite.dock(state,false)) {
                var facing=state.getValue(BlockStateProperties.FACING);
                var next=occupied.get(cell.pos().relative(facing).asLong());
                if (next!=null && PhysicalSite.dock(next.state(),true)
                        && next.state().getValue(BlockStateProperties.FACING)==facing.getOpposite())
                    return List.of(cell,next);
            }
            if (physical.plates.contains(cell.pos())) return List.of();
            BlockPos endpoint=physical.joints.get(cell.pos());
            if (endpoint!=null) {
                Cell plate=occupied.get(endpoint.asLong());
                if (plate==null || !physical.validJoint(cell,plate)) throw new IllegalArgumentException("物理转轴端点不匹配");
                return List.of(cell,plate);
            }
        }
        if (!legacy && state.getBlock() instanceof MechanicalCrafterBlock && cell.nbt().contains("ConnectedInput"))
            return crafters(cell);
        if (!legacy && state.getBlock() instanceof WaterWheelStructuralBlock) return List.of();
        if (!legacy && state.getBlock() instanceof LargeWaterWheelBlock) {
            List<Cell> wheel = new ArrayList<>(9);
            wheel.add(cell);
            var axis = state.getValue(LargeWaterWheelBlock.AXIS);
            for (Direction side : Direction.values()) {
                if (side.getAxis() == axis) continue;
                for (int step = 0; step < 2; step++) {
                    Direction last = step == 0 ? side : side.getClockWise(axis);
                    BlockPos at = (step == 0 ? cell.pos() : cell.pos().relative(side)).relative(last);
                    Cell part = occupied.get(at.asLong());
                    if (part == null || !(part.state().getBlock() instanceof WaterWheelStructuralBlock))
                        throw new IllegalArgumentException("大型水车缺少结构件 " + at.toShortString());
                    // Mirroring changes the handedness of the structural ring's invisible links.
                    part = new Cell(at, part.state().setValue(WaterWheelStructuralBlock.FACING, last.getOpposite()), part.nbt());
                    occupied.put(at.asLong(), part);
                    wheel.add(part);
                }
            }
            return List.copyOf(wheel);
        }
        if (!legacy && state.getBlock() instanceof ChestBlock && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            var direction = ChestBlock.getConnectedDirection(state);
            var other = occupied.get(cell.pos().relative(direction).asLong());
            if (other == null || !other.state().is(state.getBlock()) ||
                    other.state().getValue(ChestBlock.FACING) != state.getValue(ChestBlock.FACING) ||
                    other.state().getValue(ChestBlock.TYPE) != state.getValue(ChestBlock.TYPE).getOpposite())
                throw new IllegalArgumentException("双箱配对不完整");
            return state.getValue(ChestBlock.TYPE) == ChestType.LEFT ? List.of(cell, other) : List.of();
        }
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
            if (state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER) return List.of();
            Cell top = occupied.get(cell.pos().above().asLong());
            if (top == null || !top.state().is(state.getBlock()) ||
                top.state().getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) != DoubleBlockHalf.UPPER)
                throw new IllegalArgumentException("双层结构不完整");
            if (!legacy && state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock
                    && (top.state().getValue(BlockStateProperties.HORIZONTAL_FACING) != state.getValue(BlockStateProperties.HORIZONTAL_FACING)
                        || top.state().getValue(BlockStateProperties.DOOR_HINGE) != state.getValue(BlockStateProperties.DOOR_HINGE)
                        || top.state().getValue(BlockStateProperties.OPEN) != state.getValue(BlockStateProperties.OPEN)
                        || top.state().getValue(BlockStateProperties.POWERED) != state.getValue(BlockStateProperties.POWERED)))
                throw new IllegalArgumentException("门的上下半部配置不一致");
            return List.of(cell, top);
        }
        if (state.getBlock() instanceof BedBlock) {
            if (state.getValue(BedBlock.PART) == BedPart.HEAD) return List.of();
            var facing = state.getValue(BedBlock.FACING);
            Cell head = occupied.get(cell.pos().relative(facing).asLong());
            if (head == null || !head.state().is(state.getBlock()) || head.state().getValue(BedBlock.PART) != BedPart.HEAD
                || head.state().getValue(BedBlock.FACING) != facing)
                throw new IllegalArgumentException("床的方向或部件不完整");
            return List.of(cell, head);
        }
        if (state.getBlock() instanceof BeltBlock) {
            if (state.getValue(BeltBlock.PART) != BeltPart.START) return List.of();
            List<Cell> chain = new ArrayList<>();
            Cell current = cell;
            while (true) {
                if (current == null || !current.state().is(state.getBlock())
                    || current.state().getValue(BeltBlock.HORIZONTAL_FACING) != state.getValue(BeltBlock.HORIZONTAL_FACING)
                    || current.state().getValue(BeltBlock.SLOPE) != state.getValue(BeltBlock.SLOPE)
                    || legacy && current.state().getValue(BeltBlock.CASING) || chain.size() >= BeltConnectorItem.maxLength())
                    throw new IllegalArgumentException("传送带部件、朝向或长度不合规");
                var part = current.state().getValue(BeltBlock.PART);
                if (part == BeltPart.START && current != cell) throw new IllegalArgumentException("传送带起点重复");
                chain.add(current);
                if (part == BeltPart.END) return List.copyOf(chain);
                BlockPos next = BeltBlock.nextSegmentPosition(current.state(), current.pos(), true);
                current = next == null ? null : occupied.get(next.asLong());
            }
        }
        return List.of(cell);
    }

    /** No input may point to a foreign inventory. Require reciprocal links, one face and
     * a common plane, then bill and place the whole group as one transaction. */
    private List<Cell> crafters(Cell cell) {
        var input = cell.nbt().getCompound("ConnectedInput");
        if (!input.getBoolean("Controller")) return List.of();
        var offsets = input.getList("Data", Tag.TAG_COMPOUND);
        Direction facing = cell.state().getValue(BlockStateProperties.HORIZONTAL_FACING);
        Set<BlockPos> positions = new LinkedHashSet<>();
        List<Cell> members = new ArrayList<>();
        members.add(cell);
        for (int i = 0; i < offsets.size(); i++) {
            var offset = offset(offsets.getCompound(i));
            if (!positions.add(offset) || offset.get(facing.getAxis()) != 0)
                throw new IllegalArgumentException("动力合成器输入组平面无效");
            if (offset.equals(BlockPos.ZERO)) continue;
            var member = occupied.get(cell.pos().offset(offset).asLong());
            if (member == null || !member.state().is(cell.state().getBlock())
                    || member.state().getValue(BlockStateProperties.HORIZONTAL_FACING) != facing)
                throw new IllegalArgumentException("动力合成器输入组缺少部件");
            var link = member.nbt().getCompound("ConnectedInput");
            var links = link.getList("Data", Tag.TAG_COMPOUND);
            if (link.getBoolean("Controller") || links.size() != 1 || !offset(links.getCompound(0)).equals(offset.multiply(-1)))
                throw new IllegalArgumentException("动力合成器输入组连接不一致");
            members.add(member);
        }
        if (!positions.remove(BlockPos.ZERO)) throw new IllegalArgumentException("动力合成器输入组缺少中心");
        // A valid input may span separate crafting grids (e.g. a column of
        // output chutes between two 2x4 grids). The reciprocal in-plan links,
        // coplanarity, bounded offsets and unique membership are authoritative.
        return List.copyOf(members);
    }

    private static BlockPos offset(CompoundTag tag) {
        return new BlockPos(tag.getInt("X"), tag.getInt("Y"), tag.getInt("Z"));
    }
}
