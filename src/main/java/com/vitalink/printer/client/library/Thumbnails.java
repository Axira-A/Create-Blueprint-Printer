package com.vitalink.printer.client.library;

import com.mojang.blaze3d.platform.NativeImage;
import com.simibubi.create.foundation.utility.CreatePaths;
import com.vitalink.printer.Printer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.fml.ModList;

import java.io.IOException;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Fixed orthographic camera. Only palette sampling and the final upload use game rendering APIs. */
final class Thumbnails {
    static final int W = 128, H = 96, VERSION = 7;
    static final int MAX_TEXTURES = 24;
    private static final Path CACHE = CreatePaths.GAME_DIR.resolve(".cache/blueprint_printer");
    private static final Pattern CACHE_FILE = Pattern.compile("[a-f0-9]{64}\\.rgba");
    private static final Map<ResourceLocation, DynamicTexture> GPU = new LinkedHashMap<>(64, .75f, true);
    private static int writes, revision, modVersions;
    static int uploads;

    private Thumbnails() {}

    static int size() { return GPU.size(); }

    static void reload() {
        clear();
        // A resource pack may change in place, with the same list of selected IDs.
        revision++;
        modVersions = 1;
        for (var mod : ModList.get().getMods()) {
            modVersions = 31 * modVersions + mod.getModId().hashCode();
            modVersions = 31 * modVersions + mod.getVersion().toString().hashCode();
        }
    }

    static int revision() { return 31 * modVersions + revision; }

    static void clear() {
        var manager = Minecraft.getInstance().getTextureManager();
        for (ResourceLocation id : GPU.keySet()) manager.release(id);
        GPU.clear();
    }

    static void upload(ResourceLocation id, int[] pixels) {
        if (GPU.get(id) != null) return;
        var manager = Minecraft.getInstance().getTextureManager();
        if (GPU.size() >= MAX_TEXTURES) {
            var oldest = GPU.keySet().iterator().next();
            GPU.remove(oldest);
            manager.release(oldest);
        }
        var image = new NativeImage(W, H, false);
        DynamicTexture texture = null;
        try {
            for (int i = 0; i < pixels.length; i++) image.setPixelRGBA(i % W, i / W, pixels[i]);
            texture = new DynamicTexture(image);
            manager.register(id, texture);
            GPU.put(id, texture);
            uploads++;
        } finally {
            if (texture == null) image.close();
            else if (!GPU.containsKey(id)) texture.close();
        }
    }

    static boolean draw(GuiGraphics g, ResourceLocation id, int x, int y, int w, int h) {
        if (id == null || GPU.get(id) == null) return false;
        int dw = Math.min(w, h * W / H);
        int dh = dw * H / W;
        g.flush();
        g.blit(id, x + (w - dw) / 2, y + (h - dh) / 2, dw, dh, 0f, 0f, W, H, W, H);
        return true;
    }

    /** Sample the resource pack's actual block sprites in ABGR; never read atlas pixels from workers. */
    static int sample(BlockState state) {
        try {
            var sprite = Minecraft.getInstance().getBlockRenderer().getBlockModel(state).getParticleIcon();
            int w = sprite.contents().width(), h = sprite.contents().height();
            int r = 0, g = 0, b = 0, total = 0;
            for (int y = 0; y < h; y += Math.max(1, h / 6)) {
                for (int x = 0; x < w; x += Math.max(1, w / 6)) {
                    int abgr = sprite.getPixelRGBA(0, x, y);
                    if (abgr >>> 24 < 32) continue;
                    r += abgr & 255;
                    g += (abgr >> 8) & 255;
                    b += (abgr >> 16) & 255;
                    total++;
                }
            }
            if (total > 0) return (b / total << 16) | (g / total << 8) | r / total;
        } catch (RuntimeException ignored) {
            // Some modded dynamic models do not provide a particle sprite.
        }
        return 0xc6aa83;
    }

