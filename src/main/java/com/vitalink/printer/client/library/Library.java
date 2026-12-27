package com.vitalink.printer.client.library;

import com.google.gson.Gson;
import com.mojang.logging.LogUtils;
import com.simibubi.create.foundation.utility.CreatePaths;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Tier;
import com.vitalink.printer.Wire;
import com.vitalink.printer.client.Client;
import com.vitalink.printer.client.ClientDecode;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static com.vitalink.printer.client.Lang.tr;

/** All live state is owned by the main client thread. Disk I/O and NBT work are serialized. */
public final class Library {
    private Library() {}

    // All submissions are on the main thread. Only the newest request of each kind
    // can run next. A flood of input cannot queue old catalogs or settings snapshots.
    enum Work { LOAD, SAVE, SCAN, PREVIEW, EQUIP }
    private record Task(Work kind, Runnable action) implements Runnable {
        @Override public void run() { action.run(); }
    }
    static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(Work.values().length), Thread.ofPlatform()
                    .name("Blueprint library").daemon().factory());

    static void cancel(Work kind) {
        WORKER.getQueue().removeIf(item -> item instanceof Task task && task.kind() == kind);
    }

    static void schedule(Work kind, Runnable task) {
        cancel(kind);
        WORKER.execute(new Task(kind, task));
    }

    static void cancelEquip() {
        request++;
        cancel(Work.EQUIP);
    }
    private static final Path SETTINGS = CreatePaths.CONFIG_DIR.resolve("blueprint_printer_library.json");
    private static final Gson JSON = new Gson();
    static final Pin[] pins = new Pin[9];
    static final Set<String> favorites = new HashSet<>();
    static int current = -1, source;
    private static volatile int request;
    private static boolean loaded;
    private static boolean loading;

    record Pin(String path, String hash) {}
    private record Preferences(Set<String> stars, Pin[] shortcuts) {}

    public static void init(IEventBus bus) {
        NeoForge.EVENT_BUS.addListener((RegisterClientCommandsEvent event) ->
                event.getDispatcher().register(Commands.literal("printerstorage").executes(context -> {
                    storage();
                    return 1;
                })));
        bus.addListener((RegisterClientReloadListenersEvent event) -> event.registerReloadListener(
                (ResourceManagerReloadListener) manager -> {
                    cancelEquip();
                    QuickSlots.reset();
                    Thumbnails.reload();
                    if (Minecraft.getInstance().screen instanceof LibraryScreen screen) screen.reloadResources();
                    loadSettings();
                }));
    }

    public static void reset() {
        cancelEquip();
        QuickSlots.reset();
        if (Minecraft.getInstance().screen instanceof LibraryScreen screen) screen.onClose();
        source = 0;
        current = -1;
        Thumbnails.clear();
    }

    public static void receive(Wire.State state) {
        if ("SOURCE".equals(state.phase())) source = Math.clamp(state.done(), 0, 2);
        if (Minecraft.getInstance().screen instanceof LibraryScreen screen) screen.receive(state);
    }

    public static void open() { show(LibraryScreen.Tab.FILES); }
    public static void jobs() { show(LibraryScreen.Tab.JOBS); }
    public static void storage() { show(LibraryScreen.Tab.STORE); }

    private static void show(LibraryScreen.Tab tab) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        Tier tier = Tier.held(mc.player);
        if (tier == null && tab != LibraryScreen.Tab.STORE) return;
        loadSettings();
        cancelEquip();
        QuickSlots.reset();
        mc.setScreen(new LibraryScreen(tier, tab));
    }

    static void notifyPlayer(String text) {
        var player = Minecraft.getInstance().player;
        if (player != null) player.displayClientMessage(Component.literal(text), true);
    }

    static void ensureSelection(Tier tier) {
        if (!loaded) loadSettings();
        if (current >= 0 && current < tier.slots() && pins[current] != null) return;
        current = 0;
        for (int index = 0; index < tier.slots(); index++)
            if (pins[index] != null) { current = index; break; }
    }

    public static void confirm(Tier tier) {
        ensureSelection(tier);
        if (!loaded || pins[current] == null) {
            notifyPlayer(tr("请先在蓝图库分配快捷槽", "Assign a shortcut in the blueprint library first"));
            return;
        }
        equip(pins[current], null);
    }

    /** Selection is only a cursor. A separate attack event confirms the file. */
    public static boolean cycle(int delta) {
        var player = Minecraft.getInstance().player;
        Tier tier = player == null ? null : Tier.held(player);
        if (tier == null || delta == 0) return false;
        if (!loaded) {
            loadSettings();
            return false;
        }
        int n = Math.min(pins.length, tier.slots());
        int previous = current >= 0 && current < n ? current : (delta > 0 ? -1 : 0);
        for (int i = 1; i <= n; i++) {
            int index = Math.floorMod(previous + i * Integer.signum(delta), n);
            if (pins[index] == null) continue;
            current = index;
            QuickSlots.show(Integer.signum(delta));
            return true;
        }
        return false;
    }

    static void equip(Pin pin, LibraryScreen sourceScreen) {
        int ticket = ++request;
        Minecraft mc = Minecraft.getInstance();
        schedule(Work.EQUIP, () -> {
            if (ticket != request) return;
            try {
                Blueprint blueprint;
                try (var permit = ClientDecode.acquire()) {
                    if (ticket != request) return;
                    if (ClientDecode.lowMemory()) {
                        mc.execute(() -> {
                            if (ticket == request && mc.screen == sourceScreen)
                                fail(sourceScreen, tr("可用内存不足，请稍后重试", "Low memory. Try again later."));
                        });
                        return;
                    }
                    blueprint = PreviewDecoder.load(file(pin.path()), () -> ticket != request);
                }
                if (ticket != request) return;
                mc.execute(() -> {
                    if (ticket != request || mc.player == null || mc.screen != sourceScreen) return;
                    Tier tier = Tier.held(mc.player);
                    if (tier == null) return;
                    if (!pin.hash().equals(blueprint.hash())) {
                        fail(sourceScreen, tr("文件已变更，请刷新并重新绑定", "File changed. Refresh and reassign this shortcut."));
                    } else if (blueprint.cells().size() > tier.limit()) {
                        fail(sourceScreen, tr("超出当前设备的方块上限", "Exceeds this printer's block limit"));
                    } else {
                        if (sourceScreen != null) {
                            sourceScreen.onClose();
                            current = -1;
                            for (int i = 0; i < Math.min(pins.length, tier.slots()); i++)
                                if (pin.equals(pins[i])) { current = i; break; }
                        }
                        Client.equip(blueprint);
                    }
                });
            } catch (Exception e) {
                mc.execute(() -> {
                    if (ticket == request && mc.screen == sourceScreen)
                        fail(sourceScreen, tr("蓝图已移动、被删除或无法读取", "Blueprint moved, deleted or unreadable"));
                });
            }
        });
    }

    private static void fail(LibraryScreen screen, String message) {
        if (screen != null) screen.notice(message);
        else notifyPlayer(message);
    }

    static Path file(String relative) throws IOException {
        Path root = CreatePaths.SCHEMATICS_DIR.toAbsolutePath().normalize();
        Path file = root.resolve(relative).normalize();
        if (!file.startsWith(root) || Files.isSymbolicLink(root) || file.startsWith(CreatePaths.UPLOADED_SCHEMATICS_DIR)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().startsWith(root.toRealPath()))
            throw new IOException("Invalid schematic path");
        for (Path p = file; !p.equals(root); p = p.getParent()) {
            if (Files.isSymbolicLink(p)) throw new IOException("Symbolic link");
        }
        return file;
    }

    private static void loadSettings() {
        if (loading || loaded) return;
        loading = true;
        schedule(Work.LOAD, () -> {
            Preferences prefs = null;
            try {
                if (Files.isRegularFile(SETTINGS) && Files.size(SETTINGS) < 2 * 1024 * 1024)
                    prefs = JSON.fromJson(Files.readString(SETTINGS), Preferences.class);
            } catch (Exception e) {
                LogUtils.getLogger().warn("Cannot read blueprint shortcuts", e);
            }
            Preferences settings = prefs;
            Minecraft.getInstance().execute(() -> {
                loaded = true;
                loading = false;
                if (settings == null) return;
                if (settings.stars != null) for (String star : settings.stars)
                    if (star != null) favorites.add(star);
                if (settings.shortcuts != null)
                    for (int i = 0; i < Math.min(pins.length, settings.shortcuts.length); i++) {
                        Pin pin = settings.shortcuts[i];
                        if (pin != null && pin.path != null && pin.hash != null) pins[i] = pin;
                    }
            });
        });
    }

    static void saveSettings() {
        if (!loaded) return;
        Preferences snapshot = new Preferences(Set.copyOf(favorites), Arrays.copyOf(pins, pins.length));
        schedule(Work.SAVE, () -> {
            try {
                Files.createDirectories(SETTINGS.getParent());
                Path next = SETTINGS.resolveSibling(SETTINGS.getFileName() + ".tmp");
                Files.writeString(next, JSON.toJson(snapshot));
                Files.move(next, SETTINGS, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                LogUtils.getLogger().warn("Cannot save blueprint shortcuts", e);
                Minecraft.getInstance().execute(() -> notifyPlayer(tr("快捷栏保存失败", "Unable to save shortcuts")));
            }
        });
    }
}
