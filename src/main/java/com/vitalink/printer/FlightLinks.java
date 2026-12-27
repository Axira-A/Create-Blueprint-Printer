package com.vitalink.printer;

import com.vitalink.printer.Blueprint.Cell;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.util.*;
import java.util.function.Function;

/** Link only to matching cells in this plan. Rebuild the reverse redstone links
 * from the proxies, never from serialized absolute coordinates in another world. */
public final class FlightLinks {
    private FlightLinks() {}
    private static final Map<String,String> VECTORS=Map.of("linkedControllers","c","linkedThrusters","r",
        "linkedTargets","","linkedBlocks","o","faceAssignments","t");
    private static final Set<String> CONTROLLERS=Set.of("velocity_coupler","angular_velocity_coupler",
        "attitude_hold","altitude_hold");
    private static final Set<String> FACES=Set.of("front","back","left","right","top","bottom");
    private static final Set<String> BACK=Set.of("hasLP1","hasLP2","lp1x","lp1y","lp1z","lp2x","lp2y","lp2z",
        "lp1Idx","lp2Idx","proxyClaimed");
    private static BlockPos relative(CompoundTag entry,String prefix) {
        return new BlockPos(entry.getInt(prefix+"x"),entry.getInt(prefix+"y"),entry.getInt(prefix+"z"));
    }
    private static void put(CompoundTag entry,String prefix,BlockPos pos) {
        entry.putInt(prefix+"x",pos.getX());
        entry.putInt(prefix+"y",pos.getY());
        entry.putInt(prefix+"z",pos.getZ());
    }

    static boolean read(String path,String key,CompoundTag raw,CompoundTag out) {
        if(BACK.contains(key)&&raw.contains("proxyLinks"))return true;
        if(key.equals("proxyLinks")&&!raw.getList(key,10).isEmpty()){
            BlockConfig.unresolved(out,key);
            return true;
        }
        String prefix=VECTORS.get(key);
        if(prefix==null)return false;
        if(!(switch(key){
            case "linkedBlocks","faceAssignments" -> path.equals("flight_control_redstone_proxy");
            case "linkedTargets" -> path.equals("forward_indicator");
            default -> path.equals("flight_control_computer");
        }))return false;
        var entries=raw.getList(key,10);
        if(entries.size()>(key.equals("linkedThrusters")?128:64))return false;
        var result=new ListTag();
        for(var element:entries) {
            var part=(CompoundTag)element;
            var entry=new CompoundTag();
            if(key.equals("faceAssignments")) {
                String face=part.getString("face");
                if(!FACES.contains(face))return false;
                entry.putString("face",face);
                entry.putBoolean("hasAssign",part.getBoolean("hasAssign"));
                if(!part.getBoolean("hasAssign")) {result.add(entry);continue;}
                String name=part.getString("actionId");
                if(!name.equals("master_switch")&&!name.matches("body_[vw][xyz]_(pos|neg)"))return false;
                entry.putString("actionId",name);
            }
            for(String axis:List.of("x","y","z"))
                if(!part.contains(prefix+axis,Tag.TAG_INT)||Math.abs((long)part.getInt(prefix+axis))>128)return false;
            put(entry,prefix,relative(part,prefix));
            String desc=switch(key){
                case "linkedThrusters" -> "descId";
                case "linkedControllers" -> "typeId";
                case "linkedBlocks" -> "desc";
                default -> null;
            };
            if(desc!=null) {
                String id=part.getString(desc);
                if(!id.matches("block\\.(create_flight_control|createpropulsion)\\.[a-z_]{1,64}"))return false;
                entry.putString(desc,id);
            }
            if(key.equals("linkedThrusters")) {
                byte dir=part.getByte("dir");
                if(dir<0||dir>5)return false;
                entry.putByte("dir",dir);
                for(String name:List.of("tcx","tcy","tcz","halfAngleDeg","maxThrust")){
                    float v=part.getFloat(name);
                    if(!Float.isFinite(v)||Math.abs(v)>(name.equals("maxThrust")?100000:90))return false;
                    entry.putFloat(name,v);
                }
            }
            if(!entry.equals(part))return false;
            result.add(entry);
        }
        if(!result.isEmpty())out.put(key,result);
        return true;
    }

