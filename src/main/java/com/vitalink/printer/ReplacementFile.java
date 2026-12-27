package com.vitalink.printer;

import com.vitalink.printer.Blueprint.Cell;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.world.level.block.state.BlockState;

import java.io.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/** Stream a replacement as a structure template. Do not build a second tree of up
 * to 524288 CompoundTags on the server, nor carry untrusted source inventories. */
final class ReplacementFile {
    private ReplacementFile() {}

    static Blueprint write(Blueprint source, List<Cell> cells) throws IOException {
        var indices = new IdentityHashMap<BlockState,Integer>();
        var palette = new ListTag();
        long remaining = 4L << 20;
        for (var cell : cells) {
            if (!indices.containsKey(cell.state())) {
                if (palette.size() >= 16384) throw new IOException("替换后方块种类超限");
                indices.put(cell.state(),palette.size());
                palette.add(NbtUtils.writeBlockState(cell.state()));
            }
            if (!cell.nbt().isEmpty() && (remaining -= cell.nbt().sizeInBytes()) < 0)
                throw new IOException("替换后配置超过 4 MiB");
        }
        var output = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new BufferedOutputStream(new GZIPOutputStream(output)))) {
            out.writeByte(Tag.TAG_COMPOUND);
            out.writeUTF("");
            vector(out,"size",source.size());
            out.writeByte(Tag.TAG_LIST);
            out.writeUTF("palette");
            palette.write(out);
            if (source.physical() != null) {
                out.writeByte(Tag.TAG_COMPOUND);
                out.writeUTF("printer_physics");
                source.physical().saveTag().write(out);
            }
            out.writeByte(Tag.TAG_LIST);
            out.writeUTF("blocks");
            out.writeByte(Tag.TAG_COMPOUND);
            out.writeInt(cells.size());
            var blank = new CompoundTag();
            for (var cell : cells) {
                vector(out,"pos",cell.pos());
                out.writeByte(Tag.TAG_INT);
                out.writeUTF("state");
                out.writeInt(indices.get(cell.state()));
                if (!cell.nbt().isEmpty()) {
                    out.writeByte(Tag.TAG_COMPOUND);
                    out.writeUTF("nbt");
                    var config = cell.nbt();
                    if (config.contains(BlockConfig.NATIVE)) {
                        config = config.copy();
                        var nativeData = config.getCompound(BlockConfig.NATIVE);
                        config.remove(BlockConfig.NATIVE);
                        config.merge(nativeData);
                    }
                    if (!cell.nbt().equals(BlockConfig.extract(cell.state(),config,blank)))
                        throw new IOException("无法无损保留设备配置 " + cell.pos().toShortString());
                    config.write(out);
                }
                out.writeByte(Tag.TAG_END);
            }
            out.writeByte(Tag.TAG_END);
            if (out.size() >= (64 << 20)) throw new IOException("替换后蓝图超过读取限制");
        }
        if (output.size() > Blueprint.MAX_BYTES) throw new IOException("替换后蓝图超过 8 MiB");
        var bytes = output.toByteArray();
        return new Blueprint(Blueprint.digest(bytes),source.name(),source.size(),List.copyOf(cells),bytes,source.physical());
    }

    private static void vector(DataOutput out,String name,BlockPos pos) throws IOException {
        out.writeByte(Tag.TAG_LIST);
        out.writeUTF(name);
        out.writeByte(Tag.TAG_INT);
        out.writeInt(3);
        out.writeInt(pos.getX());
        out.writeInt(pos.getY());
        out.writeInt(pos.getZ());
    }
}
