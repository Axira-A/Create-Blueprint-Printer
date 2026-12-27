package com.vitalink.printer.compat;

import com.vitalink.printer.Printer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.p3pp3rf1y.sophisticatedbackpacks.Config;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.BackpackItem;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.wrapper.BackpackWrapper;
import net.p3pp3rf1y.sophisticatedbackpacks.backpack.wrapper.IBackpackWrapper;
import net.p3pp3rf1y.sophisticatedcore.api.IStorageWrapper;
import net.p3pp3rf1y.sophisticatedcore.upgrades.UpgradeItemBase;
import net.p3pp3rf1y.sophisticatedcore.upgrades.UpgradeType;
import net.p3pp3rf1y.sophisticatedcore.upgrades.UpgradeWrapperBase;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** A fresh, short-lived snapshot for each refill. Never hold another mod's wrapper across ticks. */
final class BackpackSupply {
    private final List<Compat.Backpack> inventories = new ArrayList<>();
    private final Set<UUID> seen = new HashSet<>();

    static void init(IEventBus bus) {
        var items = DeferredRegister.createItems(Printer.ID);
        items.register("printing_upgrade", PrintingUpgrade::new);
        items.register(bus);
    }

    static List<Compat.Backpack> find(LivingEntity actor, @Nullable IItemHandler equipped, @Nullable IItemHandler carried) {
        var supply = new BackpackSupply();
        for (ItemStack armor : actor.getArmorSlots()) supply.add(armor);
        supply.scan(equipped);
        supply.add(actor.getOffhandItem());
        if (actor instanceof Player player) {
            for (ItemStack stack : player.getInventory().items) supply.add(stack);
        } else {
            supply.add(actor.getMainHandItem());
            supply.scan(carried);
        }
        return supply.inventories;
    }

    static UUID cursor(UUID owner,UUID id,@Nullable UUID stamp) {
        var storage=net.p3pp3rf1y.sophisticatedbackpacks.backpack.BackpackStorage.get();
        var contents=storage.getOrCreateBackpackContents(id);
        String key=Printer.ID + "_receipt_" + owner;
        if(stamp!=null) {
            contents.putUUID(key,stamp);
            storage.setDirty();
        }
        return contents.hasUUID(key) ? contents.getUUID(key) : new UUID(0,0);
    }

    private void scan(@Nullable IItemHandler inventory) {
        if (inventory == null) return;
        for (int i = 0; i < inventory.getSlots(); i++) add(inventory.getStackInSlot(i));
    }

    private void add(ItemStack stack) {
        if (stack.isEmpty() || !(stack.getItem() instanceof BackpackItem)) return;
        IBackpackWrapper pack;
        try {
            pack = BackpackWrapper.fromStack(stack);
        } catch (IllegalStateException unavailable) {
            // Newer Sophisticated Backpacks can have an unresolved linked endpoint.
            return;
        }
        var uuid = pack.getContentsUuid();
        if (uuid.isEmpty() || !seen.add(uuid.get())) return;
        for (var upgrade : pack.getUpgradeHandler().getSlotWrappers().values()) {
            if (upgrade instanceof Wrapper && upgrade.isEnabled() && pack.isUpgradeRunnable(upgrade.getUpgradeStack())) {
                // The processing and I/O handlers can include nested Inception inventories.
                // Only the physical slots of this upgraded backpack are eligible.
                inventories.add(new Compat.Backpack(uuid.get(),pack.getInventoryHandler()));
                return;
            }
        }
    }

    static final class PrintingUpgrade extends UpgradeItemBase<Wrapper> {
        private static final UpgradeType<Wrapper> TYPE = new UpgradeType<>(Wrapper::new);

        PrintingUpgrade() { super(Config.SERVER.maxUpgradesPerStorage); }

        @Override public UpgradeType<Wrapper> getType() { return TYPE; }
        @Override public List<UpgradeConflictDefinition> getUpgradeConflicts() { return List.of(); }
        @Override public int getUpgradesPerStorage(String type) {
            return Math.min(1, super.getUpgradesPerStorage(type));
        }

        // Added to IUpgradeItem in recent Core releases. Older releases check the upgrade tag.
        public boolean isCompatibleWith(IStorageWrapper storage) { return storage instanceof IBackpackWrapper; }
    }

    static final class Wrapper extends UpgradeWrapperBase<Wrapper, PrintingUpgrade> {
        Wrapper(IStorageWrapper storage, ItemStack stack, Consumer<ItemStack> save) {
            super(storage, stack, save);
        }

        @Override public boolean hideSettingsTab() { return true; }
        @Override public boolean canBeDisabled() { return true; }
    }
}
