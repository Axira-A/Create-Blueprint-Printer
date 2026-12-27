package com.vitalink.printer.compat;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.items.IItemHandler;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.BackpackItem;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.wrapper.BackpackWrapper;
import net.p3pp3rf1y.sophisticatedcore.inventory.IInventoryPartHandler;
import net.p3pp3rf1y.sophisticatedcore.inventory.InventoryHandler;
import org.jetbrains.annotations.Nullable;
import top.theillusivec4.curios.api.CuriosApi;

import java.util.UUID;

/**
 * A short-lived view of the player's own physical pack. Manual sorting does not require
 * the printer upgrade. Automatic material withdrawals always use BackpackSupply instead.
 */
public record BackpackPanel(UUID id, IItemHandler contents) {
    public static final int NONE = -1, WORN = -2;
    private static final boolean ENABLED = ModList.get().isLoaded("sophisticatedbackpacks")
            && ModList.get().isLoaded("sophisticatedcore");
    private static final boolean CURIOS = ModList.get().isLoaded("curios");

    public static boolean isPack(ItemStack stack) {
        return ENABLED && !stack.isEmpty() && Packs.isPack(stack);
    }

    /** Re-resolve both slot and UUID before every operation. Never retain a foreign wrapper in a menu. */
    @Nullable
    public static BackpackPanel resolve(Player player, int source, @Nullable UUID expected) {
        if (!ENABLED || player.level().isClientSide || !player.isAlive() || player.isSpectator()) return null;
        if (source >= 0 && source < player.getInventory().items.size())
            return Packs.open(player.getInventory().getItem(source), expected);
        if (source != WORN) return null;
        for (ItemStack armor : player.getArmorSlots()) {
            var result = Packs.open(armor, expected);
            if (result != null) return result;
        }
        return CURIOS ? Curios.open(player, expected) : null;
    }

    public boolean accessible(int slot) {
        return slot >= 0 && slot < contents.getSlots() && Packs.accessible(contents, slot);
    }

    /** Respect player-specific filters and physical slot limits, including stack upgrades. */
    public int insert(Player player, int slot, ItemStack stack, int amount) {
        if (stack.isEmpty() || amount <= 0 || isPack(stack) || !accessible(slot)) return 0;
        return Packs.insert(contents, player, slot, stack, Math.min(amount, stack.getCount()));
    }

    public boolean accepts(Player player, int slot, ItemStack stack) {
        return !stack.isEmpty() && !isPack(stack) && accessible(slot) && Packs.capacity(contents, player, slot, stack) > 0;
    }

    /** Swap only real, fully extractable stacks that fit on an ordinary player cursor. */
    public ItemStack swap(Player player, int slot, ItemStack stack) {
        if (stack.isEmpty() || isPack(stack) || !accessible(slot)) return ItemStack.EMPTY;
        return Packs.swap(contents, player, slot, stack);
    }

    private static final class Curios {
        @Nullable static BackpackPanel open(Player player, @Nullable UUID expected) {
            var inventory = CuriosApi.getCuriosInventory(player);
            if (inventory.isEmpty()) return null;
            var slots = inventory.get().getEquippedCurios();
            for (int i = 0; i < slots.getSlots(); ++i) {
                var result = Packs.open(slots.getStackInSlot(i), expected);
                if (result != null) return result;
            }
            return null;
        }
    }

    // The optional mod classes must never appear in signatures loaded on vanilla/Create-only clients.
    private static final class Packs {
        static boolean isPack(ItemStack stack) { return stack.getItem() instanceof BackpackItem; }

        @Nullable static BackpackPanel open(ItemStack stack, @Nullable UUID expected) {
            if (!isPack(stack) || stack.getCount() != 1) return null;
            try {
                var wrapper = BackpackWrapper.fromStack(stack);
                if (expected != null && !expected.equals(wrapper.getContentsUuid().orElse(null))) return null;
                var inventory = wrapper.getInventoryHandler(); // Assigns a storage UUID to new packs.
                var id = wrapper.getContentsUuid().orElse(null);
                return id == null || expected != null && !id.equals(expected) ? null : new BackpackPanel(id, inventory);
            } catch (IllegalStateException unresolved) {
                return null;
            }
        }

        static boolean accessible(IItemHandler slots, int slot) {
            return ((InventoryHandler) slots).isSlotAccessible(slot);
        }

        static int capacity(IItemHandler slots, Player player, int slot, ItemStack stack) {
            InventoryHandler inventory = (InventoryHandler) slots;
            if (!inventory.isItemValid(slot, stack, player)) return 0;
            ItemStack existing = inventory.getStackInSlot(slot);
            if (!existing.isEmpty() && !ItemStack.isSameItemSameComponents(existing, stack)) return 0;
            return inventory.getStackLimit(slot, stack) - existing.getCount();
        }

        static int insert(IItemHandler slots, Player player, int slot, ItemStack stack, int amount) {
            // Limit the offered stack before insertion so an overflow/void upgrade cannot consume excess.
            int offer = Math.min(amount, capacity(slots, player, slot, stack));
            if (offer <= 0) return 0;
            InventoryHandler inventory = (InventoryHandler) slots;
            return Math.clamp(offer - inventory.insertItemOnlyToSlot(slot, stack.copyWithCount(offer), false).getCount(), 0, offer);
        }

        static ItemStack swap(IItemHandler slots, Player player, int slot, ItemStack stack) {
            InventoryHandler inventory = (InventoryHandler) slots;
            // A partition may synthesize stacks or reinterpret writes. Only a normal storage slot
            // supports an atomic replacement. Never remove first and depend on a rollback insert.
            if (inventory.getInventoryPartitioner().getPartBySlot(slot).getClass() != IInventoryPartHandler.Default.class
                    || !inventory.isItemValid(slot, stack, player)
                    || stack.getCount() > inventory.getStackLimit(slot, stack)) return ItemStack.EMPTY;
            ItemStack old = inventory.getSlotStack(slot);
            if (old.isEmpty() || old.getCount() > old.getMaxStackSize()
                    || !ItemStack.matches(old, inventory.extractItem(slot, old.getCount(), true))) return ItemStack.EMPTY;
            ItemStack taken = old.copy();
            inventory.setStackInSlot(slot, stack.copy());
            return taken;
        }
    }
}
