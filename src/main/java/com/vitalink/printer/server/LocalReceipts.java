package com.vitalink.printer.server;

import com.vitalink.printer.server.Materials.Bag;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.*;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;

import java.io.*;
import java.util.*;

/**
 * Player and world saves can fall on opposite sides of a transfer. The player
 * carries a single cursor in the same save as their inventory. The world stores
 * its cursor with escrow and inbox entries. The journal connects the cursors.
 * An uncertain or incomplete chain never creates a new item.
 */
final class LocalReceipts {
    enum Kind { PAY, REFUND, CLAIM }
    private static final String KEY = "create_blueprint_printer_receipt";
    static final UUID EMPTY = new UUID(0,0);
    private final Map<UUID,LinkedHashMap<UUID,CompoundTag>> history = new LinkedHashMap<>();
    private final Map<UUID,Integer> openOrders = new HashMap<>();
    static final String WAITING = "正在核对这笔材料，请重新装备原背包或连接原网络";

    boolean waiting(UUID order) { return openOrders.containsKey(order); }
    int waitingOrderCount() { return openOrders.size(); }

    void describe(List<String> lines, int limit) {
        for (var player : history.entrySet()) {
            for (var event : player.getValue().values()) {
                if (lines.size() >= limit) return;
                var endpoint = Endpoint.read(event);
                String source = endpoint.pack != null ? "背包 " + endpoint.pack
                    : endpoint.network >= 0 ? "网络 " + endpoint.network : "物品栏";
                lines.add("存储凭据 " + event.getUUID("order") + " " + player.getKey() + " " + source);
            }
        }
    }

    boolean hasReceipts(UUID player) { return history.containsKey(player); }

    static String encode(CompoundTag tag) {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            NbtIo.write(tag, out);
        } catch (IOException failed) { throw new UncheckedIOException(failed); }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    static CompoundTag decode(String encoded) throws IOException {
        if (encoded.length() > (4 << 20)) throw new IOException("Oversized receipt");
        byte[] bytes = Base64.getDecoder().decode(encoded);
        try (var input = new DataInputStream(new ByteArrayInputStream(bytes))) {
            return NbtIo.read(input,NbtAccounter.create(16L << 20));
        }
    }

    private static UUID cursor(ServerPlayer player) {
        var data = player.getPersistentData().getCompound(Player.PERSISTED_NBT_TAG);
        return data.hasUUID(KEY) ? data.getUUID(KEY) : EMPTY;
    }

    private static void cursor(ServerPlayer player, UUID value) {
        var root = player.getPersistentData();
        var data = root.getCompound(Player.PERSISTED_NBT_TAG);
        data.putUUID(KEY, value);
        root.put(Player.PERSISTED_NBT_TAG, data);
    }

    /** A pack's contents and the player's inventory have different SavedData
     * lifetimes. Each endpoint advances only its own token. */
    private record Endpoint(int network,UUID pack) {
        static Endpoint read(CompoundTag tag) {
            return new Endpoint(tag.contains("network") ? tag.getInt("network") : -1,
                tag.hasUUID("backpack") ? tag.getUUID("backpack") : null);
        }
        UUID saved(JobBook.Account account) {
            if(pack!=null)return account.backpacks.getOrDefault(pack,EMPTY);
            return network<0 ? account.cursor : account.networks.getOrDefault(network,EMPTY);
        }
        UUID load(ServerPlayer player) {
            if(pack!=null)return com.vitalink.printer.compat.Compat.backpackCursor(player,pack,null);
            if(network<0)return cursor(player);
            return Materials.hasNetwork() ? NetworkProof.cursor(player,network) : null;
        }
        void save(JobBook.Account account,UUID value) {
            if(pack!=null)account.backpacks.put(pack,value);
            else if(network<0)account.cursor=value;
            else account.networks.put(network,value);
        }
        void store(ServerPlayer player,UUID value) {
            if(pack!=null) {
                if(!value.equals(com.vitalink.printer.compat.Compat.backpackCursor(player,pack,value)))
                    throw new IllegalStateException("背包已不可用，请重新装备");
            } else if(network<0)cursor(player,value);
            else NetworkProof.cursor(player,network,value);
        }
    }

    static void record(JobBook book, ServerPlayer player, UUID order, Kind kind, Bag moved) {
        record(book,player,order,kind,moved,-1);
    }

    static void record(JobBook book, ServerPlayer player, UUID order, Kind kind, Bag moved, int network) {
        record(book,player,order,kind,moved,network,null,null);
    }

