package com.vitalink.printer.server;

import com.simibubi.create.AllBlocks;
import com.vitalink.printer.Printer;
import com.vitalink.printer.compat.BackpackPanel;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.DataSlot;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.common.extensions.IMenuTypeExtension;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static com.vitalink.printer.server.ClipboardExport.Status;

public final class ClipboardMenu extends AbstractContainerMenu {
    private static final DeferredRegister<MenuType<?>> MENUS = DeferredRegister.create(Registries.MENU, Printer.ID);
    public static final DeferredHolder<MenuType<?>, MenuType<ClipboardMenu>> TYPE = MENUS.register("clipboard",
            () -> IMenuTypeExtension.create((id, inv, extra) -> new ClipboardMenu(id, inv, extra.readUUID())));
    public static final String KEY = "menu." + Printer.ID + ".clipboard.";
    public static final int CANCEL = 0, CONFIRM = 1, PREVIOUS = 2, NEXT = 3, WORN = 4, SELECT = 10;
    public static final int SIDE = 144, PACK = 37, COLUMNS = 7, PAGE = COLUMNS * 6;
    private final SimpleContainer input = new SimpleContainer(1);
    // These are display copies only. Neither a container close nor a vanilla gesture can withdraw them.
    private final SimpleContainer preview = new SimpleContainer(PAGE) {
        @Override public int getMaxStackSize(ItemStack stack) { return Integer.MAX_VALUE; }
    };
    private final DataSlot source = addDataSlot(DataSlot.standalone());
    private final DataSlot page = addDataSlot(DataSlot.standalone());
    private final DataSlot size = addDataSlot(DataSlot.standalone());
    private final DataSlot status = addDataSlot(DataSlot.standalone());
    private final DataSlot locked = addDataSlot(DataSlot.standalone());
    private final ClipboardExport export = new ClipboardExport();
    private final Player owner;
    public final UUID draft;
    @Nullable private UUID selected;
    private ItemStack submitted = ItemStack.EMPTY;
    private final Set<Slot> dragTargets = new LinkedHashSet<>();
    private ItemStack dragStack = ItemStack.EMPTY;
    private int dragMode = -1, dragPage;
    private boolean closed;

    public static void init(IEventBus bus) { MENUS.register(bus); }

    public static void open(ServerPlayer player, UUID draft) {
        if (player.isSpectator() || !player.isAlive() || player.containerMenu != player.inventoryMenu) return;
        if (Quotes.missing(player, draft).isEmpty()) {
            player.displayClientMessage(Component.translatable(KEY + "empty"), true);
            return;
        }
        player.openMenu(new SimpleMenuProvider((id, inv, who) -> new ClipboardMenu(id, inv, draft),
                Component.translatable(KEY + "title")), buffer -> buffer.writeUUID(draft));
    }

    ClipboardMenu(int id, Inventory inventory, UUID draft) {
        super(TYPE.get(), id);
        this.owner = inventory.player;
        this.draft = draft;
        source.set(BackpackPanel.NONE);
        addSlot(new Slot(input, 0, 80, 25) {
            @Override public int getMaxStackSize() { return 1; }
            @Override public boolean mayPlace(ItemStack stack) { return AllBlocks.CLIPBOARD.isIn(stack); }
        });
        input.addListener(container -> {
            if (!owner.level().isClientSide && (container.isEmpty() || container.getItem(0) != submitted)) {
                submitted = ItemStack.EMPTY;
                locked.set(0);
                if (status() != Status.MORE) status.set(Status.READY.ordinal());
            }
        });
        for (int i = 0; i < 36; ++i) {
            int slot = (i + 9) % 36;
            addSlot(new Slot(inventory, slot, 8 + i % 9 * 18, i < 27 ? 84 + i / 9 * 18 : 142) {
                @Override public boolean mayPickup(Player player) { return slot != source.get(); }
                @Override public boolean mayPlace(ItemStack stack) { return slot != source.get(); }
            });
        }
        for (int i = 0; i < PAGE; ++i) {
            int local = i;
            addSlot(new Slot(preview, local, 8 - SIDE + i % COLUMNS * 18, 24 + i / COLUMNS * 18) {
                @Override public boolean isActive() { return local + page.get() * PAGE < size.get(); }
                @Override public boolean mayPickup(Player player) { return false; }
                @Override public boolean mayPlace(ItemStack stack) { return isActive() && !BackpackPanel.isPack(stack); }
            });
        }
        if (!owner.level().isClientSide) select(BackpackPanel.WORN);
    }

    public boolean hasClipboard() { return !input.isEmpty(); }
    public boolean canWrite() { return hasClipboard() && locked.get() == 0; }
    public boolean showPack() { return size.get() > 0; }
    public int source() { return source.get(); }
    public int page() { return page.get(); }
    public int pages() { return (size.get() + PAGE - 1) / PAGE; }
    public Component message() { return Component.translatable(KEY + status().name().toLowerCase(Locale.ROOT)); }
    private Status status() { return Status.values()[status.get()]; }

