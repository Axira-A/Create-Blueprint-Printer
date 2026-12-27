package com.vitalink.printer.server;

import com.vitalink.printer.Blueprint.Cell;
import com.vitalink.printer.PhysicalBlueprint;
import com.vitalink.printer.PhysicalBlueprint.Part;
import com.vitalink.printer.PhysicalPose;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.*;
import net.minecraft.world.phys.shapes.Shapes;
import net.neoforged.fml.ModList;
import org.joml.Quaterniond;

import java.util.*;

/**
 * A job addresses three spaces independently. The packed file coordinates are
 * for grouping only. Permissions and aim use the continuous world projection.
 * Terrain receipts and rollback always use Sable's actual plot coordinates.
 */
final class PhysicalSite {
    final Job job;
    final PhysicalBlueprint model;
    final List<Frame> frames=new ArrayList<>();
    final Map<BlockPos,BlockPos> joints=new HashMap<>();
    final Map<BlockPos,BlockPos> docks=new LinkedHashMap<>();
    final Set<BlockPos> plates=new HashSet<>();
    private final Map<Part,Frame> byPart=new IdentityHashMap<>();
    private final Map<Long,Frame> plots=new HashMap<>();
    private int log;
    boolean released;
    final Map<Integer,Object> constraintHandles=new HashMap<>();
    boolean closed;
    final Map<Integer,UUID> glue=new HashMap<>();

    static final class Frame {
        final Part part;
        final BlockPos origin;
        final UUID uuid;
        final Vec3 target;
        final Quaterniond rotation;
        final int x,z;
        final double dx,dy,dz;
        boolean spawned;
        Object lock;
        Frame(Part part,Job job,BlockPos origin,int x,int z,UUID uuid,boolean spawned) {
            this.part=part; this.origin=origin; this.x=x; this.z=z; this.uuid=uuid; this.spawned=spawned;
            target=job.pose.apply(part.offset());
            rotation=job.pose.rotation().mul(part.rotation());
            var matrix=new org.joml.Matrix3d().set(rotation);
            dx=.5*(Math.abs(matrix.m00)+Math.abs(matrix.m10)+Math.abs(matrix.m20))-1e-7;
            dy=.5*(Math.abs(matrix.m01)+Math.abs(matrix.m11)+Math.abs(matrix.m21))-1e-7;
            dz=.5*(Math.abs(matrix.m02)+Math.abs(matrix.m12)+Math.abs(matrix.m22))-1e-7;
        }
        Vec3 project(Vec3 site) {
            return target.add(PhysicalPose.rotate(rotation,site.subtract(Vec3.atLowerCornerOf(origin))));
        }
        Vec3 inverse(Vec3 world) {
            return Vec3.atLowerCornerOf(origin).add(PhysicalPose.rotate(new Quaterniond(rotation).conjugate(),world.subtract(target)));
        }
    }

    PhysicalSite(Job job) {
        this.job=job;
        model=job.original.physical();
        if (job.mirror!=Mirror.NONE || model.mixed() && !model.pose(job.anchor,job.rotation).equals(job.pose))
            throw new IllegalArgumentException("混合结构地基仅支持竖轴 90° 旋转");
        if (!model.unsupported().isEmpty()) throw new IllegalArgumentException(model.unsupported());
    }

    private long key(BlockPos p) {
        return ((long)(p.getX()>>log)<<32)|Integer.toUnsignedLong(p.getZ()>>log);
    }
    Frame frame(BlockPos p) {
        Frame f=plots.get(key(p));
        if (f==null) return null;
        return f.part.contains(p.subtract(f.origin).offset(f.part.origin()))?f:null;
    }
    void bind(ServerLevel level) {
        if (!ModList.get().isLoaded("sable")) throw new IllegalArgumentException("打印物理蓝图需要服务端安装 Sable");
        if ((!model.joints().isEmpty() || model.glue().stream().anyMatch(PhysicalBlueprint.Glue::honey))
                && !ModList.get().isLoaded("simulated"))
            throw new IllegalArgumentException("物理转轴或蜂蜜胶需要安装 Simulated");
        log=SableAssembly.plan(this,level);
        for (Frame frame:frames) {
            byPart.put(frame.part,frame);
            if (!frame.part.ground() && plots.put(key(frame.origin),frame)!=null)
                throw new IllegalStateException("多个子结构引用同一物理地块");
        }
        for (var link:model.joints()) {
            var plate=map(link.plate());
            if (link.docking()) {
                docks.put(map(link.bearing()),plate);
                continue;
            }
            joints.put(map(link.bearing()),plate);
            plates.add(plate);
        }
    }

    boolean validJoint(Cell a, Cell b) {
        return BuiltInRegistries.BLOCK.getKey(a.state().getBlock()).toString().equals("simulated:swivel_bearing")
            && BuiltInRegistries.BLOCK.getKey(b.state().getBlock()).toString().equals("simulated:swivel_bearing_link_block");
    }

    static boolean dock(net.minecraft.world.level.block.state.BlockState state, boolean paired) {
        var id=BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return id.getNamespace().equals("simulated")
            && id.getPath().equals(paired?"paired_docking_connector":"docking_connector");
    }
    void validate(PrintPlan plan) {
        for (var e:docks.entrySet()) {
            var first=plan.getBlockState(e.getKey()); var second=plan.getBlockState(e.getValue());
            var signal=net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED;
            var extended=net.minecraft.world.level.block.state.properties.BlockStateProperties.EXTENDED;
            if (!dock(first,false) || !dock(second,false) || !first.getValue(signal) || !second.getValue(signal)
                    || !first.getValue(extended) || !second.getValue(extended))
                throw new IllegalArgumentException("对接连接器两端不匹配");
        }
        for (var e:joints.entrySet()) if (plan.occupied.get(e.getKey().asLong())==null)
            throw new IllegalArgumentException("物理转轴缺失");
    }