    static void transform(CompoundTag config, Rotation rotation, Mirror mirror){
        if(rotation==Rotation.NONE&&mirror==Mirror.NONE)return;
        VECTORS.forEach((key,prefix)->{
            for(var value:config.getList(key,10)){
                var entry=(CompoundTag)value;
                if(!entry.contains(prefix+"x"))continue;
                put(entry,prefix,StructureTemplate.transform(relative(entry,prefix),mirror,rotation,BlockPos.ZERO));
                if(entry.contains("dir")) {
                    var face=Direction.from3DDataValue(entry.getByte("dir"));
                    entry.putByte("dir",(byte)rotation.rotate(mirror.mirror(face)).get3DDataValue());
                }
                if(mirror!=Mirror.NONE&&entry.contains("face")){
                    var face=entry.getString("face");
                    if(face.equals("left")||face.equals("right"))entry.putString("face",face.equals("left")?"right":"left");
                }
            }
        });
    }

    private static boolean matches(String key,CompoundTag link,Cell target){
        if(target==null||!EquipmentSettings.handles(target.state()))return false;
        var id=BuiltInRegistries.BLOCK.getKey(target.state().getBlock());
        String desc=target.state().getBlock().getDescriptionId();
        boolean controller=id.getNamespace().equals("create_flight_control")&&CONTROLLERS.contains(id.getPath());
        return switch(key){
            case "linkedThrusters" -> (id.toString().equals("createpropulsion:thruster")
                    ||id.toString().equals("create_flight_control:smart_vector_thruster"))&&desc.equals(link.getString("descId"));
            case "linkedControllers" -> controller && desc.equals(link.getString("typeId"));
            case "linkedBlocks" -> (controller||id.getPath().equals("flight_control_computer"))&&desc.equals(link.getString("desc"));
            case "linkedTargets","faceAssignments" -> controller;
            default -> false;
        };
    }
    public static void validate(Cell cell,Function<BlockPos,Cell> lookup){
        var data=cell.nbt();
        VECTORS.forEach((key,prefix)->{
            for(var value:data.getList(key,10)){
                var entry=(CompoundTag)value;
                if(!entry.contains(prefix+"x"))continue;
                if(!matches(key,entry,lookup.apply(cell.pos().offset(relative(entry,prefix))))) {
                    data.remove(key);
                    BlockConfig.unresolved(data,key);
                    break;
                }
            }
        });
        var links=data.getList("linkedBlocks",10);
        for(int i=0;i<links.size();i++){
            var delta=relative(links.getCompound(i),"o");
            var dest=lookup.apply(cell.pos().offset(delta));
            var target=dest.nbt();
            if(!target.contains(BlockConfig.UNRESOLVED)&&!target.contains("proxyLinks"))continue;
            var claims=new ListTag();
            for(Tag val:data.getList("faceAssignments",10)){
                var face=(CompoundTag)val;
                if(face.getBoolean("hasAssign")&&relative(face,"t").equals(delta)&&!claims.contains(face.get("actionId")))
                    claims.add(StringTag.valueOf(face.getString("actionId")));
            }
            var back=target.getList("proxyLinks",10);
            if(back.size()>=8){BlockConfig.unresolved(target,"proxyLinks");continue;}
            var entry=new CompoundTag();
            put(entry,"",cell.pos());
            entry.putInt("slot",back.size()+1);
            entry.putInt("linkIndex",i+1);
            entry.put("claims",claims);
            back.add(entry);
            target.put("proxyLinks",back);
            var remaining=new ArrayList<>(List.of(target.getString(BlockConfig.UNRESOLVED).split(", ")));
            remaining.removeIf(k->k.isEmpty()||k.equals("proxyLinks"));
            if(remaining.isEmpty())target.remove(BlockConfig.UNRESOLVED);
            else target.putString(BlockConfig.UNRESOLVED,String.join(", ",remaining));
        }
    }
}