    static void record(JobBook book,ServerPlayer player,UUID order,Kind kind,Bag moved,int network,UUID pack,Bag change) {
        if (book.journal == null || moved.isEmpty()) return;
        var endpoint=new Endpoint(network,pack);
        UUID owner = player.getUUID();
        var account = book.account(owner);
        UUID next = UUID.randomUUID();
        var tag = new CompoundTag();
        tag.putUUID("order",order);
        tag.putUUID("owner",owner);
        if (network >= 0) tag.putInt("network",network);
        if(pack!=null)tag.putUUID("backpack",pack);
        if(change!=null && !change.isEmpty())tag.put("change",change.save(player.registryAccess()));
        tag.putUUID("from",endpoint.saved(account));
        tag.putUUID("to",next);
        tag.putString("kind",kind.name());
        tag.put("moved",moved.save(player.registryAccess()));
        book.journal.record(order, owner, "LOCAL " + encode(tag));
        endpoint.store(player,next);
        endpoint.save(account,next);
        // A temporarily missing pack must not make new, unrelated inventory
        // orders wait for a receipt. Only extend an existing chain on this endpoint.
        var earlier = book.local.history.get(owner);
        if (earlier != null && earlier.values().stream().anyMatch(previous -> endpoint.equals(Endpoint.read(previous))))
            book.local.load(tag);
        book.setDirty();
    }

    void load(CompoundTag tag) {
        Kind.valueOf(tag.getString("kind"));
        UUID owner = tag.getUUID("owner");
        UUID order = tag.getUUID("order");
        tag.getUUID("from");
        if (history.computeIfAbsent(owner,ignored -> new LinkedHashMap<>()).putIfAbsent(tag.getUUID("to"),tag) == null)
            openOrders.merge(order, 1, Integer::sum);
    }

    boolean waiting(UUID owner,UUID id) {
        var events=history.get(owner);
        if (events==null) return false;
        for (var tag:events.values()) if (id.equals(tag.getUUID("order"))) return true;
        return false;
    }

    void rememberWrites(Set<UUID> writes) {
        for (var entries : history.values()) for (var tag : entries.values())
            if (writes.contains(tag.getUUID("order"))) tag.putBoolean("writing",true);
    }

    ListTag save() {
        var records = new ListTag();
        for (var entries : history.values()) for (var tag : entries.values()) records.add(tag.copy());
        return records;
    }

    /** Match by a complete chain of random IDs. A time stamp or an inventory
     * balance alone cannot prove that an unrelated player transfer happened. */
    private static List<CompoundTag> chain(Map<UUID,CompoundTag> evidence, UUID first, UUID last) {
        var result = new ArrayDeque<CompoundTag>();
        UUID cursor = last;
        while (!cursor.equals(first)) {
            var tag = evidence.get(cursor);
            if (tag == null || result.size() >= evidence.size()) return List.of();
            result.addFirst(tag);
            cursor = tag.getUUID("from");
        }
        return List.copyOf(result);
    }

    private static final class Movement {
        final Bag paid = new Bag(), delivered = new Bag(), change = new Bag();
        boolean writing, claim, chargeAhead;
        void add(Kind kind, boolean playerAhead, Bag lines) {
            claim |= kind == Kind.CLAIM;
            boolean credit = playerAhead == (kind == Kind.PAY);
            (credit ? paid : delivered).mergeAll(lines,1);
        }
        void net() {
            for(var key : List.copyOf(paid.keySet())) {
                long both = Math.min(paid.count(key),delivered.count(key));
                paid.add(key,-both);
                delivered.add(key,-both);
            }
        }
    }

