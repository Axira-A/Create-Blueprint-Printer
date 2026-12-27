package com.vitalink.printer;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;

import java.util.*;

/**
 * Cells occupy disjoint ranges on a private integer lattice so a door or belt in
 * one body can never be grouped with cells in another. Geometry is continuous:
 * each local frame is transformed separately, then rotated about the common pivot.
 * Only the static part of a mixed schematic is aligned to the world's grid.
 */
public final class PhysicalBlueprint {
    public static final int MAX_PARTS = 64, MAX_GLUE = 4096, MAX_JOINTS = 1024;
    public record Part(int first, int end, BlockPos origin, BlockPos size, Vec3 offset,
                       Quaterniond rotation, boolean ground) {
        public Part {
            if (first < 0 || end <= first || end > 524288 || !validSize(size)
                    || origin.getY() != 0 || origin.getZ() != 0 || origin.getX() < 0
                    || !(offset.lengthSqr() <= 4_000_000) || !(Math.abs(1-rotation.lengthSquared()) < .001)
                    || ground && (first != 0 || Math.abs(rotation.w) < .99999999999))
                throw new IllegalArgumentException("无效的物理子结构");
            rotation = ground ? new Quaterniond() : new Quaterniond(rotation).normalize();
        }
        @Override public Quaterniond rotation() { return new Quaterniond(rotation); }
        public AABB localBounds() {
            Vec3 min = Vec3.atLowerCornerOf(origin);
            return new AABB(min,min.add(Vec3.atLowerCornerOf(size)));
        }
        public boolean contains(BlockPos p) {
            int x = p.getX() - origin.getX();
            return x >= 0 && x < size.getX() && p.getY() >= 0 && p.getY() < size.getY()
                && p.getZ() >= 0 && p.getZ() < size.getZ();
        }
        public Vec3 local(Vec3 point) {
            return offset.add(PhysicalPose.rotate(rotation,point.subtract(Vec3.atLowerCornerOf(origin))));
        }
        public Vec3 unproject(Vec3 point) {
            return Vec3.atLowerCornerOf(origin).add(PhysicalPose.rotate(rotation().conjugate(),point.subtract(offset)));
        }
    }
    /** Endpoints always identify cells in this file, never live-world positions or entity IDs. */
    public record Joint(BlockPos bearing, BlockPos plate, boolean docking) {
        public Joint(BlockPos bearing,BlockPos plate) {this(bearing,plate,false);}
    }
    public record Glue(int part, AABB box, boolean honey) {}
    public enum Mode { FIXED, BEARING, FREE }
    public record Constraint(int a, int b, Mode mode, Vec3 first, Vec3 second, Quaterniond relative, Vec3 axisA, Vec3 axisB) {
        public Constraint {
            if (a==b || !(Math.abs(relative.lengthSquared()-1)<.001) || mode==Mode.BEARING
                    && !(Math.abs(axisA.lengthSqr()-1)<.001 && Math.abs(axisB.lengthSqr()-1)<.001))
                throw new IllegalArgumentException("无效物理约束");
            relative=new Quaterniond(relative).normalize();
        }
        @Override public Quaterniond relative() {return new Quaterniond(relative);}
    }

    private final List<Part> parts;
    private final List<Glue> glue;
    private final List<Joint> joints;
    private final List<Constraint> constraints;
    private final AABB bounds;
    private final BlockPos size;
    private final String format;
    private final String unsupported;

    static boolean validSize(BlockPos s) {
        return s.getX()>0 && s.getY()>0 && s.getZ()>0 && s.getX()<=1024 && s.getY()<=1024 && s.getZ()<=1024
            && (long)s.getX()*s.getY()*s.getZ() <= 67108864;
    }

