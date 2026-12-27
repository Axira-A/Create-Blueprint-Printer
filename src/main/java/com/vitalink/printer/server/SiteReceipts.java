package com.vitalink.printer.server;

import com.vitalink.printer.Printer;
import com.vitalink.printer.Tier;
import com.vitalink.printer.server.Materials.Bag;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.common.util.INBTSerializable;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;

import java.util.*;
import java.util.function.Supplier;

/**
 * Chunk-local evidence survives a different save order for player, overworld
 * SavedData and terrain. A material total is counted once per paid unit, in
 * the chunk of its first cell. The other cells carry only a sparse bitmap.
 * Nothing here grants a claim by comparing the type of an arbitrary block.
 */
final class SiteReceipts implements INBTSerializable<CompoundTag> {
    private static final DeferredRegister<AttachmentType<?>> TYPES =
        DeferredRegister.create(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, Printer.ID);
    private static final Supplier<AttachmentType<SiteReceipts>> PROOF =
        TYPES.register("construction", () -> AttachmentType.serializable(SiteReceipts::new).build());

    static void register(IEventBus bus) {
        TYPES.register(bus);
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(
            (net.neoforged.neoforge.event.level.ChunkEvent.Load event) -> {
                if (!(event.getLevel() instanceof ServerLevel level) || !level.getServer().isSameThread()
                        || !(event.getChunk() instanceof LevelChunk chunk)) return;
                JobBook book = ServerJobs.current();
                if (book != null && !book.stopping) retire(chunk, book);
            });
    }

    private static final class Part {
        // Each word covers a 16 by 4 strip at one height. Unused strips cost nothing.
        final Int2LongOpenHashMap present = new Int2LongOpenHashMap();
        final Int2LongOpenHashMap changed = new Int2LongOpenHashMap();
        final Bag spent = new Bag();

        static int row(BlockPos pos) { return (pos.getY()<<2) | ((pos.getZ() & 15) >>> 2); }
        static long bit(BlockPos pos) { return 1L << ((pos.getX()&15) | ((pos.getZ()&3)<<4)); }
        static boolean has(Int2LongOpenHashMap words, BlockPos pos) {
            return (words.get(row(pos)) & bit(pos)) != 0;
        }
        static void mark(Int2LongOpenHashMap words, BlockPos pos, boolean value) {
            int row=row(pos);
            long next=value ? words.get(row) | bit(pos) : words.get(row) & ~bit(pos);
            if (next==0) words.remove(row);
            else words.put(row,next);
        }
        static long[] pack(Int2LongOpenHashMap words) {
            long[] pairs=new long[words.size()*2];
            int i=0;
            for (var pair : words.int2LongEntrySet()) {
                pairs[i++]=pair.getIntKey();
                pairs[i++]=pair.getLongValue();
            }
            return pairs;
        }
        static void unpack(long[] pairs, Int2LongOpenHashMap words) {
            if ((pairs.length & 1)!=0) throw new IllegalArgumentException("Invalid claim bitmap");
            for(int i=0;i<pairs.length;i+=2) words.put(Math.toIntExact(pairs[i]),pairs[i+1]);
        }
    }

    private final Map<UUID,Part> entries = new HashMap<>();
    private CompoundTag invalid;
    private boolean needsSweep;

    // A block changed by someone else cannot be refunded. Its proof must
    // survive an out-of-order save, but not live forever in a busy chunk.
    static void retire(LevelChunk chunk, JobBook book) {
        var data = chunk.getExistingDataOrNull(PROOF);
        if (data == null || !data.retireSavedOrders(book)) return;
        if (data.entries.isEmpty() && data.invalid == null) chunk.removeData(PROOF);
        chunk.setUnsaved(true);
    }

    boolean retireSavedOrders(JobBook book) {
        if (!needsSweep) return false;
        needsSweep = false;
        return entries.keySet().removeIf(book::canRetire);
    }

    @Override public CompoundTag serializeNBT(HolderLookup.Provider registry) {
        var root=invalid==null ? new CompoundTag() : invalid.copy();
        entries.forEach((id,part)->{
            var tag=new CompoundTag();
            tag.putLongArray("placed",Part.pack(part.present));
            if(!part.changed.isEmpty()) tag.putLongArray("changed",Part.pack(part.changed));
            if(!part.spent.isEmpty()) tag.put("spent",part.spent.save(registry));
            root.put(id.toString(),tag);
        });
        return root;
    }

    @Override public void deserializeNBT(HolderLookup.Provider registry,CompoundTag root) {
        entries.clear();
        needsSweep = true;
        invalid=null;
        for(String id : root.getAllKeys()) {
            var tag=root.getCompound(id);
            try {
                var part=new Part();
                Part.unpack(tag.getLongArray("placed"),part.present);
                Part.unpack(tag.getLongArray("changed"),part.changed);
                part.spent.load(tag.getList("spent",Tag.TAG_COMPOUND),registry);
                entries.put(UUID.fromString(id),part);
            } catch (RuntimeException badEntry) {
                if(invalid==null)invalid=new CompoundTag();
                invalid.put(id,tag.copy());
                JobBook.LOG.warn("Preserved unreadable chunk receipt for {}",id,badEntry);
            }
        }
    }

