package com.vitalink.printer;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;

/** World-space pivot and rotation of a physical print. Never contains mutable JOML state. */
public record PhysicalPose(double x, double y, double z, double qx, double qy, double qz, double qw) {
    public PhysicalPose {
        double norm = qx*qx + qy*qy + qz*qz + qw*qw;
        if (!(Math.abs(x) <= 30_000_000 && Math.abs(y) <= 4096 && Math.abs(z) <= 30_000_000
                && norm >= .999 && norm <= 1.001))
            throw new IllegalArgumentException("无效的物理蓝图位置或旋转");
        double factor = 1 / Math.sqrt(norm);
        qx *= factor; qy *= factor; qz *= factor; qw *= factor;
    }

    public PhysicalPose(Vec3 center, Quaterniondc rotation) {
        this(center.x,center.y,center.z,rotation.x(),rotation.y(),rotation.z(),rotation.w());
    }

    public Vec3 center() { return new Vec3(x,y,z); }
    public Quaterniond rotation() { return new Quaterniond(qx,qy,qz,qw); }

    public static Vec3 rotate(Quaterniondc rotation, Vec3 p) {
        var v = rotation.transform(p.x,p.y,p.z,new Vector3d());
        return new Vec3(v.x,v.y,v.z);
    }
    public Vec3 apply(Vec3 point) { return center().add(rotate(rotation(),point)); }
    public Vec3 inverse(Vec3 world) { return rotate(rotation().conjugate(),world.subtract(center())); }

    public CompoundTag save() {
        var tag = new CompoundTag();
        tag.putDouble("x",x); tag.putDouble("y",y); tag.putDouble("z",z);
        tag.putDouble("qx",qx); tag.putDouble("qy",qy); tag.putDouble("qz",qz); tag.putDouble("qw",qw);
        return tag;
    }
    public static PhysicalPose read(CompoundTag tag) {
        for (var key : new String[]{"x","y","z","qx","qy","qz","qw"})
            if (!tag.contains(key,Tag.TAG_DOUBLE)) throw new IllegalArgumentException("物理姿态字段缺失 " + key);
        return new PhysicalPose(tag.getDouble("x"),tag.getDouble("y"),tag.getDouble("z"),tag.getDouble("qx"),
            tag.getDouble("qy"),tag.getDouble("qz"),tag.getDouble("qw"));
    }
}
