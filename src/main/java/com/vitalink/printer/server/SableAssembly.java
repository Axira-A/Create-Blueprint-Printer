package com.vitalink.printer.server;

import com.simibubi.create.content.contraptions.glue.SuperGlueEntity;
import com.vitalink.printer.Blueprint.Cell;
import com.vitalink.printer.PhysicalBlueprint.Part;
import com.vitalink.printer.server.PhysicalSite.Frame;
import dev.ryanhcode.sable.api.physics.constraint.FixedConstraintConfiguration;
import dev.ryanhcode.sable.api.physics.constraint.FixedConstraintHandle;
import dev.ryanhcode.sable.api.physics.constraint.GenericConstraintConfiguration;
import dev.ryanhcode.sable.api.physics.constraint.RotaryConstraintConfiguration;
import dev.ryanhcode.sable.api.physics.constraint.PhysicsConstraintHandle;
import dev.ryanhcode.sable.api.physics.constraint.ConstraintJointAxis;
import dev.ryanhcode.sable.api.sublevel.SubLevelObserver;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.SubLevel;
import dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.joml.Quaterniond;
import java.lang.ref.WeakReference;

import java.util.*;

/** Optional linkage boundary. No Sable classes in any unguarded field or method signature. */
final class SableAssembly {
    private SableAssembly() {}
    private static ServerSubLevelContainer container(ServerLevel level) {
        var c=SubLevelContainer.getContainer(level);
        if (c==null || c.physicsSystem()==null) throw new IllegalStateException("此维度没有可用的 Sable 物理引擎");
        return c;
    }
    private static BlockPos origin(ServerSubLevelContainer c,int x,int z,Part part) {
        int log=c.getLogPlotSize()+4;
        var grid=c.getOrigin();
        int half=1<<(log-1);
        var size=part.size();
        int height=c.getLevel().getHeight();
        if (size.getX()+32>half*2 || size.getZ()+32>half*2 || size.getY()>height)
            throw new IllegalArgumentException("物理结构超出 Sable 地块边界");
        return new BlockPos(((grid.x+x)<<log)+half-size.getX()/2,
            c.getLevel().getMinBuildHeight()+(height-size.getY())/2,((grid.y+z)<<log)+half-size.getZ()/2);
    }

    /** Preflight only chooses addresses. No plot, ticket, chunk or entity is
     * allocated until the first paid unit in that body is ready to be placed. */
    static int plan(PhysicalSite site,ServerLevel level) {
        var c=container(level);
        int log=c.getLogSideLength(), side=1<<log, slots=side*side;
        var taken=c.getOccupancy();
        if (site.frames.isEmpty()) {
            int next=Math.floorMod(site.job.id.hashCode(),slots);
            var used=new HashSet<Integer>();
            for (var p:site.model.parts()) {
                if (p.ground()) {
                    site.frames.add(new Frame(p,site.job,site.job.anchor,0,0,null,false));
                    continue;
                }
                int index=next;
                while (taken.get(index) || used.contains(index)) {
                    index=(index+1)%slots;
                    if (index==next) throw new IllegalArgumentException("Sable 物理地块已满");
                }
                used.add(index);
                next=(index+1)%slots;
                int x=index&(side-1),z=index>>log;
                site.frames.add(new Frame(p,site.job,origin(c,x,z,p),x,z,UUID.randomUUID(),false));
            }
        }
        for (Frame f:site.frames) {
            if (f.part.ground()) continue;
            if (f.x<0 || f.z<0 || f.x>=side || f.z>=side || f.uuid==null || !origin(c,f.x,f.z,f.part).equals(f.origin))
                throw new IllegalStateException("Sable 地块配置已改变");
            var actual=c.getSubLevel(f.x,f.z);
            if (actual!=null && f.uuid.equals(actual.getUniqueId())) f.spawned=true;
        }
        Hooks.watch(c,site);
        return c.getLogPlotSize()+4;
    }

