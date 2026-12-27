package com.vitalink.printer.server;

import com.mojang.logging.LogUtils;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Tier;
import com.vitalink.printer.server.Materials.Bag;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.*;

final class JobBook extends SavedData {
    static final Logger LOG = LogUtils.getLogger();
    static final String ID = "create_blueprint_printer";
    final Map<UUID, Job> jobs = new LinkedHashMap<>();
    final ArrayDeque<Job> work = new ArrayDeque<>();
    final LinkedHashMap<UUID,SiteReceipts.Lost> lost = new LinkedHashMap<>();
    final LinkedHashMap<UUID, NetworkReview> pending = new LinkedHashMap<>();
    final Map<UUID,NetworkReview.Guard> observers = new HashMap<>();
    final Set<UUID> settledChecks = new HashSet<>();
    final LinkedHashSet<UUID> closed = new LinkedHashSet<>();
    private final Set<UUID> priorClosures = new HashSet<>();
    private final ListTag malformedClosed = new ListTag(), malformedChecks = new ListTag();
    final ListTag unreadableTransfers = new ListTag();
    final Map<UUID, Account> accounts = new HashMap<>();
    final Map<ResourceKey<Level>, SectionIndex<Claim>> claims = new HashMap<>();
    final ListTag orphans = new ListTag();
    final ListTag orphanAccounts = new ListTag();
    final CompoundTag orphanTemplates = new CompoundTag();
    final LocalReceipts local = new LocalReceipts();
    IntentLog journal;
    int blocks;
    private long bytes;
    private final Map<String, Integer> references = new HashMap<>();
    boolean stopping;

    static final class Account {
        final Bag storage = new Bag();
        UUID cursor = LocalReceipts.EMPTY;
        final Map<UUID,UUID> backpacks = new HashMap<>();
        final Map<Integer, UUID> networks = new HashMap<>();
        final Map<UUID,Bag> unverified = new LinkedHashMap<>();
        int source = JobConfig.SOURCE.get();
        boolean quarantine;
        List<Materials.Key> lastPage = List.of();
        int page;
        String filter = "";
        UUID inspection;
        int inspectTick;
    }

    record Claim(Job job, int index) {}

    /** Bounded, read-only diagnostics. Indeterminate transfers are not releaseable jobs. */
    List<String> audit() {
        var lines = new ArrayList<String>();
        int unreadable = orphans.size() + orphanAccounts.size() + unreadableTransfers.size() + orphanTemplates.size()
            + malformedClosed.size() + malformedChecks.size();
        lines.add("工程 " + jobs.size() + " / 无法读取的存档 " + unreadable);
        int uncertain = 0;
        for (var entry : accounts.entrySet()) {
            var account = entry.getValue();
            if (account.quarantine) lines.add("账户 " + entry.getKey());
            uncertain += account.unverified.size();
        }
        for (Job task : jobs.values()) if (task.quarantine)
            lines.add(task.id + " " + task.stage + " " + task.owner + " " + task.anchor.toShortString()
                + " " + task.cursor + "/" + task.plan.units.size());
        lines.add("等待核对 · 存储凭据涉及 " + local.waitingOrderCount() + " 单 / 网络交易 " + pending.size()
            + " 笔 / 区块 " + lost.size() + " 单 / 账款 " + uncertain + " 笔");
        int limit = lines.size() + 10;
        for (var transfer : pending.values()) {
            if (lines.size() >= limit) break;
            lines.add("网络 " + transfer.network() + " 交易 " + transfer.transaction() + " 工程 " + transfer.job()
                + (transfer.withdrawal() ? " 扣取 " : " 退回 ") + transfer.amount() + (transfer.key().liquid() ? " mB" : " 件"));
        }
        local.describe(lines, limit);
        for (var site : lost.values()) {
            if (lines.size() >= limit) break;
            lines.add("区块凭据 " + site.id + " " + site.owner);
        }
        if (uncertain > 0) for (var entry : accounts.entrySet()) {
            if (lines.size() >= limit) break;
            for (var order : entry.getValue().unverified.keySet()) {
                if (lines.size() >= limit) break;
                lines.add("材料凭据 " + order + " " + entry.getKey());
            }
        }
        return lines;
    }

