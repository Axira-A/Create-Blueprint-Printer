package com.vitalink.printer.server;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/** A forced log for transaction boundaries. Only IDs found in an interrupted
 * session need reconciliation. No I/O is performed per placed block. */
final class IntentLog {
    private final Path pending;
    private final java.util.List<net.minecraft.nbt.CompoundTag> reviews = new java.util.ArrayList<>();
    private final Set<UUID> recorded = new HashSet<>();
    private final Set<UUID> interrupted = new HashSet<>();
    private final Set<UUID> sites = new HashSet<>();
    private final Set<UUID> writes = new HashSet<>();
    private final FileChannel channel;
    final boolean unclean;

    IntentLog(MinecraftServer server, JobBook book) throws IOException {
        this(server.getWorldPath(LevelResource.ROOT).resolve("data"),book);
    }

    IntentLog(Path directory, JobBook book) throws IOException {
        pending = directory.resolve("blueprint_printer.pending");
        Files.createDirectories(directory);
        unclean = Files.exists(pending) && Files.size(pending) != 0;
        if (unclean) {
            Files.copy(pending, pending.resolveSibling("blueprint_printer-" + UUID.randomUUID() + ".audit"));
            // A torn UTF-8 character in an item name must not abort the whole
            // server start. Order IDs and encoded receipts are ASCII.
            var decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE);
            try (var lines = new java.io.BufferedReader(new java.io.InputStreamReader(Files.newInputStream(pending), decoder))) {
                for (String line; (line = lines.readLine()) != null;) {
                    // A power loss can truncate the last line. All preceding complete
                    // entries remain independently usable.
                    String[] parts = line.split(" ", 5);
                    if (parts.length < 4) continue;
                    try {
                        UUID id = UUID.fromString(parts[1]);
                        interrupted.add(id);
                        if (parts[3].equals("WRITE") || parts[3].equals("COMMIT") || parts[3].equals("DEMOLISH"))
                            writes.add(id);
                        if (parts.length == 5 && parts[3].equals("SITE")) {
                            var site=new SiteReceipts.Lost(LocalReceipts.decode(parts[4]));
                            if (site.id.equals(id)) {
                                writes.add(id);
                                sites.add(id);
                                var job=book.jobs.get(id);
                                if (!book.closed.contains(id) && (job==null || !job.prepaid))
                                    book.lost.putIfAbsent(id,site);
                            }
                        }
                        if (parts.length == 5 && parts[3].equals("LOCAL"))
                            book.local.load(LocalReceipts.decode(parts[4]));
                        if (parts.length == 5 && parts[3].equals("REVIEW"))
                            reviews.add(LocalReceipts.decode(parts[4]));
                    } catch (RuntimeException | IOException invalid) {
                        JobBook.LOG.warn("Ignoring incomplete printer journal entry in {}", pending.getFileName());
                    }
                }
            }
            book.local.rememberWrites(writes);
        }
        channel = FileChannel.open(pending, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        // A second interruption must not concatenate the first new transaction
        // with the previous incomplete line. The next record forces both.
        if (unclean) {
            var separator = ByteBuffer.wrap(new byte[]{'\n'});
            while (separator.hasRemaining()) channel.write(separator);
        }
    }

    void restoreReviews(JobBook book, net.minecraft.core.HolderLookup.Provider registry) {
        for (var tag : reviews) {
            try { NetworkReview.read(tag,registry).restore(book); }
            catch (RuntimeException invalid) {
                JobBook.LOG.warn("Keeping unreadable network receipt",invalid);
                book.unreadableTransfers.add(tag.copy());
            }
        }
        reviews.clear();
    }

    boolean interrupted(UUID id) { return interrupted.contains(id); }
    boolean witnessed(UUID id) { return sites.contains(id); }
    void beginning(Job job) {
        record(job.id,job.owner,"SITE "+LocalReceipts.encode(SiteReceipts.site(job)));
        recorded.add(job.id);
    }
    boolean writing(UUID id) { return writes.contains(id); }

    void first(UUID job, UUID owner, String kind) {
        if (!recorded.contains(job)) {
            record(job, owner, kind);
            recorded.add(job);
        }
    }

    void forget(UUID job) { recorded.remove(job); }

    void record(UUID job, UUID owner, String kind) {
        String line = System.currentTimeMillis() + " " + job + " " + owner + " " + kind + "\n";
        ByteBuffer bytes = StandardCharsets.UTF_8.encode(line);
        try {
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(true);
        } catch (IOException ex) {
            throw new UncheckedIOException("Cannot record printer transaction intent", ex);
        }
    }

    void close(boolean clean) throws IOException {
        channel.close();
        if (clean) Files.deleteIfExists(pending);
    }
}
