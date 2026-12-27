package com.vitalink.printer.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Printer;
import com.vitalink.printer.Tier;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;

final class Holograms {
    private static final Map<String, HologramMesh> meshes = new LinkedHashMap<>(8, .75f, true);
    private static final List<VertexBuffer> visible = new ArrayList<>();
    private static ShaderInstance shader;

    private Holograms() {}

    static void init(IEventBus modBus) {
        modBus.addListener((RegisterClientReloadListenersEvent event) -> event.registerReloadListener(
            (ResourceManagerReloadListener) manager -> reset()));
        modBus.addListener((RegisterShadersEvent event) -> {
            shader = null;
            try {
                event.registerShader(new ShaderInstance(event.getResourceProvider(), Printer.id("projection"),
                    DefaultVertexFormat.POSITION_TEX_COLOR), instance -> shader = instance);
            } catch (IOException e) {
                LogUtils.getLogger().warn("Cannot load projection shader, falling back to tinted block textures", e);
            }
        });
    }

    static int meshCount() { return meshes.size(); }

    // Picking must never allocate or keep an off-screen mesh alive.
    static HologramMesh find(String hash) { return meshes.get(hash); }

    static void variant(String oldHash,Blueprint bp) {
        if(meshes.containsKey(bp.hash()))return;
        var from=meshes.remove(oldHash);
        if(from==null)return;
        var next=new HologramMesh(bp);
        next.reuse(from);
        next.lastUsed=Util.getMillis();
        from.close();
        meshes.put(bp.hash(),next);
    }

    static void release(String hash) {
        HologramMesh removed = meshes.remove(hash);
        if (removed != null) removed.close();
    }

    static void prune() {
        long cutoff = Util.getMillis() - 5000;
        meshes.values().removeIf(mesh -> {
            if (mesh.lastUsed > cutoff) return false;
            mesh.close();
            return true;
        });
    }

    /** The current report page has at most 32 entries. Draw one batch, independently of the projection mesh. */
    static void mark(RenderLevelStageEvent event, List<com.vitalink.printer.Wire.Problem> issues, double range) {
        Vec3 camera = event.getCamera().getPosition();
        var source = Minecraft.getInstance().renderBuffers().bufferSource();
        var lines = source.getBuffer(RenderType.lines());
        PoseStack stack = new PoseStack();
        for (var issue : issues) {
            if (issue.pos().distToCenterSqr(camera) > range * range) continue;
            var box = new AABB(issue.pos()).inflate(.035).move(-camera.x, -camera.y, -camera.z);
            LevelRenderer.renderLineBox(stack, lines, box, 1, .73f, .12f, .98f);
        }
        source.endBatch(RenderType.lines());
    }

    static void outline(RenderLevelStageEvent event, Placement pose, Blueprint original, BlockPos selected) {
        Vec3 camera = event.getCamera().getPosition();
        var source = Minecraft.getInstance().renderBuffers().bufferSource();
        var lines = source.getBuffer(RenderType.lines());
        PoseStack stack = new PoseStack();
        if (original != null) {
            AABB bounds = original.physical()!=null && pose.physical()!=null ? original.physical().bounds(pose.physical()) : pose.world(new AABB(Vec3.ZERO, Vec3.atLowerCornerOf(original.size())));
            LevelRenderer.renderLineBox(stack, lines, bounds.inflate(.015).move(-camera.x, -camera.y, -camera.z),
                1, .59f, .15f, .85f);
        }
        LevelRenderer.renderLineBox(stack, lines, new AABB(selected).inflate(.02).move(-camera.x, -camera.y, -camera.z),
            1, .67f, .24f, 1);
        source.endBatch(RenderType.lines());
    }

    static void reset() {
        GunRenderer.resetLens();
        meshes.values().forEach(HologramMesh::close);
        meshes.clear();
        visible.clear();
    }

    /** Three tapered strips in one draw, clipped by world depth. No particle objects or per-block effects. */
    static void beam(RenderLevelStageEvent event, Vec3 hit) {
        var camera = event.getCamera();
        var player = Minecraft.getInstance().player;
        HumanoidArm arm = player.getMainArm();
        if (Tier.of(player.getMainHandItem()) == null) arm = arm.getOpposite();
        Vec3 end = hit.subtract(camera.getPosition());
        double length = end.length();
        if (length < .75) return;
        end = end.scale(1 - .02 / length);
        Vec3 origin = GunRenderer.beamOrigin(event, Tier.held(player), arm);
        if (origin == null) return;
        Vec3 across = origin.cross(end).normalize();
        double pulse = 1 + .13 * Math.sin(Util.getMillis() * .012);
        Vec3 near = across.scale(.0028 * pulse);
        Vec3 far = across.scale(.00095 * length * pulse);
        ShaderInstance oldShader = RenderSystem.getShader();
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        RenderSystem.disableCull();
        RenderSystem.depthMask(false);
        RenderSystem.setShader(GameRenderer::getPositionColorShader);
        try {
            var buffer = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
            strip(buffer, origin, end, near.scale(5), far.scale(5), 0x283693FF);
            strip(buffer, origin, end, near.scale(2.3), far.scale(2.3), 0x553CE3FF);
            strip(buffer, origin, end, near, far, 0xD3CDFFFF);
            BufferUploader.drawWithShader(buffer.buildOrThrow());
        } finally {
            RenderSystem.setShader(() -> oldShader);
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            RenderSystem.disableBlend();
        }
    }

