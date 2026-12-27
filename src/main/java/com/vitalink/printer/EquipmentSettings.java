package com.vitalink.printer;

import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.util.*;

/** Typed, inventory-free configuration for devices encountered in physical templates. */
public final class EquipmentSettings {
    private EquipmentSettings() {}
    private static final String BD="beyonddimensions:net_interface", DRIVE="createpropulsion:thruster",
        STIRLING="createpropulsion:stirling_engine", BURNER="createpropulsion:liquid_burner",
        DIESEL="createdieselgenerators:large_diesel_engine", VECTOR="create_flight_control:smart_vector_thruster",
        LINK="create:redstone_link", TYPEWRITER="simulated:linked_typewriter";
    private static final String PUMP="beyonddimensions:net_pump_block";
    private static final Set<String> DEVICES=Set.of(BD,PUMP,DRIVE,STIRLING,BURNER,DIESEL,VECTOR,LINK,TYPEWRITER,
        "simulated:altitude_sensor","simulated:redstone_accumulator","simulated:throttle_lever",
        "simulated:torsion_spring",
        "create_flight_control:velocity_coupler","create_flight_control:angular_velocity_coupler",
        "create_flight_control:flight_control_computer","create_flight_control:flight_control_redstone_proxy",
        "create_flight_control:forward_indicator","create_flight_control:altitude_hold","create_flight_control:attitude_hold");
    private static final Set<String> INITIAL=Set.of("inventory","step_tick","netId","currentTick","emptyBlocks",
        "Tanks","FuelTankSync","OxidizerTankSync","Thrust","FuelDrainAccumulator","OxidizerDrainAccumulator",
        "LastOxidizerConsumedMbPerTick","LastConsumedMbPerTick","DigitalInput","RedstoneInput","activeTicks",
        "isPowered","computerActive","burnTime","heatLevelName","HeatBuffer","burnEfficiency","ConnectedToExtraKinetics",
        "Controller","AnalogSignal","Height","TankContent","Transmit","Receive","ReceivedChanged","LastKnownPosition",
        "typedEntry","msSigHigh","active","storedFluidId","fluidAmountMb","rsThrust","rsStrength","rsUp","rsDown",
        "rsLeft","rsRight","masterSwitchHigh","masterSwitchSignalHigh","working","debugTargetIndex",
        "capturedAltitude","maxThrust","tcx","tcy","tcz","UpdateConnectivity");
    private static final Set<String> SWITCHES=Set.of("hasForwardIndicatorLink","defaultEnabled","flameEffect","hasNozzle","applyTorqueDirectly",
        "applyForceDirectly","considerGravity","workDryRun","sonicBoomEnabled","hasSetAltitude","Transmitter");
    private static final Set<String> GAINS=Set.of("kpX","kpY","kpZ","kdX","kdY","kdZ","kp","kd",
        "maxWxPos","maxWxNeg","maxWyPos","maxWyNeg","maxWzPos","maxWzNeg",
        "maxVxPos","maxVxNeg","maxVyPos","maxVyNeg","maxVzPos","maxVzNeg");
    private static final Map<String,Set<String>> MODES=Map.of("control_mode",Set.of("IGNORE","POWERED","UNPOWERED","NOT_WORKING"),
        "fuzzy_mode",Set.of("ENABLE","DISABLE"),"pop_mode",Set.of("OPEN","STOP"),"filter_type",Set.of("BLACK","WHITE"));
    private static final ResourceLocation NOZZLE=ResourceLocation.parse("create_flight_control:smart_vector_thruster_nozzle");
    private static final String[] OFFSETS={"oc","cfc_o","ControllerOff","clusterControllerOffset","forwardIndicatorOffset"};
    public static boolean handles(BlockState s) {
        return s.hasBlockEntity() && DEVICES.contains(BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString());
    }
    public static boolean nozzle(BlockState s) {
        return s.hasBlockEntity() && VECTOR.equals(BuiltInRegistries.BLOCK.getKey(s.getBlock()).toString());
    }
    static ItemRequirement cost(Blueprint.Cell cell){
        var base=ItemRequirement.of(cell.state(),null);
        if(nozzle(cell.state()) && cell.nbt().getBoolean("hasNozzle")) {
            var item=BuiltInRegistries.ITEM.getOptional(NOZZLE).orElseThrow(()->new IllegalArgumentException("缺少矢量喷嘴物品"));
            return base.union(new ItemRequirement(ItemRequirement.ItemUseType.CONSUME,item));
        }
        return base;
    }

