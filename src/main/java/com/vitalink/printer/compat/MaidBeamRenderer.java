package com.vitalink.printer.compat;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.vitalink.printer.Tier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.LevelEvent;

import java.util.LinkedHashMap;

/** Two camera-facing quads per printer. No particle entities or per-tick beam packets. */
final class MaidBeamRenderer {
    private record Beam(Vec3 target, int expiry) {}
    private static final LinkedHashMap<Integer, Beam> beams = new LinkedHashMap<>();
    private static int tick;

    private MaidBeamRenderer() {}

    static void init() {
        NeoForge.EVENT_BUS.addListener(MaidBeamRenderer::render);
        NeoForge.EVENT_BUS.addListener((ClientTickEvent.Post event) -> {
            if (Minecraft.getInstance().isPaused()) return;
            tick++;
            if (!beams.isEmpty()) beams.values().removeIf(b -> tick - b.expiry >= 0);
        });
        NeoForge.EVENT_BUS.addListener((LevelEvent.Unload event) -> {
            if (event.getLevel().isClientSide()) beams.clear();
        });
    }

    static void receive(MaidPulse pulse) {
        beams.put(pulse.actor(), new Beam(Vec3.atCenterOf(pulse.target()), tick + 10));
        if (beams.size() > 64) beams.pollFirstEntry();
    }

    private static void render(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES || beams.isEmpty()) return;
        var mc = Minecraft.getInstance();
        if (mc.level == null || mc.screen != null) return;
        var buffers = mc.renderBuffers().bufferSource();
        Vec3 camera = event.getCamera().getPosition();
        float partial = event.getPartialTick().getGameTimeDeltaPartialTick(true);
        VertexConsumer vertices = null;
        for (var entry : beams.entrySet()) {
            if (!(mc.level.getEntity(entry.getKey()) instanceof LivingEntity maid)
                    || !maid.isAlive() || maid.isInvisible() || Tier.of(maid.getMainHandItem()) == null) continue;
            Vec3 eye = maid.getEyePosition(partial);
            Vec3 target = entry.getValue().target;
            Vec3 forward = target.subtract(eye).normalize();
            Vec3 hand = forward.cross(new Vec3(0, 1, 0)).normalize();
            Vec3 from = eye.add(0, -.27, 0).add(hand.scale(maid.getMainArm() == HumanoidArm.RIGHT ? .21 : -.21))
                    .add(forward.scale(.63)).subtract(camera);
            Vec3 to = target.subtract(camera);
            Vec3 across = from.cross(to).normalize();
            if (vertices == null) vertices = buffers.getBuffer(RenderType.debugQuads());
            double wave = .034 + .006 * Math.sin((tick + partial) * .8);
            strip(vertices, from, to, across.scale(wave), 0x4023CFFF);
            strip(vertices, from, to, across.scale(.009), 0xE1B5FAFF);
        }
        if (vertices != null) buffers.endBatch(RenderType.debugQuads());
    }

    private static void strip(VertexConsumer vertices, Vec3 from, Vec3 to, Vec3 offset, int color) {
        point(vertices, from.add(offset), color);
        point(vertices, from.subtract(offset), color);
        point(vertices, to.subtract(offset), color);
        point(vertices, to.add(offset), color);
    }

    private static void point(VertexConsumer vertices, Vec3 pos, int color) {
        vertices.addVertex((float)pos.x, (float)pos.y, (float)pos.z).setColor(color);
    }
}
