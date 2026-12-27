package com.vitalink.printer.client.library;

import com.vitalink.printer.Blueprint;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.state.BlockState;
import org.apache.commons.io.input.BoundedInputStream;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;

/**
 * Streaming Create structure reader for client previews. The root fields may appear in
 * any order. Store 30-bit coordinates and unsigned short palette indices until all three
 * fields are available. Never instantiate or retain the contents of a block entity.
 */
public final class PreviewDecoder {
    static final int UNPACKED = 64 << 20;
    static final int MAX_PALETTE = 16_384;
    static final int MAX_ENTRIES = 1_048_576;
    // Worst-case scratch: 6 MiB of position/index arrays, 8 MiB of duplicate bits,
    // plus the limited palette, property strings, array headers and streaming buffers.
    static final long SCRATCH = 24L << 20;

    record State(String name, Map<String, String> properties) {}
    record Accessory(int type, boolean filter, String item) {}
    record Data(int sx, int sy, int sz, int[] positions, short[] types, State[] palette,
                Map<Accessory,Integer> accessories,int bodies) {}

    private final DataInputStream in;
    private final BooleanSupplier cancelled;
    private final byte[] fieldName = new byte[6];
    private final Map<Accessory,Integer> accessories=new HashMap<>();
    private int textRemaining = 1 << 20, propertiesRemaining = 32_768;
    private int sx, sy, sz;
    private int[] positions;
    private short[] types;
    private State[] palette;

