package com.vitalink.printer;

import com.vitalink.printer.Blueprint.Cell;
import com.vitalink.printer.PhysicalBlueprint.*;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;

import java.io.IOException;
import java.util.*;

/**
 * Read-only importer. Never gives a saved plot, tick queue, entity, name, UUID,
 * material summary or capabilities to a live level. Only the normal cell
 * sanitiser, explicitly typed links, and bounded local glue boxes survive.
 */
final class PhysicalReader {
    private static final String V8 = "enxv_aeronautics_plot_print_v8";
    private static final String BEARING = "simulated:swivel_bearing", PLATE = "simulated:swivel_bearing_link_block";
    private final List<Body> bodies = new ArrayList<>();
    private final List<Cell> cells = new ArrayList<>();
    private final List<Glue> glues = new ArrayList<>();
    private final List<Joint> joints = new ArrayList<>();
    private final List<Constraint> constraints = new ArrayList<>();
    private final Map<UUID,Body> sources = new HashMap<>();
    private final Map<Integer,Body> ids = new HashMap<>();
    private final Map<BlockPos,Body> plates = new LinkedHashMap<>(), bearings = new LinkedHashMap<>();
    private final Map<BlockPos,BlockState> devices = new HashMap<>();
    private final Map<BlockPos,BlockPos> docks = new LinkedHashMap<>();
    private final List<Runnable> pending = new ArrayList<>();
    private final CompoundTag empty = new CompoundTag();
    private long remaining = 4L << 20;
    private int nextX, sections, palettes;
    private String format, unsupported = "";

    public static Blueprint read(CompoundTag root,String name,byte[] bytes) throws IOException {
        var decoder = new PhysicalReader();
        if (root.contains("sublevels") || root.contains("format")) decoder.excraft(root);
        else if (root.contains("global_extra_data") || root.contains("version")) decoder.api(root);
        else decoder.sable(root);
        return decoder.finish(name,bytes);
    }

    private static void check(boolean ok,String message) {
        if (!ok) throw new IllegalArgumentException(message);
    }
    private void unsupported(String key) {
        if (unsupported.isEmpty()) unsupported = "无法安全还原物理连接或运行实体 " + Blueprint.safeName(key);
    }
    private static int integer(CompoundTag t,String key) {
        check(t.contains(key,Tag.TAG_INT),"缺少物理结构整数字段 "+key);
        return t.getInt(key);
    }
    private static double number(CompoundTag t,String key) {
        double n = t.getDouble(key);
        check(t.contains(key,Tag.TAG_ANY_NUMERIC) && Math.abs(n)<100_000_000,"无效物理字段 "+key);
        return n;
    }
    private static Vec3 vec(CompoundTag t,String key) {
        var v=t.getCompound(key);
        return new Vec3(number(v,"x"),number(v,"y"),number(v,"z"));
    }
    private static BlockPos pos(CompoundTag t) {
        return new BlockPos(integer(t,"x"),integer(t,"y"),integer(t,"z"));
    }
    private static Quaterniond rotation(CompoundTag t,String key) {
        var q=t.getCompound(key);
        var value=new Quaterniond(number(q,"x"),number(q,"y"),number(q,"z"),number(q,"w"));
        check(Math.abs(value.lengthSquared()-1)<.001,"无效物理旋转 "+key);
        return value.normalize();
    }
    private static ListTag list(CompoundTag t,String field,int limit) {
        if (!t.contains(field)) return new ListTag();
        check(t.get(field) instanceof ListTag l && l.size()<=limit && (l.isEmpty() || l.getElementType()==Tag.TAG_COMPOUND),
            "无效或超限的物理结构列表 "+field);
        return t.getList(field,Tag.TAG_COMPOUND);
    }
    private void extras(CompoundTag t,Set<String> known) {
        for(String key:t.getAllKeys()) {
            Tag value=t.get(key);
            if (known.contains(key) || value instanceof CompoundTag c && c.isEmpty()
                    || value instanceof ListTag l && l.isEmpty()) continue;
            unsupported(key);
        }
    }
    private BlockState[] palette(ListTag list) throws IOException {
        check(!list.isEmpty() && list.size()<=16384 && (palettes+=list.size())<=262144,"物理蓝图调色板无效或过大");
        var states=new BlockState[list.size()];
        for(int i=0;i<list.size();i++) {
            var t=list.getCompound(i);
            var props=t.getCompound("Properties");
            Map<String,String> values=new HashMap<>();
            for (String key:props.getAllKeys()) values.put(key,props.getString(key));
            // The 1.3.3 wheel mount no longer has the old opt-out flag.
            // Only its old visible/default setting maps losslessly.
            String name=t.getString("Name");
            if ("offroad:wheel_mount".equals(name) && "false".equals(values.get("tracks_hidden"))
                    && BuiltInRegistries.BLOCK.get(net.minecraft.resources.ResourceLocation.parse(name))
                        .getStateDefinition().getProperty("tracks_hidden")==null)
                values.remove("tracks_hidden");
            states[i]=Blueprint.resolve(name,values);
        }
        return states;
    }

