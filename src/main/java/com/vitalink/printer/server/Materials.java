package com.vitalink.printer.server;

import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.vitalink.printer.Wire;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.fluids.FluidStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Keys always hold a private one-count copy. Neither a mutable stack nor an item id alone is a valid receipt. */
final class Materials {
    record Key(ItemStack sample, FluidStack fluid) {
        Key(ItemStack sample) { this(sample, FluidStack.EMPTY); }
        Key(FluidStack fluid) { this(icon(fluid), fluid); }
        private static ItemStack icon(FluidStack fluid) {
            if (fluid.isEmpty()) throw new IllegalArgumentException("Empty fluid key");
            var bucket = fluid.getFluid().getBucket();
            return (bucket == null || bucket == Items.AIR ? Items.BUCKET : bucket).getDefaultInstance();
        }
        Key {
            sample = sample.copyWithCount(1);
            fluid = fluid.isEmpty() ? FluidStack.EMPTY : fluid.copyWithAmount(1);
        }
        boolean liquid() { return !fluid.isEmpty(); }
        @Override public int hashCode() {
            return liquid() ? ~FluidStack.hashFluidAndComponents(fluid) : ItemStack.hashItemAndComponents(sample);
        }
        @Override public boolean equals(Object obj) {
            if (!(obj instanceof Key k) || liquid() != k.liquid()) return false;
            return liquid() ? FluidStack.isSameFluidSameComponents(fluid, k.fluid)
                : ItemStack.isSameItemSameComponents(sample, k.sample);
        }
    }

    static final class Bag extends LinkedHashMap<Key, Long> {
        long count(Key key) { return getOrDefault(key, 0L); }

        void add(Key key, long amount) {
            long result = Math.addExact(count(key), amount);
            if (result < 0) throw new IllegalStateException("Material ledger underflow");
            if (result == 0) remove(key);
            else put(key, result);
        }

        void mergeAll(Map<Key, Long> entries, int multiplier) {
            entries.forEach((k, n) -> add(k, Math.multiplyExact(n, (long) multiplier)));
        }

        void addFluid(FluidStack stack, long mb) {
            if (mb != 0) add(new Key(stack), mb);
        }

        void addRequirement(ItemRequirement req) {
            if (req.isInvalid()) throw new IllegalArgumentException("无法核算所需材料");
            if (req.isEmpty()) return;
            for (var part : req.getRequiredItems()) {
                if (part.usage != ItemRequirement.ItemUseType.CONSUME || part.stack.isEmpty())
                    throw new IllegalArgumentException("不支持工具损耗或不明材料");
                add(new Key(part.stack), part.stack.getCount());
            }
        }

        ListTag save(HolderLookup.Provider registries) {
            ListTag result = new ListTag();
            forEach((key, amount) -> {
                CompoundTag entry = new CompoundTag();
                if (key.liquid()) entry.put("fluid", key.fluid.save(registries));
                else entry.put("stack", key.sample.save(registries));
                entry.putLong("amount", amount);
                result.add(entry);
            });
            return result;
        }

        void load(ListTag tag, HolderLookup.Provider registries) {
            for (int i = 0; i < tag.size(); ++i) {
                CompoundTag entry = tag.getCompound(i);
                Key key = entry.contains("fluid") ? new Key(FluidStack.parse(registries, entry.get("fluid")).orElseThrow())
                    : new Key(ItemStack.parse(registries, entry.get("stack")).orElseThrow());
                add(key, entry.getLong("amount"));
            }
        }

        List<Wire.Line> lines(Bag held) {
            List<Wire.Line> lines = new ArrayList<>();
            for (var e : entrySet()) {
                lines.add(new Wire.Line(e.getKey().sample.copy(), held.count(e.getKey()), e.getValue(), e.getKey().fluid.copy()));
            }
            return List.copyOf(lines);
        }
    }

    /** Main inventory only. A creative inventory's add() can report success and discard overflow. */
    static long inventory(ServerPlayer player, Key key, long requested, boolean withdraw) {
        if (key.liquid()) {
            if (withdraw) throw new IllegalArgumentException("Fluid withdrawal needs a change account");
            return Supplies.fill(player, key, requested);
        }
        var inventory = player.getInventory();
        long left = requested;
        for (int pass = 0; pass < (withdraw ? 1 : 2) && left > 0; pass++) {
            for (int i = 0; i < inventory.items.size() && left > 0; i++) {
                ItemStack slot = inventory.items.get(i);
                if (pass == 1 && slot.isEmpty()) {
                    int amount = (int) Math.min(left, inventory.getMaxStackSize(key.sample));
                    inventory.setItem(i, key.sample.copyWithCount(amount));
                    left -= amount;
                } else if (pass == 0 && !slot.isEmpty() && ItemStack.isSameItemSameComponents(slot, key.sample)) {
                    if (withdraw) {
                        left -= inventory.removeItem(i, (int) Math.min(left, slot.getCount())).getCount();
                    } else {
                        int amount = (int) Math.min(left, Math.max(0, inventory.getMaxStackSize(slot) - slot.getCount()));
                        slot.grow(amount);
                        left -= amount;
                    }
                }
            }
        }
        if (requested != left) inventory.setChanged();
        return requested - left;
    }

