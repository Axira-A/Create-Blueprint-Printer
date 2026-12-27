package com.vitalink.printer.client.library;

import com.simibubi.create.AllPartialModels;
import com.simibubi.create.content.kinetics.belt.BeltBlock;
import com.simibubi.create.content.kinetics.belt.BeltPart;
import com.simibubi.create.content.kinetics.belt.BeltRenderer;
import com.simibubi.create.content.kinetics.belt.BeltSlope;
import dev.engine_room.flywheel.lib.model.baked.PartialModel;
import net.createmod.catnip.math.AngleHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/** Capture just immutable quads and frame-zero texels on the render thread.
 * No world, live block entities, atlas handles or game models are used by the raster worker. */
final class ModelCapture {
    static final int LIMIT = 4 << 20;
    record Texture(int w, int h, int[] pixels) {}
    record Face(float[] xyzuV, Texture texture, int tint, Direction side, float nx, float ny, float nz) {}
    record Shape(Face[] faces, boolean solid) {}
    final Shape[] shapes;
    private final IdentityHashMap<TextureAtlasSprite, Texture> textures = new IdentityHashMap<>();
    private final RandomSource random = RandomSource.create(42);
    private final List<Face> faces = new ArrayList<>();
    private BlockState current;
    private int count;
    int bytes;
    boolean exhausted;

    ModelCapture(int types) {
        shapes = new Shape[types];
        bytes = 8*types;
    }

