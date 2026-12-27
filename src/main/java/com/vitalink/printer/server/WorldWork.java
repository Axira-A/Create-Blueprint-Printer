package com.vitalink.printer.server;

import com.simibubi.create.content.kinetics.belt.BeltBlock;
import com.simibubi.create.content.kinetics.belt.BeltBlockEntity;
import com.simibubi.create.content.kinetics.chainDrive.ChainDriveBlock;
import com.simibubi.create.api.schematic.state.SchematicStateFilter;
import com.simibubi.create.api.schematic.state.SchematicStateFilterRegistry;
import com.simibubi.create.content.contraptions.StructureTransform;
import com.vitalink.printer.CopycatSkins;
import com.vitalink.printer.EquipmentSettings;
import com.vitalink.printer.Replacements;
import com.simibubi.create.content.kinetics.mechanicalArm.ArmInteractionPoint;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.scrollValue.ScrollValueBehaviour;
import com.vitalink.printer.server.mixin.ScrollBounds;
import com.simibubi.create.foundation.utility.BlockHelper;
import com.vitalink.printer.BlockConfig;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Blueprint.Cell;
import com.vitalink.printer.api.PrinterBlockAdapter;
import com.vitalink.printer.server.PrintPlan.Unit;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.Container;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.level.BlockEvent;

import java.util.Set;

public final class WorldWork {
    private WorldWork() {}

    /** Delay only ticks belonging to this commit. A pause, cancellation, or 100 ticks
     * of elapsed simulation always hands the source back to vanilla. */
    public static boolean deferSource(ServerLevel level, BlockPos pos, Fluid fluid) {
        var book = ServerJobs.current();
        if (book == null || book.claims.isEmpty()) return false;
        var claim = book.find(level, pos);
        if (claim == null) return false;
        var job = claim.job();
        if (job.stage != Job.Stage.COMMIT || job.quarantine || !job.compiled
                || job.cursor >= job.plan.units.size() || !"COMMITTING".equals(job.phase)) return false;
        var state = level.getFluidState(pos);
        if (!state.isSource() || state.getType() != fluid) return false;
        long now = level.getGameTime();
        if (job.plan.firstFluidTick < 0) job.plan.firstFluidTick = now;
        if (now - job.plan.firstFluidTick >= 100) return false;
        level.scheduleTick(pos, fluid, Math.clamp(fluid.getTickDelay(level), 1, 10));
        return true;
    }
    private static final Set<String> CREATE_SAFE = Set.of(
        "shaft", "cogwheel", "large_cogwheel", "gearbox", "gearshift", "clutch", "encased_chain_drive",
        "mechanical_press", "mechanical_mixer", "mechanical_pump", "mechanical_drill", "encased_fan",
        "water_wheel", "large_water_wheel", "belt", "speedometer", "stressometer", "hand_crank"
    );

    private static final CompoundTag EMPTY = new CompoundTag();