    /** Reconstruct ghost flags only. No saved item components, channel, network or capability. */
    private static CompoundTag flags(CompoundTag raw,int slots) {
        var entries=raw.getList("stacks",Tag.TAG_COMPOUND);
        if(entries.size()!=slots) return null;
        var clean=new ListTag();
        for(Tag entry:entries){
            var original=(CompoundTag)entry;
            var key=original.getCompound("key");
            long amount=original.getLong("amount");
            var fresh=new CompoundTag();
            var type=key.getString("type");
            if(type.equals("beyonddimensions:stack_type/empty") && amount==0) {
                if(key.size()!=1)return null;
            } else if(type.equals("beyonddimensions:stack_type/fluid") && amount>0 && amount<=64000 && key.size()==2) {
                var fluid=ResourceLocation.tryParse(key.getString("fluid"));
                if(fluid==null||!BuiltInRegistries.FLUID.containsKey(fluid))return null;
                fresh.putString("fluid",fluid.toString());
            } else return null;
            fresh.putString("type",type);
            var target=new CompoundTag();
            target.put("key",fresh);
            target.putLong("amount",amount);
            clean.add(target);
        }
        var result=new CompoundTag();
        result.put("stacks",clean);
        return result;
    }

    private static CompoundTag frequency(CompoundTag input) {
        if(input.isEmpty())return new CompoundTag();
        var item=ResourceLocation.tryParse(input.getString("id"));
        if(item==null||BuiltInRegistries.ITEM.get(item)==Items.AIR||input.size()!=2||input.getInt("count")!=1)return null;
        var clean=new CompoundTag();
        clean.putString("id",item.toString());
        clean.putInt("count",1);
        return clean;
    }

    private static ListTag keys(ListTag list) {
        if(list.size()>64)return null;
        var result=new ListTag();
        for(Tag entry:list){
            var old=(CompoundTag)entry;
            int key=old.getInt("GLFWKey");
            if(key<0||key>348)return null;
            var first=frequency(old.getCompound("FirstItem"));
            var second=frequency(old.getCompound("SecondItem"));
            if(first==null||second==null)return null;
            var pair=new CompoundTag();
            pair.putInt("GLFWKey",key);
            pair.put("FirstItem",first);
            pair.put("SecondItem",second);
            result.add(pair);
        }
        return result;
    }
    static boolean read(ResourceLocation id,String key,CompoundTag raw,CompoundTag out) {
        String machine=id.toString();
        if(machine.equals("simulated:swivel_bearing")&&key.equals("SwivelCog")
                &&raw.getCompound(key).getAllKeys().equals(Set.of("Speed")))return true;
        if(machine.equals("simulated:torsion_spring")&&key.equals("TorsionSpringOutput"))
            return Set.of("Speed","TargetAngle","QueuedSpeed","Angle","OldAngle","GeneratedSpeed",
                "CurrentState","RotationDurationTicks","RotationProgressTicks","LastSpringSpeed")
                .containsAll(raw.getCompound(key).getAllKeys());
        if(!DEVICES.contains(machine))return false;
        if(id.getNamespace().equals("create_flight_control")&&FlightLinks.read(id.getPath(),key,raw,out))return true;
        if(INITIAL.contains(key))return true;
        var value=raw.get(key);
        Tag clean=null;
        if(machine.equals(BD)||machine.equals(PUMP)){
            if(MODES.containsKey(key)&&MODES.get(key).contains(raw.getString(key)))clean=value;
            if(machine.equals(BD)&&key.equals("flags"))clean=flags(raw.getCompound(key),27);
            if(machine.equals(PUMP)&&key.equals("filter_slots"))clean=flags(raw.getCompound(key),36);
        } else if(machine.equals(LINK) && (key.equals("FrequencyFirst")||key.equals("FrequencyLast")))
            clean=frequency(raw.getCompound(key));
        else if(machine.equals(TYPEWRITER)&&key.equals("Keys"))clean=keys(raw.getList(key,Tag.TAG_COMPOUND));
        else if(machine.equals(DIESEL)&&key.equals("Upgrade")&&raw.getString(key).equals("createdieselgenerators:none"))return true;
        else if(SWITCHES.contains(key)&&value instanceof ByteTag b&&(b.getAsByte()==0||b.getAsByte()==1)
                && (!key.equals("hasNozzle")||machine.equals(VECTOR)))clean=value;
        else if(value instanceof NumericTag number) {
            double v=number.getAsDouble();
            boolean valid=switch(key) {
                case "ControlMode" -> machine.equals(DRIVE)&&v>=0&&v<=1&&value instanceof IntTag;
                case "DyeId" -> v>=0&&v<=15;
                case "Width" -> machine.equals(DRIVE)&&v>=1&&v<=3;
                case "DualRowValue" -> machine.equals(STIRLING)&&v>=-16&&v<=16;
                case "ScrollValue" -> (machine.equals(DIESEL)||machine.equals("simulated:torsion_spring")
                    ||machine.equals("simulated:redstone_accumulator"))&&v>=-256&&v<=256;
                case "State" -> machine.equals("simulated:throttle_lever")&&v>=0&&v<=15;
                case "DelayTicks" -> machine.equals("simulated:redstone_accumulator")&&v>=0&&v<=1200;
                case "low_signal","high_signal" -> machine.equals("simulated:altitude_sensor")&&v>=-2048&&v<=2048;
                case "flameMode","mode","altitudeMode","crystalModelVariant" -> v>=0&&v<=2;
                case "flameLenMult","soundVolScale","sonicBoomVolumeMultiplier" -> v>=0&&v<=4;
                case "flameColor" -> v>=0&&v<=0xffffff;
                case "halfAngleDeg" -> v>=0&&v<=90;
                case "nozzleRotDegS" -> v>=30&&v<=720;
                case "smallIdlePitchDeg" -> v>=-90&&v<=90;
                case "smallIdleYawDeg" -> v>=-180&&v<=180;
                case "thrustLimMult" -> v>=0&&v<=1;
                case "presetAltitude" -> v>=-2048&&v<=2048;
                case "presetAltitudeStep","holdCurrentCaptureDelaySeconds" -> v>=0&&v<=256;
                case "sonicBoomSpeedThreshold" -> v>=1&&v<=10000;
                case "clusterLocalX","clusterLocalY" -> v>=-3&&v<=3;
                case "cfc_link_width" -> v>=1&&v<=3;
                default -> GAINS.contains(key)&&v>=0&&v<=5000;
            };
            if(valid)clean=value;
            for(String prefix:OFFSETS)if(key.length()==prefix.length()+1&&key.startsWith(prefix)
                    && "xyzXYZ".indexOf(key.charAt(prefix.length()))>=0&&value instanceof IntTag&&Math.abs(v)<=128)clean=value;
        } else if(key.equals("mode")&&"LEVEL_NO_YAW".equals(raw.getString(key)))clean=value;
        else if((key.equals("bodyForwardFacing")||key.equals("forwardIndicatorFacing"))
                && Direction.byName(raw.getString(key))!=null)clean=value;
        if(clean==null)return false;
        out.put(key,clean.copy());
        return true;
    }

