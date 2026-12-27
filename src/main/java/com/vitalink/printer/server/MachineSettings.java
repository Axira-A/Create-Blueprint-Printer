package com.vitalink.printer.server;

import com.vitalink.printer.Blueprint;
import com.vitalink.printer.BlockConfig;
import com.vitalink.printer.CopycatSkins;
import com.simibubi.create.content.logistics.filter.FilterItem;
import com.simibubi.create.foundation.blockEntity.behaviour.BlockEntityBehaviour;
import com.simibubi.create.foundation.blockEntity.behaviour.filtering.FilteringBehaviour;
import com.vitalink.printer.Blueprint.Cell;
import com.vitalink.printer.Tier;
import com.vitalink.printer.Wire;
import com.vitalink.printer.api.PrinterBlockAdapter;
import com.vitalink.printer.server.Materials.Bag;
import com.vitalink.printer.server.Materials.Key;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;

import java.util.List;

/** Post-initialization repair of known settings. No source inventories are loaded. */
final class MachineSettings {
    private MachineSettings() {}

    static boolean physicalFilter(Cell cell) {
        return Blueprint.isPhysicalFilter(cell.nbt().getCompound("Filter").getString("id"));
    }

    private static Key blankFilter(Cell cell) {
        var id = net.minecraft.resources.ResourceLocation.parse(cell.nbt().getCompound("Filter").getString("id"));
        return new Key(new ItemStack(BuiltInRegistries.ITEM.get(id)));
    }

    static boolean filterIntact(ServerLevel level, Cell cell) {
        if (!cell.state().hasBlockEntity()) return true;
        var behaviour = BlockEntityBehaviour.get(level, cell.pos(), FilteringBehaviour.TYPE);
        if (behaviour == null) return !physicalFilter(cell);
        var stack = behaviour.getFilter();
        if (!physicalFilter(cell)) return !(stack.getItem() instanceof FilterItem);
        return !stack.isEmpty() && NbtUtils.compareNbt(cell.nbt().get("Filter"), stack.save(level.registryAccess()), false);
    }

    static void unlinkFilter(ServerLevel level, Cell cell) {
        if (!physicalFilter(cell)) return;
        var behaviour = BlockEntityBehaviour.get(level, cell.pos(), FilteringBehaviour.TYPE);
        if (!filterIntact(level, cell) || behaviour == null || !behaviour.setFilter(ItemStack.EMPTY))
            throw new IllegalStateException("过滤器已被修改");
    }

    // Protect functional changes even when they do not cause a block-state
    // notification. Never fingerprint inventory, animation or kinetic state.
    private static final java.util.Set<String> STABLE = java.util.Set.of("Filter","FilterAmount","UpTo",
        "InteractionPoints","SelectionMode","ScrollValue","Threshold","LowerThreshold","UpperThreshold",
        "InStacks","Inverted","OnAboveAmount","OffBelowAmount","Mode","PreferredSpoutput","DisabledSpoutput",
        "AcceptsPackages","AddressFilter","PlacedYaw","Casing","ConnectedInput","Material","EnableCT","material_data",
        "TargetOffset","TargetLine","CustomName","Lock","Owner","OwnerUUID","LootTable",
        "front_text","back_text","is_waxed","patterns","settings","flags","hasNozzle",
        "defaultEnabled","DualRowValue","Keys","FrequencyFirst","FrequencyLast","nozzleRotDegS","flameColor",
        "linkedBlocks","linkedTargets","linkedControllers","linkedThrusters","proxyLinks","faceAssignments");

    private static long fingerprint(ServerLevel level,Cell cell) {
        var entity=level.getBlockEntity(cell.pos());
        if (entity==null)return 0L;
        var data=entity.saveWithoutMetadata(level.registryAccess());
        var safe=new net.minecraft.nbt.CompoundTag();
        for (String key : data.getAllKeys()) {
            // Enabled is the historical default. Keep existing Create panel and
            // step receipts stable when Copycats+ is added to a saved world.
            if (key.equals("EnableCT") && data.getBoolean(key)) continue;
            if (STABLE.contains(key) || BlockConfig.controlKey(key)) safe.put(key, data.get(key));
        }
        if (com.simibubi.create.AllBlocks.DISPLAY_LINK.has(cell.state()) && data.contains("Source"))
            safe.put("Source",data.get("Source"));
        if (safe.isEmpty())return 0L;
        return ((long)safe.hashCode()<<32) ^ safe.sizeInBytes();
    }

    static void remember(ServerLevel level, Job job, int index) {
        var unit=job.plan.units.get(index);
        if (unit.legacy() || unit.entities()==0) return;
        for(var cell:unit.cells()) {
            if(!cell.state().hasBlockEntity())continue;
            if(physicalFilter(cell) && filterIntact(level,cell))job.installedFilters.set(index);
            recordSettings(level, job, cell);
        }
    }

    private static void recordSettings(ServerLevel level, Job job, Cell cell) {
        // Zero is an actual baseline for empty containers. Keep it implicit so a
        // print with thousands of empty barrels needs no per-barrel map entries.
        long snapshot = fingerprint(level, cell);
        long key = cell.pos().asLong();
        if (snapshot == 0L) job.settings.remove(key);
        else job.settings.put(key, snapshot);
    }

