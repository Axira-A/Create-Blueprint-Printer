package com.vitalink.printer;

import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.vitalink.printer.api.PrinterBlockAdapter;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidType;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import org.apache.commons.io.input.BoundedInputStream;

/** Immutable sparse representation. Only frozen registry reads happen on loader threads. */
public record Blueprint(String hash,String name,BlockPos size,List<Cell> cells,byte[] bytes,PhysicalBlueprint physical) {
    public Blueprint(String hash,String name,BlockPos size,List<Cell> cells,byte[] bytes) {
        this(hash,name,size,cells,bytes,null);
    }
    public static final int MAX_BYTES=8*1024*1024;
    public record Cell(BlockPos pos,BlockState state,CompoundTag nbt) {}
    public Blueprint(String hash,String name,BlockPos size,List<Cell> cells) {
        this(hash,name,size,cells,new byte[0]);
    }
    public static Blueprint load(Path path) throws IOException {
        if(Files.size(path)>MAX_BYTES)throw new IOException("Blueprint exceeds 8 MiB");
        try(InputStream in=Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)){
            return read(path.getFileName().toString().replaceFirst("(?i)\\.(nbt|excraft)$",""),in.readNBytes(MAX_BYTES+1));
        }
    }
    public static String digest(byte[] data) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));}
        catch(NoSuchAlgorithmException ex){throw new AssertionError(ex);}
    }
    public static Blueprint read(String name,byte[] compressed) throws IOException {
        return read(name,compressed,false);
    }
    /** Only the team preview channel accepts a geometry-only payload. */
    public static Blueprint readVisual(String name,byte[] compressed) throws IOException {
        return read(name,compressed,true);
    }
    @SuppressWarnings("deprecation")
    private static Blueprint read(String name,byte[] compressed,boolean visual) throws IOException {
        if(compressed.length==0||compressed.length>MAX_BYTES)throw new IOException("Invalid blueprint file size");
        try (var stream=new GZIPInputStream(new ByteArrayInputStream(compressed));
             var in=new DataInputStream(new BufferedInputStream(new BoundedInputStream(stream,64L<<20)))) {
            CompoundTag data=NbtIo.read(in,new NbtAccounter(256L<<20,48));
            if(in.read()!=-1)throw new IOException("Trailing blueprint data");
            if(data.contains("printer_visual") && !visual) throw new IOException("不能打印共享预览");
            if (data.contains("sub_levels") && (!(data.get("sub_levels") instanceof ListTag childList)
                    || !childList.isEmpty() && childList.getElementType()!=Tag.TAG_COMPOUND))
                throw new IOException("无效的 Sable 子结构列表");
            if(data.contains("sublevels") || data.contains("sub_levels") && !data.getList("sub_levels",Tag.TAG_COMPOUND).isEmpty()
                    || data.contains("global_extra_data") || data.getString("format").startsWith("enxv_"))
                return PhysicalReader.read(data,name,compressed);
            BlockPos size=vector(data,"size");
            for(int d:new int[]{size.getX(),size.getY(),size.getZ()})
                if(d<1||d>1024)throw new IOException("Invalid size: "+size.toShortString());
            if((long)size.getX()*size.getY()*size.getZ()>67108864L)throw new IOException("Volume exceeds limit");
            ListTag palette=data.getList("palette",Tag.TAG_COMPOUND);
            if(palette.isEmpty()||palette.size()>16384)throw new IOException("Invalid palette");
            ListTag entries=data.getList("blocks",Tag.TAG_COMPOUND);
            if(entries.isEmpty()||entries.size()>1048576)throw new IOException("Invalid block list");
            String physicsKey = data.contains("printer_visual") ? "printer_visual" : "printer_physics";
            PhysicalBlueprint physical = data.contains(physicsKey)
                ? PhysicalBlueprint.read(data.getCompound(physicsKey),entries.size(),visual) : null;
            if (physical!=null && !physical.size().equals(size)) throw new IOException("物理蓝图尺寸不匹配");
            int partIndex=0;
            BlockState[] states=new BlockState[palette.size()];
            for(int i=0;i<states.length;i++){
                CompoundTag tag=palette.getCompound(i);
                String id=tag.getString("Name");
                CompoundTag props=tag.getCompound("Properties");
                Map<String,String> values=new HashMap<>();
                for(String key:props.getAllKeys())values.put(key,props.getString(key));
                try {
                    states[i]=resolve(id,values);
                } catch (IOException | RuntimeException error) {
                    for (int j = 0; j < entries.size(); j++) {
                        var entry = entries.getCompound(j);
                        if (entry.getInt("state") == i)
                            throw new IOException(id + " @ " + vector(entry, "pos").toShortString() + " · " + error.getMessage(), error);
                    }
                    throw error;
                }
            }
            List<Cell> sparse=new ArrayList<>(Math.min(16384,entries.size()));
            LongOpenHashSet seen=new LongOpenHashSet();
            // Never instantiate entities, item stacks, commands or capabilities from the file.
            CompoundTag blank=new CompoundTag();
            long remainingConfig = 4L << 20;
            for(int i=0;i<entries.size();i++){
                CompoundTag t=entries.getCompound(i);
                BlockPos p=vector(t,"pos");
                int index=t.getInt("state");
                boolean inside;
                if (physical!=null) {
                    if(i>=physical.parts().get(partIndex).end()) partIndex++;
                    inside=physical.parts().get(partIndex).contains(p);
                } else inside=p.getX()>=0&&p.getX()<size.getX()&&p.getY()>=0&&p.getY()<size.getY()&&
                    p.getZ()>=0&&p.getZ()<size.getZ();
                if(!t.contains("state",Tag.TAG_INT)||index<0||index>=states.length||!inside||!seen.add(p.asLong()))
                    throw new IOException("Invalid or duplicate cell: "+p.toShortString());
                if(states[index].isAir())continue;
                if(sparse.size()>=524288)throw new IOException("Too many blocks");
                CompoundTag safe = t.contains("nbt", Tag.TAG_COMPOUND)
                    ? BlockConfig.extract(states[index], t.getCompound("nbt"), blank) : blank;
                if (safe != blank && (remainingConfig -= safe.sizeInBytes()) < 0)
                    throw new IOException("Blueprint configuration exceeds 4 MiB at " + p.toShortString());
                sparse.add(new Cell(p,states[index],safe));
            }
            if(sparse.isEmpty())throw new IOException("Empty blueprint");
            if (physical!=null && sparse.size()!=entries.size()) throw new IOException("物理子结构索引无效");
            return new Blueprint(digest(compressed),safeName(name),size,List.copyOf(sparse),compressed,physical);
        } catch(RuntimeException ex){throw new IOException("Invalid blueprint: "+ex.getMessage(),ex);}
    }
    public static String safeName(String name) {
        String safe=name.replaceAll("[\\p{Cntrl}§/\\\\]","_");
        return safe.substring(0,Math.min(96,safe.length()));
    }
    /** Both the streaming catalog and the authoritative loader validate the same palette. */
    public static BlockState resolve(String id, Map<String,String> properties) throws IOException {
        Block block=BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(id))
            .orElseThrow(()->new IOException("Missing block: "+id));
        if(block==Blocks.END_PORTAL || block==Blocks.END_GATEWAY || block==Blocks.NETHER_PORTAL)
            throw new IOException("Unsupported block: "+id);
        BlockState state=block.defaultBlockState();
        for(var entry:properties.entrySet()){
            Property<?> p=block.getStateDefinition().getProperty(entry.getKey());
            if(p==null)throw new IOException("Unknown property: "+id+"."+entry.getKey());
            state=with(state,p,entry.getValue());
        }
        return state;
    }
    static BlockPos vector(CompoundTag t,String key)throws IOException {
        ListTag xyz=t.getList(key,Tag.TAG_INT);
        if(xyz.size()!=3)throw new IOException("Invalid "+key);
        return new BlockPos(xyz.getInt(0),xyz.getInt(1),xyz.getInt(2));
    }
    private static <T extends Comparable<T>> BlockState with(BlockState s,Property<T> p,String value)throws IOException{
        return s.setValue(p,p.getValue(value).orElseThrow(()->new IOException("Invalid "+p.getName()+": "+value)));
    }
    public static Cell transform(Cell c,BlockPos anchor,Rotation rot,Mirror mirror) {
        BlockPos pos=StructureTemplate.transform(c.pos,mirror,rot,BlockPos.ZERO).offset(anchor);
        return new Cell(pos,orient(c.state, c.state.mirror(mirror).rotate(rot), rot, mirror),c.nbt);
    }

    /** BasinBlock does not implement vanilla rotation. Preserve the actual outlet
     * before Create auto-selects one from the new neighbourhood. */
    public static BlockState orient(BlockState original, BlockState transformed, Rotation rotation, Mirror mirror) {
        if (original.getBlock() instanceof com.simibubi.create.content.processing.basin.BasinBlock) {
            var property = com.simibubi.create.content.processing.basin.BasinBlock.FACING;
            return transformed.setValue(property, rotation.rotate(mirror.mirror(original.getValue(property))));
        }
        return transformed;
    }
    public Blueprint transform(BlockPos anchor,Rotation rot,Mirror mirror){
        return new Blueprint(hash,name,size,cells.stream().map(c->transform(c,anchor,rot,mirror)).toList(),bytes);
    }
    public static boolean isFlowing(BlockState state) {
        return state.getBlock() instanceof LiquidBlock && !state.getFluidState().isSource();
    }

    /** Costs are expressed in mB. Only sources carry receipts, never their downstream flow. */
    public static FluidStack fluidCost(BlockState state) {
        if (state.is(Blocks.WATER_CAULDRON)) {
            int level = state.getValue(LayeredCauldronBlock.LEVEL);
            return new FluidStack(Fluids.WATER, (level * FluidType.BUCKET_VOLUME + 1) / 3);
        }
        if (state.is(Blocks.LAVA_CAULDRON)) return new FluidStack(Fluids.LAVA, FluidType.BUCKET_VOLUME);
        var fluid = state.getFluidState();
        return fluid.isSource() ? new FluidStack(fluid.getType(), FluidType.BUCKET_VOLUME) : FluidStack.EMPTY;
    }

    public static ItemRequirement requirements(Cell cell, Level level) {
        if (CopycatSkins.isCopycat(cell.state())) return CopycatSkins.requirements(cell,level);
        BlockState state=cell.state;
        var base = itemCost(cell, level);
        var adapter = PrinterBlockAdapter.find(state.getBlock());
        return adapter == null ? base : adapter.requirements(cell, level, base);
    }

    public static int faces(BlockState state) {
        if (!state.is(Blocks.VINE) && !state.is(Blocks.GLOW_LICHEN) && !state.is(Blocks.SCULK_VEIN)) return 0;
        int total = 0;
        for (var side : List.of(BlockStateProperties.UP, BlockStateProperties.DOWN, BlockStateProperties.NORTH,
                BlockStateProperties.SOUTH, BlockStateProperties.WEST, BlockStateProperties.EAST))
            if (state.hasProperty(side) && state.getValue(side)) total++;
        return total;
    }

    /** Paid Create attachments. Items in their matching rules are ghost entries. */
    public static boolean isPhysicalFilter(String id) {
        return "create:filter".equals(id) || "create:attribute_filter".equals(id)
            || "create:package_filter".equals(id);
    }

    private static ItemRequirement itemCost(Cell cell, Level level) {
        BlockState state=cell.state;
        if (EquipmentSettings.handles(state)) return EquipmentSettings.cost(cell);
        if (state.getBlock() instanceof LiquidBlock
                || state.getBlock() instanceof com.simibubi.create.content.kinetics.waterwheel.WaterWheelStructuralBlock)
            return ItemRequirement.NONE;
        if (state.is(Blocks.WATER_CAULDRON) || state.is(Blocks.LAVA_CAULDRON))
            return new ItemRequirement(ItemRequirement.ItemUseType.CONSUME, Items.CAULDRON);
        if (state.getBlock() instanceof CandleBlock)
            return new ItemRequirement(ItemRequirement.ItemUseType.CONSUME,
                new ItemStack(state.getBlock(), state.getValue(CandleBlock.CANDLES)));
        if (state.hasProperty(BlockStateProperties.FLOWER_AMOUNT))
            return new ItemRequirement(ItemRequirement.ItemUseType.CONSUME,
                new ItemStack(state.getBlock(), state.getValue(BlockStateProperties.FLOWER_AMOUNT)));
        int surfaces = faces(state);
        if (surfaces > 0)
            return new ItemRequirement(ItemRequirement.ItemUseType.CONSUME, new ItemStack(state.getBlock(), surfaces));
        if (state.getBlock() instanceof FlowerPotBlock pot && !pot.getPotted().defaultBlockState().isAir())
            return new ItemRequirement(ItemRequirement.ItemUseType.CONSUME,
                List.of(new ItemStack(Items.FLOWER_POT), new ItemStack(pot.getPotted())));
        if (!cell.nbt.isEmpty() && !(cell.nbt.size()==1 && cell.nbt.contains(BlockConfig.UNRESOLVED))
                && PrinterBlockAdapter.find(state.getBlock()) == null
                && !(state.getBlock() instanceof com.simibubi.create.content.kinetics.belt.BeltBlock)
                && state.getBlock() instanceof EntityBlock factory) {
            var be = factory.newBlockEntity(cell.pos, state);
            if (be == null) return ItemRequirement.INVALID;
            be.setLevel(level);
            var settings = BlockConfig.applicable(cell.nbt).copy();
            String filterId = settings.getCompound("Filter").getString("id");
            if (isPhysicalFilter(filterId)) {
                // The filter is a physical item. Charge one blank filter, never the ghost entries.
                settings.remove("Filter");
                be.loadWithComponents(settings, level.registryAccess());
                return ItemRequirement.of(state, be).union(new ItemRequirement(ItemRequirement.ItemUseType.CONSUME,
                    BuiltInRegistries.ITEM.get(ResourceLocation.parse(filterId))));
            }
            be.loadWithComponents(settings, level.registryAccess());
            return ItemRequirement.of(state, be);
        }
        return legacyRequirements(cell, level);
    }

    public static ItemRequirement legacyRequirements(Cell cell, Level level) {
        BlockState state=cell.state;
        if(state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
            &&state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF)==DoubleBlockHalf.UPPER
            ||state.getBlock() instanceof BedBlock&&state.getValue(BedBlock.PART)==BedPart.HEAD)
            return ItemRequirement.NONE;
        BlockEntity be=state.getBlock() instanceof EntityBlock factory ? factory.newBlockEntity(cell.pos,state):null;
        if(be!=null)be.setLevel(level);
        return ItemRequirement.of(state,be);
    }
}