    private static void strip(BufferBuilder buffer, Vec3 start, Vec3 end, Vec3 near, Vec3 far, int color) {
        vertex(buffer, start.add(near), color);
        vertex(buffer, start.subtract(near), color);
        vertex(buffer, end.subtract(far), color);
        vertex(buffer, end.add(far), color);
    }

    private static void vertex(BufferBuilder buffer, Vec3 point, int color) {
        buffer.addVertex((float) point.x, (float) point.y, (float) point.z).setColor(color);
    }

    static void draw(RenderLevelStageEvent event, Blueprint bp, Placement pose, String phase, float progress,
                     float flash, float alpha, List<BlockPos> conflicts) {
        HologramMesh mesh = find(bp.hash());
        if(bp.physical()!=null&&pose.physical()==null)return;
        AABB box = mesh != null ? mesh.bounds() : bp.physical()!=null?bp.physical().localBounds():new AABB(Vec3.ZERO, Vec3.atLowerCornerOf(bp.size()));
        AABB world = pose.world(box);
        if (!event.getFrustum().isVisible(world.inflate(1))) return;
        if (mesh == null) {
            mesh = new HologramMesh(bp);
            meshes.put(bp.hash(), mesh);
        }
        mesh.lastUsed = Util.getMillis();
        if(!mesh.bodies.isEmpty()){
            for(int i=0;i<mesh.bodies.size();i++){
                var body=mesh.bodies.get(i);
                var frame=pose.part(bp.physical().parts().get(i));
                AABB area=frame.world(body.bounds());
                if(event.getFrustum().isVisible(area.inflate(1)))
                    drawBody(event,body,frame,area,phase,progress,flash,alpha,List.of());
            }
        } else drawBody(event,mesh,pose,world,phase,progress,flash,alpha,conflicts);
    }
    private static void drawBody(RenderLevelStageEvent event,HologramMesh mesh,Placement pose,AABB world,String phase,
                                 float progress,float flash,float alpha,List<BlockPos> conflicts) {
        var box=mesh.bounds();
        Vec3 camera = event.getCamera().getPosition();
        visible.clear();
        boolean ready = mesh.collect(pose, event.getFrustum(), camera, visible);
        boolean red = phase.equals("BLOCKED") || phase.equals("QUARANTINED");
        boolean yellow = phase.equals("CANCELLING") || phase.equals("UNDO");
        boolean orange = phase.equals("MISSING") || phase.equals("DEMOLISHING") || phase.equals("CONFIG") || yellow;
        boolean scan = phase.equals("PRINTING") || phase.equals("DEMOLISHING") || phase.equals("COMPLETED");
        float r = red || orange ? 1f : .12f;
        float g = red ? .2f : yellow ? .87f : orange ? .62f : .84f;
        float b = red || orange ? .15f : 1f;
        if (!visible.isEmpty()) {
            Matrix4f view = pose.matrix(event.getModelViewMatrix(), camera);
            float height = (float) box.getYsize();
            if (shader != null) {
                shader.safeGetUniform("Beam").set((float) box.minY + progress * height,
                    Mth.clamp(height * .023f, .18f, 1.3f), scan ? 1f : 0f, flash);
                shader.safeGetUniform("Tint").set(r, g, b, alpha);
            }
            try {
                drawBuffers(view, event.getProjectionMatrix(), r, g, b, alpha);
            } finally {
                visible.clear();
            }
        }
        if (!ready || phase.equals("FREE") || !conflicts.isEmpty() || flash > 0) {
            var source = Minecraft.getInstance().renderBuffers().bufferSource();
            var lines = source.getBuffer(RenderType.lines());
            PoseStack stack = new PoseStack();
            LevelRenderer.renderLineBox(stack, lines, world.move(-camera.x, -camera.y, -camera.z), r, g, b, .55f * alpha);
            for (BlockPos conflict : conflicts)
                LevelRenderer.renderLineBox(stack, lines, new AABB(conflict).inflate(.01).move(-camera.x, -camera.y, -camera.z),
                    1f, .1f, .05f, 1);
            source.endBatch(RenderType.lines());
        }
    }

    private static void drawBuffers(Matrix4f view, Matrix4f projection, float r, float g, float b, float alpha) {
        ShaderInstance program = shader != null ? shader : GameRenderer.getPositionTexColorShader();
        if (program == null) return;
        int oldTexture = RenderSystem.getShaderTexture(0);
        RenderSystem.setShaderTexture(0, InventoryMenu.BLOCK_ATLAS);
        RenderSystem.enableDepthTest();
        RenderSystem.depthFunc(GL11.GL_LEQUAL);
        RenderSystem.disableCull(); // also handles reflections without changing the global front-face winding.
        RenderSystem.enableBlend();
        RenderSystem.defaultBlendFunc();
        try {
            if (shader == null) RenderSystem.setShaderColor(r, g, b, .55f * alpha);
            program.setDefaultUniforms(VertexFormat.Mode.QUADS, view, projection, Minecraft.getInstance().getWindow());
            program.apply();
            // A depth prepass isolates the closest holographic surface. It avoids per-frame translucent quad sorting.
            RenderSystem.depthMask(true);
            RenderSystem.colorMask(false, false, false, false);
            submit();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.depthMask(false);
            submit();
        } finally {
            VertexBuffer.unbind();
            program.clear();
            RenderSystem.colorMask(true, true, true, true);
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            RenderSystem.disableBlend();
            RenderSystem.setShaderColor(1, 1, 1, 1);
            RenderSystem.setShaderTexture(0, oldTexture);
        }
    }

    private static void submit() {
        for (VertexBuffer buffer : visible) {
            buffer.bind();
            buffer.draw();
        }
    }
}