    private PreviewDecoder(DataInputStream in, BooleanSupplier cancelled) {
        this.in = in;
        this.cancelled = cancelled;
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new AssertionError(ex);
        }
    }

    private static void check(boolean valid, String message) throws IOException {
        if (!valid) throw new IOException(message);
    }

    private static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) throw new CancellationException();
    }

    static String hash(Path path, BooleanSupplier cancelled) throws IOException {
        long length = Files.size(path);
        check(length > 0 && length <= Blueprint.MAX_BYTES, "Invalid blueprint file size");
        MessageDigest digest = digest();
        try (var stream = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[16_384];
            int count = 0;
            for (int n; (n = stream.read(buffer)) != -1;) {
                checkCancelled(cancelled);
                count += n;
                check(count <= Blueprint.MAX_BYTES, "Blueprint exceeds 8 MiB");
                digest.update(buffer, 0, n);
            }
            check(count == length, "File changed");
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    @SuppressWarnings("deprecation")
    static Data read(Path path, String expected, BooleanSupplier cancelled) throws IOException {
        checkCancelled(cancelled);
        MessageDigest digest = digest();
        try (InputStream file = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
             var raw = new BoundedInputStream(file, Blueprint.MAX_BYTES + 1L);
             var checked = new DigestInputStream(raw, digest);
             var gzip = new GZIPInputStream(checked, 16_384);
             var limited = new BoundedInputStream(gzip, UNPACKED + 1L);
             var in = new DataInputStream(new BufferedInputStream(limited, 16_384))) {
            Data result = new PreviewDecoder(in, cancelled).parse();
            check(in.read() == -1 && limited.getCount() <= UNPACKED, "Invalid decompressed file size");
            // Include any bytes the gzip decoder did not consume. Never cache under a stale hash.
            checked.transferTo(java.io.OutputStream.nullOutputStream());
            check(raw.getCount() <= Blueprint.MAX_BYTES && expected.equals(HexFormat.of().formatHex(digest.digest())),
                    "File changed");
            return result;
        } catch(BodyData special) {
            checkCancelled(cancelled);
            Blueprint bp=load(path,cancelled);
            check(expected.equals(bp.hash()),"File changed");
            return summary(bp,cancelled);
        }
    }

    static Blueprint load(Path path, BooleanSupplier cancelled) throws IOException {
        long size = Files.size(path);
        check(size > 0 && size <= Blueprint.MAX_BYTES, "Invalid blueprint file size");
        checkCancelled(cancelled);
        byte[] bytes = new byte[(int)size];
        try (var file = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            check(file.readNBytes(bytes, 0, bytes.length) == bytes.length && file.read() == -1, "File changed");
        }
        return decode(path.getFileName().toString().replaceFirst("(?i)\\.(nbt|excraft)$", ""), bytes, cancelled);
    }

    /** Materialize cells only for a chosen projection or a single requested download.
     * Keep the exact compressed bytes for the server's independent hash and NBT checks. */
    @SuppressWarnings("deprecation")
    public static Blueprint decode(String name, byte[] bytes, BooleanSupplier cancelled) throws IOException {
        check(bytes.length > 0 && bytes.length <= Blueprint.MAX_BYTES, "Invalid blueprint file size");
        checkCancelled(cancelled);
        Data data;
        try (var gzip = new GZIPInputStream(new ByteArrayInputStream(bytes), 16_384);
             var limited = new BoundedInputStream(gzip, UNPACKED + 1L);
             var in = new DataInputStream(new BufferedInputStream(limited, 16_384))) {
            data = new PreviewDecoder(in, cancelled).parse();
            check(in.read() == -1 && limited.getCount() <= UNPACKED, "Invalid decompressed file size");
        } catch(BodyData special) {
            checkCancelled(cancelled);
            return Blueprint.readVisual(name,bytes);
        }
        for(var entry:data.palette) if(entry.name.startsWith("copycats:")||entry.name.startsWith("create:copycat_"))
            return Blueprint.readVisual(name,bytes);
        BlockState[] states = new BlockState[data.palette.length];
        for (int i = 0; i < states.length; i++) {
            if ((i & 255) == 0) checkCancelled(cancelled);
            states[i] = resolve(data, i);
        }
        List<Blueprint.Cell> cells = new ArrayList<>(Math.min(16_384, data.positions.length));
        CompoundTag blank = new CompoundTag();
        for (int i = 0; i < data.positions.length; i++) {
            if ((i & 1023) == 0) checkCancelled(cancelled);
            BlockState state = states[data.types[i]];
            if (state.isAir()) continue;
            check(cells.size() < 524_288, "Too many blocks");
            int p = data.positions[i];
            cells.add(new Blueprint.Cell(new BlockPos(x(p), y(p), z(p)), state, blank));
        }
        check(!cells.isEmpty(), "Empty blueprint");
        return new Blueprint(Blueprint.digest(bytes), Blueprint.safeName(name),
                new BlockPos(data.sx, data.sy, data.sz), List.copyOf(cells), bytes);
    }

    static BlockState resolve(Data data, int index) throws IOException {
        State state = data.palette[index];
        try {
            return Blueprint.resolve(state.name, state.properties);
        } catch (IOException | RuntimeException error) {
            for (int i = 0; i < data.positions.length; i++) {
                if (data.types[i] != index) continue;
                int p = data.positions[i];
                String message = String.valueOf(error.getMessage());
                if (!message.contains(state.name)) message = state.name + " · " + message;
                throw new IOException(message + " @ " + x(p) + ", " + y(p) + ", " + z(p), error);
            }
            throw error;
        }
    }

    private static final class BodyData extends IOException {}
    /** Only the overview raster is quantized. Placement always uses the original rigid transforms. */
    private static Data summary(Blueprint bp,BooleanSupplier cancelled) throws IOException {
        int[] points=new int[bp.cells().size()];
        short[] indices=new short[points.length];
        var types=new java.util.IdentityHashMap<BlockState,Short>();
        var states=new ArrayList<State>();
        var body=bp.physical();
        int part=0;
        var size=bp.size();
        var accessories=new HashMap<Accessory,Integer>();
        for(int i=0;i<points.length;i++){
            if((i&255)==0)checkCancelled(cancelled);
            var cell=bp.cells().get(i);
            var state=cell.state();
            if(!types.containsKey(state)){
                check(states.size()<MAX_PALETTE,"Palette too large");
                var tag=net.minecraft.nbt.NbtUtils.writeBlockState(state);
                var props=tag.getCompound("Properties");
                var values=new HashMap<String,String>();
                for(String k:props.getAllKeys())values.put(k,props.getString(k));
                types.put(state,(short)states.size());
                states.add(new State(tag.getString("Name"),values));
            }
            indices[i]=types.get(state);
            var point=cell.pos().getCenter();
            if(body!=null){
                while(i>=body.parts().get(part).end())part++;
                point=body.parts().get(part).local(point).subtract(body.localBounds().getMinPosition());
            }
            points[i]=Math.clamp((int)point.x,0,size.getX()-1) | Math.clamp((int)point.y,0,size.getY()-1)<<10
                    | Math.clamp((int)point.z,0,size.getZ()-1)<<20;
            if(!cell.nbt().isEmpty()){
                String filter=cell.nbt().getCompound("Filter").getString("id");
                if(Blueprint.isPhysicalFilter(filter))accessories.merge(new Accessory(indices[i],true,filter),1,Integer::sum);
                var skins=com.vitalink.printer.CopycatSkins.materials(state,cell.nbt());
                var unique=new java.util.HashSet<net.minecraft.world.item.Item>();
                for(var skin:skins.values())if(unique.add(skin.getBlock().asItem())){
                    var key=net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(skin.getBlock().asItem());
                    accessories.merge(new Accessory(indices[i],false,key.toString()),1,Integer::sum);
                }
            }
        }
        return new Data(size.getX(),size.getY(),size.getZ(),points,indices,states.toArray(State[]::new),accessories,
            body==null ? 0 : body.parts().size()*(body.mixed()?-1:1));
    }
    private Data parse() throws IOException {
        check(in.readUnsignedByte() == Tag.TAG_COMPOUND, "Invalid root");
        skipString();
        for (int tag; (tag = in.readUnsignedByte()) != Tag.TAG_END;) {
            checkCancelled(cancelled);
            switch (in.readUTF()) {
                case "sub_levels" -> {
                    // Sable also tags ordinary schematics with an empty list.
                    if(tag!=Tag.TAG_LIST) throw new BodyData();
                    int type=in.readUnsignedByte();
                    if(in.readInt()!=0 || type!=Tag.TAG_END && type!=Tag.TAG_COMPOUND) throw new BodyData();
                }
                case "sublevels","global_extra_data","printer_physics","printer_visual" -> throw new BodyData();
                case "size" -> {
                    check(sx == 0, "Duplicate size");
                    list(tag, Tag.TAG_INT, 3, 3);
                    sx = in.readInt();
                    sy = in.readInt();
                    sz = in.readInt();
                    check(sx > 0 && sy > 0 && sz > 0 && sx <= 1024 && sy <= 1024 && sz <= 1024
                            && (long) sx * sy * sz <= 67_108_864L, "Invalid size");
                }
                case "palette" -> {
                    check(palette == null, "Duplicate palette");
                    palette = new State[list(tag, Tag.TAG_COMPOUND, 0, MAX_PALETTE)];
                    for (int i = 0; i < palette.length; i++) {
                        if ((i & 255) == 0) checkCancelled(cancelled);
                        palette[i] = state();
                    }
                }
                case "blocks" -> {
                    check(positions == null, "Duplicate blocks");
                    positions = new int[list(tag, Tag.TAG_COMPOUND, 0, MAX_ENTRIES)];
                    types = new short[positions.length];
                    for (int i = 0; i < positions.length; i++) {
                        if ((i & 1023) == 0) checkCancelled(cancelled);
                        block(i);
                    }
                }
                default -> skip(tag, 1);
            }
        }
        check(sx > 0 && palette != null && palette.length>0 && positions != null && positions.length>0, "Missing size, blocks or palette");
        validate();
        return new Data(sx, sy, sz, positions, types, palette, Map.copyOf(accessories),0);
    }

    private void validate() throws IOException {
        int volume = sx * sy * sz;
        check(positions.length <= volume, "Invalid block count");
        // Very sparse files must not force an allocation proportional to their bounding box.
        BitSet dense = volume <= 128L * positions.length ? new BitSet(volume) : null;
        IntOpenHashSet sparse = dense == null ? new IntOpenHashSet(positions.length) : null;
        for (int i = 0; i < positions.length; i++) {
            if ((i & 1023) == 0) checkCancelled(cancelled);
            int p = positions[i];
            int x = x(p), y = y(p), z = z(p);
            check(x < sx && y < sy && z < sz && types[i] < palette.length, "Invalid position or state");
            if (dense != null) {
                int index = (y * sz + z) * sx + x;
                check(!dense.get(index), "Duplicate cell");
                dense.set(index);
            } else check(sparse.add(p), "Duplicate cell");
        }
    }

    static int x(int p) { return p & 1023; }
    static int y(int p) { return p >>> 10 & 1023; }
    static int z(int p) { return p >>> 20; }

    private int list(int tag, int element, int min, int max) throws IOException {
        check(tag == Tag.TAG_LIST && in.readUnsignedByte() == element, "Invalid list type");
        int count = in.readInt();
        check(count >= min && count <= max, "Invalid list length");
        return count;
    }

    private String text() throws IOException {
        String value = in.readUTF();
        textRemaining -= value.length();
        check(textRemaining >= 0, "Palette text exceeds preview budget");
        return value;
    }

    private State state() throws IOException {
        String id = null;
        Map<String, String> props = null;
        for (int tag; (tag = in.readUnsignedByte()) != Tag.TAG_END;) {
            switch (in.readUTF()) {
                case "Name" -> {
                    check(tag == Tag.TAG_STRING && id == null, "Invalid block name");
                    id = text();
                }
                case "Properties" -> {
                    check(tag == Tag.TAG_COMPOUND && props == null, "Invalid properties");
                    props = new HashMap<>();
                    for (int type; (type = in.readUnsignedByte()) != Tag.TAG_END;) {
                        check(type == Tag.TAG_STRING && --propertiesRemaining >= 0, "Invalid property");
                        check(props.put(text(), text()) == null, "Duplicate property");
                    }
                }
                default -> skip(tag, 3);
            }
        }
        check(id != null && !id.isEmpty(), "Missing block name");
        return new State(id, props == null ? Map.of() : props);
    }

    // Avoid constructing two transient Strings per block in a large structure.
    private String blockField() throws IOException {
        int length = in.readUnsignedShort();
        if (length>fieldName.length || length<2) {
            in.skipNBytes(length);
            return "";
        }
        in.readFully(fieldName,0,length);
        String expected=switch (length) {
            case 2 -> "id";
            case 3 -> fieldName[0]=='n' ? "nbt" : "pos";
            case 4 -> "Item";
            case 5 -> "state";
            case 6 -> "Filter";
            default -> "";
        };
        for (int i=0; i<length;i++) if(fieldName[i]!=expected.charAt(i)) return "";
        return expected;
    }

    // Only billing identifiers. Do not materialize ghost filter contents,
    // arbitrary components, inventory lists, or a second block-entity tree.
    private String itemId() throws IOException {
        String id=null;
        for (int tag; (tag=in.readUnsignedByte())!=Tag.TAG_END;) {
            String field=blockField();
            if (tag==Tag.TAG_STRING && field.equals("id")) {
                String item=in.readUTF();
                if(item.length()<=256)id=item;
            } else skip(tag,5);
        }
        return id;
    }

    private void block(int i) throws IOException {
        int pos = -1, state = -1;
        String filter=null;
        String skin=null;
        for (int tag; (tag = in.readUnsignedByte()) != Tag.TAG_END;) {
            switch (blockField()) {
                case "pos" -> {
                    check(pos == -1, "Duplicate position");
                    list(tag, Tag.TAG_INT, 3, 3);
                    int x = in.readInt(), y = in.readInt(), z = in.readInt();
                    check((x | y | z) >>> 10 == 0, "Invalid coordinates");
                    pos = x | y << 10 | z << 20;
                }
                case "nbt" -> {
                    if(tag!=Tag.TAG_COMPOUND) { skip(tag,3); break; }
                    for(int kind;(kind=in.readUnsignedByte())!=Tag.TAG_END;) {
                        String field=blockField();
                        if (kind==Tag.TAG_COMPOUND && field.equals("Filter"))filter=itemId();
                        else if(kind==Tag.TAG_COMPOUND && field.equals("Item"))skin=itemId();
                        else skip(kind,4);
                    }
                }
                case "state" -> {
                    check(state == -1 && tag == Tag.TAG_INT, "Invalid state");
                    state = in.readInt();
                    check(state >= 0 && state < MAX_PALETTE, "Invalid state index");
                }
                default -> skip(tag, 3);
            }
        }
        check(pos >= 0 && state >= 0, "Missing position or state");
        positions[i] = pos;
        types[i] = (short) state;
        if(Blueprint.isPhysicalFilter(filter))accessories.merge(new Accessory(state,true,filter),1,Integer::sum);
        if(skin!=null)accessories.merge(new Accessory(state,false,skin),1,Integer::sum);
        check(accessories.size()<=1024,"Too many accessory variants");
    }

    private void skipString() throws IOException {
        in.skipNBytes(in.readUnsignedShort());
    }

    /** Skip unknown/unused tags without allocating arrays or building an NBT tree. */
    private void skip(int tag, int depth) throws IOException {
        check(depth < 48, "NBT nesting too deep");
        checkCancelled(cancelled);
        switch (tag) {
            case Tag.TAG_BYTE -> in.skipNBytes(1);
            case Tag.TAG_SHORT -> in.skipNBytes(2);
            case Tag.TAG_INT, Tag.TAG_FLOAT -> in.skipNBytes(4);
            case Tag.TAG_LONG, Tag.TAG_DOUBLE -> in.skipNBytes(8);
            case Tag.TAG_STRING -> skipString();
            case Tag.TAG_BYTE_ARRAY, Tag.TAG_INT_ARRAY, Tag.TAG_LONG_ARRAY -> {
                int width = tag == Tag.TAG_BYTE_ARRAY ? 1 : tag == Tag.TAG_INT_ARRAY ? 4 : 8;
                int length = in.readInt();
                check(length >= 0 && length <= UNPACKED / width, "Invalid array length");
                in.skipNBytes((long) length * width);
            }
            case Tag.TAG_COMPOUND -> {
                for (int type; (type = in.readUnsignedByte()) != Tag.TAG_END;) {
                    skipString();
                    skip(type, depth + 1);
                }
            }
            case Tag.TAG_LIST -> {
                int type = in.readUnsignedByte();
                int length = in.readInt();
                check(length >= 0 && length <= UNPACKED && (length == 0 || type != Tag.TAG_END), "Invalid list length");
                int width = switch (type) {
                    case Tag.TAG_BYTE -> 1;
                    case Tag.TAG_SHORT -> 2;
                    case Tag.TAG_INT, Tag.TAG_FLOAT -> 4;
                    case Tag.TAG_LONG, Tag.TAG_DOUBLE -> 8;
                    default -> 0;
                };
                if (width != 0) in.skipNBytes((long) length * width);
                else for (int i = 0; i < length; i++) skip(type, depth + 1);
            }
            default -> throw new IOException("Unknown NBT type");
        }
    }
}
