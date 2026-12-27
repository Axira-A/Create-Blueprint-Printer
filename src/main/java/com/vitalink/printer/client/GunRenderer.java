package com.vitalink.printer.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.math.Axis;
import com.vitalink.printer.Printer;
import com.vitalink.printer.Tier;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.*;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.item.*;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.entity.HumanoidArm;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.client.extensions.common.RegisterClientExtensionsEvent;
import net.neoforged.neoforge.client.extensions.common.IClientItemExtensions;
import java.util.*;

/** Draw the same baked geometry in every context. Only the first-person optical assembly moves. */
public final class GunRenderer extends BlockEntityWithoutLevelRenderer {
    private static final EnumMap<Tier,ModelResourceLocation[]> PARTS=new EnumMap<>(Tier.class);
    private long lastFrame;
    private float extension;
    // The world pass precedes the hand pass. Keep only the previous hand's
    // projected centre, never a camera, stack, screen, or level reference.
    private record Lens(Tier tier, boolean left, float x, float y, long time) {}
    private static Lens lastLens;
    private static final float[] FRONT={-7.45f,-8.35f,-7.94f,-7.05f};

    static void resetLens(){lastLens=null;}

    static Vec3 beamOrigin(RenderLevelStageEvent event,Tier tier,HumanoidArm arm){
        Lens lens=lastLens;
        if(lens==null || lens.tier!=tier || lens.left!=(arm==HumanoidArm.LEFT)
            || Util.getMillis()-lens.time>200)return null;
        Vector3f ray=new Matrix4f(event.getProjectionMatrix()).mul(event.getModelViewMatrix())
            .invert().transformProject(new Vector3f(lens.x,lens.y,0));
        return ray.isFinite() && ray.lengthSquared()>1e-8f ? new Vec3(ray.normalize(.58f)) : null;
    }

    private static void projectLens(Tier tier,PoseStack pose,ItemDisplayContext context,long now) {
        var player=Minecraft.getInstance().player;
        if(player==null)return;
        boolean left=context==ItemDisplayContext.FIRST_PERSON_LEFT_HAND;
        boolean mainLeft=player.getMainArm()==HumanoidArm.LEFT;
        if((Tier.of(player.getMainHandItem())!=null ? mainLeft : !mainLeft)!=left)return;
        float x=FRONT[tier.ordinal()]-(tier==Tier.CREATIVE ? 2.93f : .44f);
        var centre=pose.last().pose().transformPosition(new Vector3f(.5f+x/16f,8.2f/16f,.5f));
        RenderSystem.getModelViewMatrix().transformPosition(centre);
        if(centre.z>=-.05f)return;
        RenderSystem.getProjectionMatrix().transformProject(centre);
        if(centre.isFinite())lastLens=new Lens(tier,left,centre.x,centre.y,now);
    }
    private GunRenderer(Minecraft mc){super(mc.getBlockEntityRenderDispatcher(),mc.getEntityModels());}

    public static void init(IEventBus bus){
        for(Tier t:Tier.values()){
            String prefix="item/"+t.name().toLowerCase(Locale.ROOT)+"_";
            PARTS.put(t,Arrays.stream(new String[]{"frame","optic","light"})
                .map(part->ModelResourceLocation.standalone(Printer.id(prefix+part))).toArray(ModelResourceLocation[]::new));
        }
        bus.addListener((ModelEvent.RegisterAdditional e)->PARTS.values().forEach(parts->{
            for(var part:parts)e.register(part);
        }));
        bus.addListener((RegisterClientExtensionsEvent e)->e.registerItem(new IClientItemExtensions(){
            private GunRenderer renderer;
            @Override public BlockEntityWithoutLevelRenderer getCustomRenderer(){
                if(renderer==null)renderer=new GunRenderer(Minecraft.getInstance());
                return renderer;
            }
        }, Printer.DEVICES.values().stream().map(s->s.get()).toArray(Item[]::new)));
    }

    @Override public void renderByItem(ItemStack stack,ItemDisplayContext context,PoseStack pose,
                                       MultiBufferSource buffers,int light,int overlay) {
        Tier tier=Tier.of(stack);
        if(tier==null)return;
        var mc=Minecraft.getInstance();
        var parts=PARTS.get(tier);
        long now=Util.getMillis();
        float amount=0;
        if(context.firstPerson()){
            float dt=now-lastFrame>350?0:(now-lastFrame)/1000f;
            if(dt==0&&now!=lastFrame)extension=0;
            lastFrame=now;
            extension=Mth.clamp(extension+dt*(Client.printing()?6:-5),0,1);
            amount=extension*extension*(3-2*extension);
        }
        float pulse=Mth.sin((now%1000)*.01256637f);
        pose.pushPose();
        pose.translate(-.12f*amount,.045f*amount,0);
        var sink=buffers.getBuffer(RenderType.entityCutoutNoCull(TextureAtlas.LOCATION_BLOCKS));
        for(int i=0;i<parts.length;i++){
            pose.pushPose();
            if(i>0&&amount>0){
                pose.translate(-amount*(.072f+.006f*pulse),8.2f/16,.5f);
                pose.mulPose(Axis.XP.rotationDegrees(amount*(15+6*pulse)));
                pose.translate(0,-8.2f/16,-.5f);
            }
            if(i==2&&amount>0){
                float k=1+amount*(.018f+.014f*pulse);
                pose.translate(0,8.2f/16,.5);pose.scale(1,k,k);pose.translate(0,-8.2f/16,-.5);
            }
            if(i==2&&context.firstPerson())projectLens(tier,pose,context,now);
            var model=mc.getModelManager().getModel(parts[i]);
            mc.getItemRenderer().renderModelLists(model,stack,
                i==2&&(amount>0||tier==Tier.CREATIVE)?LightTexture.FULL_BRIGHT:light,overlay,pose,sink);
            pose.popPose();
        }
        pose.popPose();
    }
}