    private final class Body {
        final int first=cells.size();
        final BlockPos origin=new BlockPos(nextX,0,0);
        final Quaterniond q;
        final boolean ground;
        final LongOpenHashSet seen=new LongOpenHashSet();
        Vec3 start, anchor=Vec3.ZERO;
        BlockPos min,max,size;
        int end,index;

        Body(Vec3 start,Quaterniond q,boolean ground) {
            this.start=start; this.q=q; this.ground=ground;
        }
        void add(BlockPos p,BlockState state,CompoundTag raw) {
            if (state.isAir()) return;
            check(cells.size()<524288 && Math.abs((long)p.getX())<1<<20 && Math.abs((long)p.getZ())<1<<20
                && Math.abs((long)p.getY())<2048 && seen.add(p.asLong()),"物理蓝图坐标重复或超限");
            if (min==null) min=max=p;
            else {
                min = new BlockPos(Math.min(min.getX(),p.getX()),Math.min(min.getY(),p.getY()),Math.min(min.getZ(),p.getZ()));
                max = new BlockPos(Math.max(max.getX(),p.getX()),Math.max(max.getY(),p.getY()),Math.max(max.getZ(),p.getZ()));
            }
            String key=BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            if (key.equals("simulated:docking_connector")) {
                if (raw.contains("OtherConnector")) {
                    BlockPos endpoint=NbtUtils.readBlockPos(raw,"OtherConnector").orElseThrow();
                    UUID id=raw.hasUUID("OtherConnectorSubLevelId")?raw.getUUID("OtherConnectorSubLevelId"):null;
                    pending.add(()->{
                        Body other=sources.get(id);
                        if (other==null) unsupported("OtherConnector");
                        else docks.put(pack(p),other.pack(endpoint));
                    });
                }
                // All other docking fields are inventories, battery, tanks
                // or live interpolation. Recover extension from block state.
                raw=empty;
            }
            boolean bearing=key.equals(BEARING), plate=key.equals(PLATE);
            if (bearing || plate) {
                boolean assembled = state.hasProperty(BlockStateProperties.ATTACHED) && state.getValue(BlockStateProperties.ATTACHED)
                    || "true".equals(stateValue(state,"assembled"));
                if (plate || assembled || raw.contains("SwivelPlate")) {
                    UUID target=raw.hasUUID("SubLevelID")?raw.getUUID("SubLevelID"):null;
                    BlockPos targetPos=NbtUtils.readBlockPos(raw,"SwivelPlate").orElse(null);
                    pending.add(()->{
                        BlockPos at=pack(p);
                        (plate?plates:bearings).put(at,this);
                        devices.put(at,state);
                        if (bearing && targetPos!=null) {
                            var other=target==null ? bodies.stream().filter(b->b.ground).findFirst().orElse(null) : sources.get(target);
                            if (other==null) unsupported("SwivelPlate");
                            else {
                                var endpoint=targetPos.offset(BlockPos.containing(other.anchor));
                                joints.add(new Joint(at,other.pack(endpoint)));
                            }
                        }
                    });
                }
                // IDs and raw plot offsets must never reach the generic block entity loader.
                raw=raw.copy();
                for (var field:List.of("ParentPos","ParentSubLevelId","SubLevelID","SwivelPlate","ConnectedToExtraKinetics","TargetAngle","Speed"))
                    raw.remove(field);
            }
            CompoundTag safe=raw.isEmpty()?empty:BlockConfig.extract(state,raw,empty);
            if (safe!=empty) check((remaining-=safe.sizeInBytes())>=0,"物理蓝图配置超过 4 MiB");
            cells.add(new Cell(p,state,safe));
        }
        BlockPos pack(BlockPos pos) {return origin.offset(pos.subtract(min));}
        void close() {
            end=cells.size();
            check(end>first,"空的物理子结构");
            size=max.subtract(min).offset(1,1,1);
            check(PhysicalBlueprint.validSize(size),"物理子结构超限");
            for (int i=first;i<end;i++) {
                var c=cells.get(i);
                cells.set(i,new Cell(pack(c.pos()),c.state(),c.nbt()));
            }
            seen.clear();
            seen.trim();
            index=bodies.size();
            bodies.add(this);
            nextX+=size.getX()+16;
            start=start.add(PhysicalPose.rotate(q,Vec3.atLowerCornerOf(min).subtract(anchor)));
        }
        void id(UUID key) {
            Body before=sources.putIfAbsent(key,this);
            check(before==null || before==this,"物理蓝图子结构 UUID 重复");
        }
        Vec3 site(BlockPos p) {
            return start.add(PhysicalPose.rotate(q,p.getCenter().subtract(Vec3.atLowerCornerOf(origin))));
        }
        Part part(Vec3 center) { return new Part(first,end,origin,size,start.subtract(center),q,ground); }
        void glue(CompoundTag tag,boolean honey) {
            check(glues.size()<PhysicalBlueprint.MAX_GLUE,"物理蓝图胶水区域过多");
            Vec3 a=corner(tag,"From"), b=corner(tag,"To");
            var box=new AABB(a,b).move(-min.getX(),-min.getY(),-min.getZ());
            var local=box.intersect(new AABB(Vec3.ZERO,Vec3.atLowerCornerOf(size)));
            if (box.intersects(new AABB(Vec3.ZERO,Vec3.atLowerCornerOf(size)))) glues.add(new Glue(index,local,honey));
        }
        private Vec3 corner(CompoundTag tag,String key) {
            var values=tag.getList(key,Tag.TAG_DOUBLE);
            check(values.size()==3,"无效的胶水坐标");
            double[] v=new double[3];
            for (int i=0;i<3;i++) {
                double n=values.getDouble(i);
                check(Math.abs(n)<1<<20 && Math.abs(n-Math.rint(n))<.001,"胶水坐标必须位于方块边界");
                v[i]=Math.rint(n);
            }
            return new Vec3(v[0],v[1],v[2]);
        }
    }