    private static ServerSubLevel existing(ServerSubLevelContainer c,Frame f) {
        var sub=c.getSubLevel(f.uuid);
        if (!(sub instanceof ServerSubLevel live) || live.isRemoved() || c.getSubLevel(f.x,f.z)!=live) return null;
        return live;
    }
    private static Vector3d target(Frame f) {return new Vector3d(f.target.x,f.target.y,f.target.z);}
    private static Vector3d pivot(Frame f) {return new Vector3d(f.origin.getX(),f.origin.getY(),f.origin.getZ());}

    static boolean ready(PhysicalSite site,ServerLevel level,List<Cell> cells,boolean removing) {
        var c=container(level);
        for (var cell:cells) {
            var f=site.frame(cell.pos());
            if (f==null) continue;
            var body=existing(c,f);
            if (body==null) {
                if (f.spawned || removing) return false;
                if (c.getOccupancy().get(c.getIndex(f.x,f.z)) || c.getSubLevel(f.uuid)!=null)
                    throw new IllegalStateException("Sable 地块已被占用，请重新确认打印");
                var pose=new Pose3d();
                pose.position().set(target(f));
                pose.rotationPoint().set(pivot(f));
                pose.orientation().set(f.rotation);
                body=(ServerSubLevel)c.allocateSubLevel(f.uuid,f.x,f.z,pose);
                f.spawned=true;
            }
            if (!removing) {
                var plot=body.getPlot();
                var p=cell.pos();
                for (int x=(p.getX()-1)>>4;x<=(p.getX()+1)>>4;x++)
                    for (int z=(p.getZ()-1)>>4;z<=(p.getZ()+1)>>4;z++) {
                        var chunk=new ChunkPos(x,z);
                        if (!plot.contains(chunk)) throw new IllegalStateException("物理地块越界");
                        if (plot.getChunkHolder(plot.toLocal(chunk))==null) plot.newEmptyChunk(chunk);
                    }
            }
        }
        return true;
    }

    private static void align(ServerSubLevelContainer c,ServerSubLevel body,Frame f) {
        var pose=body.logicalPose();
        pose.orientation().set(f.rotation);
        pose.position().add(target(f).sub(pose.transformPosition(pivot(f))));
        var pipeline=c.physicsSystem().getPipeline();
        pipeline.teleport(body,pose.position(),pose.orientation());
        pipeline.resetVelocity(body);
        body.updateLastPose();
    }
    private static void lock(ServerSubLevelContainer c,Frame f) {
        if (f.part.ground() || f.lock instanceof FixedConstraintHandle h && h.isValid()) return;
        var body=existing(c,f);
        if (body==null) return;
        align(c,body,f);
        var handle=c.physicsSystem().getPipeline().addConstraint(null,body,
            new FixedConstraintConfiguration(target(f),pivot(f),f.rotation));
        if (handle==null || !handle.isValid()) throw new IllegalStateException("无法固定施工中的 Sable 子结构");
        f.lock=handle;
    }
    static void relock(PhysicalSite site,ServerLevel level) {
        var c=container(level);
        for (Frame f:site.frames) if (f.spawned) {
            var body=existing(c,f);
            if (body==null) continue;
            lock(c,f);
            // Mass and its local rotation point change as units are added.
            // Correct any residual solver drift using the same projection
            // as the client, including when an owner is reviewing settings.
            var pose=body.logicalPose();
            if (pose.transformPosition(pivot(f)).distanceSquared(target(f))>1e-6
                    || Math.abs(pose.orientation().dot(f.rotation))<.99999999)
                align(c,body,f);
        }
    }
    static void placed(PhysicalSite site,ServerLevel level,List<Cell> cells) {
        var c=container(level);
        for (Cell cell:cells) {
            Frame f=site.frame(cell.pos());
            if (f!=null) lock(c,f);
            if (PhysicalSite.dock(cell.state(),false)) Simulated.extend(level,cell);
        }
    }
    static boolean nearby(PhysicalSite site,ServerPlayer player,double range) {
        var c=container(player.serverLevel());
        for (var f:site.frames) if (f.spawned) {
            var body=existing(c,f);
            if (body!=null) {
                Vec3 local=body.logicalPose().transformPositionInverse(player.getEyePosition());
                var p=Vec3.atLowerCornerOf(f.origin);
                if (new AABB(p,p.add(Vec3.atLowerCornerOf(f.part.size()))).distanceToSqr(local)<=range*range) return true;
            }
        }
        return false;
    }