    static boolean unchanged(ServerLevel level, Job job, Cell cell) {
        if (job.legacy || !cell.state().hasBlockEntity()) return true;
        return job.settings.get(cell.pos().asLong()) == fingerprint(level, cell);
    }

    static PrintPlan.Unit removal(Job job,int index) {
        var unit=job.plan.units.get(index);
        var credit=job.uninstalled.get(index);
        if (credit==null) return unit;
        var copy=new java.util.ArrayList<Cell>(unit.cells().size());
        for(var cell:unit.cells()) {
            if(!physicalFilter(cell) || credit.count(blankFilter(cell))==0)copy.add(cell);
            else {
                var data=cell.nbt().copy();
                data.remove("Filter");
                copy.add(new Cell(cell.pos(),cell.state(),data));
            }
        }
        return new PrintPlan.Unit(copy,unit.recipe(),unit.entities(),unit.legacy());
    }

    static void initialize(ServerLevel level, Job job, int index) {
        var unit=job.plan.units.get(index);
        int attempt=job.attempt;
        WorldWork.finish(level, unit);
        if (unit.legacy()) return;
        for (Cell cell : unit.cells()) {
            // Paid skins were verified during placement. A later mismatch may mean
            // that someone wrenched the material back out. Never reissue it here.
            if (CopycatSkins.isCopycat(cell.state())) continue;
            var adapter = PrinterBlockAdapter.find(cell.state().getBlock());
            if (adapter == null && (cell.nbt().isEmpty() || attempt == 0)) continue;
            if (level.getBlockState(cell.pos()) != cell.state()) continue;
            try {
                if (!unchanged(level,job,cell)) continue;
                if (adapter != null) adapter.initialized(level, cell, attempt);
                else if (filterIntact(level, cell) || (physicalFilter(cell) && !job.installedFilters.get(index)
                        && emptyFilter(level,cell))) {
                    // Reapply only failed cells. Never replace a filter that has been
                    // taken out by another player while the machine was starting.
                    var single = new PrintPlan.Unit(List.of(cell), unit.recipe(), 1);
                    if (WorldWork.verifyPlaced(level, single) != null) WorldWork.restore(level, cell);
                }
                if (physicalFilter(cell) && filterIntact(level,cell))job.installedFilters.set(index);
                if (cell.state().hasBlockEntity()) recordSettings(level, job, cell);
            } catch (RuntimeException | LinkageError failure) {
                JobBook.LOG.debug("Printer initialization attempt {} at {}", attempt, cell.pos(), failure);
            }
        }
    }

    static boolean emptyFilter(ServerLevel level,Cell cell) {
        var behaviour=BlockEntityBehaviour.get(level,cell.pos(),FilteringBehaviour.TYPE);
        return behaviour==null || behaviour.getFilter().isEmpty();
    }

    /** Structural changes are not configuration warnings. They must never be waived. */
    static boolean describe(Job job, int index, ServerLevel level) {
        var unit = job.plan.units.get(index);
        for (Cell cell : unit.cells()) {
            if (level.getBlockState(cell.pos()) != cell.state() ||
                cell.state().hasBlockEntity() && level.getBlockEntity(cell.pos()) == null && !cell.nbt().isEmpty()) return false;
        }
        for (Cell cell : unit.cells()) {
            String detail = WorldWork.verifyPlaced(level, new PrintPlan.Unit(List.of(cell), unit.recipe(), 1, unit.legacy()));
            if (detail == null) continue;
            int split = detail.indexOf(" · ");
            if (split >= 0) detail = detail.substring(split + 3);
            job.report(new Wire.Problem(BuiltInRegistries.BLOCK.getKey(cell.state().getBlock()).toString(),
                cell.pos(), detail.substring(0, Math.min(detail.length(), 384))));
        }
        return true;
    }

    /** Only credit an absent, paid accessory once. Its value is also subtracted
     * from future dismantling receipts, including after a save and reload. */
    static void creditAbsent(Job job, int index, ServerLevel level) {
        if (job.tier == Tier.CREATIVE || job.uninstalled.containsKey(index) || !job.valid.get(index)) return;
        Bag absent = new Bag();
        for (var cell : job.plan.units.get(index).cells()) {
            if (!level.isLoaded(cell.pos()) || !level.getBlockState(cell.pos()).is(cell.state().getBlock())) continue;
            if (physicalFilter(cell) && !job.installedFilters.get(index) && emptyFilter(level,cell))
                absent.add(blankFilter(cell),1);
            var adapter = PrinterBlockAdapter.find(cell.state().getBlock());
            if (adapter != null) absent.addRequirement(adapter.uninstalled(level, cell));
        }
        if (absent.isEmpty()) return;
        var cost = job.cost(index);
        absent.forEach((key, amount) -> {
            if (cost.getOrDefault(key, 0L) < amount)
                throw new IllegalArgumentException("附件退料超过已付数量");
        });
        SiteReceipts.deduct(level,job,index,absent);
        job.uninstalled.put(index, absent);
        job.recoverable.mergeAll(absent, -1);
        job.payments.dismantle(job.owner, index, absent);
    }
}