    private static String stateValue(BlockState state,String field) {
        var p=state.getBlock().getStateDefinition().getProperty(field);
        return p==null?"":state.getValue(p).toString();
    }

    private void sable(CompoundTag root) throws IOException {
        format="Sable + Create";
        if (!list(root,"blocks",1048576).isEmpty()) template(root,true);
        for(var entry:list(root,"sub_levels",PhysicalBlueprint.MAX_PARTS)) template((CompoundTag)entry,false);
    }
    private void template(CompoundTag t,boolean ground) throws IOException {
        var size=Blueprint.vector(t,"size");
        check(PhysicalBlueprint.validSize(size) && !t.contains("sublevels") && (ground || !t.contains("sub_levels")),
            "无效的 Sable 子结构尺寸或嵌套");
        var b=new Body(ground?Vec3.ZERO:vec(t,"position"),ground?new Quaterniond():rotation(t,"orientation"),ground);
        var palette=palette(list(t,"palette",16384));
        for(var value:list(t,"blocks",1048576)) {
            var block=(CompoundTag)value;
            var p=Blueprint.vector(block,"pos");
            int state=integer(block,"state");
            check(state>=0 && state<palette.length && p.getX()>=0 && p.getX()<size.getX() && p.getY()>=0
                && p.getY()<size.getY() && p.getZ()>=0 && p.getZ()<size.getZ(),"Sable 方块坐标或索引无效");
            b.add(p,palette[state],block.getCompound("nbt"));
        }
        if (ground && b.first==cells.size()) return;
        b.close();
        if (!ground) b.id(t.getUUID("uuid"));
        for(var value:list(t,"entities",4096)) {
            var e=((CompoundTag)value).getCompound("nbt");
            String id=e.getString("id");
            if (id.equals("create:super_glue") || id.equals("simulated:honey_glue"))
                b.glue(e,id.startsWith("simulated:"));
            else unsupported(id);
        }
    }

