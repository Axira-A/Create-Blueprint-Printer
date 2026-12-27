package com.vitalink.printer.client;

import com.simibubi.create.AllKeys;
import com.simibubi.create.content.schematics.client.tools.ToolType;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.PhysicalPose;
import org.joml.Quaterniond;
import com.vitalink.printer.Tier;
import com.vitalink.printer.Wire;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.glfw.GLFW;

import static com.vitalink.printer.client.Lang.tr;

/** One local draft. The only shared object is the immutable cached blueprint.
 * Selecting the Deploy tool never moves a fixed draft until the explicit click. */
final class Preview {
    private static final ToolType[] TOOLS = {ToolType.MOVE, ToolType.MOVE_Y, ToolType.DEPLOY,
            ToolType.ROTATE, ToolType.FLIP, ToolType.PRINT};
    private static final String[] CN = {"移动", "高度", "部署", "旋转", "镜像", "打印", "取消"};
    private static final String[] EN = {"Move", "Height", "Deploy", "Rotate", "Mirror", "Print", "Cancel"};
    static final int PRINT = 5, CANCEL = 6;

    Blueprint blueprint;
    UUID quote;
    String pendingVariant;
    int fetchAttempts;
    // A dimension key has no reference back to the level or its chunks.
    final net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension;
    boolean here() {
        var world=Minecraft.getInstance().level;
        return world!=null && world.dimension().equals(dimension);
    }
    private static final int[] BODY_TOOLS={2,1,3,PRINT,CANCEL};
    private double snap,dragRemainder;
    boolean physical(){return blueprint.physical()!=null;}
    boolean rotating(){return physical()&&positioned&&selection==3&&request==null;}
    private static double sensitivity(boolean rotation) {
        if(net.neoforged.fml.ModList.get().isLoaded("simulated")) {
            try{return Staff.value(rotation);}catch(LinkageError|RuntimeException ignored){}
        }
        return rotation?.35:.6;
    }
    private static final class Staff {
        private static double value(boolean rotation){
            var cfg=dev.simulated_team.simulated.service.SimConfigService.INSTANCE.client().itemConfig;
            return rotation?cfg.physicsStaffRotateSensitivity.get():cfg.physicsStaffScrollSensitivity.get();
        }
    }
    private void setPivot(Vec3 target,Rotation rot,Quaterniond q){
        var data=blueprint.physical();
        if(Math.abs(target.x)>29999999||Math.abs(target.z)>29999999||Math.abs(target.y)>3072)return;
        PhysicalPose base=data.pose(BlockPos.ZERO,rot);
        Vec3 delta=target.subtract(base.center());
        BlockPos anchor=BlockPos.containing(delta.add(.5,.5,.5));
        pose=new Placement(anchor,rot,Mirror.NONE).physical(data.mixed()?data.pose(anchor,rot):new PhysicalPose(target,q));
    }
    void rotate(double dx,double dy){
        if(!Double.isFinite(dx)||!Double.isFinite(dy)||pose.physical()==null)return;
        var data=blueprint.physical();
        var pos=pose.physical().center();
        double speed=sensitivity(true);
        if(data.mixed()){
            snap+=dx*speed;
            if(Math.abs(snap)<45)return;
            int steps=(int)Math.round(snap/90);
            snap-=steps*90;
            var rot=Rotation.values()[Math.floorMod(pose.rotation().ordinal()-steps,4)];
            setPivot(pos,rot,null);
        }else{
            var q=pose.physical().rotation().rotateLocalY(Math.toRadians(dx)*speed);
            var axis=Vec3.directionFromRotation(0,Minecraft.getInstance().player.getYRot()-90);
            q.premul(new Quaterniond().rotationAxis(Math.toRadians(-dy)*speed,axis.x,axis.y,axis.z)).normalize();
            setPivot(pos,pose.rotation(),q);
        }
        adjusted=true;
    }
    private void drag(int step,int range){
        var mc=Minecraft.getInstance();
        var pos=pose.physical().center();
        var eye=mc.player.getEyePosition();
        double d=eye.distanceTo(pos);
        boolean fast=mc.options.keySprint.getKey().equals(AllKeys.CTRL_MODIFIER.getKeybind().getKey())
            ?mc.options.keyShift.isDown():mc.options.keySprint.isDown();
        double shift=step*sensitivity(false)*Mth.clamp(Math.sqrt(d/10),1,5)*(fast?4:1);
        if(blueprint.physical().mixed()){
            dragRemainder+=shift;
            shift=Math.copySign(Math.floor(Math.abs(dragRemainder)),dragRemainder);
            dragRemainder-=shift;
        }
        double move=Mth.clamp(d+shift,2,Math.min(128,range))-d;
        setPivot(pos.add(mc.player.getLookAngle().scale(move)),pose.rotation(),pose.physical().rotation());
        adjusted=true;
    }
    final List<BlockPos> conflicts = new ArrayList<>();
    Placement pose = new Placement(BlockPos.ZERO, Rotation.NONE, Mirror.NONE);
    int selection;
    int distance = 8, cursor;
    boolean positioned;
    boolean adjusted;
    UUID request, server;
    long submitted;
    BlockPos centre;
    Direction face;

