package com.vitalink.printer.client;

import com.vitalink.printer.compat.BackpackPanel;
import com.vitalink.printer.server.ClipboardMenu;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;

import static com.vitalink.printer.server.ClipboardMenu.*;

/** Vanilla player inventory and one real clipboard slot. The optional left pane shares its cursor. */
public final class ClipboardScreen extends AbstractContainerScreen<ClipboardMenu> {
    private Button cancel, confirm, previous, next, worn;

    public static void init(IEventBus bus) {
        bus.addListener((RegisterMenuScreensEvent event) -> event.register(TYPE.get(), ClipboardScreen::new));
    }

    private ClipboardScreen(ClipboardMenu menu, Inventory inventory, Component title) {
        super(menu, inventory, title);
    }

    @Override protected void init() {
        super.init();
        cancel = action(CANCEL, "✕", 0xFF7B7B, "cancel");
        confirm = action(CONFIRM, "✔", 0x87FF97, "confirm");
        previous = action(PREVIOUS, "<", 0xFFFFFF, "previous");
        next = action(NEXT, ">", 0xFFFFFF, "next");
        worn = action(WORN, "↩", 0xFFFFFF, "worn");
        layout();
    }

    private Button action(int id, String glyph, int color, String tip) {
        return addRenderableWidget(Button.builder(Component.literal(glyph).withColor(color), btn -> send(id))
                .bounds(0, 0, 20, 20).tooltip(Tooltip.create(Component.translatable(KEY + tip))).build());
    }

    private void send(int id) {
        if (minecraft.gameMode != null && menu.getCarried().isEmpty())
            minecraft.gameMode.handleInventoryButtonClick(menu.containerId, id);
    }

    private void layout() {
        leftPos = (width - imageWidth) / 2;
        if (menu.showPack()) leftPos = Math.max(leftPos, SIDE);
        cancel.setPosition(leftPos + 50, topPos + 23);
        confirm.setPosition(leftPos + 106, topPos + 23);
        previous.setPosition(leftPos - SIDE + 7, topPos + 138);
        next.setPosition(leftPos - SIDE + 113, topPos + 138);
        worn.setPosition(leftPos - SIDE + 113, topPos + 2);
        boolean free = menu.getCarried().isEmpty();
        cancel.visible = confirm.visible = menu.hasClipboard();
        cancel.active = free;
        confirm.active = menu.canWrite() && free;
        next.visible = previous.visible = menu.showPack() && menu.pages() > 1;
        next.active = free && menu.page() + 1 < menu.pages();
        previous.active = free && menu.page() > 0;
        worn.visible = menu.source() >= 0;
        worn.active = free;
    }

    @Override public void render(GuiGraphics g, int mouseX, int mouseY, float partial) {
        layout();
        super.render(g, mouseX, mouseY, partial);
        renderTooltip(g, mouseX, mouseY);
    }

    @Override protected void renderBg(GuiGraphics g, float partial, int mx, int my) {
        int x = leftPos, y = topPos;
        g.blit(INVENTORY_LOCATION, x, y, 0, 0, 176, 166);
        g.fill(x + 5, y + 5, x + 171, y + 81, 0xFFC6C6C6);
        g.blit(INVENTORY_LOCATION, x + 79, y + 24, 7, 83, 18, 18);
        if (!menu.showPack()) return;
        x -= SIDE;
        g.blit(INVENTORY_LOCATION, x, y, 0, 0, 70, 166);
        g.blit(INVENTORY_LOCATION, x + 70, y, 106, 0, 70, 166);
        g.fill(x + 5, y + 5, x + 135, y + 161, 0xFFC6C6C6);
        for (int i = 0; i < PAGE; i++) {
            Slot slot = menu.getSlot(PACK + i);
            if (slot.isActive()) g.blit(INVENTORY_LOCATION, leftPos + slot.x - 1, y + slot.y - 1, 7, 83, 18, 18);
        }
        if (menu.source() >= 0) {
            Slot slot = menu.getSlot(1 + (menu.source() + 27) % 36);
            g.fill(leftPos + slot.x, y + slot.y, leftPos + slot.x + 16, y + slot.y + 16, 0xFFB28B38);
        }
    }

    @Override protected void renderLabels(GuiGraphics g, int mx, int my) {
        g.drawString(font, title, 8, 7, 0x404040, false);
        g.drawString(font, playerInventoryTitle, 8, 72, 0x404040, false);
        var lines = font.split(menu.message(), 162);
        for (int i = 0; i < Math.min(2, lines.size()); i++)
            g.drawString(font, lines.get(i), 88 - font.width(lines.get(i)) / 2, 47 + i * 10, 0x414141, false);
        if (menu.showPack()) {
            var label = menu.source() >= 0 ? menu.getSlot(1 + (menu.source() + 27) % 36).getItem().getHoverName()
                    : Component.translatable(KEY + "equipped");
            g.drawString(font, font.plainSubstrByWidth(label.getString(), 102), 8 - SIDE, 8, 0x404040, false);
            if (menu.pages() > 1) {
                String page = (menu.page() + 1) + " / " + menu.pages();
                g.drawString(font, page, 70 - SIDE - font.width(page) / 2, 144, 0x404040, false);
            }
        }
        for (int i = 1; i < PACK; i++) {
            if (BackpackPanel.isPack(menu.getSlot(i).getItem())) {
                Component hint = Component.translatable(KEY + "hint");
                g.drawString(font, hint, 168 - font.width(hint), 72, 0x545440, false);
                break;
            }
        }
    }

    @Override protected void renderSlotContents(GuiGraphics g, ItemStack stack, Slot slot, String amount) {
        if (slot.index >= PACK && stack.getCount() >= 1000) {
            int n = stack.getCount();
            amount = n >= 1_000_000 ? n / 1_000_000 + "M" : n / 1000 + "k";
        }
        super.renderSlotContents(g, stack, slot, amount);
    }

    @Override protected boolean hasClickedOutside(double x, double y, int left, int top, int button) {
        if (menu.showPack() && x >= left - SIDE && x < left && y >= top && y < top + imageHeight) return false;
        return super.hasClickedOutside(x, y, left, top, button);
    }

    @Override protected void slotClicked(Slot slot, int index, int button, ClickType type) {
        if (slot != null && slot.index > 0 && slot.index < PACK && button == 1 && type == ClickType.PICKUP
                && menu.getCarried().isEmpty() && BackpackPanel.isPack(slot.getItem())) {
            send(SELECT + slot.getContainerSlot());
            return;
        }
        super.slotClicked(slot, index, button, type);
    }

    @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (menu.showPack() && menu.pages() > 1 && x >= leftPos - SIDE && x < leftPos
                && y >= topPos && y < topPos + imageHeight && dy != 0) {
            send(dy > 0 ? PREVIOUS : NEXT);
            return true;
        }
        return super.mouseScrolled(x, y, dx, dy);
    }

    @Override public void onClose() {
        super.onClose();
        if (minecraft.player != null && minecraft.player.isAlive() && minecraft.level != null
                && minecraft.getConnection() != null) OrderScreen.resume(menu.draft);
    }
}