    private static void attachments(PhysicalSite site,ServerLevel level,ServerSubLevelContainer c) {
        constraints(site,c,true);
        site.docks.forEach((a,b)->Simulated.dock(site,level,a,b));
        for (var e:site.joints.entrySet()) {
            var f=site.frame(e.getValue());
            if (f==null) throw new IllegalStateException("转轴目标不属于本工程的物理地块");
            Simulated.attach(level,e.getKey(),e.getValue(),Objects.requireNonNull(existing(c,f)));
        }
        for (int i=0;i<site.model.glue().size();i++) {
            var glue=site.model.glue().get(i);
            var f=site.frames.get(glue.part());
            if (site.glue.containsKey(i) && level.getEntity(site.glue.get(i))!=null) continue;
            var box=glue.box().move(f.origin);
            if (f.part.ground()) {
                // A mixed file's static glue may span holes in the foundation.
                // Never include third-party blocks lying in those holes.
                var bounds=glue.box();
                Vec3 a=f.project(new Vec3(bounds.minX,bounds.minY,bounds.minZ).add(Vec3.atLowerCornerOf(f.origin)));
                Vec3 b=f.project(new Vec3(bounds.maxX,bounds.maxY,bounds.maxZ).add(Vec3.atLowerCornerOf(f.origin)));
                box=new AABB(Math.rint(a.x),Math.rint(a.y),Math.rint(a.z),Math.rint(b.x),Math.rint(b.y),Math.rint(b.z));
                for (BlockPos p:BlockPos.betweenClosed(BlockPos.containing(box.minX,box.minY,box.minZ),
                        BlockPos.containing(box.maxX-1,box.maxY-1,box.maxZ-1))) {
                    if (!level.isLoaded(p)) throw new IllegalStateException("地基胶水跨越未加载区块");
                    if (level.getBlockState(p).isAir()) continue;
                    var claim=ServerJobs.claim(level,p);
                    if (claim==null || claim.job()!=site.job) throw new IllegalStateException("地基胶水区域内存在其他建筑");
                }
            }
            Entity entity=glue.honey()?Simulated.honey(level,box):new SuperGlueEntity(level,box);
            if (!level.addFreshEntity(entity)) throw new IllegalStateException("无法恢复物理结构胶水");
            site.glue.put(i,entity.getUUID());
        }
    }

    static void finish(PhysicalSite site,ServerLevel level,boolean completed) {
        var c=container(level);
        if (completed && !site.released) {
            for (Frame f:site.frames) if (!f.part.ground()) {
                var body=existing(c,f);
                if (body==null || body.getMassTracker().isInvalid()) throw new IllegalStateException("物理结构丢失或质量无效");
                align(c,body,f);
            }
            attachments(site,level,c);
        }
        if (!completed) {
            for (UUID uuid:site.glue.values()) {
                var entity=level.getEntity(uuid);
                if (entity!=null) entity.discard();
            }
            site.glue.clear();
        }
        for (Frame f:site.frames) {
            if (!f.spawned) continue;
            if (f.lock instanceof FixedConstraintHandle h && h.isValid()) h.remove();
            f.lock=null;
            var body=existing(c,f);
            if (body==null) continue;
            if (!completed && body.getPlot().getLoadedChunks().stream().allMatch(h->
                    Arrays.stream(h.getChunk().getSections()).allMatch(s->s.hasOnlyAir())))
                c.removeSubLevel(body,SubLevelRemovalReason.REMOVED);
            else c.physicsSystem().getPipeline().wakeUp(body);
        }
        site.released=true;
        if (site.model.constraints().isEmpty() || !completed) Hooks.forget(site);
    }

