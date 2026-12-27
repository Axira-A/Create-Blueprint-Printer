package com.vitalink.printer.client;

import com.vitalink.printer.Wire;
import com.vitalink.printer.PhysicalPose;
import com.vitalink.printer.PhysicalBlueprint;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/** The wire anchor denotes the block at local (0,0,0). Reflect and turn around its centre. */
record Placement(BlockPos anchor, Rotation rotation, Mirror mirror, PhysicalPose physical, PhysicalBlueprint.Part part) {
    Placement(BlockPos anchor,Rotation rotation,Mirror mirror){this(anchor,rotation,mirror,null,null);}
    Placement physical(PhysicalPose p){return new Placement(anchor,rotation,mirror,p,null);}
    Placement part(PhysicalBlueprint.Part p){return new Placement(anchor,rotation,mirror,physical,p);}
    Placement(Wire.State state) {
        this(state.anchor(), state.rotation(), state.mirror(),state.pose(),null);
    }

    private Direction basis(Direction positive) {
        return rotation.rotate(mirror.mirror(positive));
    }

    BlockPos block(BlockPos local) {
        if(physical!=null)return BlockPos.containing(world(local.getCenter()));
        return StructureTemplate.transform(local, mirror, rotation, BlockPos.ZERO).offset(anchor);
    }

    Vec3 world(Vec3 local) {
        if(physical!=null)return physical.apply(part==null ? local : part.local(local));
        Direction x = basis(Direction.EAST);
        Direction z = basis(Direction.SOUTH);
        double dx = local.x - .5, dz = local.z - .5;
        return new Vec3(anchor.getX() + .5 + dx * x.getStepX() + dz * z.getStepX(),
            anchor.getY() + local.y, anchor.getZ() + .5 + dx * x.getStepZ() + dz * z.getStepZ());
    }

    Vec3 local(Vec3 world) {
        if(physical!=null){
            var pos=physical.inverse(world);
            return part==null?pos:part.unproject(pos);
        }
        Direction x = basis(Direction.EAST);
        Direction z = basis(Direction.SOUTH);
        double dx = world.x - anchor.getX() - .5, dz = world.z - anchor.getZ() - .5;
        return new Vec3(.5 + dx * x.getStepX() + dz * x.getStepZ(),
            world.y - anchor.getY(), .5 + dx * z.getStepX() + dz * z.getStepZ());
    }

    AABB world(AABB box) {
        if(physical!=null) {
            var centre=world(box.getCenter());
            var q=physical.rotation();
            if(part!=null)q.mul(part.rotation());
            var m=new org.joml.Matrix3d().rotation(q);
            double x=box.getXsize()*.5,y=box.getYsize()*.5,z=box.getZsize()*.5;
            return new AABB(centre,centre).inflate(
                Math.abs(m.m00)*x+Math.abs(m.m10)*y+Math.abs(m.m20)*z,
                Math.abs(m.m01)*x+Math.abs(m.m11)*y+Math.abs(m.m21)*z,
                Math.abs(m.m02)*x+Math.abs(m.m12)*y+Math.abs(m.m22)*z);
        }
        return new AABB(world(new Vec3(box.minX, box.minY, box.minZ)), world(new Vec3(box.maxX, box.maxY, box.maxZ)));
    }

    Matrix4f matrix(Matrix4f view, Vec3 camera) {
        if(physical!=null) {
            var origin=world(Vec3.ZERO).subtract(camera);
            var rotation=physical.rotation();
            if(part!=null)rotation.mul(part.rotation());
            return new Matrix4f(view).translate((float)origin.x,(float)origin.y,(float)origin.z)
                .rotate(new org.joml.Quaternionf(rotation));
        }
        Direction x = basis(Direction.EAST);
        Direction z = basis(Direction.SOUTH);
        Vec3 origin = world(Vec3.ZERO).subtract(camera);
        Matrix4f model = new Matrix4f().m00(x.getStepX()).m02(x.getStepZ()).m20(z.getStepX()).m22(z.getStepZ())
            .setTranslation((float) origin.x, (float) origin.y, (float) origin.z);
        return new Matrix4f(view).mul(model);
    }

    Placement at(BlockPos pos) {
        return new Placement(pos, rotation, mirror);
    }

    Placement turn(boolean clockwise) {
        return new Placement(anchor, rotation.getRotated(clockwise ? Rotation.CLOCKWISE_90 : Rotation.COUNTERCLOCKWISE_90), mirror);
    }

    Placement flip(Direction.Axis worldAxis) {
        boolean reflectX = basis(Direction.EAST).getAxis() == worldAxis;
        Mirror axis = reflectX ? Mirror.FRONT_BACK : Mirror.LEFT_RIGHT;
        if (mirror == Mirror.NONE) return new Placement(anchor, rotation, axis);
        return new Placement(anchor, mirror == axis ? rotation : rotation.getRotated(Rotation.CLOCKWISE_180), Mirror.NONE);
    }
}