    void capture(int type, BlockState state) {
        if (exhausted) return;
        var mc = Minecraft.getInstance();
        current = state;
        boolean solid = false;
        faces.clear();
        try {
            solid = state.canOcclude() && state.isSolidRender(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            var model = mc.getBlockRenderer().getBlockModel(state);
            if (model != mc.getModelManager().getMissingModel()) read(model, null);
            var key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
            if (key.getNamespace().equals("create")) mechanical(key.getPath());
            if (faces.isEmpty() && !exhausted && !state.getBlock().asItem().getDefaultInstance().isEmpty()) {
                var fallback = mc.getItemRenderer().getModel(new ItemStack(state.getBlock()), mc.level, null, 0);
                if (fallback == mc.getModelManager().getMissingModel() || !fallback.isGui3d()) return;
                read(fallback, null);
            }
        } catch (RuntimeException | LinkageError unavailable) {
            // Dynamic models may require a real block entity or connected model data.
        } finally {
            if (!faces.isEmpty()) {
                shapes[type] = new Shape(faces.toArray(Face[]::new),solid);
                count++;
                bytes += 48 + 8*faces.size();
            }
            faces.clear();
            current = null;
        }
    }

    void seal() { textures.clear(); }
    int models() { return count; }

    private void read(BakedModel model, Matrix4f transform) {
        if (model == null || exhausted) return;
        for (int i=-1;i<6;i++) {
            Direction side = i<0 ? null : Direction.from3DDataValue(i);
            random.setSeed(42);
            List<BakedQuad> quads = model.getQuads(current, side, random, ModelData.EMPTY, null);
            for (var quad : quads) {
                if (bytes > LIMIT-8192) { exhausted=true; return; }
                if (faces.size() >= 1024) return;
                var sprite = quad.getSprite();
                if (sprite == null) continue;
                var texture = textures.computeIfAbsent(sprite,this::sample);
                int[] source = quad.getVertices();
                int stride = source.length/4;
                if (stride < 6) continue;
                float[] data = new float[20];
                float du = Math.max(1e-9f,sprite.getU1()-sprite.getU0());
                float dv = Math.max(1e-9f,sprite.getV1()-sprite.getV0());
                var v = new Vector3f();
                boolean valid = true;
                for (int k=0;k<4;k++) {
                    int p=k*stride;
                    v.set(Float.intBitsToFloat(source[p]),Float.intBitsToFloat(source[p+1]),Float.intBitsToFloat(source[p+2]));
                    if (transform != null) transform.transformPosition(v);
                    if (!v.isFinite() || v.lengthSquared()>400) { valid=false;break; }
                    data[5*k]=v.x; data[5*k+1]=v.y; data[5*k+2]=v.z;
                    data[5*k+3]=(Float.intBitsToFloat(source[p+4])-sprite.getU0())/du;
                    data[5*k+4]=(Float.intBitsToFloat(source[p+5])-sprite.getV0())/dv;
                }
                if (!valid) continue;
                var dir = quad.getDirection();
                v.set(dir.getStepX(),dir.getStepY(),dir.getStepZ());
                if (transform!=null) transform.transformDirection(v).normalize();
                int tint = quad.isTinted() ? Minecraft.getInstance().getBlockColors().getColor(current,null,null,quad.getTintIndex()) : -1;
                faces.add(new Face(data,texture,tint,transform==null?side:null,v.x,v.y,v.z));
                bytes += 176;
            }
        }
    }

    private Texture sample(TextureAtlasSprite sprite) {
        int max = 32;
        int sw = sprite.contents().width(), sh = sprite.contents().height();
        int w = Math.min(sw,max), h = Math.min(sh,max);
        int[] pixels = new int[w*h];
        for(int y=0;y<h;y++)for(int x=0;x<w;x++) pixels[x+y*w]=sprite.getPixelRGBA(0,x*sw/w,y*sh/h);
        bytes += 112 + 4*pixels.length;
        return new Texture(w,h,pixels);
    }

    private void add(PartialModel part,Matrix4f transform) { read(part.get(),transform); }

    private static Matrix4f center() { return new Matrix4f().translate(.5f,.5f,.5f); }

    private Matrix4f axis() {
        var axis = current.hasProperty(BlockStateProperties.AXIS) ? current.getValue(BlockStateProperties.AXIS)
            : current.hasProperty(BlockStateProperties.HORIZONTAL_AXIS) ? current.getValue(BlockStateProperties.HORIZONTAL_AXIS)
            : current.hasProperty(BlockStateProperties.FACING) ? current.getValue(BlockStateProperties.FACING).getAxis() : Direction.Axis.Y;
        var transform = center();
        if (axis == Direction.Axis.X) transform.rotateZ((float)(Math.PI*.5));
        if (axis == Direction.Axis.Z) transform.rotateX((float)(Math.PI*.5));
        return transform.translate(-.5f,-.5f,-.5f);
    }

    private void mechanical(String id) {
        switch(id) {
            case "mechanical_arm" -> {
                // Create's native part origins are the pivots. A folded resting
                // pose keeps the arm recognizable without constructing a live BE.
                Matrix4f arm = center();
                var ceiling = current.getBlock().getStateDefinition().getProperty("ceiling");
                if (ceiling != null && current.getValue(ceiling).equals(Boolean.TRUE)) arm.rotateX((float)Math.PI);
                add(AllPartialModels.ARM_COG, new Matrix4f(arm).translate(-.5f,-.5f,-.5f));
                arm.translate(0,.25f,0).rotateY(-.38f);
                add(AllPartialModels.ARM_BASE,arm);
                arm.translate(0,.125f,0).rotateX(1.98f);
                add(AllPartialModels.ARM_LOWER_BODY,arm);
                arm.translate(0,0,-14f/16f).rotateX(-2.34f);
                add(AllPartialModels.ARM_UPPER_BODY,arm);
                arm.translate(0,0,-15f/16f).rotateX(-.62f);
                add(AllPartialModels.ARM_CLAW_BASE,arm);
                add(AllPartialModels.ARM_CLAW_GRIP_LOWER,new Matrix4f(arm).translate(0,-.0625f,-.375f));
                add(AllPartialModels.ARM_CLAW_GRIP_UPPER,new Matrix4f(arm).translate(0,.0625f,-.375f));
            }
            case "belt" -> belt();
            case "shaft" -> { if (faces.isEmpty()) add(AllPartialModels.SHAFT,axis()); }
            case "cogwheel" -> {
                faces.clear();
                add(AllPartialModels.COGWHEEL,axis());
            }
            case "large_cogwheel" -> {
                // The item fallback always faces upwards. Use the same axis-aligned
                // tooth and shaft partials as Create's kinetic renderer.
                faces.clear();
                add(AllPartialModels.SHAFTLESS_LARGE_COGWHEEL,axis());
                add(AllPartialModels.COGWHEEL_SHAFT,axis());
            }
            case "water_wheel", "large_water_wheel" -> {
                faces.clear();
                var wheel = com.simibubi.create.content.kinetics.waterwheel.WaterWheelRenderer.generateModel(
                    new com.simibubi.create.content.kinetics.waterwheel.WaterWheelRenderer.ModelKey(
                        id.equals("large_water_wheel"),current,net.minecraft.world.level.block.Blocks.SPRUCE_PLANKS.defaultBlockState()));
                read(wheel, axis());
            }
            case "andesite_encased_cogwheel", "brass_encased_cogwheel" -> add(AllPartialModels.SHAFTLESS_COGWHEEL,axis());
            case "andesite_encased_large_cogwheel", "brass_encased_large_cogwheel" -> add(AllPartialModels.SHAFTLESS_LARGE_COGWHEEL,axis());
            case "mechanical_mixer" -> {
                add(AllPartialModels.SHAFTLESS_COGWHEEL,new Matrix4f());
                add(AllPartialModels.MECHANICAL_MIXER_HEAD,new Matrix4f());
                add(AllPartialModels.MECHANICAL_MIXER_POLE,new Matrix4f());
            }
            case "mechanical_press" -> add(AllPartialModels.MECHANICAL_PRESS_HEAD,new Matrix4f());
            case "millstone" -> add(AllPartialModels.MILLSTONE_COG,new Matrix4f());
            case "encased_fan" -> add(AllPartialModels.ENCASED_FAN_INNER,axis());
            case "mechanical_pump" -> add(AllPartialModels.MECHANICAL_PUMP_COG,axis());
        }
    }

    private void belt() {
        var facing = current.getValue(BeltBlock.HORIZONTAL_FACING);
        var slope = current.getValue(BeltBlock.SLOPE);
        var part = current.getValue(BeltBlock.PART);
        boolean up=slope==BeltSlope.UPWARD, down=slope==BeltSlope.DOWNWARD, sideways=slope==BeltSlope.SIDEWAYS;
        boolean reverse=down || slope==BeltSlope.VERTICAL && facing.getAxisDirection()==Direction.AxisDirection.POSITIVE;
        boolean start=part==(reverse?BeltPart.END:BeltPart.START), end=part==(reverse?BeltPart.START:BeltPart.END);
        var matrix = center().rotateY((float)Math.toRadians(AngleHelper.horizontalAngle(facing)+(up?180:0)+(sideways?270:0)))
            .rotateZ(sideways?(float)Math.PI/2:0)
            .rotateX(!up && !down && slope!=BeltSlope.HORIZONTAL?(float)Math.PI/2:0)
            .translate(-.5f,-.5f,-.5f);
        add(BeltRenderer.getBeltPartial(up||down,start,end,false),matrix);
        if (!up && !down) add(BeltRenderer.getBeltPartial(false,start,end,true),matrix);
        if (part != BeltPart.MIDDLE) {
            var dir = sideways ? Direction.UP : facing.getClockWise();
            var pulley = center();
            if (dir.getAxis() == Direction.Axis.X) pulley.rotateY((float)Math.PI/2);
            if (dir.getAxis() == Direction.Axis.Y) pulley.rotateX((float)Math.PI/2);
            add(AllPartialModels.BELT_PULLEY,pulley.rotateX((float)Math.PI/2).translate(-.5f,-.5f,-.5f));
        }
    }
}