    PhysicalBlueprint(String format, List<Part> frames, List<Glue> glue, List<Joint> joints, List<Constraint> constraints, String unsupported) {
        this.format = format;
        this.unsupported = unsupported;
        this.parts = List.copyOf(frames);
        this.glue = List.copyOf(glue);
        this.joints = List.copyOf(joints);
        this.constraints = List.copyOf(constraints);
        if (parts.isEmpty() || parts.size()>MAX_PARTS || parts.size()==1 && mixed()
                || glue.size()>MAX_GLUE || joints.size()+constraints.size()>MAX_JOINTS)
            throw new IllegalArgumentException("物理结构数量无效或过大");
        int first = 0, x = 0;
        long volume = 0;
        for (Part part : parts) {
            if (part.first != first || part.origin.getX()!=x) throw new IllegalArgumentException("物理子结构范围不连续");
            first = part.end;
            x += part.size.getX() + 16;
            volume += (long)part.size.getX() * part.size.getY() * part.size.getZ();
        }
        bounds = enclosing(parts,null);
        size = new BlockPos((int)Math.ceil(bounds.getXsize()-1e-8),(int)Math.ceil(bounds.getYsize()-1e-8),
            (int)Math.ceil(bounds.getZsize()-1e-8));
        if (volume>67108864L || !validSize(size) || !(bounds.getCenter().lengthSqr()<1e-8))
            throw new IllegalArgumentException("物理结构超限或中心位置无效");
        long staticVolume=0;
        for (Glue g : glue) {
            var s = parts.get(g.part).size;
            AABB b = g.box;
            if (!(b.minX>=0 && b.minY>=0 && b.minZ>=0 && b.maxX<=s.getX() && b.maxY<=s.getY()
                    && b.maxZ<=s.getZ() && b.getXsize()>0 && b.getYsize()>0 && b.getZsize()>0))
                throw new IllegalArgumentException("胶水区域超出子结构");
            if (parts.get(g.part).ground && (staticVolume+=(long)(b.getXsize()*b.getYsize()*b.getZsize()))>65536)
                throw new IllegalArgumentException("地基胶水区域过大");
        }
        var endpoints = new HashSet<BlockPos>();
        for (Joint j : joints) {
            Part a = partAt(j.bearing), b = partAt(j.plate);
            if (a==null || b==null || a==b || !endpoints.add(j.bearing) || !endpoints.add(j.plate)
                    || a.local(j.bearing.getCenter()).distanceToSqr(b.local(j.plate.getCenter())) > (j.docking?16:1))
                throw new IllegalArgumentException("无效的物理连接端点");
        }
        for (Constraint c:constraints) {
            var a=parts.get(c.a); var b=parts.get(c.b);
            if (a.ground || b.ground || !validEndpoint(a,c.first) || !validEndpoint(b,c.second)
                    || a.offset.add(PhysicalPose.rotate(a.rotation,c.first))
                        .distanceToSqr(b.offset.add(PhysicalPose.rotate(b.rotation,c.second)))>.25)
                throw new IllegalArgumentException("物理约束锚点不重合或超限");
            if (c.mode==Mode.FIXED && Math.abs(new Quaterniond(a.rotation).mul(c.relative).dot(b.rotation))<.995
                    || c.mode==Mode.BEARING && Math.abs(PhysicalPose.rotate(a.rotation,c.axisA)
                        .dot(PhysicalPose.rotate(b.rotation,c.axisB)))<.99)
                throw new IllegalArgumentException("物理约束方向与子结构不一致");
        }
    }
    private static boolean validEndpoint(Part p,Vec3 point) {
        return new AABB(Vec3.ZERO,Vec3.atLowerCornerOf(p.size)).inflate(64).contains(point);
    }

    public List<Part> parts() { return parts; }
    public List<Glue> glue() { return glue; }
    public List<Joint> joints() { return joints; }
    public List<Constraint> constraints() { return constraints; }
    public String format() { return format; }
    public String unsupported() { return unsupported; }
    public BlockPos size() { return size; }
    public AABB localBounds() { return bounds; }
    public boolean mixed() { return parts.getFirst().ground; }
    public AABB bounds(PhysicalPose pose) { return enclosing(parts,pose); }
    public Vec3 world(Part part,PhysicalPose pose,Vec3 point) { return pose.apply(part.local(point)); }
    public Vec3 unproject(Part part,PhysicalPose pose,Vec3 point) { return part.unproject(pose.inverse(point)); }
    public Part partAt(BlockPos cell) {
        int lo=0, hi=parts.size();
        while (hi-lo>1) {
            int mid=(lo+hi)>>>1;
            if (parts.get(mid).origin.getX()<=cell.getX()) lo=mid; else hi=mid;
        }
        Part p=parts.get(lo);
        return p.contains(cell)?p:null;
    }

    public PhysicalPose pose(BlockPos anchor, Rotation rotation) {
        var q = new Quaterniond().rotationY(-rotation.ordinal()*Math.PI/2);
        Vec3 start = mixed() ? parts.getFirst().offset : bounds.getMinPosition();
        return new PhysicalPose(anchor.getCenter().subtract(PhysicalPose.rotate(q,start.add(.5,.5,.5))),q);
    }

    static AABB enclosing(List<Part> parts, PhysicalPose pose) {
        AABB result = null;
        for (Part p : parts) {
            Vec3 pos = pose == null ? p.offset : pose.apply(p.offset);
            Quaterniond q = pose == null ? p.rotation : pose.rotation().mul(p.rotation);
            for (int i=0; i<8; i++) {
                var corner = new Vec3((i&1)==0 ? 0 : p.size.getX(), (i&2)==0 ? 0 : p.size.getY(),
                    (i&4)==0 ? 0 : p.size.getZ());
                var v = pos.add(PhysicalPose.rotate(q,corner));
                var point = new AABB(v,v);
                result = result==null ? point : result.minmax(point);
            }
        }
        return Objects.requireNonNull(result);
    }

    public CompoundTag visualTag() {
        var root = new CompoundTag();
        root.putString("format",format);
        var list = new ListTag();
        for (Part p : parts) {
            var t = new PhysicalPose(p.offset,p.rotation).save();
            t.putInt("end",p.end);
            t.put("size",NbtUtils.writeBlockPos(p.size));
            t.putBoolean("ground",p.ground);
            list.add(t);
        }
        root.put("parts",list);
        return root;
    }