    private static LevelChunk loaded(ServerLevel level,BlockPos pos) {
        return level.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4);
    }

    private static Part find(ServerLevel level,UUID id,BlockPos pos) {
        var chunk=loaded(level,pos);
        var data=chunk==null ? null : chunk.getExistingDataOrNull(PROOF);
        return data==null ? null : data.entries.get(id);
    }

    static boolean owns(ServerLevel level,Job job,BlockPos pos) {
        if (!job.witnessed) return true;
        var part=find(level,job.id,pos);
        return part!=null && Part.has(part.present,pos);
    }

    static boolean edited(ServerLevel level,Job job,BlockPos pos) {
        var part=find(level,job.id,pos);
        return part!=null && Part.has(part.changed,pos);
    }

    static void changed(ServerLevel level,Job job,BlockPos pos) {
        if (!job.witnessed) return;
        var part=find(level,job.id,pos);
        if (part==null || !Part.has(part.present,pos)) return;
        Part.mark(part.present,pos,false);
        Part.mark(part.changed,pos,true);
        loaded(level,pos).setUnsaved(true);
    }

    static void placed(ServerLevel level,Job job,int index) {
        if (!job.witnessed) return;
        boolean first=true;
        for (var cell : job.plan.units.get(index).cells()) {
            var chunk=Objects.requireNonNull(loaded(level,cell.pos()),"Construction chunk unloaded");
            // Spawn chunks may predate the ServerStarted event.
            var data = chunk.getData(PROOF);
            if (data.needsSweep && ServerJobs.current() != null) {
                retire(chunk, ServerJobs.current());
                data = chunk.getData(PROOF);
            }
            var part=data.entries.computeIfAbsent(job.id,k->new Part());
            if (first && job.tier!=Tier.CREATIVE) part.spent.mergeAll(job.cost(index),1);
            Part.mark(part.present,cell.pos(),true);
            chunk.setUnsaved(true);
            first=false;
        }
    }

    static void deduct(ServerLevel level,Job job,int index,Map<Materials.Key, Long> cost) {
        if (!job.witnessed || job.tier==Tier.CREATIVE) return;
        var pos=job.plan.units.get(index).cells().getFirst().pos();
        var part=find(level,job.id,pos);
        if (part==null) return;
        part.spent.mergeAll(cost,-1);
        loaded(level,pos).setUnsaved(true);
    }

    static void removed(ServerLevel level,Job job,int index,Map<Materials.Key, Long> cost) {
        if (!job.witnessed) return;
        deduct(level,job,index,cost);
        for (var cell : job.plan.units.get(index).cells()) {
            var chunk=loaded(level,cell.pos());
            var data=chunk==null ? null : chunk.getExistingDataOrNull(PROOF);
            var part=data==null ? null : data.entries.get(job.id);
            if (part==null) continue;
            Part.mark(part.present,cell.pos(),false);
            if (part.present.isEmpty() && part.changed.isEmpty() && part.spent.isEmpty()) data.entries.remove(job.id);
            if (data.entries.isEmpty() && data.invalid==null) chunk.removeData(PROOF);
            chunk.setUnsaved(true);
        }
    }

    static CompoundTag site(Job job) {
        var tag=new CompoundTag();
        tag.putUUID("order",job.id);
        tag.putUUID("owner",job.owner);
        tag.putString("level",job.dimension.location().toString());
        tag.putLongArray("chunks",job.plan.chunks.toLongArray());
        return tag;
    }

    /** This path runs only if a paid player's inventory survived but the
     * corresponding order did not. Read loaded chunks without ticking,
     * ticketing or modifying any construction. */
    static final class Lost {
        final CompoundTag site;
        final UUID id,owner;
        final long[] chunks;
        private final Bag spent=new Bag();
        private int next;
        Lost(CompoundTag site) {
            this.site=site;
            id=site.getUUID("order");
            owner=site.getUUID("owner");
            chunks=site.getLongArray("chunks");
            if (chunks.length==0) throw new IllegalArgumentException("Missing site chunks");
        }
        private boolean check(JobBook book,MinecraftServer server) {
            if(book.local.waiting(owner,id))return false;
            var account=book.account(owner);
            var paid=account.unverified.get(id);
            if (paid==null) return true;
            var level=server.getLevel(ResourceKey.create(Registries.DIMENSION,ResourceLocation.parse(site.getString("level"))));
            if (level==null)return false;
            for(int n=0;n<16 && next<chunks.length;n++) {
                long key=chunks[next];
                var chunk=level.getChunkSource().getChunkNow(ChunkPos.getX(key),ChunkPos.getZ(key));
                if(chunk==null)return false;
                var data=chunk.getExistingDataOrNull(PROOF);
                if(data!=null) {
                    if(data.invalid!=null && data.invalid.contains(id.toString()))return false;
                    Part part=data.entries.get(id);
                    if(part!=null)spent.mergeAll(part.spent,1);
                }
                next++;
            }
            if(next<chunks.length)return false;
            LocalReceipts.subtract(paid,spent);
            account.storage.mergeAll(paid,1);
            account.unverified.remove(id);
            book.closeOrder(id);
            JobBook.LOG.info("Reconciled paid order {} from {} saved chunks, credited {} kinds",id,chunks.length,paid.size());
            return true;
        }
    }

    static void poll(JobBook book,MinecraftServer server) {
        for(int i=Math.min(book.lost.size(),4);i>0;i--) {
            var head=book.lost.pollFirstEntry();
            try {
                if(head.getValue().check(book,server)) { book.setDirty(); continue; }
            } catch (RuntimeException failure) {
                JobBook.LOG.debug("Site receipt not available yet",failure);
            }
            book.lost.putLast(head.getKey(),head.getValue());
        }
    }
}