    private void api(CompoundTag root) throws IOException {
        check(integer(root,"version")==1,"不支持的 Sable Schematic API 版本");
        format="Sable API v1";
        for(var value:list(root,"sub_levels",PhysicalBlueprint.MAX_PARTS)) {
            var t=(CompoundTag)value;
            var pose=t.getCompound("relative_pose");
            Quaterniond q=rotation(pose,"orientation");
            var b=new Body(vec(pose,"position"),q,false);
            b.anchor=vec(pose,"rotation_point").subtract(Vec3.atLowerCornerOf(pos(t.getCompound("blocks_origin"))));
            var states=palette(list(t,"block_palette",16384));
            var config=list(t,"block_entities",524288);
            var used=new BitSet(config.size());
            for (var entry:list(t,"blocks",524288)) {
                var block=(CompoundTag)entry;
                int paletteIndex=integer(block,"palette_id");
                check(paletteIndex>=0 && paletteIndex<states.length,"无效的 Sable 方块索引");
                int id=block.contains("block_entity_data_id")?integer(block,"block_entity_data_id"):-1;
                check(id>=-1 && id<config.size() && (id<0 || !used.get(id)),"重复或无效的 Sable 方块配置索引");
                if (id>=0) used.set(id);
                b.add(pos(block.getCompound("local_pos")),states[paletteIndex],id<0?empty:config.getCompound(id));
            }
            b.close();
            check(ids.putIfAbsent(integer(t,"id"),b)==null,"重复的物理子结构编号");
            if (t.hasUUID("source_uuid")) b.id(t.getUUID("source_uuid"));
            extras(t.getCompound("extra_data"),Set.of());
            if (!list(t,"entities",4096).isEmpty()) unsupported("entities");
        }
        var global=root.getCompound("global_extra_data");
        String glueKey="sable_schematic_api:create/super_glue", hingeKey="sable_schematic_api:simulated/swivel_bearing";
        extras(global,Set.of(glueKey,hingeKey));
        for(var value:list(global.getCompound(glueKey),"glue",PhysicalBlueprint.MAX_GLUE)) {
            var g=(CompoundTag)value;
            referenced(g).glue(g,false);
        }
        for(var value:list(global.getCompound(hingeKey),"links",PhysicalBlueprint.MAX_JOINTS)) {
            var link=(CompoundTag)value;
            joints.add(new Joint(reference(link,"bearing_ref"),reference(link,"plate_ref")));
        }
    }
    private Body referenced(CompoundTag ref) {
        Body b=ids.get(integer(ref,"sub_level_id"));
        check(b!=null,"引用了不存在的物理子结构");
        return b;
    }
    private BlockPos reference(CompoundTag link,String key) {
        var t=link.getCompound(key);
        return referenced(t).pack(pos(t.getCompound("local_pos")));
    }