    static ResourceLocation key(String hash, int angle, int packId) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update((hash + ":" + VERSION + ":" + angle + ":" + packId)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Printer.id("thumb/" + HexFormat.of().formatHex(digest.digest()));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** A folder uses one GPU texture. Child rasters are copied into a single
     * 128x96 staging array and do not acquire GPU slots of their own. */
    static final class Mosaic {
        final Catalog.Entry entry;
        final int[] pixels = new int[W * H];
        final StringBuilder signature = new StringBuilder("folder/");
        int next;
        Mosaic(Catalog.Entry entry) { this.entry = entry; }
        void skip() { next++; signature.append('-'); }
        void paste(Image image, String hash) {
            int side = entry.children.size() <= 1 ? 1 : entry.children.size() <= 4 ? 2 : 3;
            int rows = (entry.children.size()+side-1)/side;
            int w = W/side, h = H/side;
            int x0 = next%side*w, y0 = next/side*h + (H-rows*h)/2;
            for (int y=0; y<h; y++) for (int x=0; x<w; x++) {
                pixels[(y0+y)*W+x0+x] = image.pixels()[(y*H/h)*W+x*W/w];
            }
            signature.append(hash);
            next++;
        }
    }

    record Info(int sx, int sy, int sz, int blocks,int bodies) {}
    record Image(Info info, int[] pixels) {}

    private static Path path(ResourceLocation key) {
        return CACHE.resolve(key.getPath().substring("thumb/".length()) + ".rgba");
    }

    // Metadata in this bounded cache is for display only. Equip always rereads and validates.
    static Image read(ResourceLocation key) {
        Path path = path(key);
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(path) != (W * H + 5) * Integer.BYTES) return null;
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)))) {
                int x = in.readInt(), y = in.readInt(), z = in.readInt(), count = in.readInt(), bodies=in.readInt();
                if (x <= 0 || x > 1024 || y <= 0 || y > 1024 || z <= 0 || z > 1024
                        || (long) x * y * z > 67_108_864L || count <= 0 || count > 524_288 || bodies < -64 || bodies > 64 || bodies==0 && count > x * y * z)
                    return null;
                int[] pixels = new int[W * H];
                for (int i = 0; i < pixels.length; i++) pixels[i] = in.readInt();
                return new Image(new Info(x, y, z, count,bodies), pixels);
            }
        } catch (IOException ignored) {
            return null;
        }
    }

    static void write(ResourceLocation key, Image image) {
        try {
            Files.createDirectories(CACHE);
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path(key),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                    java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)))) {
                out.writeInt(image.info.sx);
                out.writeInt(image.info.sy);
                out.writeInt(image.info.sz);
                out.writeInt(image.info.blocks);
                out.writeInt(image.info.bodies);
                for (int pixel : image.pixels) out.writeInt(pixel);
            }
            if (++writes % 32 == 1) prune();
        } catch (IOException ignored) {
            // A read-only instance keeps the in-memory cache.
        }
    }

    private static void prune() throws IOException {
        record Recent(Path file, long modified) {}
        var keep = new PriorityQueue<>(Comparator.comparingLong(Recent::modified));
        try (var files = Files.newDirectoryStream(CACHE, "*.rgba")) {
            for (var path : files) {
                if (!CACHE_FILE.matcher(path.getFileName().toString()).matches()
                        || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                keep.add(new Recent(path, Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis()));
                if (keep.size() > 512) Files.deleteIfExists(keep.remove().file());
            }
        }
    }

    record Counts(BlockState[] states, int[] counts, int[] first, Map<PreviewDecoder.Accessory,Integer> accessories) {}

    /** Reuse the packed decoder arrays and compact out air without allocating one object per cell. */
    static final class Geometry {
        final int sx, sy, sz;
        final int[] positions;
        final short[] types;
        final BlockState[] states;
        final Counts costs;
        final Info info;
        final int[] colors;
        int sampled;
        ModelCapture detail;

        void capture(int i) {
            if (costs.counts()[i] == 0) return;
            colors[i] = sample(states[i]);
            if (info.blocks() > 65_536) return;
            if (detail == null) {
                if (com.vitalink.printer.client.ClientDecode.lowMemory()) return;
                detail = new ModelCapture(states.length);
            }
            detail.capture(i, states[i]);
        }

        Geometry(PreviewDecoder.Data data, BooleanSupplier cancelled) throws IOException {
            sx = data.sx();
            sy = data.sy();
            sz = data.sz();
            positions = data.positions();
            types = data.types();
            states = new BlockState[data.palette().length];
            colors = new int[states.length];
            costs = new Counts(states, new int[states.length], new int[states.length],data.accessories());
            var unique = new IdentityHashMap<BlockState, Integer>();
            short[] canonical = new short[states.length];
            for (int i = 0; i < states.length; i++) {
                if ((i & 255) == 0 && cancelled.getAsBoolean()) throw new CancellationException();
                states[i] = PreviewDecoder.resolve(data, i);
                Integer first = unique.putIfAbsent(states[i], i);
                canonical[i] = (short) (first == null ? i : first);
            }
            int count = 0;
            for (int i = 0; i < positions.length; i++) {
                if ((i & 1023) == 0 && cancelled.getAsBoolean()) throw new CancellationException();
                short type = canonical[types[i]];
                if (states[type].isAir()) continue;
                if (count >= 524_288) throw new IOException("Too many blocks");
                if (costs.counts[type]++ == 0) costs.first[type] = positions[i];
                positions[count] = positions[i];
                types[count++] = type;
            }
            if (count == 0) throw new IOException("Empty blueprint");
            info = new Info(sx, sy, sz, count,data.bodies());
        }

        long bytes() { return (detail == null ? 0L : detail.bytes) + 6L * positions.length + 20L * states.length + 2L * W * H * Integer.BYTES; }

        Image render(int angle, BooleanSupplier cancelled) {
            if (detail != null && detail.models() != 0 && !com.vitalink.printer.client.ClientDecode.lowMemory())
                return new ModelRaster(this,angle).render(cancelled);
            int[] pixels = new int[W * H], depth = new int[W * H];
            Arrays.fill(depth, Integer.MIN_VALUE);
            double scale = Math.min((W - 6.0) / (sx + sz), (H - 6.0) / (sy + (sx + sz) * .5));
            int dx = angle == 1 || angle == 2 ? -1 : 1, dz = angle >= 2 ? -1 : 1;
            for (int i = 0; i < info.blocks; i++) {
                if ((i & 1023) == 0 && cancelled.getAsBoolean()) throw new CancellationException();
                int pos = positions[i];
                int x = PreviewDecoder.x(pos), y = PreviewDecoder.y(pos), z = PreviewDecoder.z(pos);
                double a = (x + .5 - sx * .5) * dx, b = (z + .5 - sz * .5) * dz;
                double cx = W * .5 + (a - b) * scale * (angle % 2 == 0 ? 1 : -1);
                double cy = H * .5 + ((a + b) * .5 - y - .5 + sy * .5) * scale;
                int d = x * dx + y + z * dz;
                int color = colors[types[i]];
                // A projected voxel is a hexagon with a diamond top and two shaded side faces.
                double r = Math.max(.76, scale);
                for (int v = Math.max(0, (int) (cy - r)); v < Math.min(H, cy + r); v++) {
                    for (int u = Math.max(0, (int) (cx - r)); u < Math.min(W, cx + r); u++) {
                        int offset = v * W + u;
                        if (d < depth[offset]) continue;
                        double ax = Math.abs(u + .5 - cx), ay = v + .5 - cy;
                        if (ax > r || Math.abs(ay) > r - .5 * ax) continue;
                        int light = ay <= -.5 * ax ? 256 : u + .5 < cx ? 205 : 155;
                        pixels[offset] = lit(color, light);
                        depth[offset] = d;
                    }
                }
            }
            return new Image(info, pixels);
        }

        static int lit(int color, int light) {
            return 0xff000000 | (((color & 0xff00ff) * light >>> 8) & 0xff00ff)
                    | (((color & 0x00ff00) * light >>> 8) & 0x00ff00);
        }
    }
}
