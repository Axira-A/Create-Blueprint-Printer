package com.vitalink.printer.server;

import com.vitalink.printer.compat.Compat;
import com.vitalink.printer.server.Materials.Key;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.BucketItem;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidUtil;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.wrapper.PlayerMainInvWrapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.HashMap;

import static net.neoforged.neoforge.fluids.capability.IFluidHandler.FluidAction.SIMULATE;

/** Owner-only inputs for one quote. No helper entity or capability is kept by a job. */
final class Supplies {
    final List<IItemHandler> sources = new ArrayList<>();
    final Map<Integer, UUID> backpackIds = new HashMap<>();

    Supplies(JobBook.Account account, ServerPlayer owner) {
        if (account.quarantine || account.source == 2) return;
        sources.add(new PlayerMainInvWrapper(owner.getInventory()));
        for (var pack : Compat.backpackSources(owner)) {
            backpackIds.put(sources.size(), pack.id());
            sources.add(pack.slots());
        }
    }

    /** Quote one slot once, including reservations made for other lines. Sophisticated Core
     * caps every extraction (including simulation) at the vanilla item stack size even when
     * a stack upgrade stores more. Only its ordinary physical slots can prove a larger balance. */
    int extractable(int source, int slot, ItemStack current, int requested) {
        int count = Math.min(current.getCount(), requested);
        if (count <= 0) return 0;
        var handler = sources.get(source);
        ItemStack probe = handler.extractItem(slot, count, true);
        if (!ItemStack.isSameItemSameComponents(probe, current)) return 0;
        int available = Math.min(count, probe.getCount());
        if (available == current.getMaxStackSize() && count > available && backpackIds.containsKey(source)
                && PhysicalSlot.matches(handler, slot, current)) return count;
        return available;
    }

    // Keep optional Sophisticated Core types off the common class's verification path.
    private static final class PhysicalSlot {
        static boolean matches(IItemHandler handler, int slot, ItemStack current) {
            return handler instanceof net.p3pp3rf1y.sophisticatedcore.inventory.InventoryHandler inventory
                    && inventory.isSlotAccessible(slot)
                    && inventory.getInventoryPartitioner().getPartBySlot(slot).getClass()
                        == net.p3pp3rf1y.sophisticatedcore.inventory.IInventoryPartHandler.Default.class
                    && ItemStack.matches(inventory.getSlotStack(slot), current);
        }
    }

    /** Exchange only the fluid's registered, unmodified bucket. Capabilities on copies of
     * portable tanks may point at live network storage, so never execute on a copy. */
    static boolean standardBucket(Key key) {
        if (!(key.sample().getItem() instanceof BucketItem) || key.sample().is(Items.BUCKET)) return false;
        var tank = FluidUtil.getFluidHandler(key.sample().copy()).orElse(null);
        var full = key.fluid().copyWithAmount(1000);
        return tank != null && FluidStack.matches(full, tank.drain(full.copy(), SIMULATE))
            && key.sample().getCraftingRemainingItem().is(Items.BUCKET);
    }

    static long fill(ServerPlayer player, Key key, long amount) {
        if (amount < 1000 || !standardBucket(key)) return 0;
        var inventory = player.getInventory();
        long left = amount;
        var empty = Items.BUCKET.getDefaultInstance();
        for (int slot = 0; slot < inventory.items.size() && left >= 1000; slot++) {
            ItemStack stack = inventory.items.get(slot);
            while (!stack.isEmpty() && left >= 1000 && ItemStack.isSameItemSameComponents(stack, empty)) {
                if (stack.getCount() == 1) {
                    inventory.setItem(slot, key.sample().copy());
                    left -= 1000;
                    break;
                }
                int free = inventory.getFreeSlot();
                if (free < 0) break;
                inventory.removeItem(slot, 1);
                inventory.setItem(free, key.sample().copy());
                left -= 1000;
            }
        }
        if (amount != left) inventory.setChanged();
        return amount - left;
    }
}
