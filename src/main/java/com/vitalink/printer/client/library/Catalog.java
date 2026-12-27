package com.vitalink.printer.client.library;

import com.simibubi.create.content.schematics.requirement.ItemRequirement;
import com.simibubi.create.foundation.utility.CreatePaths;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Wire;
import com.vitalink.printer.client.ClientDecode;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.FluidUtil;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

import static com.vitalink.printer.client.Lang.tr;

/** Directory metadata is cheap. Parsing and GPU work are requested only for visible entries. */
final class Catalog {
    final Minecraft mc = Minecraft.getInstance();
    private final java.util.function.BooleanSupplier lowMemory;

    Catalog() { this(ClientDecode::lowMemory); }

    Catalog(java.util.function.BooleanSupplier lowMemory) { this.lowMemory = lowMemory; }

    boolean waitingForMemory() {
        Job job = active;
        return job != null && job.phase == Phase.WAIT_MEMORY;
    }
    List<Entry> files = List.of();
    List<String> folders = List.of("");
    List<Entry> directories = List.of();
    private final Entry[] shortcuts = new Entry[9];

    private final int packs = 31 * mc.getResourcePackRepository().getSelectedIds().hashCode() + Thumbnails.revision();
    private final Map<Entry, Integer> visible = new LinkedHashMap<>();
    // Worker-only, so identical files also share results when the disk cache is read-only.
    private final Map<ResourceLocation, Thumbnails.Image> cache = new LinkedHashMap<>(32, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<ResourceLocation, Thumbnails.Image> eldest) {
            return size() > Thumbnails.MAX_TEXTURES;
        }
    };
    private volatile boolean cancelled;
    private volatile Job active;
    private volatile Thumbnails.Geometry selectedMesh;
    private int stableTicks;
    private boolean rendered;
    private static volatile long scratch;
    static volatile int decodes;
    static final long BUDGET = 32L << 20;
    boolean scanning = true;
    String failure = "";
    Entry selected;
    Estimate estimate;

    static final class Entry {
        final String path, folder, title;
        final boolean directory;
        final List<Entry> children;
        int descendants;
        final ResourceLocation[] images = new ResourceLocation[4];
        String error = "";
        String hash;
        BlockPos size;
        int blocks,bodies;

        Entry(String path) { this(path, false); }
        Entry(String path, boolean directory) {
            this.path = path;
            this.directory = directory;
            int split = path.lastIndexOf('/');
            folder = split < 0 ? "" : path.substring(0, split);
            title = path.substring(split+1, directory || path.lastIndexOf('.')<=split ? path.length() : path.lastIndexOf('.'));
            children = directory ? new ArrayList<>(9) : List.of();
        }

        Library.Pin pin() { return new Library.Pin(path, hash); }

        boolean ready() { return hash != null && error.isEmpty(); }
    }

    Entry shortcut(int index, Library.Pin pin) {
        var entry = shortcuts[index];
        if (entry == null || !pin.path().equals(entry.path) || !pin.hash().equals(entry.hash)) {
            entry = new Entry(pin.path());
            entry.hash = pin.hash();
            shortcuts[index] = entry;
        }
        return entry;
    }

    private record Scan(List<Entry> entries, List<String> folders, List<Entry> directories, String error) {}
    private volatile Scan scanResult;

    void scan() {
        Library.schedule(Library.Work.SCAN, () -> {
            ArrayList<Entry> result = new ArrayList<>();
            TreeSet<String> categories = new TreeSet<>();
            String error = "";
            Path root = CreatePaths.SCHEMATICS_DIR;
            try {
                Files.createDirectories(root);
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    private int pathBudget = 4 << 20;
                    @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        if (cancelled) return FileVisitResult.TERMINATE;
                        if (dir.equals(CreatePaths.UPLOADED_SCHEMATICS_DIR) || Files.isSymbolicLink(dir))
                            return FileVisitResult.SKIP_SUBTREE;
                        String name = root.relativize(dir).toString().replace('\\','/');
                        if ((pathBudget -= name.length()) < 0 || categories.size() >= 50_000)
                            throw new IOException("Directory budget exceeded");
                        categories.add(name);
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
                        if (cancelled) return FileVisitResult.TERMINATE;
                        String filename = path.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (attrs.isRegularFile() && (filename.endsWith(".nbt") || filename.endsWith(".excraft"))) {
                            if (result.size() >= 50_000) throw new IOException("50,000+ schematics");
                            Entry entry = new Entry(root.relativize(path).toString().replace('\\', '/'));
                            pathBudget -= entry.path.length();
                            if (pathBudget < 0) throw new IOException("Catalog path budget exceeded");
                            result.add(entry);
                            categories.add(entry.folder);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                    @Override public FileVisitResult visitFileFailed(Path file, IOException e) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (Exception ex) {
                error = message(ex);
            }
            if (cancelled) return;
            result.sort(Comparator.comparing(e -> e.path, String.CASE_INSENSITIVE_ORDER));
            categories.add("");
            var directories = new LinkedHashMap<String, Entry>();
            for (String path : categories) if (!path.isEmpty()) directories.put(path,new Entry(path,true));
            // Parent links avoid doing a full file scan for every folder card.
            for (Entry file : result) {
                if (cancelled) return;
                for (Entry parent = directories.get(file.folder); parent != null; parent = directories.get(parent.folder)) {
                    parent.descendants++;
                    if (parent.children.size() < 9) parent.children.add(file);
                }
            }
            if (!cancelled) scanResult = new Scan(result, List.copyOf(categories), List.copyOf(directories.values()), error);
        });
    }

    boolean takeScan() {
        Scan scan = scanResult;
        if (scan == null || cancelled) return false;
        scanResult = null;
        files = scan.entries;
        folders = scan.folders;
        directories = scan.directories;
        scanning = false;
        failure = scan.error;
        return true;
    }

    void select(Entry entry) {
        if (selected == entry) return;
        Library.cancelEquip();
        if (waitingForMemory() && active.target != entry) active = null;
        selected = entry;
        selectedMesh = null;
        estimate = null;
        stableTicks = 0;
    }

    void suspend() {
        visible.clear();
        rendered = false;
        active = null;
        folderImage = null;
        Library.cancel(Library.Work.PREVIEW);
        selectedMesh = null;
        Thumbnails.clear();
    }

    void close() {
        cancelled = true;
        Library.cancel(Library.Work.SCAN);
        Library.cancelEquip();
        suspend();
        scanResult = null;
        files = List.of();
        folders = List.of("");
        directories = List.of();
        selected = null;
        estimate = null;
    }

    private static String message(Exception e) {
        String text = e.getMessage();
        if (text == null || text.isBlank()) text = e.getClass().getSimpleName();
        return text.substring(0, Math.min(200, text.length())).replace('\n', ' ');
    }

    void beginFrame() {
        visible.clear();
        rendered = true;
    }

    void request(Entry entry, int angle) {
        if (!cancelled && entry.error.isEmpty()) visible.merge(entry, 1 << angle, (a, b) -> a | b);
    }

    private boolean stable() {
        return selected != null && selected.error.isEmpty() && stableTicks >= 5;
    }

    private boolean visible(Entry entry, int view) {
        return (visible.getOrDefault(entry, 0) & (1 << view)) != 0;
    }

    boolean idle() {
        if (scanning || active != null || (!rendered && !files.isEmpty())) return false;
        if (!visible.isEmpty()) return false;
        return selected == null || !selected.error.isEmpty()
                || estimate != null && (estimate.lines != null || !estimate.error.isEmpty());
    }

    boolean pending() { return scanning || active != null; }
    static long scratchBytes() { return scratch; }

    long geometryBytes() {
        Job job = active;
        var current = job == null ? null : job.geometry;
        return scratch + (selectedMesh == null ? 0 : selectedMesh.bytes())
                + (current == null || current == selectedMesh ? 0 : current.bytes());
    }

    // The main thread owns selection, model access and uploads. One job hands off data
    // using its volatile phase. No client callback ever captures a decoded blueprint.
    private enum Phase { READ, WAIT_MEMORY, SAMPLE, RASTER, DONE }
    private final class Job {
        final Entry entry, target;
        final int angle;
        final boolean needCounts;
        final String expected;
        volatile Phase phase = Phase.READ;
        long retryAt;
        String hash;
        ResourceLocation id;
        Thumbnails.Image image;
        volatile Thumbnails.Geometry geometry;
        String error;

        Job(Entry entry, Entry target, int angle, boolean needCounts) {
            this.entry = entry;
            this.target = target;
            this.angle = angle;
            this.needCounts = needCounts;
            expected = entry.hash;
            if (entry == selected) geometry = selectedMesh;
        }

        boolean obsolete() { return cancelled || active != this; }

        void read() {
            if (obsolete()) return;
            try {
                Path path = Library.file(entry.path);
                hash = PreviewDecoder.hash(path, this::obsolete);
                if (expected != null && !expected.equals(hash)) {
                    throw new IOException(tr("文件内容已变，请刷新目录", "File changed. Refresh the library."));
                }
                id = Thumbnails.key(hash, angle, packs);
                image = cache.get(id);
                if (image == null) image = Thumbnails.read(id);
                if (image == null || needCounts) {
                    if (geometry == null) {
                        Thumbnails.Geometry decoded;
                        try (var permit = ClientDecode.acquire()) {
                            if (obsolete()) return;
                            // A collection or a different mod can temporarily consume
                            // our headroom. Do not permanently mark a valid file bad.
                            if (lowMemory.getAsBoolean()) {
                                retryAt = System.nanoTime() + 250_000_000L;
                                phase = Phase.WAIT_MEMORY;
                                return;
                            }
                            if (geometryBytes() + PreviewDecoder.SCRATCH > BUDGET)
                                throw new IOException(tr("预览超出内存预算", "Preview exceeds memory budget"));
                            scratch = PreviewDecoder.SCRATCH;
                            decodes++;
                            decoded = new Thumbnails.Geometry(PreviewDecoder.read(path, hash, this::obsolete), this::obsolete);
                        } finally {
                            scratch = 0;
                        }
                        geometry = decoded;
                    }
                    if (image == null) {
                        phase = Phase.SAMPLE;
                        return;
                    }
                }
                finish();
            } catch (Exception ex) {
                error = message(ex);
                phase = Phase.DONE;
            }
        }

        void raster() {
            if (obsolete()) return;
            try {
                image = geometry.render(angle, this::obsolete);
                if (obsolete()) return;
                Thumbnails.write(id, image);
                finish();
            } catch (Exception ex) {
                error = message(ex);
                phase = Phase.DONE;
            }
        }

        private void finish() {
            cache.put(id, image);
            phase = Phase.DONE;
        }
    }

    private Thumbnails.Mosaic folderImage;
    private void start(Entry entry, int angle) {
        Entry source = entry;
        if (entry.directory) {
            if (entry.children.isEmpty()) return;
            if (folderImage == null || folderImage.entry != entry) folderImage = new Thumbnails.Mosaic(entry);
            source = entry.children.get(folderImage.next);
        }
        Job task = new Job(source, entry, angle, stable() && entry == selected && estimate == null);
        active = task;
        Library.schedule(Library.Work.PREVIEW, task::read);
    }

    private void fail(Entry entry, String error) {
        if (error.startsWith("Missing block: ")) {
            String id = error.substring("Missing block: ".length());
            int separator = id.indexOf(':');
            String mod = separator > 0 ? id.substring(0, separator) : "minecraft";
            error = !ModList.get().isLoaded(mod)
                    ? tr("缺失模组 ", "Missing mod ") + mod + " · " + id
                    : tr("未注册方块 ", "Unknown block ") + id;
        } else if (error.startsWith("Unsupported block: ")) {
            error = tr("不支持的方块 ", "Unsupported block ") + error.substring("Unsupported block: ".length());
        }
        entry.error = error;
    }

    private void complete(Job job) {
        Entry entry = job.entry;
        if (job.target.directory) {
            if (folderImage == null || folderImage.entry != job.target) return;
            if (job.error == null) folderImage.paste(job.image,job.hash);
            else folderImage.skip();
            if (folderImage.next == job.target.children.size()) {
                try {
                    var id = Thumbnails.key(folderImage.signature.toString(),0,packs);
                    Thumbnails.upload(id, folderImage.pixels);
                    job.target.images[0] = id;
                } catch (RuntimeException ex) { fail(job.target,message(ex)); }
                folderImage = null;
            }
            return;
        }
        if (job.error != null) {
            fail(entry, job.error);
            return;
        }
        try {
            Thumbnails.upload(job.id, job.image.pixels());
        } catch (RuntimeException e) {
            fail(entry, message(e));
            return;
        }
        var info = job.image.info();
        entry.hash = job.hash;
        entry.size = new BlockPos(info.sx(), info.sy(), info.sz());
        entry.blocks = info.blocks();
        entry.bodies = info.bodies();
        entry.images[job.angle] = job.id;
        if (entry == selected && job.geometry != null) selectedMesh = job.geometry;
    }

    void pump() {
        if (cancelled || mc.level == null || scanning) return;
        long deadline = System.nanoTime() + 1_000_000;
        if (stableTicks < 5) stableTicks++;
        Job job = active;
        if (job != null) {
            if (!visible(job.target, job.angle) && !(job.entry == selected && job.needCounts)) {
                active = null;
                Library.cancel(Library.Work.PREVIEW);
            } else if (job.phase == Phase.WAIT_MEMORY) {
                // Keep a single, cancellable request. Recheck without reading
                // or hashing the file again while pressure persists.
                long now = System.nanoTime();
                if (now - job.retryAt >= 0) {
                    if (lowMemory.getAsBoolean()) job.retryAt = now + 250_000_000L;
                    else {
                        job.phase = Phase.READ;
                        Library.schedule(Library.Work.PREVIEW,job::read);
                    }
                }
            } else if (job.phase == Phase.SAMPLE) {
                var mesh = job.geometry;
                while (mesh.sampled < mesh.states.length && System.nanoTime() < deadline) {
                    int i = mesh.sampled++;
                    mesh.capture(i);
                }
                if (mesh.sampled == mesh.states.length) {
                    if (mesh.detail != null) mesh.detail.seal();
                    job.phase = Phase.RASTER;
                    Library.schedule(Library.Work.PREVIEW, job::raster);
                }
            } else if (job.phase == Phase.DONE) {
                complete(job);
                active = null;
                visible.computeIfPresent(job.target, (entry, mask) -> {
                    // Keep the card pending until the whole mosaic is ready. Otherwise each
                    // completed child can switch to a different folder and discard the partial image.
                    if (entry.directory && folderImage != null && folderImage.entry == entry) return mask;
                    int left = mask & ~(1 << job.angle);
                    return left == 0 || !entry.error.isEmpty() ? null : left;
                });
            }
        }

        if (stable() && estimate == null && selectedMesh != null) estimate = new Estimate(selectedMesh.costs);
        if (estimate != null) estimate.advance(mc, deadline);
        if (active != null || !rendered) return;
        int mask = visible.getOrDefault(selected, 0);
        if (mask != 0 || stable() && estimate == null) {
            start(selected, mask == 0 ? 0 : Integer.numberOfTrailingZeros(mask));
        } else if (!visible.isEmpty()) {
            var first = visible.entrySet().iterator().next();
            start(first.getKey(), Integer.numberOfTrailingZeros(first.getValue()));
        }
    }

    /** Material estimates use the same Create rules as the server and never reserve anything. */
    static final class Estimate {
        private record ItemKey(ItemStack item) {
            @Override public int hashCode() { return ItemStack.hashItemAndComponents(item); }
            @Override public boolean equals(Object other) {
                return other instanceof ItemKey key && ItemStack.isSameItemSameComponents(item, key.item);
            }
        }
        private record FluidKey(FluidStack fluid) {
            @Override public int hashCode() { return FluidStack.hashFluidAndComponents(fluid); }
            @Override public boolean equals(Object other) {
                return other instanceof FluidKey key && FluidStack.isSameFluidSameComponents(fluid, key.fluid);
            }
        }
        private final Map<ItemKey, Long> costs = new LinkedHashMap<>();
        private final Map<FluidKey, Long> fluids = new LinkedHashMap<>();
        private Thumbnails.Counts samples;
        private java.util.Iterator<Map.Entry<PreviewDecoder.Accessory,Integer>> accessories;
        private int cursor, nextRefresh;
        String error = "";
        List<Wire.Line> lines;
        long available, total, itemTotal, fluidTotal;

        Estimate(Thumbnails.Counts samples) { this.samples = samples; }

        void advance(Minecraft mc, long deadline) {
            if (!error.isEmpty() || mc.player == null) return;
            try {
                while (samples != null && cursor < samples.states().length) {
                    if (System.nanoTime() > deadline) return;
                    int i = cursor++, count = samples.counts()[i];
                    if (count == 0) continue;
                    var state = samples.states()[i];
                    if (Blueprint.isFlowing(state)) continue;
                    var fluid = Blueprint.fluidCost(state);
                    if (!fluid.isEmpty())
                        fluids.merge(new FluidKey(fluid.copyWithAmount(1)), (long) fluid.getAmount() * count, Long::sum);
                    int p = samples.first()[i];
                    var pos = new BlockPos(PreviewDecoder.x(p), PreviewDecoder.y(p), PreviewDecoder.z(p));
                    var cell = new Blueprint.Cell(pos, samples.states()[i], new net.minecraft.nbt.CompoundTag());
                    var request = Blueprint.requirements(cell, mc.level);
                    if (request.isInvalid()) throw new IllegalArgumentException(tr("未知材料", "Unknown material"));
                    for (var req : request.getRequiredItems()) {
                        if (req.usage != ItemRequirement.ItemUseType.CONSUME || req.stack.isEmpty())
                            throw new IllegalArgumentException(tr("不支持的消耗方式", "Unsupported material"));
                        costs.merge(new ItemKey(req.stack.copyWithCount(1)), (long) req.stack.getCount() * count, Long::sum);
                    }
                    if (costs.size() + fluids.size() > 4096) throw new IllegalArgumentException(tr("材料种类超限", "Too many materials"));
                }
                if (samples!=null) {
                    if (accessories==null)accessories=samples.accessories().entrySet().iterator();
                    while (accessories.hasNext()) {
                        if (System.nanoTime()>deadline) return;
                        var line=accessories.next();
                        var extra=line.getKey();
                        var block=samples.states()[extra.type()].getBlock();
                        if (extra.filter() ? !net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block)
                                .getNamespace().equals("create") : !(block instanceof com.simibubi.create.content.decoration.copycat.CopycatBlock))
                            continue;
                        var id=ResourceLocation.tryParse(extra.item());
                        if (id==null)continue;
                        var item=net.minecraft.core.registries.BuiltInRegistries.ITEM.get(id);
                        if(item!=net.minecraft.world.item.Items.AIR)
                            costs.merge(new ItemKey(new ItemStack(item)),line.getValue().longValue(),Long::sum);
                    }
                    accessories=null;
                }
                if (lines != null && mc.player.tickCount < nextRefresh) return;
                samples = null;
                nextRefresh = mc.player.tickCount + 15;
                Map<ItemKey, Long> held = new HashMap<>();
                Map<FluidKey, Long> contained = new HashMap<>();
                for (ItemStack stack : mc.player.getInventory().items) {
                    if (stack.isEmpty()) continue;
                    held.merge(new ItemKey(stack), (long) stack.getCount(), Long::sum);
                    if (!fluids.isEmpty()) FluidUtil.getFluidContained(stack).ifPresent(f ->
                            contained.merge(new FluidKey(f), (long) stack.getCount() * f.getAmount(), Long::sum));
                }
                total = available = itemTotal = fluidTotal = 0;
                lines = new ArrayList<>(costs.size() + fluids.size());
                for (var e : costs.entrySet()) {
                    long have = held.getOrDefault(e.getKey(), 0L);
                    lines.add(new Wire.Line(e.getKey().item(), have, e.getValue()));
                    itemTotal += e.getValue();
                    if (have >= e.getValue()) available++;
                    total++;
                }
                for (var e : fluids.entrySet()) {
                    long have = contained.getOrDefault(e.getKey(), 0L);
                    lines.add(new Wire.Line(ItemStack.EMPTY, have, e.getValue(), e.getKey().fluid()));
                    if (have >= e.getValue()) available++;
                    total++;
                    fluidTotal += e.getValue();
                }
            } catch (Exception e) {
                samples = null;
                costs.clear();
                fluids.clear();
                error = message(e);
            }
        }
    }
}
