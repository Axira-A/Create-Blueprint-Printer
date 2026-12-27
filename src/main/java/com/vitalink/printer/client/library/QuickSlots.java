package com.vitalink.printer.client.library;

import com.mojang.blaze3d.systems.RenderSystem;
import com.vitalink.printer.Tier;
import com.vitalink.printer.client.HudOptions;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.util.Mth;

/** A tiny view over the same serialized, bounded catalog worker used by the library. */
public final class QuickSlots {
    private static Catalog thumbnails;
    private static final Catalog.Entry[] entries = new Catalog.Entry[9];
    private static final int[] slots = new int[9];
    private static int length, focus;
    private static Tier tier;
    private static long opened, lastChange, released;
    private static boolean selecting;
    private static float slide;

    private QuickSlots() {}
    private static int chatInset;
    public static int chatInset() { return visible() ? chatInset : 0; }

    public static boolean visible() { return thumbnails != null && length > 0; }

    public static void reset() {
        release();
        tier = null;
        opened = lastChange = released = 0;
        selecting = false;
        slide = 0;
    }

    private static void release() {
        // Suspending drops the in-flight job and textures without cancelling a new shortcut equip.
        if (thumbnails != null) thumbnails.suspend();
        thumbnails = null;
        java.util.Arrays.fill(entries, null);
        length = 0;
        chatInset = 0;
    }

    static void show(int direction) {
        long now = Util.getMillis();
        if (thumbnails == null) opened = now;
        slide = direction == 0 ? 0 : Mth.clamp(offset(now) + direction, -1.5f, 1.5f);
        lastChange = now;
    }

    private static float offset(long now) {
        float left = Mth.clamp(1 - (now - lastChange) / 175f, 0, 1);
        return slide * left * left;
    }

    public static void tick(Tier held, boolean choosing) {
        if (held == null) {
            if (tier != null || thumbnails != null) reset();
            return;
        }
        if (tier != held) {
            reset();
            tier = held;
        }
        long now = Util.getMillis();
        if (choosing && !selecting) {
            released = 0;
            show(0);
        } else if (!choosing && selecting) released = now;
        selecting = choosing;
        if (!selecting && !HudOptions.ALWAYS.get() &&
                (released == 0 || now - released >= lingerDuration() + fadeDuration())) {
            if (thumbnails != null) release();
            return;
        }
        Library.ensureSelection(held);
        length = 9;
        focus = Library.current;
        for (int i = 0; i < length; i++) {
            slots[i] = i;
            var pin = Library.pins[i];
            if (i >= tier.slots() || pin == null || pin.path().length() < 4) {
                entries[i] = null;
                continue;
            }
            if (entries[i] == null || !pin.hash().equals(entries[i].hash)) {
                entries[i] = new Catalog.Entry(pin.path());
                entries[i].hash = pin.hash();
            }
        }
        if (thumbnails == null) {
            opened = now;
            thumbnails = new Catalog();
            thumbnails.scanning = false;
        }
        thumbnails.pump();
    }

    private static long lingerDuration() {
        return HudOptions.LINGER.get() ? Math.round(HudOptions.DURATION.get() * 1000) : 0;
    }

    private static int fadeDuration() { return HudOptions.ANIMATE.get() ? 170 : 0; }