    @Override public boolean stillValid(Player player) {
        return !closed && player == owner && player.isAlive() && !player.isSpectator();
    }

    @Override public boolean clickMenuButton(Player player, int action) {
        if (!(player instanceof ServerPlayer server) || !stillValid(player) || !getCarried().isEmpty()) return false;
        if (action == CONFIRM && canWrite()) {
            submitted = input.getItem(0);
            Status result = export.append(submitted, Quotes.missing(server, draft), player.registryAccess());
            status.set(result.ordinal());
            locked.set(1);
            input.setChanged();
        } else if (action == CANCEL && hasClipboard()) {
            setCarried(input.removeItem(0, 1));
        } else if (action == PREVIOUS || action == NEXT) {
            int target = page.get() + (action == PREVIOUS ? -1 : 1);
            if (target < 0 || target >= pages()) return false;
            page.set(target);
        } else if (action == WORN) {
            select(BackpackPanel.WORN);
        } else if (action >= SELECT && action < SELECT + 36) {
            select(action - SELECT);
        } else return false;
        broadcastChanges();
        return true;
    }

    private void select(int slot) {
        var view = BackpackPanel.resolve(owner, slot, null);
        if (view == null && slot != BackpackPanel.WORN) return;
        selected = view == null ? null : view.id();
        source.set(view == null ? BackpackPanel.NONE : slot);
        page.set(0);
        refresh(view);
    }

    @Nullable private BackpackPanel resolve() {
        if (selected == null) return null;
        var view = BackpackPanel.resolve(owner, source.get(), selected);
        if (view == null) {
            selected = null;
            source.set(BackpackPanel.NONE);
            refresh(null);
        }
        return view;
    }

    @Override public void broadcastChanges() {
        if (selected != null) refresh(resolve());
        super.broadcastChanges();
    }

    private void refresh(@Nullable BackpackPanel view) {
        size.set(view == null ? 0 : Math.min(Short.MAX_VALUE, view.contents().getSlots()));
        page.set(Math.min(page.get(), Math.max(0, pages() - 1)));
        for (int i = 0; i < PAGE; ++i) {
            int slot = page.get() * PAGE + i;
            ItemStack current = view != null && slot < size.get() && view.accessible(slot)
                    ? view.contents().getStackInSlot(slot) : ItemStack.EMPTY;
            if (!ItemStack.matches(current, preview.getItem(i))) preview.setItem(i, current.copy());
        }
    }

