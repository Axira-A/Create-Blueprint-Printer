package com.vitalink.printer.server;

import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Wire;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.AbstractList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.RandomAccess;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.zip.GZIPOutputStream;

/** Creates a separate, content-addressed visual blueprint for teammates.
 * The worker only reads immutable local coordinates, block states and frozen registries.
 * It never forwards the original bytes, file name, block configuration or unused palette entries. */
final class SharedPreview {
    private SharedPreview() {}

    static CompletableFuture<Blueprint> create(Blueprint original) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return encode(original);
                } catch (IOException invalid) {
                    throw new CompletionException(invalid);
                }
            }, Wire.WORK);
        } catch (RejectedExecutionException busy) {
            return CompletableFuture.failedFuture(busy);
        }
    }

    private static Blueprint encode(Blueprint source) throws IOException {
        BlockPos size = source.size().immutable();
        int count = source.cells().size();
        if (size.getX() < 1 || size.getY() < 1 || size.getZ() < 1
                || size.getX() > 1024 || size.getY() > 1024 || size.getZ() > 1024
                || (long) size.getX() * size.getY() * size.getZ() > 67_108_864L
                || count < 1 || count > 524_288) throw new IOException("Invalid shared preview dimensions");

        var palette = new LinkedHashMap<BlockState, Integer>();
        int[] positions = new int[count];
        short[] indices = new short[count];
        var compressed = new BoundedBytes();
        try (var gzip = new GZIPOutputStream(compressed, 16_384);
             var out = new DataOutputStream(new BufferedOutputStream(gzip, 16_384))) {
            field(out, Tag.TAG_COMPOUND, "");
            vector(out, "size", size);
            if(source.physical()!=null){
                field(out,Tag.TAG_COMPOUND,"printer_visual");
                source.physical().visualTag().write(out);
            }
            compounds(out, "blocks", count);
            int index = 0;
            for (var cell : source.cells()) {
                BlockPos p = cell.pos();
                if (source.physical()==null && (p.getX() < 0 || p.getY() < 0 || p.getZ() < 0
                        || p.getX() >= size.getX() || p.getY() >= size.getY() || p.getZ() >= size.getZ()))
                    throw new IOException("Expected source coordinates");
                Integer type = palette.get(cell.state());
                if (type == null) {
                    if (palette.size() >= 16_384) throw new IOException("Too many block states");
                    type = palette.size();
                    palette.put(cell.state(), type);
                }
                positions[index] = p.getX() | p.getY() << 10 | p.getZ() << 20;
                indices[index++] = type.shortValue();
                vector(out, "pos", p);
                field(out, Tag.TAG_INT, "state");
                out.writeInt(type);
                if(!cell.nbt().isEmpty()){
                    var visual=com.vitalink.printer.CopycatSkins.visual(cell.state(),cell.nbt());
                    if(!visual.isEmpty()){
                        field(out,Tag.TAG_COMPOUND,"nbt");
                        visual.write(out);
                    }
                }
                out.writeByte(Tag.TAG_END);
            }
            writePalette(out, palette);
            out.writeByte(Tag.TAG_END);
            if (out.size() > (64 << 20)) throw new IOException("Shared preview exceeds decoded size limit");
        }

        byte[] bytes = compressed.toByteArray();
        if(source.physical()!=null)return Blueprint.readVisual("",bytes);
        var cells = new Cells(positions, indices, palette.keySet().toArray(BlockState[]::new));
        return new Blueprint(Blueprint.digest(bytes), "", size, cells, bytes);
    }

    private static void field(DataOutputStream out, int type, String name) throws IOException {
        out.writeByte(type);
        out.writeUTF(name);
    }

    private static void compounds(DataOutputStream out, String name, int count) throws IOException {
        field(out, Tag.TAG_LIST, name);
        out.writeByte(Tag.TAG_COMPOUND);
        out.writeInt(count);
    }

    private static void vector(DataOutputStream out, String name, BlockPos pos) throws IOException {
        field(out, Tag.TAG_LIST, name);
        out.writeByte(Tag.TAG_INT);
        out.writeInt(3);
        out.writeInt(pos.getX());
        out.writeInt(pos.getY());
        out.writeInt(pos.getZ());
    }

    private static <T extends Comparable<T>> String value(BlockState state, Property<T> property) {
        return property.getName(state.getValue(property));
    }

    private static void writePalette(DataOutputStream out, Map<BlockState, Integer> palette) throws IOException {
        // Match the streaming client's limits. Omitting defaults keeps complex states compact.
        int text = 1 << 20, properties = 32_768;
        compounds(out, "palette", palette.size());
        for (BlockState state : palette.keySet()) {
            String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
            if ((text -= id.length()) < 0) throw new IOException("Shared preview palette too large");
            field(out, Tag.TAG_STRING, "Name");
            out.writeUTF(id);
            BlockState defaults = state.getBlock().defaultBlockState();
            if (state != defaults) {
                field(out, Tag.TAG_COMPOUND, "Properties");
                for (var property : state.getProperties()) {
                    if (state.getValue(property).equals(defaults.getValue(property))) continue;
                    String name = property.getName(), value = value(state, property);
                    if (--properties < 0 || (text -= name.length() + value.length()) < 0)
                        throw new IOException("Shared preview properties too large");
                    field(out, Tag.TAG_STRING, name);
                    out.writeUTF(value);
                }
                out.writeByte(Tag.TAG_END);
            }
            out.writeByte(Tag.TAG_END);
        }
    }

    /** Check before growing the byte array, including when the gzip trailer is written. */
    private static final class BoundedBytes extends ByteArrayOutputStream {
        @Override public void write(byte[] data, int offset, int length) {
            if (length > Blueprint.MAX_BYTES - count) throw new IllegalArgumentException("Shared preview exceeds 8 MiB");
            super.write(data, offset, length);
        }

        @Override public void write(int data) {
            if (count >= Blueprint.MAX_BYTES) throw new IllegalArgumentException("Shared preview exceeds 8 MiB");
            super.write(data);
        }
    }

    /** Six bytes per cell, without retaining the source cells or their mutable NBT. */
    private static final class Cells extends AbstractList<Blueprint.Cell> implements RandomAccess {
        private final int[] positions;
        private final short[] indices;
        private final BlockState[] palette;

        Cells(int[] positions, short[] indices, BlockState[] palette) {
            this.positions = positions;
            this.indices = indices;
            this.palette = palette;
        }

        @Override public int size() { return positions.length; }

        @Override public Blueprint.Cell get(int index) {
            int p = positions[index];
            var pos = new BlockPos(p & 1023, (p >>> 10) & 1023, p >>> 20);
            return new Blueprint.Cell(pos, palette[indices[index]], new CompoundTag());
        }
    }
}