    public static void draw(GuiGraphics g) {
        if (thumbnails == null || length == 0) return;
        long now = Util.getMillis();
        boolean animate = HudOptions.ANIMATE.get();
        float in = animate ? Mth.clamp((now - opened) / 180f, 0, 1) : 1;
        long elapsed = now - released - lingerDuration();
        float out = selecting || HudOptions.ALWAYS.get() || elapsed <= 0 ? 1 :
                animate ? Mth.clamp(1 - elapsed / 170f, 0, 1) : 0;
        float opacity = in * out * HudOptions.OPACITY.get() / 100f;
        if (opacity < .025f) { chatInset = 0; return; }
        int count = length;
        int half = count / 2;
        int width = (half * 2 + 1) * 37 + 10;
        var anchor = HudOptions.ANCHOR.get();
        boolean centred = anchor == HudOptions.Anchor.BOTTOM_CENTER;
        boolean bottom = centred || anchor == HudOptions.Anchor.BOTTOM_LEFT || anchor == HudOptions.Anchor.BOTTOM_RIGHT;
        boolean right = anchor == HudOptions.Anchor.BOTTOM_RIGHT || anchor == HudOptions.Anchor.TOP_RIGHT;
        float scale = Math.min(HudOptions.SCALE.get() * .01f, (g.guiWidth() - 16f) / width);
        int reserve = centred || bottom && width * scale + 10 > g.guiWidth() / 2f - 105 ? 59 : 0;
        float cx = centred ? g.guiWidth() / 2f : right ? g.guiWidth() - 7 - width * scale / 2 : 7 + width * scale / 2;
        float cy = bottom ? g.guiHeight() - reserve - 8 - 33 * scale : 8 + 21 * scale;
        // Reserve the text column even when the slot bar is anchored on the left.
        if (bottom && (!right || cx - width * scale / 2 < 166)) {
            cy = Math.min(cy, g.guiHeight() - 76 - 33 * scale);
        }
        if (bottom && com.vitalink.printer.client.Client.editing()) cy = Math.min(cy,g.guiHeight()-117-33*scale);
        chatInset = bottom ? Math.max(0, Math.round(g.guiHeight() - cy + 27 * scale - 36)) : 0;
        float offset = animate ? offset(now) : 0;
        var font = Minecraft.getInstance().font;
        thumbnails.beginFrame();
        g.pose().pushPose();
        g.pose().translate(cx, cy + (1 - in) * (1 - in) * 20, 0);
        g.pose().scale(scale, scale, 1);
        try {
            // Always request the centre first. Adjacent cards only render once, even with two pins.
            for (int i = 0; i < count; i++) {
                int d = (i + 1) / 2 * (i % 2 == 0 ? -1 : 1);
                int slot = slots[Math.floorMod(focus + d, length)];
                var entry = entries[slot];
                float pos = d + (count == 1 ? 0 : offset);
                float distance = Math.abs(pos);
                float alpha = opacity * Mth.clamp(1 - distance / (half + 1.3f), .15f, 1)
                        * Mth.clamp(half + 1 - distance, 0, 1);
                if (alpha < .025f) continue;
                float active = Math.max(0, 1 - distance);
                int w = Math.round(35 - 3 * Math.min(4, distance) + 6 * active), h = w * 3 / 4;
                int x = Math.round(pos * 37) - w / 2, y = -h / 2 - Math.round(4 * active);
                g.fill(x - 1, y - 1, x + w + 1, y + h + 1, tint(i == 0 ? 0xEFB958 : 0x6399AA, alpha));
                g.fill(x, y, x + w, y + h, tint(0x0B202D, alpha));
                if (entry == null) {
                    g.drawString(font, String.valueOf(slot + 1), x + 2, y + 2, tint(0xFFF0C8, alpha));
                    if (slot >= tier.slots()) lock(g, x + w / 2, y + h / 2, tint(0xD1AC77, alpha));
                    else g.fill(x + w / 2 - 2, y + h / 2, x + w / 2 + 3, y + h / 2 + 1, tint(0xBBD1CA, alpha));
                    continue;
                }
                RenderSystem.enableBlend();
                RenderSystem.setShaderColor(1, 1, 1, alpha);
                boolean drawn;
                try {
                    drawn = Thumbnails.draw(g, entry.images[0], x, y, w, h);
                } finally {
                    RenderSystem.setShaderColor(1, 1, 1, 1);
                }
                if (!drawn) {
                    thumbnails.request(entry, 0);
                    g.drawCenteredString(font, entry.error.isEmpty() ? "…" : "!", x + w / 2, y + h / 2 - 4,
                            tint(0xF3C982, alpha));
                }
                g.drawString(font, String.valueOf(slot + 1), x + 2, y + 2, tint(0xFFF0C8, alpha));
            }
            int max = Math.max(width, 86);
            String title = entries[focus] == null ? "" : font.plainSubstrByWidth(entries[focus].title, max);
            int tx = Mth.clamp(0, Math.round((font.width(title) - width) / 2f), Math.max(0, max));
            g.drawCenteredString(font, title, centred ? 0 : right ? -tx : tx, 17, tint(0xDDFBFF, opacity));
        } finally {
            g.pose().popPose();
        }
    }

    static void lock(GuiGraphics g, int x, int y, int argb) {
        g.fill(x - 4, y, x + 5, y + 6, argb);
        g.fill(x - 3, y - 3, x - 1, y, argb);
        g.fill(x + 2, y - 3, x + 4, y, argb);
        g.fill(x - 2, y - 5, x + 3, y - 3, argb);
        g.fill(x, y + 2, x + 1, y + 5, (argb & 0xff000000) | 0x292126);
    }

    private static int tint(int color, float alpha) {
        return Math.max(4, Math.round(255 * alpha)) << 24 | color;
    }
}
