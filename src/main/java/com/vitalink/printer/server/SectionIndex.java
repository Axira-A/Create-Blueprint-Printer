package com.vitalink.printer.server;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Packed block positions split by 16^3 world section. Growing or shrinking a
 * site never needs to rehash the individual cells in other sections. Isolated
 * positions need no table. Dense sections use one reference per block.
 */
final class SectionIndex<T> {
    private static final int DENSE_AT = 768;
    private static final int SPARSE_AT = 128;
    private final Long2ObjectOpenHashMap<Page<T>> pages = new Long2ObjectOpenHashMap<>();
    private int size;

    private static short offset(long pos) {
        return (short) ((BlockPos.getX(pos) & 15) | ((BlockPos.getZ(pos) & 15) << 4) | ((BlockPos.getY(pos) & 15) << 8));
    }

    int size() { return size; }
    boolean isEmpty() { return size == 0; }
    boolean containsKey(long pos) { return get(pos) != null; }

    T get(long pos) {
        var page = pages.get(SectionPos.blockToSection(pos));
        return page == null ? null : page.get(offset(pos));
    }

    T put(long pos, T value) {
        Objects.requireNonNull(value);
        long key = SectionPos.blockToSection(pos);
        var page = pages.get(key);
        if (page == null) {
            page = new Page<>();
            pages.put(key, page);
        }
        T old = page.put(offset(pos), value);
        if (old == null) size++;
        return old;
    }

    T remove(long pos) {
        long key = SectionPos.blockToSection(pos);
        var page = pages.get(key);
        if (page == null) return null;
        T old = page.remove(offset(pos));
        if (old != null) {
            size--;
            if (page.used == 0) pages.remove(key);
        }
        return old;
    }

    /** Diagnostic snapshot only. Construction order is defined by PrintPlan.units. */
    List<T> values() {
        var all = new ArrayList<T>(size);
        for (var page : pages.values()) {
            if (page.dense != null) {
                for (T value : page.dense) if (value != null) all.add(value);
            } else if (page.sparse != null) all.addAll(page.sparse.values());
            else all.add(page.first);
        }
        return all;
    }

    private static final class Page<T> {
        int used;
        short firstKey;
        T first;
        Short2ObjectOpenHashMap<T> sparse;
        T[] dense;

        T get(short key) {
            if (dense != null) return dense[key];
            if (sparse != null) return sparse.get(key);
            return key == firstKey ? first : null;
        }

        @SuppressWarnings("unchecked")
        T put(short key, T value) {
            if (dense != null) {
                T old = dense[key];
                if (old == null) used++;
                dense[key] = value;
                return old;
            }
            if (sparse == null) {
                if (used == 0 || firstKey == key) {
                    T old = first;
                    first = value;
                    firstKey = key;
                    used = 1;
                    return old;
                }
                sparse = new Short2ObjectOpenHashMap<>(4);
                sparse.put(firstKey, first);
                first = null;
            }
            T old = sparse.put(key, value);
            if (old == null && ++used >= DENSE_AT) {
                dense = (T[]) new Object[4096];
                for (var entry : sparse.short2ObjectEntrySet()) dense[entry.getShortKey()] = entry.getValue();
                sparse = null;
            }
            return old;
        }

        T remove(short key) {
            if (dense != null) {
                T old = dense[key];
                if (old == null) return null;
                dense[key] = null;
                if (--used == SPARSE_AT) {
                    sparse = new Short2ObjectOpenHashMap<>(used);
                    for (short k = 0; k < dense.length; k++) if (dense[k] != null) sparse.put(k, dense[k]);
                    dense = null;
                }
                return old;
            }
            if (sparse != null) {
                T old = sparse.remove(key);
                if (old != null && --used == 1) {
                    var entry = sparse.short2ObjectEntrySet().iterator().next();
                    firstKey = entry.getShortKey();
                    first = entry.getValue();
                    sparse = null;
                }
                return old;
            }
            if (key != firstKey) return null;
            T old = first;
            first = null;
            used = 0;
            return old;
        }
    }
}