    private void excraft(CompoundTag root) throws IOException {
        check(V8.equals(root.getString("format")),"不支持的 excraft 版本");
        format="excraft v8";
        int min=integer(root,"source_min_build_height");
        check(min>=-2048 && min<=2047 && (min&15)==0,"无效的 excraft 源高度");
        var rootRotation=rotation(root,"root_orientation");
        var rootId=root.getUUID("root_sublevel");
        var parts=list(root,"sublevels",PhysicalBlueprint.MAX_PARTS);
        var rootPart=parts.stream().map(t->(CompoundTag)t).filter(t->rootId.equals(t.getUUID("sublevel_id")))
            .findFirst().orElseThrow(()->new IllegalArgumentException("excraft 缺少主结构"));
        Vec3 origin=vec(rootPart,"relative_position");
        for (var value:parts) {
            var t=(CompoundTag)value;
            check("saved_plot_local_v1".equals(t.getString("local_anchor_space")),"无法识别的 excraft 坐标空间");
            Vec3 relative=vec(t,"relative_position").subtract(origin);
            Quaterniond q=new Quaterniond(rootRotation).mul(rotation(t,"relative_orientation"));
            var b=new Body(PhysicalPose.rotate(rootRotation,relative),q,false);
            b.anchor=vec(t,"local_anchor");
            if (!list(t,"runtime_contraptions",1024).isEmpty()) unsupported("runtime_contraptions");
            b.id(t.getUUID("sublevel_id"));
            if (t.hasUUID("original_sublevel_id")) b.id(t.getUUID("original_sublevel_id"));
            var plot=t.getCompound("plot");
            var chunks=plot.getCompound("chunks");
            check(chunks.size()<=4096,"excraft 区块过多");
            int log=integer(plot,"log_size");
            check(log>=1 && log<=13,"excraft 地块范围无效");
            for(String key:new TreeSet<>(chunks.getAllKeys())) {
                long packed=Long.parseLong(key);
                int x=ChunkPos.getX(packed),z=ChunkPos.getZ(packed);
                check(x>=0 && x<1<<log && z>=0 && z<1<<log,"excraft 区块超出地块范围");
                chunk(b,chunks.getCompound(key),x<<4,z<<4,min);
            }
            b.close();
            for (String key:List.of("AST_CreateSuperGlue","AST_SimulatedHoneyGlue"))
                for (var g:list(plot,key,PhysicalBlueprint.MAX_GLUE)) b.glue((CompoundTag)g,key.contains("Honey"));
            extras(t,Set.of("relative_position","relative_orientation","relative_rotation_offset","local_anchor_space",
                "sublevel_id","original_sublevel_id","name","local_anchor","plot","runtime_contraptions"));
        }
        for (var entry:list(root,"toolgun_constraints",PhysicalBlueprint.MAX_JOINTS)) {
            var tag=(CompoundTag)entry;
            check("saved_plot_local_v1".equals(tag.getString("constraint_space")),"无法识别的物理约束坐标");
            Body a=sources.get(tag.getUUID("first_sublevel")),b=sources.get(tag.getUUID("second_sublevel"));
            check(a!=null && b!=null && a!=b,"物理约束引用了无效的子结构");
            Mode mode=Mode.valueOf(tag.getString("mode"));
            constraints.add(new Constraint(a.index,b.index,mode,
                vec(tag,"first_local").subtract(Vec3.atLowerCornerOf(a.min)),
                vec(tag,"second_local").subtract(Vec3.atLowerCornerOf(b.min)),
                rotation(tag,"relative_orientation"),
                mode==Mode.BEARING?vec(tag,"first_axis_local"):Vec3.ZERO,
                mode==Mode.BEARING?vec(tag,"second_axis_local"):Vec3.ZERO));
        }
        extras(root,Set.of("root_orientation","root_sublevel","root_rotation_offset","format","sublevels","name",
            "source_min_build_height","AST_MaterialSummary","toolgun_constraints"));
    }

