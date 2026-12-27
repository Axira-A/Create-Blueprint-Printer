package com.vitalink.printer.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.vitalink.printer.Wire;
import java.util.UUID;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Vector4f;

import static com.vitalink.printer.client.Lang.tr;

/** One centre-anchored reticle shared by every job. Coordinates are normalized so GUI scaling is harmless. */
final class ProgressRing {
    private static final int STEPS = 80;
    private static final float[] X = new float[STEPS + 1], Y = new float[STEPS + 1];
    static {
        for (int i = 0; i <= STEPS; i++) {
            double a = i * Math.PI * 2 / STEPS;
            X[i] = (float) Math.sin(a);
            Y[i] = -(float) Math.cos(a);
        }
    }

    private UUID id;
    private long lastFrame;
    private float x, y, opacity, progress;
    private float size, distanceFade;
    private int percentage;
    private String phase;
    private Wire.State state;
    private long received;
    private int cancelTicks;
    private long remaining;
    private String caption = "";
    private long lastSecond = -1;
    private Vec3 centre;

    void reset() {
        id = null;
        lastFrame = 0;
        centre = null;
        state = null;
        opacity = 0;
    }

    void hide(RenderLevelStageEvent event) { update(event, null, null); }

    static float distanceFade(double blocks) {
        double start = HudOptions.FADE_START.get();
        double end = Math.max(start + .5, HudOptions.FADE_END.get());
        float a = Mth.clamp((float) ((end - blocks) / (end - start)), 0, 1);
        return a * a * (3 - 2 * a);
    }

    void update(RenderLevelStageEvent event, Wire.State hit, Vec3 anchor) {
        long now = Util.getMillis();
        long dt = lastFrame == 0 ? 0 : Math.min(80, now - lastFrame);
        lastFrame = now;
        if (hit != null) {
            if (!hit.id().equals(id)) opacity = 0;
            id = hit.id();
            phase = hit.phase();
            progress = Mth.clamp(hit.done() / (float) Math.max(1, hit.total()), 0f, 1f);
            percentage = Math.clamp(hit.done() * 100L / Math.max(1, hit.total()), 0, 100);
            if (state != hit) {
                state = hit;
                received = now;
            }
            cancelTicks = hit.cancelTicks();
            long delta = phase.equals("PRINTING") && !Minecraft.getInstance().isPaused() ? Math.min(now - received, 1100) : 0;
            remaining = hit.remainingMillis() < 0 ? -1 : Math.max(0, hit.remainingMillis() - delta);
            centre = anchor;
        }
        if (centre == null) return;
        Vec3 relative = centre.subtract(event.getCamera().getPosition());
        distanceFade = distanceFade(relative.length());
        Vector4f clip = new Vector4f((float) relative.x, (float) relative.y, (float) relative.z, 1);
        event.getModelViewMatrix().transform(clip);
        event.getProjectionMatrix().transform(clip);
        if (clip.w > .001f) {
            x = .5f * (1 + clip.x / clip.w);
            y = .5f * (1 - clip.y / clip.w);
            // Convert the world-space diameter to a fraction of the current viewport.
            size = .5f * HudOptions.DIAMETER.get().floatValue() * Math.abs(event.getProjectionMatrix().m11()) / clip.w;
        } else distanceFade = 0;
        opacity = Mth.clamp(opacity + (hit == null ? -dt / 200f : dt / 150f), 0f, 1f);
        if (opacity == 0 && hit == null) reset();
    }

    /** Whether the cancel readout is large enough and fully inside this viewport. */
    boolean render(GuiGraphics graphics) {
        if (opacity * distanceFade < .025f || centre == null) return false;
        int width = graphics.guiWidth(), height = graphics.guiHeight();
        float scale = Math.clamp(size * height / 44f, .16f, Math.min(2.5f, height / 150f));
        int px = Math.round(x * width), py = Math.round(y * height);
        if (px < -60 || px > width + 60 || py < -76 || py > height + 60) return false;
        int accent = switch (phase) {
            case "MISSING", "DEMOLISHING" -> 0xFFBC54;
            case "CANCELLING", "UNDO", "CONFIG" -> 0xFFDE49;
            case "BLOCKED", "QUARANTINED" -> 0xFF6E5A;
            case "COMPLETED" -> 0x6BFFD0;
            default -> 0x5DE4FF;
        };
        float t = opacity * opacity * (3 - 2 * opacity) * distanceFade;
        int cx = 0, cy = 0;
        graphics.pose().pushPose();
        graphics.pose().translate(px, py, 0);
        graphics.pose().scale(scale, scale, 1);
        VertexConsumer out = graphics.bufferSource().getBuffer(RenderType.gui());
        Matrix4f mat = graphics.pose().last().pose();
        arc(out, mat, cx, cy, 0, 22, 1, color(0x061018, t * .85f));
        arc(out, mat, cx, cy, 17, 20, 1, color(0x40565E, t));
        arc(out, mat, cx, cy, 17, 20, progress, color(accent, t));
        graphics.flush();
        String percent = percentage + "%";
        var font = Minecraft.getInstance().font;
        graphics.drawCenteredString(font, percent, cx, cy - 4, color(0xFFFFFF, t));
        if (phase.equals("CANCELLING")) {
            graphics.fill(-22, 25, 22, 30, color(0x291D07,t));
            graphics.fill(-21, 26, -21 + Math.round(42 * cancelTicks / 40f), 29, color(0xFFDB36,t));
        } else if (remaining >= 0) {
            long seconds = (remaining + 999) / 1000;
            if (seconds != lastSecond) {
                lastSecond = seconds;
                long mins = seconds / 60, secs = seconds % 60;
                caption = (mins < 10 ? "0" : "") + mins + ":" + (secs < 10 ? "0" : "") + secs;
            }
            int half = font.width(caption) / 2 + 3;
            graphics.fill(-half, 23, half, 35, color(0x061018,t * .80f));
            graphics.drawCenteredString(font, caption, cx, cy + 25, color(0xFFF1C9, t));
        }
        graphics.pose().popPose();
        return phase.equals("CANCELLING") && t > .45f && scale >= .6f
            && px >= 22 * scale && px + 22 * scale <= width && py + 25 * scale >= 0 && py + 30 * scale <= height;
    }

    private static int color(int rgb, float t) {
        return rgb | Math.max(4, (int) (255 * t)) << 24;
    }

    private static void arc(VertexConsumer out, Matrix4f mat, int cx, int cy, float a, float b, float progress, int color) {
        float end = Mth.clamp(progress, 0f, 1f) * STEPS;
        for (int i = 0; i < end; i++) {
            float f = Math.min(1f, end - i);
            float dx = Mth.lerp(f, X[i], X[i+1]), dy = Mth.lerp(f, Y[i], Y[i+1]);
            out.addVertex(mat, cx + X[i] * a, cy + Y[i] * a, 0).setColor(color);
            out.addVertex(mat, cx + dx * a, cy + dy * a, 0).setColor(color);
            out.addVertex(mat, cx + dx * b, cy + dy * b, 0).setColor(color);
            out.addVertex(mat, cx + X[i] * b, cy + Y[i] * b, 0).setColor(color);
        }
    }
}
