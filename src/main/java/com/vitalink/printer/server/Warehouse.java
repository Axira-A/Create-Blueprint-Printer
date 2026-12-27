package com.vitalink.printer.server;

import com.vitalink.printer.Tier;
import com.vitalink.printer.Wire;
import com.vitalink.printer.server.JobBook.Account;
import com.vitalink.printer.server.Materials.Key;
import com.vitalink.printer.server.Materials.Bag;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;

import java.util.*;

final class Warehouse {
    private static final int PAGE = 32;

    static void source(ServerPlayer player, Account account) {
        send(player, "SOURCE", account.source, 3, "", List.of());
    }

    private static void send(ServerPlayer player, String phase, int value, int max, String message, List<Wire.Line> lines) {
        Tier held = Tier.held(player);
        Wire.send(player, new Wire.State(Wire.TARGET, "", "", player.level().dimension().location().toString(),
            BlockPos.ZERO, Rotation.NONE, Mirror.NONE, held == null ? Tier.BASIC : held, phase, value, max, Messages.forPlayer(player,message), lines));
    }

    static void handle(JobBook book, ServerPlayer player, Wire.Action action) {
        UUID owner = player.getUUID();
        Account account = book.account(owner);
        if (action.op().equals("SOURCE")) {
            if (action.value() >= 0 && action.value() <= 2) {
                account.source = action.value();
                book.setDirty();
            }
            source(player, account);
            return;
        }
        if (book.local.hasReceipts(owner)) book.local.reconcile(book, player);
        boolean query = action.op().equals("STORE");
        boolean network = action.op().equals("NETWORK");
        String filter = query ? action.hash().strip().toLowerCase(Locale.ROOT) : account.filter;
        List<Key> keys = matching(account, filter);
        String message = "";
        int page = query ? action.value() : account.page;
        if (account.quarantine) message = "正在核对这笔转存";
        else if (!query) {
            List<Key> visible = page(keys, page);
            if (!visible.equals(account.lastPage) || !network && !action.hash().strip().equalsIgnoreCase(filter))
                message = "库存已改变，请重新选择";
            else if (network && !Materials.hasNetwork()) message = "维度网络不可用";
            else {
                int index = action.value();
                boolean bulk = network || index == -1;
                int quantity = bulk ? 0 : action.anchor().getX();
                if (!bulk && (index < 0 || index / PAGE != page || index % PAGE >= visible.size() || quantity < 0)) return;
                List<Key> requested = bulk ? visible : List.of(visible.get(index % PAGE));
                long moved = 0;
                UUID transaction = UUID.randomUUID();
                var delivered = new Bag();
                var networkDelivery = new NetworkReview.Delivery(true);
                try {
                    if (!requested.isEmpty() && book.journal != null) book.journal.record(transaction, owner,
                        (network ? "NETWORK " : "CLAIM ") + page + " " + index + " " + quantity);
                    for (Key key : requested) {
                        long count = account.storage.count(key);
                        if (quantity != 0) count = Math.min(count, quantity);
                        long sent = network
                            ? networkDelivery.send(book,player,transaction,key,count,false)
                            : Materials.inventory(player, key, count, false);
                        account.storage.add(key, -sent);
                        if (!network) delivered.add(key,sent);
                        moved = Math.addExact(moved, sent);
                    }
                    message = moved == 0 ? "空间不足或目标不可用" : "已转出 " + moved;
                } catch (RuntimeException | LinkageError ex) {
                    message = "本笔转存中止，未转出部分保留在回收仓";
                    JobBook.LOG.error("Transfer {} stopped for {}", transaction,owner, ex);
                } finally {
                    LocalReceipts.record(book,player,transaction,LocalReceipts.Kind.CLAIM,delivered);
                    networkDelivery.finish(book,player,transaction,LocalReceipts.Kind.CLAIM);
                    keys = matching(account,filter);
                }
                book.setDirty();
            }
        }
        int pages = Math.max(1, Math.ceilDiv(keys.size(), PAGE));
        account.page = Math.clamp(page, 0, pages - 1);
        account.filter = filter;
        account.lastPage = page(keys, account.page);
        var lines = account.lastPage.stream().map(k -> new Wire.Line(k.sample().copy(), account.storage.count(k), 0, k.fluid().copy())).toList();
        send(player, "STORE", account.page, pages, message, lines);
    }

    private static List<Key> matching(Account account, String filter) {
        return account.storage.keySet().stream().filter(key -> filter.isEmpty()
            || key.liquid() && (BuiltInRegistries.FLUID.getKey(key.fluid().getFluid()).toString().contains(filter)
                || key.fluid().getHoverName().getString().toLowerCase(Locale.ROOT).contains(filter))
            || BuiltInRegistries.ITEM.getKey(key.sample().getItem()).toString().contains(filter)
            || key.sample().getHoverName().getString().toLowerCase(Locale.ROOT).contains(filter)).toList();
    }

    private static List<Key> page(List<Key> keys, int page) {
        int from = (int)Math.min(keys.size(), Math.max(0, page) * (long)PAGE);
        return List.copyOf(keys.subList(from, Math.min(keys.size(), from + PAGE)));
    }
}
