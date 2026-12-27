package com.vitalink.printer.client.library;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ItemStack;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

import static com.vitalink.printer.client.Lang.tr;

/** Pixel-aligned controls shared by the catalog, ledger and recovery inbox. */
abstract class WorkbenchScreen extends Screen {
    static final int INK = 0xff10161a, DARK = 0xff161f23, BASE = 0xff233037, FACE = 0xff324249;
    static final int EDGE = 0xff4d6264, CREAM = 0xfff8edd5, MUTED = 0xffb8c7c4, DIM = 0xff829b9e;
    static final int BRASS = 0xffe1ae66, SHADOW = 0xff875238, CYAN = 0xff75e4e0, RED = 0xffff9881;
    static final int BLUE = 0xff15353f, GUIDE = 0xff24505c;

    GuiGraphics g;
    int left, right, top, bottom, mx, my;
    private String tooltip;
    private ItemStack itemTip;
    private final List<Hit> hits = new ArrayList<>();
    private Dialog dialog;
    private record Dialog(String title, String body, String confirm, Runnable onAccept) {}
    private record Hit(int x, int y, int w, int h, IntConsumer handler) {
        boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + w && mouseY >= y && mouseY < y + h;
        }
    }

    WorkbenchScreen() { super(Component.literal(tr("蓝图打印枪", "Blueprint Printer"))); }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void removed() {
        hits.clear();
        dialog = null;
        tooltip = null;
        itemTip = null;
        g = null;
        super.removed();
    }

    @Override protected void init() {
        int w = Math.min(width - 8, 510), h = Math.min(height - 8, 330);
        left = (width - w) / 2 + 7;
        right = left + w - 14;
        top = (height - h) / 2 + 29;
        bottom = top + h - 36;
        hits.clear();
    }

    EditBox input(String hint, int max) {
        EditBox field = new EditBox(font, 0, 0, 90, 11, Component.literal(hint));
        field.setHint(Component.literal(hint));
        field.setMaxLength(max);
        field.setTextColor(CREAM);
        field.setBordered(false);
        field.visible = false;
        return addWidget(field);
    }

    void field(EditBox input, int x, int y, int w, float partial) {
        box(x, y, w, 17, INK, input.isFocused() ? CYAN : EDGE);
        input.setPosition(x + 4, y + 5);
        input.setWidth(w - 8);
        input.visible = true;
        input.render(g, mx, my, partial);
        click(x, y, w, 17, button -> {
            setFocused(input);
            input.mouseClicked(mx, my, button);
        });
    }

    @Override public void render(GuiGraphics graphics, int mouseX, int mouseY, float partial) {
        g = graphics;
        mx = mouseX;
        my = mouseY;
        tooltip = null;
        itemTip = null;
        hits.clear();
        g.fill(0, 0, width, height, 0xa00d1012);
        int x = left - 7, y = top - 29, w = right - left + 14, h = bottom - top + 36;
        box(x + 2, y + 3, w, h, 0xb0000000, 0x80000000);
        box(x, y, w, h, SHADOW, INK);
        box(x + 2, y + 2, w - 4, h - 4, BASE, BRASS);
        g.fill(x + 3, y + 3, x + w - 3, top - 4, DARK);
        g.fill(x + 3, top - 4, x + w - 3, top - 3, INK);
        // Corner rivets and the printer's brass lens.
        for (int a : new int[]{x + 2, x + w - 5}) for (int b : new int[]{y + 2, y + h - 5}) {
            rect(a, b, 3, 3, SHADOW);
            rect(a, b, 2, 2, BRASS);
            rect(a + 1, b + 1, 1, 1, INK);
        }
        int ly = top - 20;
        rect(left + 2, ly, 8, 12, BRASS);
        rect(left, ly + 2, 12, 8, BRASS);
        box(left + 2, ly + 2, 8, 8, BLUE, INK);
        rect(left + 4, ly + 4, 4, 4, CYAN);
        rect(left + 4, ly + 4, 2, 2, CREAM);
        drawContent(partial);
        if (dialog != null) {
            hits.clear();
            tooltip = null;
            itemTip = null;
            g.pose().pushPose();
            g.pose().translate(0, 0, 270);
            g.fill(0, 0, width, height, 0xba080c0e);
            int dx = (width - 244) / 2, dy = (height - 106) / 2;
            box(dx, dy, 244, 106, DARK, BRASS);
            label(dialog.title, dx + 10, dy + 10, BRASS, 224);
            var lines = font.split(Component.literal(dialog.body), 222);
            for (int i = 0; i < Math.min(lines.size(), 5); i++)
                g.drawString(font, lines.get(i), dx + 10, dy + 27 + i * 10, CREAM, false);
            button(dx + 10, dy + 79, 108, 18, tr("返回", "Back"), false, () -> dialog = null);
            button(dx + 126, dy + 79, 108, 18, dialog.confirm, true, () -> {
                Dialog accepted = dialog;
                dialog = null;
                if (accepted != null) accepted.onAccept.run();
            });
            g.pose().popPose();
        }
        g.flush();
        if (itemTip != null) g.renderTooltip(font, itemTip, mx, my);
        else if (tooltip != null && !tooltip.isBlank())
            g.renderTooltip(font, font.split(Component.literal(tooltip), Math.min(244, width - 24)), mx, my);
        g = null;
    }

    abstract void drawContent(float partial);

    void confirm(String title, String body, String text, Runnable accept) {
        clearFocus();
        hits.clear();
        dialog = new Dialog(title, body, text, accept);
    }

    boolean confirming() { return dialog != null; }

    void rect(int x, int y, int w, int h, int color) {
        // GuiGraphics.fill flushes after every unbatched rectangle. Keep adjacent grid lines
        // in one GUI buffer. Text, items and sprite boundaries flush the completed batch.
        if (w <= 0 || h <= 0) return;
        var pose = g.pose().last().pose();
        var vertices = g.bufferSource().getBuffer(net.minecraft.client.renderer.RenderType.gui());
        vertices.addVertex(pose, x + w, y + h, 0).setColor(color);
        vertices.addVertex(pose, x + w, y, 0).setColor(color);
        vertices.addVertex(pose, x, y, 0).setColor(color);
        vertices.addVertex(pose, x, y + h, 0).setColor(color);
    }

    void box(int x, int y, int w, int h, int color, int edge) {
        rect(x, y, w, h, edge);
        rect(x + 1, y + 1, w - 2, h - 2, color);
    }

    void grid(int x, int y, int w, int h) {
        rect(x, y, w, h, BLUE);
        for (int xx = x + w / 2 % 10; xx < x + w; xx += 10) rect(xx, y, 1, h, GUIDE);
        for (int yy = y + h / 2 % 10; yy < y + h; yy += 10) rect(x, yy, w, 1, GUIDE);
    }

    void meter(int x, int y, int w, long amount, long total, int tone) {
        rect(x, y, w, 4, INK);
        if (total > 0) rect(x, y, (int) Math.clamp(w * (double) amount / total, 0, w), 4, tone);
    }

    void label(String text, int x, int y, int color, int max) {
        boolean clipped = font.width(text) > max;
        String shortText = clipped ? font.plainSubstrByWidth(text, Math.max(1, max - font.width("…"))) + "…" : text;
        g.drawString(font, shortText, x, y, color, false);
        if (clipped) tip(text, x, y, max, 10);
    }

    void center(String text, int x, int y, int w, int color) {
        int len = font.width(text);
        label(text, x + Math.max(0, (w - len) / 2), y, color, w);
    }

    void tip(String text, int x, int y, int w, int h) {
        if (hover(x, y, w, h)) tooltip = text;
    }

    void icon(ItemStack stack, int x, int y) {
        if (stack == null || stack.isEmpty()) return;
        g.flush();
        g.renderItem(stack, x, y);
        if (hover(x, y, 16, 16)) itemTip = stack;
    }

    boolean hover(int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    void click(int x, int y, int w, int h, IntConsumer action) {
        hits.add(new Hit(x, y, w, h, action));
    }

    void button(int x, int y, int w, int h, String name, boolean primary, Runnable action) {
        boolean enabled = action != null, active = enabled && hover(x, y, w, h);
        int color = !enabled ? DARK : primary ? active ? 0xffffce85 : BRASS : active ? GUIDE : FACE;
        int edge = !enabled ? INK : primary ? SHADOW : active ? CYAN : EDGE;
        box(x, y, w, h, color, edge);
        if (enabled) rect(x + 1, y + 1, w - 2, 1, primary ? CREAM : active ? CYAN : 0xff607176);
        center(name, x + 2, y + (h - 8) / 2, w - 4, !enabled ? DIM : primary ? INK : active ? CYAN : CREAM);
        if (enabled) click(x, y, w, h, b -> { if (b == 0) action.run(); });
    }

    void scrollTrack(int x, int y, int h, int scroll, int visible, int total, IntConsumer set) {
        if (total <= visible) return;
        int size = Math.max(8, h * visible / total);
        rect(x, y, 3, h, INK);
        rect(x, y + (h - size) * scroll / (total - visible), 3, size, BRASS);
        click(x - 1, y, 5, h, b -> set.accept(Math.clamp((my - y - size / 2) * (total - visible) / (h - size), 0, total - visible)));
    }

    @Override public boolean mouseClicked(double x, double y, int button) {
        mx = (int) x;
        my = (int) y;
        if (!confirming() && super.mouseClicked(x, y, button)) return true;
        clearFocus();
        for (int i = hits.size() - 1; i >= 0; --i) {
            Hit hit = hits.get(i);
            if (hit.contains(x, y)) {
                minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, .92f));
                hit.handler.accept(button);
                return true;
            }
        }
        return confirming();
    }

    @Override public boolean keyPressed(int key, int scan, int modifiers) {
        if (dialog != null) {
            if (key == GLFW.GLFW_KEY_ESCAPE) dialog = null;
            return true;
        }
        return super.keyPressed(key, scan, modifiers);
    }
}
