package com.vitalink.printer.client;

import com.vitalink.printer.Blueprint;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.ToDoubleFunction;

/** One owner for projected files. Priority is distance, with -1 pinned and infinity idle. */
final class ProjectionCache {
    // Reserve space for both transfer buffers even when they alias a cached file.
    static final long LIMIT = (96L << 20) - 2L * Blueprint.MAX_BYTES;
    private final Map<String, Blueprint> files = new LinkedHashMap<>(8, .75f, true);
    private final ToDoubleFunction<String> distance;
    private final Consumer<String> release;

    ProjectionCache(ToDoubleFunction<String> distance, Consumer<String> release) {
        this.distance = distance;
        this.release = release;
    }

    // Conservative charge for cells, sparse index tables and section lists.
    static long cost(Blueprint b) {
        BlockPos s = b.size();
        long sections = ((s.getX() + 15L) >> 4) * ((s.getY() + 15L) >> 4) * ((s.getZ() + 15L) >> 4);
        int cells = b.cells().size();
        if(b.physical()!=null){
            sections=0;
            for(var frame:b.physical().parts()){
                BlockPos f=frame.size();
                sections+=((f.getX()+30L)>>4)*((f.getY()+15L)>>4)*((f.getZ()+15L)>>4);
            }
        }
        return b.bytes().length + 4096L + cells * 96L + Math.min(cells, sections) * 512L;
    }

    long bytes() {
        long bytes = 0;
        for (Blueprint b : files.values()) bytes += cost(b);
        return bytes;
    }

    int size() { return files.size(); }
    boolean contains(String hash) { return files.containsKey(hash); }
    Blueprint get(String hash) { return files.get(hash); }

    /** Do not evict until a replacement is actually available and fits. */
    boolean canFit(long extra, double priority) {
        int pinned = 0;
        for (Blueprint b : files.values()) {
            if (distance.applyAsDouble(b.hash()) > priority) continue;
            extra += cost(b);
            pinned++;
        }
        return pinned < 8 && extra <= LIMIT;
    }

    boolean put(Blueprint bp, double priority) {
        if (contains(bp.hash())) return true;
        long extra = cost(bp);
        long total = bytes() + extra;
        if (total > LIMIT || files.size() >= 8) {
            if (!canFit(extra, priority)) return false;
            // Stable sort preserves least-recently-used order within a priority.
            var candidates = new ArrayList<>(files.values());
            candidates.sort(Comparator.comparingDouble((Blueprint b) -> distance.applyAsDouble(b.hash())).reversed());
            for (Blueprint b : candidates) {
                if (total <= LIMIT && files.size() < 8) break;
                release.accept(b.hash());
                files.remove(b.hash());
                total -= cost(b);
            }
        }
        files.put(bp.hash(), bp);
        return true;
    }

    void trimIdle() {
        files.keySet().removeIf(hash -> {
            if (distance.applyAsDouble(hash) != Double.POSITIVE_INFINITY) return false;
            release.accept(hash);
            return true;
        });
    }

    void clear() {
        files.keySet().forEach(release);
        files.clear();
    }
}