    Preview(Blueprint bp, Tier tier) {
        blueprint = bp;
        dimension = Minecraft.getInstance().level.dimension();
        tick(tier);
    }

    void tick(Tier tier) {
        var mc = Minecraft.getInstance();
        var player = mc.player;
        if (!positioned) {
            var ray = player.pick(tier.range(), 1f, false);
            if (!Client.adjusting() && ray instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK)
                centre = hit.getBlockPos().relative(hit.getDirection());
            else centre = BlockPos.containing(player.getEyePosition().add(
                player.getLookAngle().scale(Math.min(tier.range(), distance))));
            recenter(pose);
        }
        if(physical())return;
        // Probe just the active draft. Idle copies share their mesh and do not scan.
        if (cursor >= blueprint.cells().size()) {
            conflicts.clear();
            cursor = 0;
        }
        int end = Math.min(cursor + 192, blueprint.cells().size());
        for (; cursor < end && conflicts.size() < 24; cursor++) {
            BlockPos p = pose.block(blueprint.cells().get(cursor).pos());
            if (mc.level.isOutsideBuildHeight(p) || mc.level.isLoaded(p) && !mc.level.getBlockState(p).isAir())
                conflicts.add(p);
        }
        if (conflicts.size() == 24) cursor = blueprint.cells().size();
    }

    private Direction horizontal() {
        return face != null && face.getAxis().isHorizontal() ? face : Minecraft.getInstance().player.getDirection().getOpposite();
    }

    private void recenter(Placement next) {
        if(physical()){
            var data=blueprint.physical();
            var q=pose.physical()==null?new Quaterniond():pose.physical().rotation();
            var box=data.bounds(new PhysicalPose(Vec3.ZERO,q));
            setPivot(centre.getCenter().add(0,-.5-box.minY,0),next.rotation(),q);
            return;
        }
        Vec3 half = new Vec3(blueprint.size().getX() * .5, 0, blueprint.size().getZ() * .5);
        BlockPos origin = BlockPos.containing(next.at(BlockPos.ZERO).world(half));
        Placement moved = next.at(centre.subtract(origin));
        if (!pose.equals(moved)) {
            pose = moved;
            conflicts.clear();
            cursor = 0;
        }
    }

    void scroll(int step, int range) {
        if (request != null) return;
        if (Client.menuDown()) {
            if (positioned) {
                if(physical()){
                    int index=0;
                    while(index<BODY_TOOLS.length-1 && BODY_TOOLS[index]!=selection)index++;
                    selection=BODY_TOOLS[Math.floorMod(index-step,BODY_TOOLS.length)];
                    snap=dragRemainder=0;
                }else selection = Math.floorMod(selection - step, CN.length);
                adjusted = false;
            }
            return;
        }
        if (!Client.adjusting()) return;
        if (!positioned) {
            distance = Mth.clamp(distance + step, 1, range);
            return;
        }
        if(physical()){
            if(selection==1)drag(step,range);
            return;
        }
        Placement next = pose;
        switch (selection) {
            case 0 -> centre = centre.relative(horizontal(), -step);
            case 1 -> centre = centre.above(step);
            case 3 -> next = pose.turn(step > 0);
            case 4 -> next = pose.flip(horizontal().getAxis());
            default -> { return; }
        }
        adjusted = true;
        recenter(next);
    }

    void use() {
        if (request != null) return;
        if (Minecraft.getInstance().player.isShiftKeyDown()) {
            Minecraft.getInstance().setScreen(new Coordinates());
            return;
        }
        if (!positioned) {
            positioned = true;
            selection = physical()?2:0;
            Client.placed(this);
            return;
        }
        switch (selection) {
            case 2 -> {
                Client.follow(this);
                positioned = false;
                selection = 0;
            }
            case CANCEL -> Client.cancelPreview();
            case PRINT -> submit();
            default -> {
                if (!adjusted && selection == 4) recenter(pose.flip(horizontal().getAxis()));
                if (!physical() && !adjusted && selection == 3) recenter(pose.turn(true));
                selection = PRINT;
            }
        }
        adjusted = false;
    }

