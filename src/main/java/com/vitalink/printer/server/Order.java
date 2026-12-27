package com.vitalink.printer.server;

import com.vitalink.printer.Tier;
import com.vitalink.printer.server.Materials.Bag;
import com.vitalink.printer.server.Materials.Key;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.*;

/**
 * Single server-thread quote and capture. No capability or inventory reference escapes
 * this operation. Quantities for bucket lines are mB on the receipt, buckets in slots.
 */
final class Order {
    private static final class Slot {
        final int source, index;
        int reserved;
        Slot(int source, int index) { this.source = source; this.index = index; }
    }
    private record Line(Key key, long amount, Slot slot, int count, int network) {
        String source() {
            return slot != null ? (slot.source == 0 ? "inventory" : "backpack")
                : network < 0 ? "change" : "network:" + network;
        }
        boolean container() { return slot != null && key.liquid(); }
    }
    private final JobBook book;
    private final ServerPlayer player;
    private final Job job;
    private final Bag needs;
    private final JobBook.Account account;
    private final Supplies supply;
    private final List<IItemHandler> handlers;
    private final Map<Integer,UUID> backpackIds;
    private final IdentityHashMap<Item, List<Slot>> slots = new IdentityHashMap<>();
    private final List<Line> lines = new ArrayList<>();
    private final List<Line> taken = new ArrayList<>();
    private final Bag available = new Bag();
    private final int net;

    private Order(JobBook book, ServerPlayer player, Job job) {
        this(book,player,job,job.plan.need);
    }

    static Bag availability(JobBook book,ServerPlayer player,Bag need) {
        var probe=new Order(book,player,null,need);
        probe.quote();
        return probe.available;
    }

    private Order(JobBook book, ServerPlayer player, Job job, Bag needs) {
        this.needs=needs;
        this.book = book;
        this.player = player;
        this.job = job;
        account = book.account(player.getUUID());
        supply = new Supplies(account, player);
        handlers=supply.sources;
        backpackIds=supply.backpackIds;
        net = account.source == 1 ? -1 : Materials.networkId(player);
    }

    /** A short quote returns the exact available quantities and performs no mutation. */
    static boolean pay(JobBook book, ServerPlayer owner, Job job) {
        if (!owner.getUUID().equals(job.owner) || !job.compiled)
            throw new IllegalArgumentException("付款人或工程无效");
        if (job.prepaid || job.tier == Tier.CREATIVE) {
            job.prepaid = true;
            return true;
        }
        if (job.stage != Job.Stage.CHECK && job.stage != Job.Stage.ACTIVE && job.stage != Job.Stage.QUEUED)
            throw new IllegalStateException("Cannot capture an order during construction");
        if (book.local.hasReceipts(job.owner)) book.local.reconcile(book, owner);
        if (book.local.waiting(job.id)) throw new IllegalStateException(LocalReceipts.WAITING);
        var order = new Order(book, owner, job);
        if (!order.quote()) {
            job.shortfall = job.plan.need.lines(order.available).stream().filter(line -> line.count() < line.needed()).toList();
            if (book == ServerJobs.current()) Quotes.retain(job,owner);
            return false;
        }
        order.capture();
        return true;
    }