    void reconcile(JobBook book, ServerPlayer player) {
        UUID owner = player.getUUID();
        var events = history.get(owner);
        if (events == null) return;
        var account = book.account(owner);
        record Channel(Endpoint endpoint, UUID persisted, boolean ahead) {}
        var channels = new ArrayList<Channel>();
        var accounts = new LinkedHashMap<Endpoint,Map<UUID,CompoundTag>>();
        for (var tag : events.values()) {
            accounts.computeIfAbsent(Endpoint.read(tag),k->new LinkedHashMap<>()).put(tag.getUUID("to"),tag);
        }
        var orders = new LinkedHashMap<UUID,Movement>();
        int matched=0;
        for (var entry : accounts.entrySet()) {
            var endpoint=entry.getKey();
            var saved=endpoint.saved(account);
            UUID local;
            try { local=endpoint.load(player); }
            catch(RuntimeException | LinkageError temporarilyOffline) { continue; }
            if(local==null) continue; // A removed or offline network can be checked on the next poll.
            var moves = chain(entry.getValue(),saved,local);
            boolean playerAhead = !moves.isEmpty();
            if(!playerAhead && !local.equals(saved)) {
                moves=chain(entry.getValue(),local,saved);
                if(moves.isEmpty())continue;
            }
            if(!playerAhead && !local.equals(saved)) {
                try { endpoint.store(player,saved); }
                catch(RuntimeException | LinkageError temporarilyOffline) { continue; }
            }
            channels.add(new Channel(endpoint,local,playerAhead));
            matched+=moves.size();
            for (var tag : moves) {
                var movement = orders.computeIfAbsent(tag.getUUID("order"), k -> new Movement());
                var lines = new Bag();
                lines.load(tag.getList("moved",Tag.TAG_COMPOUND),player.registryAccess());
                movement.add(Kind.valueOf(tag.getString("kind")),playerAhead,lines);
                if (!playerAhead && tag.contains("change"))
                    movement.change.load(tag.getList("change",Tag.TAG_COMPOUND),player.registryAccess());
                movement.writing |= tag.getBoolean("writing");
                movement.chargeAhead |= playerAhead && tag.getString("kind").equals("PAY");
            }
        }
        if (channels.isEmpty()) return;
        orders.forEach((order,movement) -> {
            movement.net();
            // A filled bucket may have survived in an older inventory while
            // its fractional change already reached the newer warehouse.
            for (var entry:movement.change.entrySet()) {
                var key=entry.getKey();
                long overlap=Math.min(entry.getValue(),Math.min(account.storage.count(key),movement.delivered.count(key)));
                account.storage.add(key,-overlap);
                movement.delivered.add(key,-overlap);
            }
            Job job = book.jobs.get(order);
            if (!movement.delivered.isEmpty()) {
                // The player already has the items. Do not hand them out again
                // if an older saved escrow is later withdrawn.
                if (job != null) {
                    job.previouslyDelivered.computeIfAbsent(owner, ignored -> new Bag()).mergeAll(movement.delivered,1);
                    if (job.stage != Job.Stage.BUILDING) {
                        job.resume = true;
                        if (!job.reconciling) job.recovered("现场已保留，可续打或撤回");
                    }
                } else if (movement.claim) subtract(account.storage,movement.delivered);
            }
            if (!movement.paid.isEmpty()) {
                // A lost world-side charge with a possible write needs a
                // position check before releasing these funds.
                if (movement.chargeAhead && movement.writing && (job == null || !job.prepaid)) {
                    account.unverified.computeIfAbsent(order, ignored -> new Bag()).mergeAll(movement.paid,1);
                } else account.storage.mergeAll(movement.paid,1);
            }
            if (job == null) book.closeOrder(order);
        });
        for(var channel:channels) {
            if(channel.ahead()) channel.endpoint().save(account,channel.persisted());
            for (UUID key : accounts.get(channel.endpoint()).keySet()) {
                var consumed = events.remove(key);
                if (consumed != null) openOrders.computeIfPresent(consumed.getUUID("order"),
                        (order, count) -> count <= 1 ? null : count - 1);
            }
        }
        if(events.isEmpty()) history.remove(owner);
        book.setDirty();
        JobBook.LOG.info("Reconciled {} transfers across {} storage endpoints for {}",matched,channels.size(),owner);
    }

    private int nextPlayer;

    void poll(JobBook book,net.minecraft.server.MinecraftServer server) {
        if(history.isEmpty())return;
        int budget=8;
        // Retry unavailable endpoints without starving later logins.
        var online = server.getPlayerList().getPlayers();
        for (int scanned = 0; scanned < online.size(); scanned++) {
            if (nextPlayer >= online.size()) nextPlayer = 0;
            var p = online.get(nextPlayer++);
            if(!history.containsKey(p.getUUID()))continue;
            try { reconcile(book,p); }
            catch (RuntimeException | LinkageError retry) { JobBook.LOG.debug("Waiting for receipt reconciliation",retry); }
            if(--budget<=0)break;
        }
    }

    /** Remove only the proven overlap. Preserve any unused offset for a later
     * partial dismantle of the same order. */
    static void subtract(Bag balance, Bag advance) {
        for (var key : List.copyOf(advance.keySet())) {
            long matched = Math.min(balance.count(key), advance.count(key));
            balance.add(key,-matched);
            advance.add(key,-matched);
        }
    }

    static CompoundTag bags(Map<UUID,Bag> source, HolderLookup.Provider registry) {
        var tag = new CompoundTag();
        source.forEach((id,bag)->{ if(!bag.isEmpty())tag.put(id.toString(),bag.save(registry)); });
        return tag;
    }
    static void readBags(CompoundTag tag, Map<UUID,Bag> output, HolderLookup.Provider registry) {
        for (String id : tag.getAllKeys()) {
            Bag amount = new Bag();
            amount.load(tag.getList(id,Tag.TAG_COMPOUND),registry);
            if (!amount.isEmpty()) output.put(UUID.fromString(id),amount);
        }
    }
}