    static boolean hasNetwork() {
        return JobConfig.NETWORK.get() && ModList.get().isLoaded("beyonddimensions");
    }

    static long network(ServerPlayer player, Key key, long amount, boolean withdraw, boolean automatic) {
        return amount <= 0 || !hasNetwork() ? 0 : Beyond.transfer(player, key, amount, withdraw, automatic, false);
    }

    static long simulate(ServerPlayer player, Key key, long amount) {
        return amount <= 0 || !hasNetwork() ? 0 : Beyond.transfer(player, key, amount, true, true, true);
    }

    static int networkId(ServerPlayer player) {
        return hasNetwork() ? Beyond.id(player) : -1;
    }

    static long networkBalance(ServerPlayer player, Key key, int id) {
        return hasNetwork() ? Beyond.balance(player, key, id) : -1;
    }

    // Keep every optional class reference out of the enclosing class's descriptors and verifier.
    static void networkItems(ServerPlayer player,java.util.function.Consumer<ItemStack> sink) {
        if(networkId(player)>=0) Beyond.items(player,sink);
    }
    private static final class Beyond {
        static void items(ServerPlayer player,java.util.function.Consumer<ItemStack> sink) {
            var network=com.wintercogs.beyonddimensions.api.dimensionnet.DimensionsNet.getPrimaryNetFromPlayer(player);
            if(network==null || network.deleted || !network.isOwner(player)) return;
            for(var e:network.getUnifiedStorage().getStorage()) {
                if(e.amount()>0 && e.key() instanceof com.wintercogs.beyonddimensions.api.storage.key.impl.ItemStackKey key)
                    sink.accept(key.getReadOnlyStack());
            }
        }
        static int id(ServerPlayer player) {
            var network = com.wintercogs.beyonddimensions.api.dimensionnet.DimensionsNet.getPrimaryNetFromPlayer(player);
            return network != null && !network.deleted && network.isOwner(player) ? network.getId() : -1;
        }
        static long balance(ServerPlayer player, Key material, int id) {
            if (id < 0 || id(player) != id) return -1;
            var network = com.wintercogs.beyonddimensions.api.dimensionnet.DimensionsNet.getPrimaryNetFromPlayer(player);
            com.wintercogs.beyonddimensions.api.storage.key.IStackKey<?> key = material.liquid()
                ? new com.wintercogs.beyonddimensions.api.storage.key.impl.FluidStackKey(material.fluid.copy())
                : new com.wintercogs.beyonddimensions.api.storage.key.impl.ItemStackKey(material.sample.copy());
            return network.getUnifiedStorage().getStackByKey(key).amount();
        }
        static long transfer(ServerPlayer player, Key material, long amount, boolean withdraw, boolean automatic, boolean simulate) {
            var network = com.wintercogs.beyonddimensions.api.dimensionnet.DimensionsNet.getPrimaryNetFromPlayer(player);
            if (network == null || network.deleted || !network.isOwner(player)) return 0;
            var storage = network.getUnifiedStorage();
            com.wintercogs.beyonddimensions.api.storage.key.IStackKey<?> key = material.liquid()
                ? new com.wintercogs.beyonddimensions.api.storage.key.impl.FluidStackKey(material.fluid.copy())
                : new com.wintercogs.beyonddimensions.api.storage.key.impl.ItemStackKey(material.sample.copy());
            // A network can deliberately discard, convert or charge for an insertion. Automatic
            // refunds must never opt into such rules. The inbox offers an explicit, confirmed transfer.
            if (automatic && !withdraw &&
                com.wintercogs.beyonddimensions.api.dimensionnet.rule.UnifiedStorageRules.insertTable().next(key, null) != null)
                return 0;
            var reply = withdraw ? storage.extract(key, amount, simulate, false) : storage.insert(key, amount, simulate);
            if (reply.amount() < 0 || reply.amount() > amount || reply.amount() > 0 && !key.equals(reply.key()))
                throw new IllegalStateException("Unexpected Beyond Dimensions transfer result");
            return withdraw ? reply.amount() : amount - reply.amount();
        }
    }
}