    boolean ground(BlockPos p) { return Objects.requireNonNull(model.partAt(p)).ground(); }

    BlockPos map(BlockPos p) {
        var part=Objects.requireNonNull(model.partAt(p));
        if (part.ground()) return StructureTemplate.transform(p,Mirror.NONE,job.rotation,BlockPos.ZERO).offset(job.anchor);
        return byPart.get(part).origin.offset(p.subtract(part.origin()));
    }

    BlockPos project(BlockPos site) {
        var frame=frame(site);
        return frame==null?site:BlockPos.containing(frame.project(site.getCenter()));
    }

    boolean nearby(ServerPlayer player,double range) {
        return model.mixed() && job.area.distanceToSqr(player.getEyePosition())<=range*range
            || ModList.get().isLoaded("sable") && SableAssembly.nearby(this,player,range);
    }

    boolean aimed(LivingEntity player,Vec3 start,Vec3 end) {
        var hit=player.level().clip(new ClipContext(start,end,ClipContext.Block.OUTLINE,ClipContext.Fluid.NONE,player));
        if (hit.getType()!=HitResult.Type.MISS) {
            var claim=ServerJobs.claim(player.level(),hit.getBlockPos());
            if (claim!=null && claim.job()==job && job.stage==Job.Stage.COMMIT) return true;
            end=hit.getLocation().lerp(start,.000001);
        }
        for (Frame f:frames) {
            Vec3 first=f.part.ground()?start:f.inverse(start), last=f.part.ground()?end:f.inverse(end);
            var found=BlockGetter.traverseBlocks(first,last,job.plan,(view,pos)->{
                var c=view.occupied.get(pos.asLong());
                if (c==null || (f.part.ground()?frame(pos)!=null:frame(pos)!=f)) return null;
                try {
                    var shape=c.state().getShape(view,pos);
                    if ((shape.isEmpty()?Shapes.block():shape).clip(first,last,pos)==null) return null;
                } catch (RuntimeException unsupported) {
                    if (Shapes.block().clip(first,last,pos)==null) return null;
                }
                return Boolean.TRUE;
            }, ignored->Boolean.FALSE);
            if (found) return true;
        }
        return false;
    }

    String verify(ServerPlayer owner, List<Cell> cells, boolean committing) {
        for (Cell c:cells) {
            Frame f=frame(c.pos());
            if (f==null) {
                if (!committing) {
                    String reason=WorldWork.verifyFlow(owner,c);
                    if (reason!=null) return reason;
                }
                continue;
            }
            // In addition to Sable's storage plot, check the actual occupied
            // world cells. A rotated cube can overlap more than its centre voxel.
            Vec3 center=f.project(c.pos().getCenter());
            var dx=f.dx; var dy=f.dy; var dz=f.dz;
            for(var p:BlockPos.betweenClosed(BlockPos.containing(center.add(-dx,-dy,-dz)),BlockPos.containing(center.add(dx,dy,dz)))) {
                String reason=WorldWork.verifyProjected(owner,new Cell(p.immutable(),c.state(),c.nbt()),committing);
                if (reason!=null) return reason;
            }
        }
        return null;
    }

    boolean ready(ServerLevel level,List<Cell> cells,boolean removing) {
        return SableAssembly.ready(this,level,cells,removing);
    }
    void placed(ServerLevel level,List<Cell> cells) { SableAssembly.placed(this,level,cells); }
    void finish(ServerLevel level,boolean completed) {
        if (ModList.get().isLoaded("sable") && !frames.isEmpty()) SableAssembly.finish(this,level,completed);
    }
    void close() {
        closed=true;
        if (ModList.get().isLoaded("sable")) SableAssembly.close(this);
    }
    void relock(ServerLevel level) {
        if (!released && !frames.isEmpty() && ModList.get().isLoaded("sable")) SableAssembly.relock(this,level);
    }

    CompoundTag save() {
        var tag=new CompoundTag();
        var list=new ListTag();
        for (Frame f:frames) {
            var entry=new CompoundTag();
            entry.putLong("pos",f.origin.asLong());
            entry.putInt("x",f.x);
            entry.putInt("z",f.z);
            if (f.uuid!=null) entry.putUUID("uuid",f.uuid);
            entry.putBoolean("spawned",f.spawned);
            list.add(entry);
        }
        tag.put("frames",list);
        tag.putBoolean("released",released);
        var entities=new CompoundTag();
        glue.forEach((index,id)->entities.putUUID(index.toString(),id));
        tag.put("glue",entities);
        return tag;
    }

    void read(CompoundTag tag) {
        var list=tag.getList("frames",Tag.TAG_COMPOUND);
        if (!list.isEmpty() && list.size()!=model.parts().size()) throw new IllegalStateException("物理地块记录不完整");
        for (int i=0;i<list.size();i++) {
            var t=list.getCompound(i);
            frames.add(new Frame(model.parts().get(i),job,BlockPos.of(t.getLong("pos")),t.getInt("x"),t.getInt("z"),
                t.hasUUID("uuid")?t.getUUID("uuid"):null,t.getBoolean("spawned")));
        }
        released=tag.getBoolean("released");
        var entities=tag.getCompound("glue");
        for (String key:entities.getAllKeys()) glue.put(Integer.parseInt(key),entities.getUUID(key));
    }
}