    private static String name(String prefix,String axis){
        return prefix+((prefix.equals("oc")||prefix.equals("cfc_o"))?axis:axis.toUpperCase(Locale.ROOT));
    }

    /** Convert BD's legacy keys through its own settings codec on the server. Never
     * instantiate a BE or give the codec an inventory or network id. */
    public static void prepare(BlockState state,CompoundTag data,Rotation rotation,Mirror mirror) {
        FlightLinks.transform(data,rotation,mirror);
        String machine=BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        if(BD.equals(machine)||PUMP.equals(machine)){
            var modes=new CompoundTag();
            for(String k:MODES.keySet())if(data.contains(k)){modes.put(k,data.get(k));data.remove(k);}
            if(!modes.isEmpty()) {
                try {
                    var tag=Beyond.convert(modes,PUMP.equals(machine));
                    if(tag.isEmpty())BlockConfig.unresolved(data,"settings");
                    else data.put("settings",tag);
                } catch(RuntimeException | LinkageError incompatible){BlockConfig.unresolved(data,"settings");}
            }
        }
        for(String k:List.of("bodyForwardFacing","forwardIndicatorFacing"))if(data.contains(k)){
            Direction face=Direction.byName(data.getString(k));
            if(face!=null)data.putString(k,rotation.rotate(mirror.mirror(face)).getName());
        }
        for(String prefix:OFFSETS){
            String x=name(prefix,"x"),y=name(prefix,"y"),z=name(prefix,"z");
            if(!data.contains(x)&&!data.contains(y)&&!data.contains(z))continue;
            if(!data.contains(x)||!data.contains(y)||!data.contains(z)){
                data.remove(x);data.remove(y);data.remove(z);BlockConfig.unresolved(data,prefix);continue;
            }
            var target=StructureTemplate.transform(new BlockPos(data.getInt(x),data.getInt(y),data.getInt(z)),mirror,rotation,BlockPos.ZERO);
            data.putInt(x,target.getX());data.putInt(y,target.getY());data.putInt(z,target.getZ());
        }
    }

    public static void checkLinks(BlockGetter plan,Blueprint.Cell cell) {
        var data=cell.nbt();
        for(String prefix:OFFSETS){
            String x=name(prefix,"x"),y=name(prefix,"y"),z=name(prefix,"z");
            if(!data.contains(x))continue;
            var target=plan.getBlockState(cell.pos().offset(data.getInt(x),data.getInt(y),data.getInt(z)));
            String expected=switch(prefix){
                case "ControllerOff" -> DRIVE;
                case "clusterControllerOffset" -> VECTOR;
                case "forwardIndicatorOffset" -> "create_flight_control:forward_indicator";
                default -> "create_flight_control:flight_control_computer";
            };
            if(!expected.equals(BuiltInRegistries.BLOCK.getKey(target.getBlock()).toString())){
                data.remove(x);data.remove(y);data.remove(z);BlockConfig.unresolved(data,prefix);
                if(prefix.equals("forwardIndicatorOffset"))data.remove("hasForwardIndicatorLink");
            }
        }
    }
    private static final class Beyond {
        static CompoundTag convert(CompoundTag source,boolean pump) {
            return com.wintercogs.beyonddimensions.common.block.entity.BaseMachineBlockEntity.readSettings(
                (pump?com.wintercogs.beyonddimensions.common.init.BDMachineTypes.NET_PUMP
                    :com.wintercogs.beyonddimensions.common.init.BDMachineTypes.NET_INTERFACE).get(),source).toTag();
        }
    }
}