    private void chunk(Body body,CompoundTag chunk,int x,int z,int min) throws IOException {
        var config=new HashMap<BlockPos,CompoundTag>();
        for(var v:list(chunk,"block_entities",65536)) {
            var entity=(CompoundTag)v;
            check(config.putIfAbsent(pos(entity),entity)==null,"excraft 存在重复方块实体");
        }
        var table=chunk.getCompound("sections");
        for(String key:new TreeSet<>(table.getAllKeys())) {
            int section=Integer.parseInt(key);
            check(section>=0 && section<256 && ++sections<=16384,"excraft 区块段无效或过多");
            int y=min+(section<<4);
            var data=table.getCompound(key);
            if (!data.contains("block_states")) continue;
            var states=data.getCompound("block_states");
            var palette=palette(list(states,"palette",4096));
            if (palette.length==1 && palette[0].isAir()) continue;
            var packed=states.getLongArray("data");
            int bits=Math.max(4,32-Integer.numberOfLeadingZeros(palette.length-1)), count=64/bits;
            check(palette.length==1 || packed.length==(4096+count-1)/count,"excraft 区块段数据不完整");
            long mask=(1L<<bits)-1;
            for (int i=0;i<4096;i++) {
                int index=palette.length==1?0:(int)((packed[i/count]>>>(bits*(i%count)))&mask);
                check(index<palette.length,"excraft 无效方块状态编号");
                if (palette[index].isAir()) continue;
                var p=new BlockPos(x+(i&15),y+(i>>8),z+((i>>4)&15));
                body.add(p,palette[index],config.getOrDefault(p,empty));
            }
        }
    }

    private void link() {
        pending.forEach(Runnable::run);
        var unmatched=new LinkedHashSet<>(bearings.keySet());
        var unused=new LinkedHashSet<>(plates.keySet());
        for (Joint j:joints)
            check(unmatched.remove(j.bearing()) && unused.remove(j.plate()),"转轴连接端点无效或重复");
        // Some converted API files discarded the UUID pair but retained a unique
        // assembled bearing and its matching generated plate. Never guess between alternatives.
        if (unmatched.size()==1 && unused.size()==1) {
            joints.add(new Joint(unmatched.iterator().next(),unused.iterator().next()));
        } else if (!unmatched.isEmpty() || !unused.isEmpty()) unsupported("SwivelPlate");
        for (Joint j:joints) {
            Body a=bearings.get(j.bearing()), b=plates.get(j.plate());
            check(a!=b && !b.ground,"无效的转轴子结构");
            BlockState first=devices.get(j.bearing()), second=devices.get(j.plate());
            var facing=BlockStateProperties.FACING;
            check(first.hasProperty(facing) && second.hasProperty(facing),"转轴缺少方向");
            Vec3 normalA=PhysicalPose.rotate(a.q,Vec3.atLowerCornerOf(first.getValue(facing).getNormal()));
            Vec3 normalB=PhysicalPose.rotate(b.q,Vec3.atLowerCornerOf(second.getValue(facing).getNormal()));
            check(normalA.dot(normalB)>.99,"转轴方向不匹配");
            // Schematic API v1 sometimes serialises the pre-crop pivot for a child.
            // Its typed joint anchors provide the exact translation in that case.
            Vec3 adjust=a.site(j.bearing()).add(normalA).subtract(b.site(j.plate()).add(normalB));
            if (adjust.lengthSqr()>.0001) {
                if (a.ground || b.end-b.first<=a.end-a.first) b.start=b.start.add(adjust);
                else a.start=a.start.subtract(adjust);
            }
        }
        docks.forEach((a,b)->{
            check(a.equals(docks.get(b)) && !a.equals(b),"对接连接器缺少另一端");
            if (a.compareTo(b)<0) joints.add(new Joint(a,b,true));
        });
    }

    private Blueprint finish(String name,byte[] bytes) {
        check(!bodies.isEmpty(),"空的物理蓝图");
        link();
        Vec3 center=PhysicalBlueprint.enclosing(bodies.stream().map(b->b.part(Vec3.ZERO)).toList(),null).getCenter();
        var meta=new PhysicalBlueprint(format,bodies.stream().map(b->b.part(center)).toList(),glues,joints,constraints,unsupported);
        return new Blueprint(Blueprint.digest(bytes),Blueprint.safeName(name),meta.size(),List.copyOf(cells),bytes,meta);
    }
}