    static JobBook open(MinecraftServer server) {
        JobBook book = server.overworld().getDataStorage().computeIfAbsent(
            new SavedData.Factory<>(JobBook::new, JobBook::read), ID);
        try {
            book.journal = new IntentLog(server,book);
            if (book.journal.unclean) {
                book.journal.restoreReviews(book,server.registryAccess());
                LOG.warn("Interrupted printer session. Checking individual receipts and loaded construction cells.");
                book.setDirty();
            } else if (!book.settledChecks.isEmpty()) {
                book.settledChecks.clear();
                book.setDirty();
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot open printer intent log", e);
        }
        return book;
    }

    Account account(UUID id) { return accounts.computeIfAbsent(id, ignored -> new Account()); }

    void add(Job job) {
        if (jobs.putIfAbsent(job.id, job) != null) throw new IllegalStateException("Duplicate order");
        work.addLast(job);
        blocks += job.original.cells().size();
        if (references.merge(job.original.hash(), 1, Integer::sum) == 1) bytes += job.original.bytes().length;
        setDirty();
    }

    boolean full(Blueprint blueprint) {
        return jobs.size() >= 65536 || blocks + (long) blueprint.cells().size() > JobConfig.TOTAL.get()
            || (!references.containsKey(blueprint.hash()) && bytes + blueprint.bytes().length > ((long) JobConfig.TEMPLATE_MIB.get() << 20));
    }

    void closeOrder(UUID id) {
        closed.add(id);
        if (closed.size() > 4096) priorClosures.remove(closed.removeFirst());
    }

    void remove(Job job) {
        if (!jobs.remove(job.id, job)) return;
        if (job.physical!=null) job.physical.close();
        work.remove(job);
        if (job.prepaid || job.cursor != 0 || job.undo) {
            closeOrder(job.id);
        }
        if (journal != null) journal.forget(job.id);
        blocks -= job.original.cells().size();
        if (references.merge(job.original.hash(), -1, Integer::sum) == 0) {
            bytes -= job.original.bytes().length;
            references.remove(job.original.hash());
        }
        setDirty();
    }

    Claim find(ServerLevel level, BlockPos pos) {
        var index = claims.get(level.dimension());
        return index == null ? null : index.get(pos.asLong());
    }

    void register(Job job, int index) {
        var positions = claims.computeIfAbsent(job.dimension, ignored -> new SectionIndex<>());
        Claim claim = new Claim(job, index);
        var unit = job.plan.units.get(index);
        for (var cell : unit.cells())
            if (positions.containsKey(cell.pos().asLong()))
                throw new IllegalStateException("Overlapping ownership at " + cell.pos());
        for (var cell : unit.cells()) positions.put(cell.pos().asLong(), claim);
        job.valid.set(index);
        job.live += unit.weight();
        if (job.tier != Tier.CREATIVE) job.recoverable.mergeAll(job.cost(index), 1);
    }

    void invalidate(Job job, int index) {
        if (!job.valid.get(index)) return;
        var positions = claims.get(job.dimension);
        var unit = job.plan.units.get(index);
        for (var cell : unit.cells()) positions.remove(cell.pos().asLong());
        if (positions.isEmpty()) claims.remove(job.dimension);
        job.valid.clear(index);
        job.live -= unit.weight();
        if (job.tier != Tier.CREATIVE) job.recoverable.mergeAll(job.cost(index), -1);
        setDirty();
    }

    @Override public CompoundTag save(CompoundTag tag, HolderLookup.Provider provider) {
        ListTag entries = orphans.copy();
        CompoundTag templates = orphanTemplates.copy();
        for (Job job : jobs.values()) {
            templates.putByteArray(job.original.hash(), job.original.bytes());
            entries.add(job.save(provider));
        }
        tag.put("jobs", entries);
        tag.put("templates", templates);
        ListTag players = orphanAccounts.copy();
        accounts.forEach((id, a) -> {
            CompoundTag account = new CompoundTag();
            account.putUUID("id", id);
            account.putInt("source", a.source);
            account.putUUID("cursor",a.cursor);
            var networks = new CompoundTag();
            a.networks.forEach((idNum,stamp) -> networks.putUUID(Integer.toString(idNum),stamp));
            account.put("networkCursors",networks);
            var packs=new CompoundTag();
            a.backpacks.forEach((uuid,stamp)->packs.putUUID(uuid.toString(),stamp));
            account.put("backpackCursors",packs);
            account.put("unverified", LocalReceipts.bags(a.unverified,provider));
            account.putBoolean("quarantine", a.quarantine);
            account.put("storage", a.storage.save(provider));
            players.add(account);
        });
        tag.put("players", players);
        tag.put("localReceipts",local.save());
        var sites = new ListTag();
        lost.values().forEach(v->sites.add(v.site.copy()));
        tag.put("sites",sites);
        var checks = unreadableTransfers.copy();
        pending.values().forEach(record -> checks.add(record.save(provider)));
        tag.put("pendingTransfers", checks);
        var settled = malformedClosed.copy();
        for (var id : closed) settled.add(net.minecraft.nbt.NbtUtils.createUUID(id));
        tag.put("closed", settled);
        var resolved = malformedChecks.copy();
        for (var id : settledChecks) resolved.add(net.minecraft.nbt.NbtUtils.createUUID(id));
        tag.put("settledChecks",resolved);
        tag.putInt("schema", 4);
        return tag;
    }

    private static void readIds(CompoundTag source, String key, Set<UUID> valid, ListTag invalid) {
        for (var id : source.getList(key, Tag.TAG_INT_ARRAY)) {
            if (((net.minecraft.nbt.IntArrayTag)id).size() == 4)
                valid.add(net.minecraft.nbt.NbtUtils.loadUUID(id));
            else invalid.add(id.copy());
        }
        if (!invalid.isEmpty()) LOG.warn("Preserving {} malformed IDs in printer {}", invalid.size(), key);
    }

    // SavedData writes asynchronously. Only an order already closed in the
    // ledger we actually read from disk can lose its last chunk evidence.
    private void rememberClosures() {
        if (closed.isEmpty() || !orphans.isEmpty() || !orphanAccounts.isEmpty() || !unreadableTransfers.isEmpty()) return;
        priorClosures.addAll(closed);
        priorClosures.removeAll(jobs.keySet());
        priorClosures.removeAll(lost.keySet());
        priorClosures.removeIf(local::waiting);
        for (var transfer : pending.values()) priorClosures.remove(transfer.job());
        for (var account : accounts.values()) priorClosures.removeAll(account.unverified.keySet());
    }

    boolean canRetire(UUID id) {
        return priorClosures.contains(id) && !jobs.containsKey(id) && !lost.containsKey(id)
            && !local.waiting(id) && (journal == null || !journal.interrupted(id));
    }

    static JobBook read(CompoundTag tag, HolderLookup.Provider registry) {
        JobBook book = new JobBook();
        for (var data : tag.getList("sites",Tag.TAG_COMPOUND)) {
            try {
                var site=new SiteReceipts.Lost((CompoundTag)data);
                book.lost.put(site.id,site);
            } catch (RuntimeException unreadable) { LOG.warn("Unreadable site record",unreadable); }
        }
        for (var data : tag.getList("localReceipts",Tag.TAG_COMPOUND)) {
            try { book.local.load((CompoundTag)data); }
            catch (RuntimeException bad) { LOG.warn("Incomplete local receipt",bad); }
        }
        readIds(tag, "settledChecks", book.settledChecks, book.malformedChecks);
        readIds(tag, "closed", book.closed, book.malformedClosed);
        for (var entry : tag.getList("pendingTransfers", Tag.TAG_COMPOUND)) {
            try {
                var transfer = NetworkReview.read((CompoundTag)entry, registry);
                book.pending.put(transfer.transaction(), transfer);
            } catch (RuntimeException ex) {
                LOG.error("Preserving unreadable transfer", ex);
                book.unreadableTransfers.add(entry.copy());
            }
        }
        CompoundTag templates = tag.getCompound("templates");
        Map<String, Blueprint> decoded = new HashMap<>();
        ListTag entries = tag.getList("jobs", Tag.TAG_COMPOUND);
        for (int i = 0; i < entries.size(); i++) {
            CompoundTag state = entries.getCompound(i);
            String hash = state.getString("hash");
            try {
                Blueprint blueprint = decoded.get(hash);
                if (blueprint == null) {
                    blueprint = Blueprint.read(state.getString("name"), templates.getByteArray(hash));
                    if (!hash.equals(blueprint.hash())) throw new IOException("Hash mismatch");
                    decoded.put(hash, blueprint);
                }
                String name = Blueprint.safeName(state.getString("name"));
                if (!name.equals(blueprint.name()))
                    blueprint = new Blueprint(hash, name, blueprint.size(), blueprint.cells(), blueprint.bytes(), blueprint.physical());
                book.add(Job.read(state, blueprint, registry));
            } catch (Exception e) {
                LOG.error("Preserving invalid job {} for manual reconciliation", state.get("id"), e);
                book.orphans.add(state.copy());
                book.orphanTemplates.putByteArray(hash, templates.getByteArray(hash));
            }
        }
        ListTag players = tag.getList("players", Tag.TAG_COMPOUND);
        for (int i = 0; i < players.size(); i++) {
            CompoundTag state = players.getCompound(i);
            try {
                Account a = new Account();
                a.source = state.getInt("source");
                if (state.hasUUID("cursor")) a.cursor = state.getUUID("cursor");
                var packs=state.getCompound("backpackCursors");
                for (var pack:packs.getAllKeys()) if(packs.hasUUID(pack))
                    a.backpacks.put(UUID.fromString(pack),packs.getUUID(pack));
                var networks = state.getCompound("networkCursors");
                for (var number : networks.getAllKeys()) if (networks.hasUUID(number))
                    a.networks.put(Integer.parseInt(number),networks.getUUID(number));
                LocalReceipts.readBags(state.getCompound("unverified"),a.unverified,registry);
                // Earlier versions could quarantine an entire account. Only individual
                // receipts can be withheld in the current ledger.
                a.quarantine = false;
                a.storage.load(state.getList("storage", Tag.TAG_COMPOUND), registry);
                book.accounts.put(state.getUUID("id"), a);
            } catch (RuntimeException e) {
                LOG.error("Preserving unreadable warehouse {}", state.get("id"), e);
                book.orphanAccounts.add(state.copy());
            }
        }
        book.rememberClosures();
        return book;
    }
}