    public CompoundTag saveTag() {
        var root = visualTag();
        if (!unsupported.isEmpty()) root.putString("unsupported",unsupported);
        var boxes = new ListTag();
        for (Glue g : glue) {
            var t = new CompoundTag();
            t.putInt("part",g.part);
            t.putBoolean("honey",g.honey);
            t.put("from",NbtUtils.writeBlockPos(BlockPos.containing(g.box.minX,g.box.minY,g.box.minZ)));
            t.put("to",NbtUtils.writeBlockPos(BlockPos.containing(g.box.maxX,g.box.maxY,g.box.maxZ)));
            boxes.add(t);
        }
        root.put("glue",boxes);
        var links = new ListTag();
        for (Joint j : joints) {
            var t = new CompoundTag();
            t.put("bearing",NbtUtils.writeBlockPos(j.bearing));
            t.put("plate",NbtUtils.writeBlockPos(j.plate));
            if (j.docking) t.putBoolean("docking",true);
            links.add(t);
        }
        root.put("joints",links);
        var records=new ListTag();
        for (var c:constraints) {
            var t=new PhysicalPose(c.first,c.relative).save();
            t.putInt("a",c.a); t.putInt("b",c.b); t.putString("mode",c.mode.name());
            t.put("second",new PhysicalPose(c.second,new Quaterniond()).save());
            if (c.mode==Mode.BEARING) {
                t.put("axisA",new PhysicalPose(c.axisA,new Quaterniond()).save());
                t.put("axisB",new PhysicalPose(c.axisB,new Quaterniond()).save());
            }
            records.add(t);
        }
        root.put("constraints",records);
        return root;
    }

    public static PhysicalBlueprint readVisual(CompoundTag tag,int count) { return read(tag,count,true); }

    static PhysicalBlueprint read(CompoundTag tag,int count,boolean visual) {
        var entries = tag.getList("parts",Tag.TAG_COMPOUND);
        if (entries.size()>MAX_PARTS) throw new IllegalArgumentException("过多的物理子结构");
        var parts = new ArrayList<Part>();
        int first=0, x=0;
        for (var entry : entries) {
            var t = (CompoundTag)entry;
            var transform = PhysicalPose.read(t);
            var size = NbtUtils.readBlockPos(t,"size").orElseThrow();
            var p = new Part(first,t.getInt("end"),new BlockPos(x,0,0),size,transform.center(),transform.rotation(),t.getBoolean("ground"));
            parts.add(p);
            first = p.end;
            x += size.getX()+16;
        }
        if (first!=count) throw new IllegalArgumentException("物理蓝图方块数量不匹配");
        var boxes = new ArrayList<Glue>();
        var links = new ArrayList<Joint>();
        var constraints = new ArrayList<Constraint>();
        if (!visual) {
            var g = tag.getList("glue",Tag.TAG_COMPOUND);
            var l = tag.getList("joints",Tag.TAG_COMPOUND);
            if (g.size()>MAX_GLUE || l.size()>MAX_JOINTS) throw new IllegalArgumentException("过多的物理连接");
            for (var entry : g) {
                var t = (CompoundTag)entry;
                boxes.add(new Glue(t.getInt("part"),new AABB(
                    Vec3.atLowerCornerOf(NbtUtils.readBlockPos(t,"from").orElseThrow()),
                    Vec3.atLowerCornerOf(NbtUtils.readBlockPos(t,"to").orElseThrow())),t.getBoolean("honey")));
            }
            for (var entry : l) {
                var t = (CompoundTag)entry;
                links.add(new Joint(NbtUtils.readBlockPos(t,"bearing").orElseThrow(),NbtUtils.readBlockPos(t,"plate").orElseThrow(),t.getBoolean("docking")));
            }
            var records=tag.getList("constraints",Tag.TAG_COMPOUND);
            if (records.size()>MAX_JOINTS) throw new IllegalArgumentException("过多的物理约束");
            for (var entry:records) {
                var t=(CompoundTag)entry;
                var startPose=PhysicalPose.read(t);
                var mode=Mode.valueOf(t.getString("mode"));
                constraints.add(new Constraint(t.getInt("a"),t.getInt("b"),mode,startPose.center(),
                    PhysicalPose.read(t.getCompound("second")).center(),startPose.rotation(),
                    mode==Mode.BEARING?PhysicalPose.read(t.getCompound("axisA")).center():Vec3.ZERO,
                    mode==Mode.BEARING?PhysicalPose.read(t.getCompound("axisB")).center():Vec3.ZERO));
            }
        }
        return new PhysicalBlueprint(Blueprint.safeName(tag.getString("format")),parts,boxes,links,constraints,
            visual?"仅供预览":Blueprint.safeName(tag.getString("unsupported")));
    }
}