    boolean submit() {
        if (Wire.uploading() || pendingVariant != null || request!=null || !positioned) return false;
        request = UUID.randomUUID();
        quote=null;
        submitted = net.minecraft.Util.getMillis();
        Wire.upload(blueprint, new Wire.Action("POSITION",request,blueprint.hash(),pose.anchor(),
            pose.rotation(),pose.mirror(),0,pose.physical()));
        return true;
    }

    void release() {
        request = server = null;
        selection = PRINT;
    }

    void hud(GuiGraphics g) {
        if (!positioned || request != null) return;
        var font = Minecraft.getInstance().font;
        int mid = g.guiWidth()/2;
        int step = Math.min(40, (g.guiWidth() - 18) / 7);
        int y = g.guiHeight() - 101;
        int count=physical()?BODY_TOOLS.length:CN.length;
        for (int n=0;n<count;n++) {
            int i=physical()?BODY_TOOLS[n]:n;
            boolean active = i == selection;
            int x = mid + (n-count/2)*step;
            int py = y - (active ? 3 : 0);
            if (active) {
                g.fill(x-12, py-4, x+12, py+20, 0xD830251D);
                g.fill(x-11, py-3, x+11, py+19, 0xFFDFAC55);
                g.fill(x-10, py-2, x+10, py+18, 0xEA473328);
            }
            if (i < TOOLS.length) TOOLS[i].getIcon().render(g, x-8, py);
            else {
                g.flush();
                com.mojang.blaze3d.systems.RenderSystem.enableBlend();
                g.blit(com.vitalink.printer.Printer.id("textures/gui/cancel.png"), x-8, py, 0, 0, 16, 16, 16, 16);
            }
            g.drawCenteredString(font, physical()&&i==1?tr("距离","Distance"):tr(CN[i], EN[i]), x, y+21, active ? 0xFFFFD77B : 0xFFEEEEEE);
        }
    }

    private final class Coordinates extends Screen {
        private final EditBox[] fields = new EditBox[3];
        private boolean invalid;

        Coordinates() { super(Component.literal(tr("精确定位 · 原点", "Position · anchor"))); }

        @Override protected void init() {
            int[] values = {pose.anchor().getX(), pose.anchor().getY(), pose.anchor().getZ()};
            for (int i = 0; i < fields.length; i++) {
                EditBox field = new EditBox(font, width / 2 - 128 + 88 * i, height / 2 - 9, 80, 18,
                    Component.literal("XYZ".substring(i, i + 1)));
                field.setMaxLength(10);
                field.setValue(Integer.toString(values[i]));
                field.setFilter(s -> s.matches("-?[0-9]*"));
                fields[i] = addRenderableWidget(field);
            }
            setInitialFocus(fields[0]);
            addRenderableWidget(Button.builder(Component.literal(tr("应用", "Apply")), btn -> apply())
                .bounds(width / 2 - 54, height / 2 + 18, 108, 20).build());
        }

        private void apply() {
            try {
                BlockPos pos = new BlockPos(Integer.parseInt(fields[0].getValue()), Integer.parseInt(fields[1].getValue()),
                    Integer.parseInt(fields[2].getValue()));
                if (!minecraft.level.getWorldBorder().isWithinBounds(pos) || minecraft.level.isOutsideBuildHeight(pos)) {
                    invalid = true;
                    return;
                }
                var delta=pos.subtract(pose.anchor());
                centre = centre.offset(delta);
                if(physical())setPivot(pose.physical().center().add(Vec3.atLowerCornerOf(delta)),pose.rotation(),pose.physical().rotation());
                else recenter(pose);
                positioned = true;
                selection = physical()?2:0;
                Client.placed(Preview.this);
                onClose();
            } catch (NumberFormatException error) {
                invalid = true;
            }
        }

        @Override public boolean keyPressed(int key, int scan, int mods) {
            if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
                apply();
                return true;
            }
            return super.keyPressed(key, scan, mods);
        }

        @Override public void render(GuiGraphics g, int x, int y, float partial) {
            super.render(g, x, y, partial);
            g.drawCenteredString(font, title, width / 2, height / 2 - 43, 0xFF8FEEFF);
            for (int i = 0; i < fields.length; i++)
                g.drawString(font, "XYZ".substring(i, i + 1), fields[i].getX(), height / 2 - 22, 0xFFFFD598);
            if (invalid) g.drawCenteredString(font, tr("无效坐标", "Invalid coordinates"), width / 2, height / 2 + 48, 0xFFFF7766);
        }

        @Override public boolean isPauseScreen() { return false; }
    }
}