    private boolean quote() {
        for (int h = 0; h < handlers.size(); h++) {
            var inventory = handlers.get(h);
            for (int i = 0; i < inventory.getSlots(); i++) {
                var stack = inventory.getStackInSlot(i);
                if (!stack.isEmpty()) slots.computeIfAbsent(stack.getItem(), ignored -> new ArrayList<>()).add(new Slot(h, i));
            }
        }
        if(job!=null) {
            job.payments.verify(job.escrow);
            available.putAll(job.escrow);
        }
        // Reserve exact items before convertible containers, even if the fluid
        // appeared first in the blueprint palette.
        for (int pass = 0; pass < 2; pass++) for (var entry : needs.entrySet()) {
            Key key = entry.getKey();
            if (key.liquid() != (pass == 1)) continue;
            long left = entry.getValue() - available.count(key);
            if (left < 0) throw new IllegalStateException("Overfunded order");
            if (left == 0) continue;
            if (key.liquid()) {
                long change = account.source == 2 ? 0 : Math.min(left, account.storage.count(key));
                if (change > 0) {
                    lines.add(new Line(key, change, null, 0, -1));
                    left -= change;
                }
                left -= reserveNetwork(key, left);
            }
            if (left > 0 && (!key.liquid() || Supplies.standardBucket(key))) {
                for (Slot slot : slots.getOrDefault(key.sample().getItem(), List.of())) {
                    var handler = handlers.get(slot.source);
                    var stack = handler.getStackInSlot(slot.index);
                    if (!ItemStack.isSameItemSameComponents(stack, key.sample())) continue;
                    int count = (int)Math.min(stack.getCount() - slot.reserved, key.liquid() ? (left+999)/1000 : left);
                    if (count <= 0) continue;
                    count = supply.extractable(slot.source, slot.index, stack, count + slot.reserved) - slot.reserved;
                    if (count <= 0) continue;
                    long amount = key.liquid() ? Math.min(left, 1000L * count) : count;
                    lines.add(new Line(key, amount, slot, count, -1));
                    slot.reserved += count;
                    left -= amount;
                    if (left == 0) break;
                }
            }
            if (!key.liquid()) left -= reserveNetwork(key, left);
            if (entry.getValue() > left) available.put(key, entry.getValue() - left);
        }
        return available.equals(needs);
    }

    private long reserveNetwork(Key key, long request) {
        if (request <= 0 || net < 0) return 0;
        long amount = Materials.simulate(player, key, request);
        if (amount > 0) lines.add(new Line(key, amount, null, 0, net));
        return amount;
    }

    private void capture() {
        var receipt = new LinkedHashMap<String, Bag>();
        for (var line : lines) receipt.computeIfAbsent(line.source(), ignored -> new Bag()).add(line.key, line.amount);
        if (book.journal != null) {
            var planned = new net.minecraft.nbt.CompoundTag();
            receipt.forEach((kind, bag) -> planned.put(kind, bag.save(player.registryAccess())));
            book.journal.record(job.id, job.owner, "ORDER " + planned);
        }
        try {
            for (var line : lines) capture(line);
        } catch (RuntimeException | LinkageError failure) {
            Collections.reverse(taken);
            for (var line : taken) rollback(line);
            book.setDirty();
            if (book.journal != null) book.journal.record(job.id, job.owner, "ABORT");
            throw failure;
        }
        for (var line : taken) {
            job.payments.credit(job.owner, line.key, line.amount);
            job.escrow.add(line.key, line.amount);
        }
        job.receipt.putAll(receipt);
        job.prepaid = true;
        job.shortfall = List.of();
        book.setDirty();
        // Bucket change is issued only after every withdrawal succeeded.
        for (var line : taken) if (line.container()) {
            account.storage.add(line.key, line.count * 1000L - line.amount);
            returnItems(line.slot, new ItemStack(Items.BUCKET, line.count));
        }
        if(book.journal!=null) {
            var local=new LinkedHashMap<Integer,Bag>();
            var change=new HashMap<Integer,Bag>();
            for(var line:taken) if(line.slot!=null) {
                int source=line.slot.source;
                long full=line.container() ? line.count*1000L : line.amount;
                local.computeIfAbsent(source,ignored->new Bag()).add(line.key,full);
                if(full>line.amount) change.computeIfAbsent(source,ignored->new Bag()).add(line.key,full-line.amount);
            }
            local.forEach((source,amounts)->LocalReceipts.record(book,player,job.id,LocalReceipts.Kind.PAY,
                amounts,-1,backpackIds.get(source),change.get(source)));
        }
        Bag dimension = receipt.get("network:" + net);
        if (dimension != null) LocalReceipts.record(book,player,job.id,LocalReceipts.Kind.PAY,dimension,net);
        if (book.journal != null) book.journal.record(job.id, job.owner, "PAID");
    }

