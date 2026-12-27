package com.vitalink.printer.server;

import com.vitalink.printer.server.Materials.Bag;
import com.vitalink.printer.server.Materials.Key;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;

import java.util.*;

/**
 * The stable contributor order partitions each material into contiguous ranges.
 * Keep one index entry per payer transition, not one receipt per placed block.
 * Replaying the same prefix of the plan after a restart reproduces attribution even
 * when a middle block was broken or the owner cancelled a partial demolition.
 */
final class Payments {
    private final LinkedHashMap<UUID, Bag> deposits = new LinkedHashMap<>();
    final LinkedHashMap<UUID, Bag> due = new LinkedHashMap<>();
    private record Boundary(UUID payer, Map<UUID, Long> split) {}
    private final Map<Key, TreeMap<Integer, Boundary>> ranges = new HashMap<>();
    private final LinkedHashMap<UUID, Bag> remaining = new LinkedHashMap<>();
    private int committed;
    private boolean allocating;

    void migrate(UUID id, Key key, long balance) {
        if (deposits.isEmpty() || deposits.size() == 1 && deposits.containsKey(id) && !deposits.get(id).containsKey(key))
            credit(id, key, balance);
    }

    void credit(UUID id, Key key, long amount) {
        if (allocating) throw new IllegalStateException("Already committing");
        deposits.computeIfAbsent(id, ignored -> new Bag()).add(key, amount);
    }

    void commit(int index, Map<Key, Long> cost) {
        if (deposits.isEmpty()) return;
        if (index != committed) throw new IllegalStateException("Out of order receipt");
        if (!allocating) {
            deposits.forEach((id, bag) -> remaining.computeIfAbsent(id, ignored -> new Bag()).putAll(bag));
            allocating = true;
        }
        committed++;

        cost.forEach((key, total) -> {
            long left = total;
            var tree = ranges.computeIfAbsent(key, ignored -> new TreeMap<>());
            Map<UUID, Long> split = null;
            for (var entry : remaining.entrySet()) {
                long part = Math.min(left, entry.getValue().count(key));
                if (part == 0) continue;
                entry.getValue().add(key, -part);
                left -= part;
                if (left > 0 && split == null) split = new LinkedHashMap<>();
                if (split != null) split.put(entry.getKey(), part);
                if (left == 0) {
                    if (split != null || tree.isEmpty() || !tree.lastEntry().getValue().payer().equals(entry.getKey()))
                        tree.put(index, new Boundary(entry.getKey(), split));
                    break;
                }
            }
            if (left != 0) throw new IllegalStateException("Unfunded construction");
        });
    }

    private void refund(UUID id, Key key, long amount) {
        due.computeIfAbsent(id, ignored -> new Bag()).add(key, amount);
    }

    void dismantle(UUID owner, int index, Map<Key, Long> cost) {
        dismantle(owner,index,cost,Map.of());
    }

    /** A failed accessory can be a fraction of a split receipt. Allocate its
     * credit from the front, then skip precisely that prefix on removal. */
    void dismantle(UUID owner, int index, Map<Key, Long> cost, Map<Key, Long> alreadyReturned) {
        cost.forEach((key, total) -> {
            if (deposits.isEmpty()) { refund(owner, key, total); return; }
            var boundary = Objects.requireNonNull(ranges.get(key).floorEntry(index));
            if (boundary.getKey() == index && boundary.getValue().split() != null) {
                long skip = alreadyReturned.getOrDefault(key,0L);
                long outstanding = total;
                for (var part : boundary.getValue().split().entrySet()) {
                    long ignore = Math.min(skip,part.getValue());
                    skip -= ignore;
                    long send = Math.min(outstanding,part.getValue()-ignore);
                    if (send > 0) refund(part.getKey(),key,send);
                    outstanding -= send;
                    if (outstanding == 0) break;
                }
                if (outstanding != 0) throw new IllegalStateException("Split refund exceeds contribution");
            } else refund(boundary.getValue().payer(), key, total);
        });
    }

    void returnUnused(UUID owner, Bag escrow) {
        if (escrow.isEmpty()) return;
        if (deposits.isEmpty()) escrow.forEach((key, amount) -> refund(owner, key, amount));
        else {
            var unused = allocating ? remaining : deposits;
            verify(escrow);
            unused.forEach((id, bag) -> bag.forEach((key, amount) -> refund(id, key, amount)));
        }
        escrow.clear();
    }

    void verify(Bag escrow) {
        if (deposits.isEmpty()) return;
        Bag balance = new Bag();
        for (var bag : (allocating ? remaining : deposits).values()) balance.mergeAll(bag, 1);
        if (!balance.equals(escrow)) throw new IllegalStateException("Unbalanced contributor ledger");
    }

    private static ListTag save(Map<UUID, Bag> bags, HolderLookup.Provider registry) {
        ListTag result = new ListTag();
        bags.forEach((id, bag) -> {
            CompoundTag entry = new CompoundTag();
            entry.putUUID("payer", id);
            entry.put("balance", bag.save(registry));
            result.add(entry);
        });
        return result;
    }

    void save(CompoundTag tag, HolderLookup.Provider registry) {
        tag.putInt("committedUnits", committed);
        tag.put("deposits", save(deposits, registry));
        tag.put("due", save(due, registry));
    }

    private static void load(ListTag list, Map<UUID, Bag> bags, HolderLookup.Provider registry) {
        for (int i = 0; i < list.size(); i++) {
            var entry = list.getCompound(i);
            var bag = new Bag();
            bag.load(entry.getList("balance", Tag.TAG_COMPOUND), registry);
            if (bags.put(entry.getUUID("payer"), bag) != null) throw new IllegalArgumentException("Duplicate payer");
        }
    }

    void load(CompoundTag tag, HolderLookup.Provider registry) {
        committed = tag.getInt("committedUnits");
        load(tag.getList("deposits", Tag.TAG_COMPOUND), deposits, registry);
        load(tag.getList("due", Tag.TAG_COMPOUND), due, registry);
    }

    void restore(Job job) {
        if (deposits.isEmpty()) return;
        int count = committed;
        committed = 0;
        if (count < 0 || count > job.plan.units.size() || job.valid.length() > count)
            throw new IllegalArgumentException("Invalid construction ledger");
        for (int i = 0; i < count; i++) commit(i, job.plan.units.get(i).recipe().cost());
        if (job.stage != Job.Stage.BUILDING && job.stage != Job.Stage.DEMOLISH) verify(job.escrow);
    }
}
