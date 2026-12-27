package com.vitalink.printer.server;

import com.simibubi.create.AllBlocks;
import com.simibubi.create.AllDataComponents;
import com.simibubi.create.content.equipment.clipboard.ClipboardContent;
import com.simibubi.create.content.equipment.clipboard.ClipboardEntry;
import com.simibubi.create.content.equipment.clipboard.ClipboardOverrides.ClipboardType;
import com.vitalink.printer.Wire;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.connection.ConnectionType;

import java.util.ArrayList;
import java.util.List;

/** One export session, shared by all clipboards inserted into a single open menu. */
final class ClipboardExport {
    // Create's clipboard UI has pages 0..50 and its schematic checklist uses seven icon rows per page.
    static final int PAGES = 51, ROWS = 7;
    private static final int MAX_BYTES = 128 * 1024;
    private final Materials.Bag written = new Materials.Bag();

    enum Status { READY, DONE, MORE, FULL, READ_ONLY, EMPTY, INVALID }

    Status append(ItemStack stack, List<Wire.Line> lines, RegistryAccess registry) {
        if (stack.getCount() != 1 || !AllBlocks.CLIPBOARD.isIn(stack)) return Status.INVALID;
        ClipboardContent old = stack.getOrDefault(AllDataComponents.CLIPBOARD_CONTENT, ClipboardContent.EMPTY);
        if (old.readOnly()) return Status.READ_ONLY;
        Materials.Bag pending = new Materials.Bag();
        for (var line : lines) {
            long need = line.needed() - line.count();
            if (need > 0 && (!line.stack().isEmpty() || !line.fluid().isEmpty()))
                pending.add(new Materials.Key(line.stack(), line.fluid()), need);
        }
        pending.replaceAll((key, amount) -> amount - written.count(key));
        pending.values().removeIf(n -> n <= 0);
        if (pending.isEmpty()) return lines.isEmpty() || written.isEmpty() ? Status.EMPTY : Status.DONE;

        List<List<ClipboardEntry>> pages = new ArrayList<>(old.pages());
        while (!pages.isEmpty() && pages.getLast().isEmpty()) pages.removeLast();
        int first = pages.size();
        if (first >= PAGES) return Status.FULL;
        var added = new Materials.Bag();
        var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(256, MAX_BYTES), registry, ConnectionType.NEOFORGE);
        try {
            // Bound actual wire size even if existing notes or an icon have unusually large components.
            ItemStack.STREAM_CODEC.encode(buffer, stack);
            List<ClipboardEntry> page = null;
            for (var row : pending.entrySet()) {
                if (page == null || page.size() >= ROWS) {
                    if (pages.size() >= PAGES) break;
                    page = new ArrayList<>(ROWS);
                    pages.add(page);
                }
                Materials.Key key = row.getKey();
                long amount = row.getValue();
                var text = (key.liquid() ? key.fluid().getHoverName() : key.sample().getHoverName()).copy()
                        .append(key.liquid() ? " " + amount + " mB" : " ×" + amount);
                var entry = new ClipboardEntry(false, text);
                // A clipboard icon is also a Create stock request. Never order a bucket per mB.
                if (!key.liquid() && amount <= Integer.MAX_VALUE && !key.sample().has(AllDataComponents.CLIPBOARD_CONTENT))
                    entry.displayItem(key.sample().copy(), (int) amount);
                try {
                    ClipboardEntry.STREAM_CODEC.encode(buffer, entry);
                } catch (IndexOutOfBoundsException full) {
                    if (page.isEmpty()) pages.removeLast();
                    break;
                }
                if (buffer.writerIndex() > MAX_BYTES - 1024) {
                    if (page.isEmpty()) pages.removeLast();
                    break;
                }
                page.add(entry);
                added.add(key, amount);
            }
        } catch (IndexOutOfBoundsException full) {
            return Status.FULL;
        } catch (RuntimeException unencodable) {
            return Status.INVALID;
        } finally {
            buffer.release();
        }
        if (added.isEmpty()) return Status.FULL;
        stack.set(AllDataComponents.CLIPBOARD_CONTENT, old.setType(ClipboardType.WRITTEN)
                .setPages(pages.stream().map(List::copyOf).toList()).setPreviouslyOpenedPage(first));
        written.mergeAll(added, 1);
        return added.size() == pending.size() ? Status.DONE : Status.MORE;
    }
}
