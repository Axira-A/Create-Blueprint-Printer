package com.vitalink.printer.server;

import com.vitalink.printer.Printer;
import com.wintercogs.beyonddimensions.api.dimensionnet.DimensionsNet;
import com.wintercogs.beyonddimensions.api.dimensionnet.data.NetDataType;
import com.wintercogs.beyonddimensions.api.registry.BDRegistries;
import com.wintercogs.beyonddimensions.api.storage.key.IStackKey;
import com.wintercogs.beyonddimensions.api.storage.key.impl.FluidStackKey;
import com.wintercogs.beyonddimensions.api.storage.key.impl.ItemStackKey;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredRegister;

import java.util.UUID;
import java.util.function.Supplier;

/** Loaded only when Beyond Dimensions is installed. This server-side cursor is
 * persisted in the very same SavedData as the unified item and fluid storage. */
final class NetworkProof {
    private static final DeferredRegister<NetDataType<?>> TYPES = DeferredRegister.create(BDRegistries.NET_DATA_TYPE_KEY,Printer.ID);
    private static final Supplier<NetDataType<CompoundTag>> CURSORS = TYPES.register("receipts",
        () -> NetDataType.builder(CompoundTag::new).codec(CompoundTag.CODEC)
            .merge((kept,absorbed) -> absorbed.copy().merge(kept)).build());

    static void register(IEventBus bus) { TYPES.register(bus); }

    private static DimensionsNet owned(ServerPlayer player,int id) {
        var net = DimensionsNet.getNetFromId(id);
        return net == null || net.deleted || !net.isOwner(player) ? null : net;
    }

    static UUID cursor(ServerPlayer player,int id) {
        var net=owned(player,id);
        return net == null ? null : cursor(net,player.getUUID());
    }

    static UUID cursor(DimensionsNet net,UUID owner) {
        var data=net.getExistingData(CURSORS.get()).orElse(null);
        String key=owner.toString();
        return data == null || !data.hasUUID(key) ? LocalReceipts.EMPTY : data.getUUID(key);
    }

    static void cursor(ServerPlayer player, int id, UUID stamp) {
        var net=owned(player,id);
        if(net==null)throw new IllegalStateException("维度网络所有者已变化");
        net.updateData(CURSORS.get(), old -> {
            var next=old.copy();
            next.putUUID(player.getUUID().toString(),stamp);
            return next;
        });
    }

    /**
     * Never infer an old transfer from a later balance. If the immediate read
     * failed, a short-lived bridge proves that nothing touched this specific
     * key between the transfer and the next read. A reset, replacement of the
     * storage or an overlapping change invalidates that evidence.
     */
    static NetworkReview.Witness watch(ServerPlayer player, NetworkReview receipt) {
        var net = owned(player,receipt.network());
        if (net == null) return null;
        var storage = net.getUnifiedStorage();
        IStackKey<?> selected = receipt.key().liquid()
            ? new FluidStackKey(receipt.key().fluid().copy()) : new ItemStackKey(receipt.key().sample().copy());
        var touched = new java.util.concurrent.atomic.AtomicBoolean();
        var delta = storage.subscribeDelta(touched,(material,n,insert)->{
            if (selected.equals(material)) touched.set(true);
        });
        AutoCloseable reset;
        try {
            reset = storage.subscribeAny(touched,()->touched.set(true));
        } catch (RuntimeException | LinkageError failed) {
            detach(delta);
            throw failed;
        }
        return new NetworkReview.Witness() {
            @Override public long amount() {
                if (touched.get() || net.deleted || net.getUnifiedStorage()!=storage
                        || DimensionsNet.getNetFromId(receipt.network())!=net) return -1;
                long after=storage.getStackByKey(selected).amount();
                return touched.get() ? -1 : receipt.difference(after);
            }
            @Override public void close() {
                detach(reset);
                detach(delta);
            }
        };
    }

    private static void detach(AutoCloseable subscription) {
        try { subscription.close(); }
        catch (Exception cleanup) { JobBook.LOG.warn("Could not detach a network observer",cleanup); }
    }

    /** Scope the observer to the synchronous call, even when a listener throws.
     * Only this key's deltas during that call can prove an ambiguous result. */
    static long transfer(ServerPlayer player, int id, Materials.Key key, long amount, boolean withdraw,boolean automatic) {
        var network = owned(player,id);
        if(network==null)return 0;
        var storage = network.getUnifiedStorage();
        IStackKey<?> selected = key.liquid() ? new FluidStackKey(key.fluid().copy()) : new ItemStackKey(key.sample().copy());
        long[] observed = {0};
        var subscription=storage.subscribeDelta(observed,(material,size,insert)->{
            if(selected.equals(material)) observed[0]=Math.addExact(observed[0],insert==withdraw ? -size : size);
        });
        try {
            return Materials.network(player, key, amount, withdraw, automatic);
        } catch(RuntimeException | LinkageError failure) {
            if (observed[0] > 0 && observed[0] <= amount) {
                JobBook.LOG.warn("Recovered a transfer from its synchronous network delta",failure);
                return observed[0];
            }
            throw failure;
        } finally {
            detach(subscription);
        }
    }
}