    private static Vector3d point(Frame f,Vec3 p) {return pivot(f).add(p.x,p.y,p.z);}
    private static Vector3d axis(Vec3 p) {return new Vector3d(p.x,p.y,p.z).normalize();}

    /** Only internally allocated UUIDs can participate. The file supplies local
     * coordinates, never a pipeline handle or a live body ID. */
    private static void constraints(PhysicalSite site,ServerSubLevelContainer c,boolean requireAll) {
        var pipeline=c.physicsSystem().getPipeline();
        for (int i=0;i<site.model.constraints().size();i++) {
            var spec=site.model.constraints().get(i);
            if(site.constraintHandles.get(i) instanceof PhysicsConstraintHandle existing && existing.isValid()) continue;
            var a=site.frames.get(spec.a()); var b=site.frames.get(spec.b());
            var left=existing(c,a); var right=existing(c,b);
            if (left==null || right==null) {
                if (requireAll) throw new IllegalStateException("无法加载约束两端的物理子结构");
                continue;
            }
            var first=point(a,spec.first()); var second=point(b,spec.second());
            PhysicsConstraintHandle handle=switch(spec.mode()) {
                case FIXED -> pipeline.addConstraint(left,right,new FixedConstraintConfiguration(first,second,spec.relative()));
                case BEARING -> pipeline.addConstraint(left,right,new RotaryConstraintConfiguration(first,second,
                    axis(spec.axisA()),axis(spec.axisB())));
                case FREE -> pipeline.addConstraint(left,right,new GenericConstraintConfiguration(first,second,
                    new Quaterniond(),spec.relative(),Set.of(ConstraintJointAxis.LINEAR_X,
                        ConstraintJointAxis.LINEAR_Y,ConstraintJointAxis.LINEAR_Z)));
            };
            if (handle==null || !handle.isValid()) throw new IllegalStateException("无法恢复物理约束 "+spec.mode());
            site.constraintHandles.put(i,handle);
        }
    }

    static void close(PhysicalSite site) {
        for (var entry:site.constraintHandles.values()) if (entry instanceof PhysicsConstraintHandle h && h.isValid()) h.remove();
        site.constraintHandles.clear();
        for (var f:site.frames) {
            if (f.lock instanceof FixedConstraintHandle h && h.isValid()) h.remove();
            f.lock=null;
        }
        Hooks.forget(site);
    }

    /** Sable re-creates its pipeline bodies when chunks reload. Repair only
     * links whose endpoints just streamed in. No per-tick job or terrain scan. */
    private static final class Hooks implements SubLevelObserver {
        private static final Map<SubLevelContainer,Hooks> indexes=new WeakHashMap<>();
        private final Map<UUID,WeakReference<PhysicalSite>> indexed=new HashMap<>();
        private final Set<PhysicalSite> dirty=Collections.newSetFromMap(new WeakHashMap<>());
        private final Set<PhysicalSite> assembling=Collections.newSetFromMap(new WeakHashMap<>());
        static void watch(ServerSubLevelContainer c,PhysicalSite site) {
            if (site.released && site.model.constraints().isEmpty()) return;
            // Only server-thread callbacks touch the index. Weak keys avoid
            // retaining the old world on an integrated-server restart.
            Hooks hooks=indexes.computeIfAbsent(c,level->{
                Hooks created=new Hooks();
                level.addObserver(created);
                return created;
            });
            var ref=new WeakReference<>(site);
            for (Frame f:site.frames) if (!f.part.ground()) hooks.indexed.put(f.uuid,ref);
            if (site.released) hooks.dirty.add(site);
            else hooks.assembling.add(site);
        }
        static void forget(PhysicalSite site) {
            for (var h:indexes.values()) {
                for (Frame f:site.frames) {
                    var ref=h.indexed.get(f.uuid);
                    if (ref!=null && ref.get()==site) h.indexed.remove(f.uuid);
                }
                h.dirty.remove(site);
                h.assembling.remove(site);
            }
        }
        @Override public void onSubLevelAdded(SubLevel body) {
            var ref=indexed.get(body.getUniqueId());
            if (ref!=null) {
                var site=ref.get();
                if (site!=null && !site.closed) dirty.add(site);
                else indexed.remove(body.getUniqueId());
            }
        }
        @Override public void tick(SubLevelContainer container) {
            if (dirty.isEmpty() && assembling.isEmpty()) return;
            assembling.removeIf(site->site.released || site.closed);
            for (var site:assembling) if (site.job.stage==Job.Stage.COMMIT) dirty.add(site);
            for (var site:List.copyOf(dirty)) {
                dirty.remove(site);
                if (site.closed) continue;
                try {
                    if (site.released) constraints(site,(ServerSubLevelContainer)container,false);
                    else if (site.job.stage==Job.Stage.COMMIT) relock(site,(ServerLevel)container.getLevel());
                } catch (RuntimeException | LinkageError unavailable) {
                    JobBook.LOG.error("Could not restore physical print {}",site.job.id,unavailable);
                }
            }
        }
    }