    private void capture(Line line) {
        Key key = line.key;
        if (line.slot != null) {
            // Keep probes and pricing O(slots). Only an actual payment needs each native
            // extraction. Record each successful batch so a later failure rolls it back once.
            int limit = key.sample().getMaxStackSize();
            if (line.count > limit) {
                if (limit < 1 || !backpackIds.containsKey(line.slot.source)) throw changed();
                long amount = line.amount;
                for (int left = line.count; left > 0; ) {
                    int batch = Math.min(left, limit);
                    long debit = line.container() ? Math.min(amount, batch * 1000L) : batch;
                    capture(new Line(key, debit, line.slot, batch, -1));
                    left -= batch;
                    amount -= debit;
                }
                return;
            }
            var handler = handlers.get(line.slot.source);
            int slot = line.slot.index;
            var before = handler.getStackInSlot(slot);
            int count = before.getCount();
            if (!ItemStack.isSameItemSameComponents(before, key.sample()) || count < line.count) throw changed();
            ItemStack result;
            try {
                result = handler.extractItem(slot, line.count, false);
            } catch (RuntimeException | LinkageError problem) {
                // Only compensate a provable, same-slot, synchronous mutation.
                try {
                    var after = handler.getStackInSlot(slot);
                    if ((after.isEmpty() || ItemStack.isSameItemSameComponents(key.sample(), after))
                        && count - after.getCount() == line.count) taken.add(line);
                } catch (RuntimeException | LinkageError extra) { problem.addSuppressed(extra); }
                throw problem;
            }
            if (result.getCount() != line.count || !ItemStack.isSameItemSameComponents(result, key.sample())) {
                if (!result.isEmpty()) returnItems(line.slot, result);
                throw changed();
            }
        } else if (line.network < 0) {
            account.storage.add(key, -line.amount);
        } else {
            if (Materials.networkId(player) != line.network) throw changed();
            long got = NetworkReview.transfer(book, player, job.id, key, line.amount, true);
            if (got != line.amount) {
                if (got > 0) taken.add(new Line(key, got, null, 0, net));
                throw changed();
            }
        }
        taken.add(line);
    }

    private static IllegalStateException changed() { return new IllegalStateException("材料来源已变化，请重新确认"); }

    private void rollback(Line line) {
        if (line.slot != null) returnItems(line.slot, line.key.sample().copyWithCount(line.count));
        else if (line.network < 0) account.storage.add(line.key, line.amount);
        else {
            long returned = NetworkReview.transfer(book, player, job.id, line.key, line.amount, false);
            account.storage.add(line.key, line.amount - returned);
        }
    }

    private void returnItems(Slot slot, ItemStack items) {
        returnToSource(account, job.id, handlers.get(slot.source), slot.index, items);
    }

    // A bulk helper can throw after mutating an unknown number of slots. Keep a
    // per-slot boundary so a failed rollback never loses a known remainder or
    // retries an already successful insertion.
    static void returnToSource(JobBook.Account account, UUID order, IItemHandler handler, int preferred, ItemStack items) {
        if (items.isEmpty()) return;
        var key = new Key(items);
        int left = items.getCount();
        int count;
        try { count = handler.getSlots(); }
        catch (RuntimeException | LinkageError unavailable) { count = 0; }
        // Original slot first, then matching stacks, then empty slots.
        for (int pass = 0; pass < 3 && left > 0; pass++) {
            for (int i = 0; i < count && left > 0; i++) {
                if ((pass == 0) != (i == preferred)) continue;
                int before;
                try {
                    var stack = handler.getStackInSlot(i);
                    if (pass == 1 && stack.isEmpty() || pass == 2 && !stack.isEmpty()
                            || !stack.isEmpty() && !ItemStack.isSameItemSameComponents(stack, key.sample())) continue;
                    before = stack.getCount();
                } catch (RuntimeException | LinkageError unreadable) { continue; }
                try {
                    var rest = handler.insertItem(i, key.sample().copyWithCount(left), false);
                    if (!rest.isEmpty() && (rest.getCount() > left || !ItemStack.isSameItemSameComponents(rest, key.sample())))
                        throw changed();
                    left = rest.getCount();
                } catch (RuntimeException | LinkageError failure) {
                    try {
                        var after = handler.getStackInSlot(i);
                        int moved = after.getCount() - before;
                        if (moved < 0 || moved > left || !after.isEmpty() && !ItemStack.isSameItemSameComponents(after,key.sample()))
                            throw changed();
                        left -= moved;
                    } catch (RuntimeException | LinkageError unknown) {
                        // Neither issue a second credit nor block other transfers.
                        account.unverified.computeIfAbsent(order, ignored -> new Bag()).add(key,left);
                        JobBook.LOG.warn("Held an unconfirmed container return in {} at slot {}",order,i,failure);
                        return;
                    }
                }
            }
        }
        if (left > 0) account.storage.add(key,left);
    }
}