    static Cell prepare(ServerLevel level, Cell source, Cell input, StructureTransform transform,
                        Rotation rotation, Mirror mirror, boolean legacy) {
        if (legacy) return legacyChecked(new Cell(input.pos(), input.state(), EMPTY));
        BlockState state = transform == null ? input.state() : Blueprint.orient(source.state(), transform.apply(source.state()), rotation, mirror);
        var block = state.getBlock();
        var id = BuiltInRegistries.BLOCK.getKey(block);
        if (block != source.state().getBlock() || block instanceof BaseFireBlock || state.isAir()
                || state.is(Blocks.RESPAWN_ANCHOR) && state.getValue(RespawnAnchorBlock.CHARGE) != 0
                || state.is(Blocks.LECTERN) && state.getValue(LecternBlock.HAS_BOOK)
                || state.is(Blocks.JUKEBOX) && state.getValue(JukeboxBlock.HAS_RECORD)
                || block instanceof CakeBlock && state.getValue(CakeBlock.BITES) != 0
                || state.is(Blocks.POWDER_SNOW_CAULDRON) || state.is(Blocks.MOVING_PISTON))
            throw new IllegalArgumentException("特殊或受限方块");
        if (state.hasProperty(BlockStateProperties.EXTENDED) && state.getValue(BlockStateProperties.EXTENDED)
                && !state.is(Blocks.PISTON) && !state.is(Blocks.STICKY_PISTON) && !PhysicalSite.dock(state,false)
                || state.hasProperty(BlockStateProperties.OCCUPIED) && state.getValue(BlockStateProperties.OCCUPIED)
                || block instanceof AbstractFurnaceBlock && state.getValue(BlockStateProperties.LIT)
                || state.is(Blocks.COMPOSTER) && state != Blocks.COMPOSTER.defaultBlockState()
                || !(block instanceof AbstractCauldronBlock) && !state.is(Blocks.PISTON) && !state.is(Blocks.STICKY_PISTON)
                    && !PhysicalSite.dock(state,false) && BlockHelper.setZeroAge(state) != state)
            throw new IllegalArgumentException("无法安全复现运行或生长状态");
        if (level.dimensionType().ultraWarm() && (state.is(Blocks.WATER_CAULDRON)
                || state.getFluidState().is(FluidTags.WATER)))
            throw new IllegalArgumentException("该维度无法放置水");
        if (block instanceof LiquidBlock && state.getFluidState().isEmpty())
            throw new IllegalArgumentException("无法识别流体");
        if (source.nbt().contains(BlockConfig.REJECT))
            throw new IllegalArgumentException(source.nbt().getString(BlockConfig.REJECT));
        var filter = SchematicStateFilterRegistry.REGISTRY.get(state);
        BlockState allowed = filter != null ? filter.filterStates(null, state)
            : block instanceof SchematicStateFilter rule ? rule.filterStates(null, state) : state;
        if (allowed != state) throw new IllegalArgumentException("Create 不允许还原该状态");
        CompoundTag config = source.nbt();
        if (com.simibubi.create.AllBlocks.BASIN.has(state)) {
            // A basin with several outlets otherwise picks the last global compass
            // direction. Preserve the selected outlet in structure-local space.
            config = config.copy();
            Direction side = state.getValue(com.simibubi.create.content.processing.basin.BasinBlock.FACING);
            if (side.getAxis().isHorizontal()) config.putString("PreferredSpoutput", side.name());
            else if (config.contains("PreferredSpoutput"))
                config.putString("PreferredSpoutput", rotation.rotate(mirror.mirror(Direction.valueOf(config.getString("PreferredSpoutput")))).name());
            var disabled = config.getList("DisabledSpoutput", Tag.TAG_STRING);
            for (int i = 0; i < disabled.size(); i++) {
                var original = Direction.valueOf(disabled.getString(i));
                disabled.set(i, net.minecraft.nbt.StringTag.valueOf(rotation.rotate(mirror.mirror(original)).name()));
            }
        }
        var adapter = PrinterBlockAdapter.find(block);
        if (adapter != null) {
            config = adapter.transform(config.copy(), rotation, mirror);
            if (config.sizeInBytes() > 16 * 1024) throw new IllegalArgumentException("适配器配置过大");
        } else if (EquipmentSettings.handles(state) && !config.isEmpty()) {
            config = config.copy();
            EquipmentSettings.prepare(state,config,rotation,mirror);
        } else if (CopycatSkins.isCopycat(state)) {
            // These components have already been reconstructed from the actual material.
            // Do not give an isolated preview BE a live level: its load() can redraw neighbours.
            if (transform != null && !config.isEmpty()) {
                config = config.copy();
                CopycatSkins.transform(level, source.state(), state, config, transform);
            }
        } else if (block instanceof BeltBlock) {
            String casing = config.getString("Casing");
            if (state.getValue(BeltBlock.CASING) != (casing.equals("BRASS") || casing.equals("ANDESITE")))
                throw new IllegalArgumentException("传送带外壳信息不完整");
        } else if (!config.isEmpty()) {
            // The importer can retain only diagnostics for an add-on. Loading
            // an empty payload is unnecessary and some BEs mutate the world
            // from load() even when a destination plot has not been allocated.
            if (config.size()==1 && config.contains(BlockConfig.UNRESOLVED))
                return new Cell(input.pos(),state,config);
            config = config.copy();
            if (!(block instanceof EntityBlock factory)) throw new IllegalArgumentException("无方块实体");
            BlockEntity preview = factory.newBlockEntity(input.pos(), state);
            if (preview == null) throw new IllegalArgumentException("方块实体不可用");
            if (transform != null && config.contains("TargetOffset")) {
                var relative = NbtUtils.readBlockPos(config, "TargetOffset").orElseThrow();
                config.put("TargetOffset", NbtUtils.writeBlockPos(StructureTemplate.transform(relative, mirror, rotation, BlockPos.ZERO)));
            }
            if (transform != null && config.contains("InteractionPoints"))
                for (Tag point : config.getList("InteractionPoints", Tag.TAG_COMPOUND))
                    ArmInteractionPoint.transformPos((CompoundTag) point, transform);
            if (transform != null && config.contains("Material")) {
                var skin = NbtUtils.readBlockState(level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.BLOCK),
                    config.getCompound("Material"));
                config.put("Material", NbtUtils.writeBlockState(transform.apply(skin)));
            }
            if (transform != null && config.contains("ConnectedInput")) {
                for (Tag entry : config.getCompound("ConnectedInput").getList("Data", Tag.TAG_COMPOUND)) {
                    var part = (CompoundTag) entry;
                    var relative = new BlockPos(part.getInt("X"), part.getInt("Y"), part.getInt("Z"));
                    var rotated = StructureTemplate.transform(relative, mirror, rotation, BlockPos.ZERO);
                    part.putInt("X", rotated.getX());
                    part.putInt("Y", rotated.getY());
                    part.putInt("Z", rotated.getZ());
                }
            }
            preview.setLevel(level);
            if (config.contains("ScrollValue")) {
                var control = BlockEntityBehaviour.get(preview, ScrollValueBehaviour.TYPE);
                if (control == null) {
                    config.remove("ScrollValue");
                    BlockConfig.unresolved(config,"ScrollValue");
                } else if (!withinLimits(control, config.getInt("ScrollValue")))
                    throw new IllegalArgumentException("调节值超出设备范围");
            }
            if (config.contains(BlockConfig.NATIVE)) resolveNative(level,state,preview,config);
            var created = preview.saveWithoutMetadata(level.registryAccess());
            preview.loadWithComponents(created.merge(BlockConfig.applicable(config)), level.registryAccess());
            if (id.getNamespace().equals("create")) {
                var permitted = BlockHelper.prepareBlockEntityData(level, state, preview);
                for (String key : Set.copyOf(BlockConfig.applicable(config).getAllKeys()))
                    if ((permitted == null || !permitted.contains(key)) &&
                        !(id.getPath().equals("stockpile_switch") && key.equals("InStacks")) &&
                        !id.getPath().equals("package_frogport") &&
                        !(id.getPath().equals("basin") && (key.equals("PreferredSpoutput") || key.equals("DisabledSpoutput"))))
                    {
                        config.remove(key);
                        BlockConfig.unresolved(config, key);
                    }
            }
            // Some settings only serialize once the controller exists. Verify in-world.
        }
        return new Cell(input.pos(), state, config);
    }

    private static boolean withinLimits(ScrollValueBehaviour control, int value) {
        var bounds = (ScrollBounds) control;
        return value >= bounds.printer$minimum() && value <= bounds.printer$maximum();
    }

    /** Only test scalar controls emitted by the add-on's own Create integration.
     * Untrusted inventory, ownership, program text and arbitrary nested tags
     * are never candidates. Re-read the allowed value from a detached entity. */
    static void resolveNative(ServerLevel level, BlockState state, BlockEntity preview, CompoundTag config) {
        var candidates = config.getCompound(BlockConfig.NATIVE);
        config.remove(BlockConfig.NATIVE);
        CompoundTag defaults;
        try { defaults = BlockHelper.prepareBlockEntityData(level,state,preview); }
        catch (RuntimeException | LinkageError unsupported) { defaults = null; }
        for (var key : new java.util.TreeSet<>(candidates.getAllKeys())) {
            var value = candidates.get(key);
            if (defaults != null && defaults.contains(key,value.getId()) && BlockConfig.candidate(key,value)) {
                try {
                    var test = ((EntityBlock)state.getBlock()).newBlockEntity(preview.getBlockPos(),state);
                    if (test != null) {
                        test.setLevel(level);
                        if (key.equals("ScrollValue")) {
                            var control = BlockEntityBehaviour.get(test,ScrollValueBehaviour.TYPE);
                            if (control == null || !withinLimits(control, candidates.getInt(key)))
                                throw new IllegalArgumentException("设备调节范围无法确认");
                        }
                        var fresh = test.saveWithoutMetadata(level.registryAccess());
                        fresh.put(key,value.copy());
                        test.loadWithComponents(fresh,level.registryAccess());
                        var safe = BlockHelper.prepareBlockEntityData(level,state,test);
                        if (safe != null && value.equals(safe.get(key))) {
                            config.put(key,value.copy());
                            continue;
                        }
                    }
                } catch (RuntimeException | LinkageError unsupported) {
                    JobBook.LOG.debug("Native setting did not round-trip: {}",key,unsupported);
                }
            }
            BlockConfig.unresolved(config,key);
        }
    }

    private static String differences(ServerLevel level, BlockEntity entity, CompoundTag expected) {
        var keys = BlockConfig.applicable(expected).getAllKeys();
        if (keys.isEmpty()) return null;
        var actual = entity.saveWithoutMetadata(level.registryAccess());
        var missing = new java.util.TreeSet<String>();
        for (String key : keys) {
            if (NbtUtils.compareNbt(expected.get(key), actual.get(key), false)) continue;
            if (key.equals("proxyLinks") && NbtUtils.compareNbt(expected.get(key),actual.get(key),true)
                    && NbtUtils.compareNbt(actual.get(key),expected.get(key),true)) continue; // unordered set of claims
            if (expected.get(key) instanceof CompoundTag a && actual.get(key) instanceof CompoundTag b) {
                for (var child : a.getAllKeys())
                    if (!NbtUtils.compareNbt(a.get(child), b.get(child), false))
                        missing.add(key + "." + child);
            } else missing.add(key);
        }
        return missing.isEmpty() ? null : "未能还原配置 " + String.join(", ",missing);
    }

    private static Cell legacyChecked(Cell input) {
        BlockState state = input.state();
        var block = state.getBlock();
        var id = BuiltInRegistries.BLOCK.getKey(block);
        if (block instanceof GameMasterBlock || block instanceof BaseFireBlock || block instanceof LiquidBlock
            || state.isAir() || id.getPath().contains("creative") || state.is(Blocks.TNT)
            || block instanceof AbstractCauldronBlock && !state.is(Blocks.CAULDRON)
            || state.hasBlockEntity() && !(block instanceof BedBlock || block instanceof ChestBlock
                || block instanceof BarrelBlock || block instanceof AbstractFurnaceBlock
                || id.getNamespace().equals("create") && CREATE_SAFE.contains(id.getPath())))
            throw new IllegalArgumentException("暂不支持的方块 " + id);
        if (state.hasProperty(BlockStateProperties.WATERLOGGED)) state = state.setValue(BlockStateProperties.WATERLOGGED, false);
        if (state.hasProperty(BlockStateProperties.EXTENDED)) state = state.setValue(BlockStateProperties.EXTENDED, false);
        if (state.hasProperty(BlockStateProperties.OCCUPIED)) state = state.setValue(BlockStateProperties.OCCUPIED, false);
        if (block instanceof AbstractFurnaceBlock) state = state.setValue(BlockStateProperties.LIT, false);
        if (state.is(Blocks.COMPOSTER)) state = Blocks.COMPOSTER.defaultBlockState();
        state = BlockHelper.setZeroAge(state);
        return state == input.state() ? input : new Cell(input.pos(), state, input.nbt());
    }

    static boolean sameMaterial(BlockState before, BlockState after) {
        if (before == after) return true;
        // Removing a source, draining a waterlogged block, or changing a cauldron's level
        // invalidates the original receipt, even if a later fluid update refills the cell.
        if (before.getFluidState() != after.getFluidState() || before.is(Blocks.WATER_CAULDRON)) return false;
        if (!before.is(after.getBlock()) && (!(before.getBlock() instanceof WeatheringCopper)
                || WeatheringCopper.getNext(before.getBlock()).orElse(null) != after.getBlock())) return false;
        return sameQuantity(before, after);
    }

    private static boolean sameQuantity(BlockState before, BlockState after) {
        if (Blueprint.faces(before) != Blueprint.faces(after)) return false;
        // A slab, candle cluster, layered block, pulley, etc. can be changed without changing block id.
        for (Property<?> property : java.util.List.<Property<?>>of(BlockStateProperties.SLAB_TYPE, BlockStateProperties.LAYERS,
            BlockStateProperties.CANDLES, BlockStateProperties.EGGS, BlockStateProperties.PICKLES, BlockStateProperties.FLOWER_AMOUNT,
            BlockStateProperties.DOUBLE_BLOCK_HALF, BlockStateProperties.BED_PART, BeltBlock.PART, BeltBlock.CASING)) {
            if (before.hasProperty(property) && (!after.hasProperty(property) || !before.getValue(property).equals(after.getValue(property)))) return false;
        }
        return true;
    }

    private static boolean needsBlockEntity(BlockState state) {
        return state.hasBlockEntity() && (!(state.getBlock() instanceof com.simibubi.create.content.decoration.slidingDoor.SlidingDoorBlock)
            || state.getValue(DoorBlock.HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER);
    }

    static boolean isTransientShape(BlockState expected, BlockState live) {
        if (expected == live) return true;
        Block block = expected.getBlock();
        if (!live.is(block) || !sameMaterial(expected, live)) return false;
        if (block instanceof WallBlock || block instanceof CrossCollisionBlock) return true;
        if (block instanceof BaseRailBlock track)
            return expected.setValue(track.getShapeProperty(),live.getValue(track.getShapeProperty()))==live;
        if (block instanceof HopperBlock) return expected.setValue(HopperBlock.ENABLED,live.getValue(HopperBlock.ENABLED))==live;
        if (block instanceof TrapDoorBlock && !expected.getValue(TrapDoorBlock.POWERED).equals(live.getValue(TrapDoorBlock.POWERED)))
            return expected.setValue(TrapDoorBlock.POWERED,live.getValue(TrapDoorBlock.POWERED))
                .setValue(TrapDoorBlock.OPEN,live.getValue(TrapDoorBlock.OPEN))==live;
        if (com.simibubi.create.AllBlocks.REDSTONE_LINK.has(expected))
            return expected.setValue(BlockStateProperties.POWERED,live.getValue(BlockStateProperties.POWERED))==live;
        if (PhysicalSite.dock(expected,false)) return expected
            .setValue(BlockStateProperties.POWERED,live.getValue(BlockStateProperties.POWERED))
            .setValue(BlockStateProperties.EXTENDED,live.getValue(BlockStateProperties.EXTENDED))==live;
        // Removing a chain member turns its neighbours into end/single pieces.
        // Keep axis, connection plane and all gearshift settings authoritative.
        if (block instanceof ChainDriveBlock)
            return expected.setValue(ChainDriveBlock.PART, live.getValue(ChainDriveBlock.PART)) == live;
        if (com.simibubi.create.AllBlocks.DISPLAY_BOARD.has(expected))
            return expected.getValue(BlockStateProperties.HORIZONTAL_FACING) == live.getValue(BlockStateProperties.HORIZONTAL_FACING);
        if (block instanceof StairBlock) return expected.setValue(StairBlock.SHAPE, live.getValue(StairBlock.SHAPE)) == live;
        if (block instanceof FenceGateBlock) return expected.setValue(FenceGateBlock.IN_WALL, live.getValue(FenceGateBlock.IN_WALL)) == live;
        return false;
    }

    static boolean matches(BlockState original, BlockState now) {
        return sameMaterial(original, now) || (original.getFluidState() == now.getFluidState()
            && original.getBlock() instanceof WeatheringCopper && now.getBlock() instanceof WeatheringCopper
            && WeatheringCopper.getFirst(original.getBlock()) == WeatheringCopper.getFirst(now.getBlock()) && sameQuantity(original, now));
    }

    private static boolean containsMaterials(ServerLevel level, BlockPos pos) {
        var entity = level.getBlockEntity(pos);
        if (entity == null) return false;
        if (entity instanceof Container box && !box.isEmpty()) return true;
        if (entity instanceof CampfireBlockEntity campfire && campfire.getItems().stream().anyMatch(item -> !item.isEmpty())
            || entity instanceof LecternBlockEntity lectern && lectern.hasBook()
            || entity instanceof BeehiveBlockEntity hive && hive.getOccupantCount() > 0) return true;
        if (entity instanceof BeltBlockEntity belt && belt.isController() && !belt.getInventory().getTransportedItems().isEmpty())
            return true;
        if (entity instanceof com.simibubi.create.foundation.blockEntity.SmartBlockEntity) {
            var data = entity.saveWithoutMetadata(level.registryAccess());
            for (String name : java.util.List.of("HeldItem", "HeldBox", "InsertedBox", "Item", "TankContent"))
                if (!(name.equals("Item") && CopycatSkins.isCopycat(entity.getBlockState()))
                        && !data.getCompound(name).isEmpty()) return true;
            for (String name : java.util.List.of("Overflow", "FluidOverflow", "QueuedExitingPackages", "TransportedItems"))
                if (data.get(name) instanceof net.minecraft.nbt.ListTag l && !l.isEmpty()) return true;
        }
        if (hasContents(level, pos, null)) return true;
        for (Direction side : Direction.values()) if (hasContents(level, pos, side)) return true;
        return false;
    }

    private static boolean hasContents(ServerLevel level, BlockPos pos, Direction side) {
        var items = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, side);
        if (items != null) {
            if (items.getSlots() > 1024) return true;
            for (int i = 0; i < items.getSlots(); i++) if (!items.getStackInSlot(i).isEmpty()) return true;
        }
        var tanks = level.getCapability(Capabilities.FluidHandler.BLOCK, pos, side);
        if (tanks != null) {
            if (tanks.getTanks() > 128) return true;
            for (int i = 0; i < tanks.getTanks(); i++) if (!tanks.getFluidInTank(i).isEmpty()) return true;
        }
        var energy = level.getCapability(Capabilities.EnergyStorage.BLOCK, pos, side);
        if (energy != null && energy.getEnergyStored() != 0) return true;
        return false;
    }

    static String verify(ServerPlayer owner, Unit unit, boolean removing, boolean committing) {
        for (Cell c : unit.cells()) {
            String reason = verify(owner, c, removing, committing);
            if (reason != null) return BuiltInRegistries.BLOCK.getKey(c.state().getBlock()) + " · " + reason;
        }
        return null;
    }

    static boolean temporary(String reason) {
        int prefix = reason.indexOf(" · ");
        String message = prefix < 0 ? reason : reason.substring(prefix + 3);
        return message.startsWith("等待区块加载") || message.startsWith("等待玩家或生物离开")
            || message.startsWith("目标位置已占用");
    }

    static String verifyFlow(ServerPlayer owner, Cell c) {
        String reason = verify(owner, c, false, false);
        return reason == null ? null : BuiltInRegistries.BLOCK.getKey(c.state().getBlock()) + " · " + reason;
    }

    /** Only create the controller for this checked pair, never all six neighbours.
     * Create drops invalid targets from an arm on its very first tick. */
    static String ensureController(ServerPlayer owner, PrintPlan plan, int index) {
        var cell = plan.generated.get(index);
        var pos = cell.pos();
        var side = plan.wheelSides.get(index);
        var wheel = pos.relative(side);
        var other = pos.relative(side.getOpposite());
        var level = owner.serverLevel();
        if (!level.isLoaded(pos) || !level.isLoaded(wheel) || !level.isLoaded(other))
            return "等待区块加载 " + pos.toShortString();
        if (com.simibubi.create.AllBlocks.CRUSHING_WHEEL_CONTROLLER.has(level.getBlockState(pos))) return null;
        if (!level.getBlockState(pos).isAir()) throw new IllegalStateException("粉碎轮控制器位置已占用 " + pos.toShortString());
        String blocked = verifyFlow(owner,cell);
        if (blocked != null) return blocked;
        var state = level.getBlockState(wheel);
        if (state != plan.getBlockState(wheel) || level.getBlockState(other) != plan.getBlockState(other)
                || !(state.getBlock() instanceof com.simibubi.create.content.kinetics.crusher.CrushingWheelBlock block))
            throw new IllegalStateException("粉碎轮组已被改动 " + pos.toShortString());
        block.updateControllers(state,level,wheel,side.getOpposite());
        if (!com.simibubi.create.AllBlocks.CRUSHING_WHEEL_CONTROLLER.has(level.getBlockState(pos)))
            throw new IllegalStateException("未生成粉碎轮控制器 " + pos.toShortString());
        return null;
    }

    /** Only repair connections in a cell still owned by this project, after its
     * last neighbour is present. Never replace another block or its inventory. */
    static boolean finish(ServerLevel level, Unit unit) {
        boolean changed = false;
        for (Cell cell : unit.cells()) {
            if (!level.isLoaded(cell.pos())) continue;
            var live = level.getBlockState(cell.pos());
            if (live != cell.state() && isTransientShape(cell.state(), live)) {
                changed |= level.setBlock(cell.pos(), cell.state(),
                    Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS);
            }
        }
        return changed;
    }

    /** A second pass after the last write catches shape changes, ticks and delayed BE initialization. */
    static String verifyPlaced(ServerLevel level, Unit unit) {
        for (Cell cell : unit.cells()) {
            var pos = cell.pos();
            if (!level.isLoaded(pos)) return "等待区块加载 " + pos.toShortString();
            var state = cell.state();
            String reason = null;
            try {
                var live = level.getBlockState(pos);
                if (unit.legacy() ? !matches(state, live) : state != live)
                    reason = "邻居更新后方块状态已改变";
                else if (needsBlockEntity(live) && level.getBlockEntity(pos) == null)
                    reason = "方块实体没有初始化";
                else if (!unit.legacy()) {
                    var adapter = PrinterBlockAdapter.find(state.getBlock());
                    if (adapter != null) {
                        reason = adapter.difference(level, cell);
                    } else if (CopycatSkins.isCopycat(state)) {
                        if (!skinMatches(level, cell)) reason = "伪装材料、纹理方向或连接设置未能还原";
                    } else if (!cell.nbt().isEmpty()) {
                        var entity = level.getBlockEntity(pos);
                        if (entity instanceof BeltBlockEntity belt) {
                            if (!belt.casing.name().equals(cell.nbt().getString("Casing")))
                                reason = "传送带外壳已改变";
                        } else if (entity == null) reason = "配置目标不存在";
                        else reason = differences(level,entity,cell.nbt());
                    }
                    if (cell.nbt().contains(BlockConfig.UNRESOLVED)) {
                        String unsupported = "需重新设置 " + cell.nbt().getString(BlockConfig.UNRESOLVED);
                        reason = reason == null ? unsupported : reason + " · " + unsupported;
                    }
                }
            } catch (RuntimeException invalid) {
                reason = java.util.Objects.toString(invalid.getMessage(), "无法复核配置");
            }
            if (reason != null)
                return BuiltInRegistries.BLOCK.getKey(state.getBlock()) + " @ " + pos.toShortString() + " · " + reason;
        }
        return null;
    }

    private static String verify(ServerPlayer owner, Cell c, boolean removing, boolean committing) {
        return verify(owner,c,removing,committing,false);
    }

    static String verifyProjected(ServerPlayer owner, Cell c, boolean committing) {
        return verify(owner,c,false,committing,true);
    }

    private static String verify(ServerPlayer owner, Cell c, boolean removing, boolean committing, boolean projection) {
        ServerLevel level = owner.serverLevel();
        BlockPos p = c.pos();
        if (!level.hasChunksAt(p.offset(-1, 0, -1), p.offset(1, 0, 1))) return "等待区块加载 " + p.toShortString();
        if (level.isOutsideBuildHeight(p) || !level.getWorldBorder().isWithinBounds(p) || !level.mayInteract(owner, p)
            || !owner.getAbilities().mayBuild) return "没有施工权限 " + p.toShortString();
        BlockState live = level.getBlockState(p);
        if (NeoForge.EVENT_BUS.post(new com.vitalink.printer.api.PrinterPermissionEvent(
            owner, p, removing ? live : c.state(), removing, committing)).isCanceled())
            return "目标区域受保护 " + p.toShortString();
        if (removing) {
            if (!matches(c.state(), live)) return "建筑记录需要复核 " + p.toShortString();
            if (!nozzleMatches(level,c)) return "矢量喷嘴已改变 " + p.toShortString();
            if (CopycatSkins.isCopycat(live) && !skinMatches(level, c))
                return "拟态材料已经改变 " + p.toShortString();
            var adapter = PrinterBlockAdapter.find(c.state().getBlock());
            if (adapter != null && (!adapter.matches(level, c) || !adapter.canRemove(level, c)))
                return "适配器拒绝回收 " + p.toShortString();
            if (!MachineSettings.filterIntact(level, c)) return "过滤器已经改变 " + p.toShortString();
            if (containsMaterials(level, p)) return "请清空容器、流体或传送带 " + p.toShortString();
            if (NeoForge.EVENT_BUS.post(new BlockEvent.BreakEvent(level, p, live, owner)).isCanceled())
                return "拆除受保护 " + p.toShortString();
        } else {
            if (committing && Replacements.restricted(c.state().getBlock())
                    && !owner.isCreative() && !owner.hasPermissions(2)) return "没有特殊方块施工权限 " + p.toShortString();
            if (!live.isAir() || live.hasBlockEntity() || !live.getFluidState().isEmpty()) return "目标位置已占用 " + p.toShortString();
            if (committing && !projection && c.state().getBlock() instanceof FallingBlock && FallingBlock.isFree(level.getBlockState(p.below())))
                return "重力方块缺少支撑 " + p.toShortString();
            // Only the dependent upper half is still missing its support during a grouped
            // preflight. The lower plant or door must already have a valid substrate.
            boolean secondary = c.state().hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                && c.state().getValue(BlockStateProperties.DOUBLE_BLOCK_HALF)
                    == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER;
            // Some structures use a stable state that the item placement rule won't
            // produce (decorative candles and a mixer directly over another basin).
            if (committing && !projection && !secondary && !c.state().is(Blocks.PISTON_HEAD) && !(c.state().getBlock() instanceof CandleBlock)
                    && !PhysicalSite.dock(c.state(),true)
                    && !com.simibubi.create.AllBlocks.MECHANICAL_MIXER.has(c.state())
                    && !com.simibubi.create.AllBlocks.MECHANICAL_PRESS.has(c.state())
                    && !com.simibubi.create.AllBlocks.CRUSHING_WHEEL.has(c.state())
                    && !c.state().canSurvive(level, p))
                return "缺少支撑或放置条件不满足 " + p.toShortString();
            if (!level.getEntitiesOfClass(LivingEntity.class, new AABB(p), e -> !e.isSpectator()).isEmpty())
                return "等待玩家或生物离开 " + p.toShortString();
            var place = new BlockEvent.EntityPlaceEvent(BlockSnapshot.create(level.dimension(), level, p),
                level.getBlockState(p.below()), owner) {
                @Override public BlockState getPlacedBlock() { return c.state(); }
                @Override public BlockState getState() { return c.state(); }
            };
            if (NeoForge.EVENT_BUS.post(place).isCanceled()) return "施工受保护 " + p.toShortString();
        }
        return null;
    }

    private static boolean skinMatches(ServerLevel level, Cell cell) {
        var entity = level.getBlockEntity(cell.pos());
        if (entity == null) return false;
        try {
            return CopycatSkins.intact(cell.state(), cell.nbt(), entity.saveWithoutMetadata(level.registryAccess()));
        } catch (RuntimeException | LinkageError modified) {
            return false;
        }
    }

    private static boolean nozzleMatches(ServerLevel level,Cell cell) {
        if (!EquipmentSettings.nozzle(cell.state())) return true;
        var be=level.getBlockEntity(cell.pos());
        return be!=null && be.saveWithoutMetadata(level.registryAccess()).getBoolean("hasNozzle")
            ==cell.nbt().getBoolean("hasNozzle");
    }

    private static void detachNozzle(ServerLevel level,Cell cell){
        if(!EquipmentSettings.nozzle(cell.state())||!cell.nbt().getBoolean("hasNozzle"))return;
        var be=level.getBlockEntity(cell.pos());
        if(be==null)return;
        var saved=be.saveWithoutMetadata(level.registryAccess());
        saved.putBoolean("hasNozzle",false);
        be.loadWithComponents(saved,level.registryAccess());
        if(be.saveWithoutMetadata(level.registryAccess()).getBoolean("hasNozzle"))
            throw new IllegalStateException("无法卸下矢量喷嘴");
    }

    /** Perform no inventory operations until all members have been rechecked and written. */
    static void apply(ServerLevel level, Unit unit, boolean removing) {
        boolean belt = unit.cells().getFirst().state().getBlock() instanceof BeltBlock;
        boolean grouped = unit.weight() > 1;
        int flags = grouped || !unit.legacy() ? Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE : Block.UPDATE_ALL;
        if (removing) flags |= Block.UPDATE_SUPPRESS_DROPS;
        // Create normally converts adjacent parts back to shafts when one belt breaks. The whole
        // chain is already reserved and empty here, so suppress that cascade, just as for a move.
        if (removing && (belt || CopycatSkins.isCopycat(unit.cells().getFirst().state())))
            flags |= Block.UPDATE_MOVE_BY_PISTON;
        if (grouped && unit.cells().getLast().state().is(Blocks.PISTON_HEAD))
            flags |= Block.UPDATE_MOVE_BY_PISTON;
        if (grouped) {
            for (Cell cell : unit.cells()) {
                BlockState live = level.getBlockState(cell.pos());
                if (removing ? !matches(cell.state(), live) : !live.isAir())
                    throw new IllegalStateException("结构位置已变化 " + cell.pos().toShortString());
            }
        }
        int written = 0;
        try {
            for (Cell cell : unit.cells()) {
                BlockState live = level.getBlockState(cell.pos());
                if (removing && grouped && live.isAir() && PhysicalSite.dock(cell.state(),true)
                        && PhysicalSite.dock(unit.cells().getFirst().state(),false)) continue;
                if (removing ? !matches(cell.state(), live) : !live.isAir()) throw new IllegalStateException("Concurrent modification");
                if (removing && (!nozzleMatches(level,cell) || containsMaterials(level, cell.pos())
                        || CopycatSkins.isCopycat(live) && !skinMatches(level, cell)))
                    throw new IllegalStateException("材料状态已变化 " + cell.pos().toShortString());
                if (removing) {
                    MachineSettings.unlinkFilter(level, cell);
                    detachNozzle(level,cell);
                }
                BlockState target = removing ? Blocks.AIR.defaultBlockState() : cell.state();
                if (!level.setBlock(cell.pos(), target, flags)) throw new IllegalStateException("Placement failed at " + cell.pos());
                written++;
            }
            if (belt && !removing) BeltBlock.initBelt(level, unit.cells().getFirst().pos());
            if (!unit.legacy() && !removing)
                for (Cell cell : unit.cells()) {
                    try { restore(level, cell); }
                    catch (RuntimeException | LinkageError delayed) {
                        JobBook.LOG.debug("Deferring printer settings at {}", cell.pos(), delayed);
                    }
                }
            for (Cell cell : unit.cells()) {
                BlockPos pos = cell.pos();
                if (grouped || !unit.legacy()) {
                    level.updateNeighborsAt(pos, cell.state().getBlock());
                    level.getBlockState(pos).updateNeighbourShapes(level, pos, Block.UPDATE_ALL | Block.UPDATE_SUPPRESS_DROPS);
                }
                BlockState live = level.getBlockState(pos);
                if (removing ? !live.isAir() : !matches(cell.state(), live) || needsBlockEntity(live) && level.getBlockEntity(pos) == null)
                    throw new IllegalStateException("Unexpected result at " + pos);
                if (!unit.legacy() && !removing) {
                    // Only connectivity may differ while adjacent supports are still missing.
                    if (!isTransientShape(cell.state(), live)) throw new IllegalStateException("放置后状态不符 " + pos.toShortString());
                    // A skin is a paid, removable item. Never commit a receipt for an
                    // absent material, then attempt to recreate it on a later tick.
                    if (CopycatSkins.isCopycat(live) && !skinMatches(level,cell))
                        throw new IllegalStateException("伪装材料未正确安装 " + pos.toShortString());
                    if(!nozzleMatches(level,cell))throw new IllegalStateException("矢量喷嘴未正确安装 " + pos.toShortString());
                    // Configuration readback is delayed until all neighbours have initialized.
                }
            }
        } catch (RuntimeException | LinkageError failure) {
            // Removal handlers may have already changed an inventory or a neighbouring member.
            // The caller quarantines uncertain writes without issuing a refund.
            if (!removing && !unit.legacy()) {
                try {
                    for (int i = 0; i < written; i++) {
                        Cell cell = unit.cells().get(i);
                        if (level.getBlockState(cell.pos()).is(cell.state().getBlock())
                                && !containsMaterials(level, cell.pos())) {
                            if (MachineSettings.physicalFilter(cell) && !MachineSettings.emptyFilter(level,cell))
                                MachineSettings.unlinkFilter(level,cell);
                            detachNozzle(level,cell);
                            level.setBlock(cell.pos(), Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS |
                                Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_MOVE_BY_PISTON | Block.UPDATE_SUPPRESS_DROPS);
                        }
                    }
                } catch (RuntimeException | LinkageError cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    static void restore(ServerLevel level, Cell cell) {
        var adapter = PrinterBlockAdapter.find(cell.state().getBlock());
        if (adapter != null) {
            adapter.placed(level, cell);
        } else if (!cell.nbt().isEmpty()) {
            var entity = level.getBlockEntity(cell.pos());
            if (entity == null) throw new IllegalStateException("缺少方块实体 " + cell.pos().toShortString());
            if (entity instanceof BeltBlockEntity belt) {
                var casing = BeltBlockEntity.CasingType.valueOf(cell.nbt().getString("Casing"));
                belt.setCasingType(casing);
                if (belt.casing != casing) throw new IllegalStateException("传送带外壳不符");
            } else {
                // Merge with the *new* BE to preserve runtime identity, connectivity and coordinates.
                CompoundTag fresh = entity.saveWithoutMetadata(level.registryAccess());
                entity.loadWithComponents(fresh.merge(BlockConfig.applicable(cell.nbt())), level.registryAccess());
                // Verification is delayed until the next machine tick.
            }
            entity.setChanged();
            level.sendBlockUpdated(cell.pos(), cell.state(), cell.state(), Block.UPDATE_CLIENTS);
        }
    }
}