    private static final class Simulated {
        static void extend(ServerLevel level,Cell cell) {
            if (level.getBlockEntity(cell.pos()) instanceof dev.simulated_team.simulated.content.blocks.docking_connector.DockingConnectorBlockEntity connector) {
                boolean powered=cell.state().getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.POWERED);
                connector.powered=powered;
                int extension=powered?1:0;
                connector.extension.setValue(extension);
                connector.extension.updateChaseTarget(extension);
                connector.setChanged();
            }
        }
        static void dock(PhysicalSite site,ServerLevel level,BlockPos a,BlockPos b) {
            if (!(level.getBlockEntity(a) instanceof dev.simulated_team.simulated.content.blocks.docking_connector.DockingConnectorBlockEntity first)
                    || !(level.getBlockEntity(b) instanceof dev.simulated_team.simulated.content.blocks.docking_connector.DockingConnectorBlockEntity second)
                    || first.hasOtherConnector() && !b.equals(first.otherConnectorPosition)
                    || second.hasOtherConnector() && !a.equals(second.otherConnectorPosition))
                throw new IllegalStateException("物理对接端点已被修改");
            // Signals can be absent until the very last neighbouring block
            // has been restored. Initialise both endpoints from the verified
            // snapshot before asking Simulated to rebuild its own constraint.
            extend(level,site.job.plan.occupied.get(a.asLong()));
            extend(level,site.job.plan.occupied.get(b.asLong()));
            first.pairTo(second);
            if (!b.equals(first.otherConnectorPosition) || !a.equals(second.otherConnectorPosition))
                throw new IllegalStateException("对接连接器未能连接");
            first.setChanged();
            second.setChanged();
        }
        static Entity honey(ServerLevel level,AABB box) {
            return new dev.simulated_team.simulated.content.entities.honey_glue.HoneyGlueEntity(level,box);
        }
        static void attach(ServerLevel level,BlockPos bearing,BlockPos endpoint,ServerSubLevel body) {
            if (!(level.getBlockEntity(bearing) instanceof dev.simulated_team.simulated.content.blocks.swivel_bearing.SwivelBearingBlockEntity be)
                    || !(level.getBlockEntity(endpoint) instanceof dev.simulated_team.simulated.content.blocks.swivel_bearing.link_block.SwivelBearingPlateBlockEntity))
                throw new IllegalStateException("无法找到物理转轴的两个端点");
            be.setSubLevelID(body.getUniqueId());
            be.setPlatePos(endpoint);
            be.reattachConstraint(body,true);
            be.setChanged();
            be.sendData();
            level.getBlockEntity(endpoint).setChanged();
        }
    }
}