    @Override public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
        return slot.index < PACK && slot.mayPickup(owner) && super.canTakeItemForPickAll(stack, slot);
    }

    @Override public boolean canDragTo(Slot slot) {
        return (slot.index >= PACK ? slot.isActive() : slot.mayPickup(owner)) && super.canDragTo(slot);
    }

    @Override public void clicked(int index, int button, ClickType type, Player player) {
        if (!stillValid(player) || index >= slots.size()) return;
        // Vanilla would write directly to the display copies. Handle the entire drag, including
        // gestures spanning player and pack slots, in one server-side operation on mouse release.
        if (type == ClickType.QUICK_CRAFT && (showPack() || dragMode >= 0)
                && getQuickcraftType(button) != QUICKCRAFT_TYPE_CLONE) {
            if (!player.level().isClientSide) drag(index, button);
            return;
        }
        if (dragMode >= 0) clearDrag();
        if (index >= PACK) {
            if (player.level().isClientSide || (button != 0 && button != 1)) return;
            if (type == ClickType.QUICK_MOVE) quickMoveStack(player, index);
            else if (type == ClickType.PICKUP) transfer(index - PACK, button == 1, false);
            return;
        }
        if (index > 0 && getSlot(index).getContainerSlot() == source.get()) return;
        if (type == ClickType.SWAP && button == source.get()) return;
        super.clicked(index, button, type, player);
    }

    private void clearDrag() {
        dragTargets.clear();
        dragStack = ItemStack.EMPTY;
        dragMode = -1;
    }

    private void drag(int index, int button) {
        int stage = getQuickcraftHeader(button), mode = getQuickcraftType(button);
        if (stage == QUICKCRAFT_HEADER_START) {
            resetQuickCraft();
            clearDrag();
            if (getCarried().isEmpty() || !isValidQuickcraftType(mode, owner)) return;
            dragStack = getCarried().copy();
            dragPage = page();
            dragMode = mode;
            return;
        }
        if (dragMode != mode || dragPage != page() || !ItemStack.matches(getCarried(), dragStack)) {
            clearDrag();
            return;
        }
        if (stage == QUICKCRAFT_HEADER_CONTINUE) {
            if (index >= 0 && dragTargets.size() < dragStack.getCount()) dragTargets.add(getSlot(index));
            return;
        }
        if (stage == QUICKCRAFT_HEADER_END) {
            var view = resolve();
            if (view != null) distribute(view);
        }
        clearDrag();
    }

    private void distribute(BackpackPanel view) {
        dragTargets.removeIf(slot -> {
            if (!canDragTo(slot) || !slot.mayPlace(dragStack) || !canItemQuickReplace(slot, dragStack, true)) return true;
            if (slot.index < PACK) return slot.getItem().getCount() >= slot.getMaxStackSize(dragStack);
            int target = dragPage * PAGE + slot.index - PACK;
            return !view.accepts(owner, target, dragStack)
                    || !ItemStack.matches(view.contents().getStackInSlot(target), slot.getItem());
        });
        if (dragTargets.isEmpty()) return;
        int share = getQuickCraftPlaceCount(dragTargets, dragMode, dragStack);
        ItemStack cursor = getCarried();
        for (Slot slot : dragTargets) {
            if (cursor.isEmpty()) break;
            if (slot.index < PACK) cursor = slot.safeInsert(cursor, share);
            else cursor.shrink(view.insert(owner, dragPage * PAGE + slot.index - PACK, cursor, share));
        }
        setCarried(cursor);
    }

    private void transfer(int local, boolean right, boolean quick) {
        var view = resolve();
        int slot = page.get() * PAGE + local;
        if (view == null || !view.accessible(slot)) return;
        ItemStack current = view.contents().getStackInSlot(slot);
        // Automation or a remote change can race a click on a paginated slot. Refresh before retrying.
        if (!ItemStack.matches(current, preview.getItem(local))) return;
        ItemStack carried = getCarried();
        if (carried.isEmpty()) {
            if (current.isEmpty()) return;
            int count = Math.min(current.getMaxStackSize(), current.getCount());
            if (right) count = (count + 1) / 2;
            if (quick && getSlot(0).mayPlace(current) && !hasClipboard()) {
                input.setItem(0, view.contents().extractItem(slot, 1, false));
                return;
            }
            if (quick) count = Math.min(count, spaceFor(current));
            if (count <= 0) return;
            ItemStack taken = view.contents().extractItem(slot, count, false);
            if (quick) moveItemStackTo(taken, 1, PACK, false);
            if (!taken.isEmpty()) setCarried(taken);
        } else if (!quick) {
            if (!current.isEmpty() && !ItemStack.isSameItemSameComponents(current, carried)) {
                ItemStack taken = view.swap(owner, slot, carried);
                if (!taken.isEmpty()) setCarried(taken);
                return;
            }
            int moved = view.insert(owner, slot, carried, right ? 1 : carried.getCount());
            if (moved > 0) setCarried(carried.copyWithCount(carried.getCount() - moved));
        }
    }

    private int spaceFor(ItemStack stack) {
        int space = 0;
        for (int i = 1; i < PACK; i++) {
            Slot slot = getSlot(i);
            if (!slot.mayPlace(stack)) continue;
            if (!slot.hasItem()) return stack.getMaxStackSize();
            if (ItemStack.isSameItemSameComponents(slot.getItem(), stack))
                space += Math.max(0, slot.getMaxStackSize(stack) - slot.getItem().getCount());
        }
        return space;
    }

    @Override public ItemStack quickMoveStack(Player player, int index) {
        if (!stillValid(player) || index < 0 || index >= slots.size()) return ItemStack.EMPTY;
        if (index >= PACK) {
            if (!player.level().isClientSide) transfer(index - PACK, false, true);
            return ItemStack.EMPTY;
        }
        Slot from = getSlot(index);
        if (!from.mayPickup(player) || !from.hasItem()) return ItemStack.EMPTY;
        ItemStack stack = from.getItem();
        ItemStack original = stack.copy();
        if (index == 0) {
            if (!moveItemStackTo(stack, 1, PACK, false)) return ItemStack.EMPTY;
        } else if (!hasClipboard() && getSlot(0).mayPlace(stack)) {
            if (!moveItemStackTo(stack, 0, 1, false)) return ItemStack.EMPTY;
        } else if (showPack()) {
            var view = resolve();
            if (view == null || BackpackPanel.isPack(stack)) return ItemStack.EMPTY;
            // Fill matching stacks first, then empty slots, across every physical page.
            for (int pass = 0; pass < 2 && !stack.isEmpty(); pass++) {
                for (int i = 0; i < size.get() && !stack.isEmpty(); ++i) {
                    if (view.contents().getStackInSlot(i).isEmpty() != (pass == 1)) continue;
                    stack.shrink(view.insert(player, i, stack, stack.getCount()));
                }
            }
        } else if (index <= 27) {
            if (!moveItemStackTo(stack, 28, PACK, false)) return ItemStack.EMPTY;
        } else if (!moveItemStackTo(stack, 1, 28, false)) return ItemStack.EMPTY;
        if (stack.getCount() == original.getCount()) return ItemStack.EMPTY;
        if (stack.isEmpty()) from.setByPlayer(ItemStack.EMPTY);
        else from.setChanged();
        from.onTake(player, stack);
        return original;
    }

    @Override public void removed(Player player) {
        if (closed) return;
        closed = true;
        super.removed(player);
        if (!player.level().isClientSide) clearContainer(player, input);
    }
}
