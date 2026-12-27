package com.vitalink.printer.server;

import com.vitalink.printer.server.Materials.Bag;
import com.vitalink.printer.server.Materials.Key;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;

/** Only the indeterminate transfer is held. Never retry the side effect itself.
 * An aborted withdrawal earns a credit only for a verified debit. An interrupted
 * insertion earns a credit only for the undelivered remainder. */
record NetworkReview(UUID transaction, UUID job, UUID owner, int network, Key key, long amount,
                     long before, boolean withdrawal, boolean claim) {
    interface Witness {
        long amount();
        void close();
    }

    record Guard(Witness witness, int until) {}

    static long transfer(JobBook book, ServerPlayer player, UUID job, Key key, long amount, boolean withdraw) {
        return transfer(book,player,job,key,amount,withdraw,true);
    }

    /** A single durable network stamp covers an entire order or inbox page. */
    static final class Delivery {
        private final boolean claim;
        Delivery(boolean claim) { this.claim=claim; }
        private final java.util.Map<Integer,Bag> sent = new java.util.LinkedHashMap<>();
        long send(JobBook book, ServerPlayer player, UUID job, Key key, long amount, boolean automatic) {
            return transfer(book,player,job,key,amount,false,automatic,this);
        }
        void finish(JobBook book, ServerPlayer player, UUID job, LocalReceipts.Kind kind) {
            sent.forEach((id,bag)->LocalReceipts.record(book,player,job,kind,bag,id));
            sent.clear();
        }
    }

    static long transfer(JobBook book, ServerPlayer player, UUID job, Key key, long amount, boolean withdraw, boolean automatic) {
        return transfer(book,player,job,key,amount,withdraw,automatic,null);
    }

    private static long transfer(JobBook book, ServerPlayer player, UUID job, Key key, long amount, boolean withdraw,
                                 boolean automatic, Delivery delivery) {
        if (amount <= 0 || !Materials.hasNetwork()) return 0;
        int id;
        long before;
        try {
            id = Materials.networkId(player);
            if (id < 0) return 0;
            before = Materials.networkBalance(player, key, id);
        } catch (RuntimeException | LinkageError badReading) {
            JobBook.LOG.warn("Storage query unavailable for {}", job, badReading);
            return 0;
        }
        if (before < 0) return 0;
        long moved;
        try {
            moved = NetworkProof.transfer(player,id,key,amount,withdraw,automatic);
        } catch (RuntimeException | LinkageError failure) {
            var review = new NetworkReview(UUID.randomUUID(), job, player.getUUID(), id, key, amount, before, withdraw, delivery!=null && delivery.claim);
            long exact = review.observed(player);
            if (exact >= 0) {
                if (delivery!=null && exact>0) delivery.sent.computeIfAbsent(id,ignored->new Bag()).add(key,exact);
                return exact;
            }
            review.defer(book,player);
            JobBook.LOG.warn("Deferring uncertain transfer {} of order {}", review.transaction, job, failure);
            ServerJobs.notice(player, "维度网络响应异常，正在复查本笔材料");
            // The call is not retried. On refund keep the amount out of free
            // storage until reconciliation. On capture force full compensation.
            return withdraw ? 0 : amount;
        }
        if (delivery!=null && moved>0) delivery.sent.computeIfAbsent(id,ignored->new Bag()).add(key,moved);
        return moved;
    }

    void defer(JobBook book, ServerPlayer player) {
        book.pending.put(transaction,this);
        book.setDirty();
        if (book.journal!=null)
            book.journal.record(job,owner,"REVIEW " + LocalReceipts.encode(save(player.registryAccess())));
        if (book.observers.size() >= 64) return;
        try {
            var witness = NetworkProof.watch(player,this);
            if (witness!=null) book.observers.put(transaction,new Guard(witness,player.server.getTickCount()+200));
        } catch (RuntimeException | LinkageError unavailable) {
            JobBook.LOG.debug("No live witness for {}", transaction, unavailable);
        }
    }

    private long observed(ServerPlayer player) {
        try { return difference(Materials.networkBalance(player, key, network)); }
        catch (RuntimeException | LinkageError stillOffline) { return -1; }
    }

    long difference(long after) {
        if (after < 0) return -1;
        long diff = withdrawal ? before - after : after - before;
        return diff >= 0 && diff <= amount ? diff : -1;
    }

    static void detach(JobBook book) {
        book.observers.values().forEach(guard -> guard.witness().close());
        book.observers.clear();
    }

    static void poll(JobBook book, MinecraftServer server) {
        // Never open a new observation window on a historical receipt. A
        // later balance, including an identical change by another machine,
        // cannot establish the result of that original transaction.
        for (var id : java.util.List.copyOf(book.observers.keySet())) {
            var guard = book.observers.get(id);
            var review = book.pending.get(id);
            long exact = -1;
            if (review != null) {
                try { exact = guard.witness().amount(); }
                catch (RuntimeException | LinkageError unavailable) { /* retry while observation is continuous */ }
                if (exact < 0 && server.getTickCount() < guard.until()) continue;
            }
            guard.witness().close();
            book.observers.remove(id);
            if (exact >= 0 && exact <= review.amount) review.settle(book,exact);
        }
    }

    private void settle(JobBook book, long exact) {
        if (!book.pending.containsKey(transaction) || exact<0 || exact>amount) return;
        long due = withdrawal ? exact : amount-exact;
        if (due > 0) book.account(owner).storage.add(key,due);
        book.pending.remove(transaction);
        book.settledChecks.add(transaction);
        JobBook.LOG.info("Reconciled network receipt {}: credited {}", transaction,due);
        book.setDirty();
    }

    /** Replay an indeterminate transfer only if the saved world predates its
     * reservation. No inventory call is made during journal recovery. */
    void restore(JobBook book) {
        if (book.settledChecks.contains(transaction) || book.pending.putIfAbsent(transaction,this)!=null) return;
        if (!withdrawal) {
            if (claim) {
                var storage=book.account(owner).storage;
                storage.add(key,-Math.min(amount,storage.count(key)));
            } else {
                var order=book.jobs.get(job);
                if (order!=null && order.stage!=Job.Stage.BUILDING)
                    order.previouslyDelivered.computeIfAbsent(owner,ignored->new Bag()).add(key,amount);
            }
        }
        book.setDirty();
    }

    CompoundTag save(HolderLookup.Provider registry) {
        CompoundTag data = new CompoundTag();
        data.putUUID("transaction", transaction);
        data.putUUID("job", job);
        data.putUUID("owner", owner);
        data.putInt("network", network);
        var line = new Bag();
        line.add(key, amount);
        data.put("material", line.save(registry));
        data.putLong("before", before);
        data.putBoolean("withdraw", withdrawal);
        data.putBoolean("claim",claim);
        return data;
    }

    static NetworkReview read(CompoundTag data, HolderLookup.Provider registry) {
        var line = new Bag();
        line.load(data.getList("material", Tag.TAG_COMPOUND), registry);
        if (line.size() != 1) throw new IllegalArgumentException("Invalid network receipt");
        var entry = line.firstEntry();
        return new NetworkReview(data.getUUID("transaction"), data.getUUID("job"), data.getUUID("owner"),
            data.getInt("network"), entry.getKey(), entry.getValue(), data.getLong("before"), data.getBoolean("withdraw"),data.getBoolean("claim"));
    }
}
