package com.vitalink.printer.client.library;

import com.vitalink.printer.Tier;
import com.vitalink.printer.Printer;
import com.vitalink.printer.client.OrderScreen;
import com.simibubi.create.foundation.utility.CreatePaths;
import java.nio.file.Files;
import com.vitalink.printer.Wire;
import com.vitalink.printer.client.Client;
import com.vitalink.printer.client.HudOptions;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.client.extensions.common.IClientFluidTypeExtensions;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.vitalink.printer.client.Lang.tr;

final class LibraryScreen extends WorkbenchScreen {
    enum Tab { FILES, MATERIALS, JOBS, STORE }
    private Tab tab;
    private final Tier tier;
    private final boolean network = ModList.get().isLoaded("beyonddimensions");
    private final Map<UUID, List<Wire.Line>> costs = new HashMap<>();
    private final List<Wire.State> tasks = new ArrayList<>();
    private final List<Catalog.Entry> filtered = new ArrayList<>();
    private Catalog catalog;
    private Wire.State store;
    private UUID jobId;
    private EditBox query, quantity;
    private List<Wire.Line> materialInput, materialRows;
    private String materialQuery;
    private boolean materialShortage;
    private String folder = "", lastQuery = "", message = "";
    private boolean starred, shortage, initialized;
    private int messageTicks, searchTicks, storeIndex = -1, angle, split, scroll, maxScroll, fileScroll;
    private int dragPin = -1, slotsY, slotsWidth;
    private int waitingTicks;
    private boolean listed;

    LibraryScreen(Tier tier, Tab tab) {
        this.tier = tier;
        this.tab = tab;
    }

    @Override protected void init() {
        super.init();
        split = right - Math.clamp((right - left) * 36 / 100, 129, 180);
        String text = query == null ? "" : query.getValue();
        String count = quantity == null ? "" : quantity.getValue();
        query = input(tr("搜索…", "Search…"), 48);
        query.setValue(text);
        query.setResponder(this::search);
        quantity = input(tr("全部", "All"), 9);
        quantity.setFilter(value -> value.matches("[0-9]*"));
        quantity.setValue(count);
        if (!initialized) {
            initialized = true;
            change(tab);
        }
    }

    private void search(String value) {
        scroll = 0;
        if (tab == Tab.FILES) filter();
        if (tab == Tab.STORE) searchTicks = 7;
    }

    @Override public void removed() {
        releaseCatalog();
        Library.cancelEquip();
        costs.clear();
        tasks.clear();
        store = null;
        super.removed();
    }

    Catalog catalog() { return catalog; }

    boolean showsFiles() { return tab == Tab.FILES; }

    private void releaseCatalog() {
        if (catalog != null) catalog.close();
        catalog = null;
        filtered.clear();
        materialInput = materialRows = null;
    }

    void receive(Wire.State state) {
        switch (state.phase()) {
            case "STORE" -> {
                store = state;
                scroll = 0;
                storeIndex = -1;
                waitingTicks = 0;
                quantity.setValue("");
                if (!state.message().isBlank()) notice(state.message());
            }
            case "SOURCE" -> { if (!state.message().isBlank()) notice(state.message()); }
            default -> { if (listed) track(state); }
        }
    }

    private void track(Wire.State state) {
        if (Wire.TARGET.equals(state.id())) return;
        int i = 0;
        while (i < tasks.size() && !tasks.get(i).id().equals(state.id())) i++;
        if (List.of("REMOVED", "COMPLETED", "CANCELLED", "RECYCLED", "SHORT", "REJECTED").contains(state.phase())) {
            if (i < tasks.size()) tasks.remove(i);
            costs.remove(state.id());
            return;
        }
        if (i < tasks.size()) tasks.set(i, state);
        else tasks.add(state);
        if (!state.lines().isEmpty() || state.phase().equals("BUILDING")) costs.put(state.id(), state.lines());
    }

    private void change(Tab to) {
        clearFocus();
        if (tab == Tab.FILES && to != Tab.FILES) {
            lastQuery = query.getValue();
            fileScroll = scroll;
            Library.cancelEquip();
            if (catalog != null) catalog.suspend();
        }
        if (to == Tab.JOBS || to == Tab.STORE) releaseCatalog();
        if (!listed && (to == Tab.JOBS || to == Tab.MATERIALS)) {
            listed = true;
            Wire.State target = Client.target();
            if (target != null) {
                track(target);
                jobId = target.id();
            }
            for (var task : Client.states()) track(task);
            Wire.send(new Wire.Action("LIST", Wire.TARGET));
        }
        tab = to;
        dragPin = -1;
        searchTicks = 0;
        messageTicks = 0;
        query.visible = quantity.visible = false;
        query.setValue(to == Tab.FILES ? lastQuery : "");
        scroll = 0;
        switch (tab) {
            case FILES -> {
                if (catalog == null) refresh();
                else filter();
                scroll = fileScroll;
            }
            case JOBS -> {
                if (jobId == null && !tasks.isEmpty()) jobId = tasks.getFirst().id();
                if (jobId != null) Wire.send(new Wire.Action("DETAIL", jobId));
            }
            case STORE -> requestStore(0);
            case MATERIALS -> { }
        }
    }

    @Override public void tick() {
        if (minecraft.player == null || tier != null && Tier.held(minecraft.player) != tier) {
            onClose();
            return;
        }
        if (messageTicks > 0) messageTicks--;
        if (catalog != null && (tab == Tab.FILES || tab == Tab.MATERIALS)) {
            if (catalog.takeScan()) {
                if (!catalog.folders.contains(folder)) folder = "";
                filter();
                scroll = fileScroll;
                if (!catalog.failure.isEmpty()) notice(catalog.failure);
            }
            catalog.pump();
        }
        if (waitingTicks > 0 && --waitingTicks == 0) {
            store = null;
            storeIndex = -1;
            if (tab == Tab.STORE) notice(tr("同步超时，请按 F5 刷新", "Sync timed out. Press F5 to refresh."));
        }
        if (tab == Tab.STORE && waitingTicks == 0 && searchTicks > 0 && --searchTicks == 0) requestStore(0);
        if (tab == Tab.JOBS && jobId != null && minecraft.player.tickCount % 40 == 0
                && tasks.stream().anyMatch(t -> t.id().equals(jobId) && !t.phase().equals("BUILDING")))
            Wire.send(new Wire.Action("DETAIL", jobId));
    }

    void notice(String text) {
        message = text;
        messageTicks = 60;
    }

    void reloadResources() {
        releaseCatalog();
        if (tab == Tab.MATERIALS) change(Tab.FILES);
        else if (tab == Tab.FILES) refresh();
    }

    void refresh() {
        releaseCatalog();
        if (tab == Tab.MATERIALS) {
            change(Tab.FILES);
            return;
        }
        if (tab == Tab.FILES) {
            catalog = new Catalog();
            filtered.clear();
            catalog.scan();
        } else if (tab == Tab.STORE) requestStore(store == null ? 0 : store.done());
        else Wire.send(new Wire.Action("LIST", Wire.TARGET));
    }

    private void filter() {
        if (catalog == null) return;
        String term = query.getValue().strip().toLowerCase(Locale.ROOT);
        filtered.clear();
        boolean deep = starred || !term.isEmpty();
        String prefix = folder.isEmpty() ? "" : folder + "/";
        if (!starred) for (var entry : catalog.directories) {
            if (entry.folder.equals(folder) && (term.isEmpty() || entry.title.toLowerCase(Locale.ROOT).contains(term))) filtered.add(entry);
        }
        for (var entry : catalog.files) {
            if (deep ? !entry.path.startsWith(prefix) : !folder.equals(entry.folder)) continue;
            if (starred && !Library.favorites.contains(entry.path)) continue;
            if (term.isEmpty() || entry.path.toLowerCase(Locale.ROOT).contains(term)) filtered.add(entry);
        }
        if (!filtered.contains(catalog.selected)) {
            angle = 0;
            catalog.select(filtered.stream().filter(entry -> !entry.directory).findFirst().orElse(null));
        }
        scroll = 0;
    }

    private void navigate(String path) {
        folder = path;
        starred = false;
        fileScroll = 0;
        query.setValue("");
        filter();
        clearFocus();
    }

    private void parent() {
        int last = folder.lastIndexOf('/');
        navigate(last < 0 ? "" : folder.substring(0, last));
    }

    private void openSchematics() {
        try {
            var root = CreatePaths.SCHEMATICS_DIR.toAbsolutePath().normalize();
            Files.createDirectories(root);
            net.minecraft.Util.getPlatform().openFile(root.toFile());
        } catch (Exception unavailable) {
            notice(tr("无法打开蓝图文件夹", "Cannot open schematics folder"));
        }
    }

    private void sprite(String id, int x, int y, int side) {
        g.flush();
        com.mojang.blaze3d.systems.RenderSystem.enableBlend();
        g.blit(Printer.id("textures/gui/" + id + ".png"), x, y, side, side, 0f, 0f, 16, 16, 16, 16);
    }

    private void symbol(int x, int y, int w, String id, String hint, Runnable action) {
        button(x, y, w, 17, "", false, action);
        sprite(id, x + (w - 14)/2, y+1, 14);
        tip(hint, x, y, w, 17);
    }

    private void refreshButton(int x, int w) {
        symbol(x, top, w, "refresh", tr("刷新（F5）", "Refresh (F5)"), this::refresh);
    }

    private void breadcrumbs(int w) {
        int x = left, y = top + 20;
        int rootWidth = Math.min(w/2, font.width("schematics") + 4);
        label("schematics", x, y+3, folder.isEmpty() ? CREAM : CYAN, rootWidth);
        click(x, y, rootWidth, 14, button -> navigate(""));
        x += rootWidth;
        if (folder.isEmpty()) return;
        String[] parts = folder.split("/");
        int first = parts.length-1, space = w - rootWidth - font.width(parts[first])-12;
        while (first > 0 && space > font.width(parts[first-1])+17) space -= font.width(parts[--first])+10;
        if (first > 0) { label("…", x, y+3, DIM, 8); x+=8; }
        for (int i=first;i<parts.length;i++) {
            label("/", x, y+3, DIM, 8);
            x += 9;
            int width = Math.min(left+w-x,font.width(parts[i])+4);
            String path = String.join("/", java.util.Arrays.copyOf(parts,i+1));
            label(parts[i], x, y+3, i==parts.length-1 ? BRASS : CYAN, width);
            click(x,y,width,14,button -> navigate(path));
            tip(path,x,y,width,14);
            x += width;
        }
    }

    @Override void drawContent(float partial) {
        query.visible = quantity.visible = false;
        int y = top - 23, x = right - 178;
        String grade = tier == null ? "" : tier == Tier.CREATIVE ? "  C" : "  T" + (tier.ordinal() + 1);
        label(tr("蓝图打印枪", "PRINTER") + grade, left + 17, y + 5, BRASS, x - left - 52);
        button(x - 34, y, 31, 17, "HUD", false, () -> minecraft.setScreen(new HudOptions(null)));
        tip(tr("快捷栏显示设置", "Quick slot settings"), x - 34, y, 31, 17);
        boolean files = tab == Tab.FILES || tab == Tab.MATERIALS;
        button(x, y, 55, 17, tr("蓝图库", "Library"), files, tier == null ? null : () -> change(Tab.FILES));
        button(x + 58, y, 46, 17, tr("任务", "Jobs"), tab == Tab.JOBS, tier == null ? null : () -> change(Tab.JOBS));
        button(x + 107, y, 50, 17, tr("回收仓", "Storage"), tab == Tab.STORE, () -> change(Tab.STORE));
        button(right - 18, y, 18, 17, "×", false, this::onClose);
        switch (tab) {
            case FILES -> files(partial);
            case MATERIALS -> materials(partial);
            case JOBS -> jobs();
            case STORE -> storage(partial);
        }
        if (messageTicks > 0) {
            box(left, bottom - 19, right - left, 19, DARK, BRASS);
            center(message, left + 4, bottom - 14, right - left - 8, BRASS);
            click(left, bottom - 19, right - left, 19, b -> messageTicks = 0);
        }
    }

    private void files(float partial) {
        catalog.beginFrame();
        int w = split - left - 5, h = bottom - top - 84;
        int columns = Math.clamp(w / 72, 2, 4);
        int rows = Math.max(1, h / 64);
        int cw = (w - 3) / columns, ch = h / rows;
        int pinned = folder.isEmpty() ? 0 : 1;
        int capacity = rows * columns - pinned;
        int stride = Math.min(columns,capacity);
        int last = rows + Math.max(0, Math.ceilDiv(filtered.size() - capacity, stride));
        maxScroll = Math.max(0, last - rows);
        scroll = Math.clamp(scroll, 0, maxScroll);
        field(query, left, top, w - 68, partial);
        int fx = left + w - 86;
        symbol(fx+21, top, 19, "folder", tr("打开蓝图文件夹", "Open schematics folder"), this::openSchematics);
        button(fx+42, top, 19, 17, "★", starred, () -> { starred = !starred; filter(); });
        tip(tr("只看收藏", "Favorites only"), fx + 42, top, 19, 17);
        refreshButton(fx + 63,23);
        breadcrumbs(w);
        int first = scroll * stride;
        if (pinned != 0) {
            int y = top + 36;
            boolean hot = hover(left,y,cw-2,ch-2);
            box(left,y,cw-2,ch-2,hot ? 0xFFDCF5FF : 0xFFAFD6EB,hot ? CYAN : 0xFF739FB9);
            int size = Math.min(27, Math.min(ch-24,cw-9));
            sprite("up",left+(cw-size-2)/2,y+(ch-size-17)/2,size);
            String back = tr("返回上级","Up one level");
            center(back,left+2,y+ch-14,cw-6,0xFF183B54);
            tip(back + "  (Backspace)",left,y,cw-2,ch-2);
            click(left,y,cw-2,ch-2,b -> {if(b==0) parent();});
            if (filtered.isEmpty())
                center(catalog.scanning ? tr("读取目录…","Scanning…") : starred || !query.getValue().isBlank()
                    ? tr("没有匹配的蓝图","No matching files") : tr("空文件夹","Empty folder"),
                    left+cw+1,y+ch/2-4,w-cw-5,MUTED);
        } else if (filtered.isEmpty()) {
            box(left, top + 36, w, h - 1, DARK, EDGE);
            center(catalog.scanning ? tr("读取目录…", "Scanning…") : folder.isEmpty() || starred || !query.getValue().isBlank() ? tr("没有匹配的蓝图", "No matching files") : tr("空文件夹","Empty folder"),
                    left + 3, top + h / 2, w - 6, CREAM);
            center("schematics/  *.nbt · *.excraft", left + 3, top + h / 2 + 15, w - 6, CYAN);
        }
        for (int i = first; i < Math.min(filtered.size(), first + capacity); i++) {
            var file = filtered.get(i);
            int slot = i - first + pinned;
            int x = left + slot % columns * cw, y = top + 36 + slot / columns * ch;
            boolean selected = catalog.selected == file;
            boolean hot = hover(x, y, cw - 2, ch - 2);
            box(x, y, cw - 2, ch - 2, selected ? GUIDE : hot ? FACE : DARK, selected ? CYAN : hot ? BRASS : EDGE);
            grid(x + 2, y + 2, cw - 6, ch - 20);
            if (file.directory) {
                if (file.children.isEmpty()) sprite("folder", x+cw/2-11,y+(ch-21)/2-9,20);
                else thumbnail(file, 0, x+2, y+3, cw-6, ch-22);
                sprite("folder", x+3, y+ch-17, 13);
                label(file.title, x+18,y+ch-14,0xFFFFB844,cw-23);
                tip(file.path+"\n"+file.descendants+tr(" 份蓝图", " blueprints"),x,y,cw-2,ch-2);
                click(x,y,cw-2,ch-2,b -> { if (b==0) navigate(file.path); });
                continue;
            }
            thumbnail(file, 0, x + 2, y + 3, cw - 6, ch - 22);
            if (Library.favorites.contains(file.path)) label("★", x + 4, y + 4, BRASS, 11);
            center(file.title, x + 3, y + ch - 14, cw - 8, selected ? CYAN : CREAM);
            tip(file.path + (file.error.isEmpty() ? "" : "\n" + file.error) + "\n" +
                    tr("右键切换收藏", "Right-click to toggle favorite"), x, y, cw - 2, ch - 2);
            click(x, y, cw - 2, ch - 2, b -> {
                if (b == 1) favorite(file);
                else { angle = 0; catalog.select(file); }
            });
        }
        scrollTrack(left + w - 3, top + 36, h - 2, scroll, rows, last, value -> scroll = value);
        details();
        shortcuts();
    }

    private void favorite(Catalog.Entry file) {
        if (!Library.favorites.add(file.path)) Library.favorites.remove(file.path);
        Library.saveSettings();
        if (starred) filter();
    }

    private void thumbnail(Catalog.Entry file, int view, int x, int y, int w, int h) {
        if (!file.error.isEmpty()) { center("!", x, y + h / 2 - 4, w, RED); return; }
        if (!Thumbnails.draw(g, file.images[view], x, y, w, h)) {
            center("• • •", x, y + h / 2 - 4, w, CYAN);
            catalog.request(file, view);
        }
    }

    private void details() {
        var file = catalog.selected;
        int x = split + 5, w = right - x - 5, y = bottom - 48;
        box(split, top, right - split, y - top, DARK, EDGE);
        if (file == null) {
            center(tr("选择本地蓝图", "Select a blueprint"), x, top + 12, w, MUTED);
            return;
        }
        label(file.title, x, top + 6, CREAM, w - 20);
        boolean star = Library.favorites.contains(file.path);
        button(right - 20, top + 3, 16, 15, "★", star, () -> favorite(file));
        if (!file.error.isEmpty()) {
            label(tr("文件不可用", "Unavailable"), x, top + 27, RED, w);
            var text = font.split(Component.literal(file.error), w);
            for (int i = 0; i < Math.min(text.size(), (y - top - 47) / 11); i++)
                g.drawString(font, text.get(i), x, top + 42 + i * 11, MUTED, false);
            tip(file.error, x, top + 20, w, y - top - 25);
            return;
        }
        int h = y - top - 100;
        grid(x, top + 21, w, h);
        thumbnail(file, angle, x + 1, top + 22, w - 2, h - 2);
        click(x, top + 21, w, h, button -> angle = (angle + (button == 1 ? 3 : 1)) % 4);
        tip(tr("点击旋转视图", "Click to rotate view"), x, top + 21, w, h);
        button(x, top + h + 7, 14, 14, "<", false, () -> angle = (angle + 3) % 4);
        button(x + w - 14, top + h + 7, 14, 14, ">", false, () -> angle = (angle + 1) % 4);
        if (!file.ready()) {
            if (catalog.waitingForMemory())
                label(tr("内存紧张，稍后自动重试", "Low memory, retrying automatically"), x, y - 44, BRASS, w);
            return;
        }
        var size = file.size;
        label(size.getX() + " × " + size.getY() + " × " + size.getZ() + "   ·   " + file.blocks, x, y - 74, CREAM, w);
        boolean allowed = file.blocks <= tier.limit();
        String eta = tier.speed() == 0 ? tr("创造", "Creative") : duration(file.blocks, tier.speed());
        if (file.bodies!=0) {
            boolean engine=net.neoforged.fml.ModList.get().isLoaded("sable");
            String mode=file.bodies<0?tr("混合 · 90°","Mixed · 90°"):tr("物理 · 3D","Physics · 3D");
            String hint=engine?mode:tr("需要 Sable","Requires Sable");
            int bw=Math.min(w-6,font.width(hint)+8);
            rect(x+2,top+23,bw,13,0xDA152329);
            label(hint,x+6,top+26,engine?CYAN:BRASS,bw-6);
        }
        label(allowed ? tr("预计 ", "ETA  ") + eta :
                tr("超限  ", "Over limit  ") + tier.limit(), x, y - 62, allowed ? MUTED : RED, w);
        var estimate = catalog.estimate;
        boolean ready = estimate != null && estimate.lines != null;
        if (ready) {
            String totals = estimate.itemTotal + tr(" 件", " items")
                    + (estimate.fluidTotal > 0 ? " + " + estimate.fluidTotal + " mB" : "");
            label(tr("材料 ", "Cost  ") + totals, x, y - 50, MUTED, w);
            int percent = (int) (100 * estimate.available / Math.max(1, estimate.total));
            String info = tier == Tier.CREATIVE ? tr("无需材料", "Free print") : tr("已备齐种类 ", "Types ready  ") + percent + "%";
            label(info, x, y - 38, CYAN, w);
            meter(x, y - 27, w, tier == Tier.CREATIVE ? estimate.total : estimate.available, estimate.total, CYAN);
        } else {
            boolean error = estimate != null && !estimate.error.isEmpty();
            label(error ? estimate.error : catalog.waitingForMemory()
                ? tr("内存紧张，稍后自动重试", "Low memory, retrying automatically")
                : tr("统计材料…", "Counting…"), x, y - 44, error ? RED : DIM, w);
        }
        int half = (w - 3) / 2;
        button(x, y - 21, half, 17, tr("材料", "Cost"), false, ready ? () -> change(Tab.MATERIALS) : null);
        button(x + half + 3, y - 21, w - half - 3, 17, tr("投影", "Equip"), true, allowed ? () -> equip(file.pin()) : null);
    }

    private static String duration(int count, int speed) {
        int seconds = Math.ceilDiv(count, speed);
        return seconds > 59 ? seconds / 60 + "m " + seconds % 60 + "s" : seconds + "s";
    }

    private void equip(Library.Pin pin) {
        notice(tr("校验文件…", "Checking file…"));
        Library.equip(pin, this);
    }

    private void shortcuts() {
        int start = left + 34;
        slotsWidth = (right-start)/9;
        slotsY = bottom-43;
        label(tr("快捷栏","Slots"), left, slotsY+9, BRASS, 33);
        label("" + tier.slots() + "/9", left, slotsY+23, MUTED, 32);
        for (int index=0; index<9; index++) {
            int i=index, x=start+i*slotsWidth, w=slotsWidth-2;
            boolean open=i<tier.slots();
            var pin = Library.pins[i];
            boolean active = open && i==Library.current;
            boolean hot = open && hover(x,slotsY,w,43);
            box(x,slotsY,w,43, hot ? GUIDE : DARK, hot ? CYAN : active ? BRASS : EDGE);
            if (!open) {
                sprite("lock",x+(w-14)/2,slotsY+10,14);
                center(tr("锁定","Locked"),x+1,slotsY+30,w-2,DIM);
                tip(i<6 ? tr("需要精密打印枪","Requires precision tier") :
                        tr("需要高级打印枪","Requires advanced tier"),x,slotsY,w,43);
            } else if (pin != null) {
                var entry = catalog.shortcut(i,pin);
                thumbnail(entry,0,x+4,slotsY+2,w-8,26);
                center(entry.title,x+2,slotsY+30,w-4,CREAM);
            } else center("+",x,slotsY+17,w,DIM);
            label(String.valueOf(i+1), x+3, slotsY+3, open ? BRASS : DIM, 9);
            if (!open) continue;
            String hint = tr("左键绑定，右键清除，拖动交换", "Click to bind, right-click to clear, drag to swap");
            tip(pin==null ? hint : pin.path()+"\n"+hint, x,slotsY,w,43);
            click(x,slotsY,w,43,b -> {
                if (b==1) { Library.pins[i] = null; Library.saveSettings(); }
                else if (b==0) dragPin=i;
            });
        }
    }

    @Override public boolean mouseReleased(double x, double y, int button) {
        if (dragPin >= 0 && button == 0 && tab == Tab.FILES && !confirming()) {
            int from = dragPin;
            dragPin = -1;
            int to = (int) (x - left - 34) / slotsWidth;
            if (x >= left + 34 && to < tier.slots() && y >= slotsY && y < slotsY + 43) {
                if (to == from) {
                    var file = catalog.selected;
                    if (file == null || !file.ready()) return true;
                    Library.pins[to] = file.pin();
                } else {
                    var old = Library.pins[to];
                    Library.pins[to] = Library.pins[from];
                    Library.pins[from] = old;
                }
                Library.saveSettings();
            }
            return true;
        }
        return super.mouseReleased(x, y, button);
    }

    private void source(int x, int y, int w) {
        String name = switch (Library.source) {
            case 1 -> tr("仅背包", "Inventory");
            case 2 -> tr("仅网络", "Network");
            default -> tr("智能取材", "Smart");
        };
        button(x, y, w, 17, name, false, () -> {
            int next = (Library.source + 1) % 3;
            if (next == 2 && !network) next = 0;
            Wire.send(new Wire.Action("SOURCE", Wire.TARGET, next));
        });
        tip(network ? tr("点击切换材料来源。智能模式优先背包，再使用个人主网络。",
                        "Switch supply. Smart uses inventory, then your own primary network.") :
                tr("未安装超越维度，智能模式只使用背包。", "Beyond Dimensions unavailable. Smart uses inventory."),
                x, y, w, 17);
    }

    private void materials(float partial) {
        var estimate = catalog.estimate;
        if (estimate == null || estimate.lines == null) return;
        int w = right - left;
        button(left, top, 47, 17, tr("< 返回", "< Back"), false, () -> change(Tab.FILES));
        field(query, left + 50, top, w - 184, partial);
        button(right - 131, top, 62, 17, tr("仅缺少", "Missing"), shortage, () -> {
            shortage = !shortage;
            scroll = 0;
        });
        source(right - 66, top, 66);
        label(catalog.selected.title, left, top + 24, BRASS, w - 140);
        label(tr("背包 / 需求", "Inventory / required"), right - 132, top + 24, MUTED, 132);
        String search = query.getValue().strip().toLowerCase(Locale.ROOT);
        if (materialInput != estimate.lines || !search.equals(materialQuery) || shortage != materialShortage) {
            materialInput = estimate.lines;
            materialQuery = search;
            materialShortage = shortage;
            materialRows = materialInput.stream()
                    .filter(row -> !shortage || row.count() < row.needed())
                    .filter(row -> search.isEmpty() || displayName(row).toLowerCase(Locale.ROOT).contains(search)
                            || materialId(row).contains(search)).toList();
        }
        ledger(materialRows, left, top + 37, w, bottom - top - 62, false);
        label(tr("背包预估。暂存的余液会在后续打印时自动取用。", "Inventory estimate. Stored fluid is reused on later prints."),
                left, bottom - 14, DIM, w - 65);
        button(right - 62, bottom - 18, 62, 18, tr("投影", "Equip"), true,
                catalog.selected.blocks <= tier.limit() ? () -> equip(catalog.selected.pin()) : null);
    }

    private static String displayName(Wire.Line line) {
        return (line.fluid().isEmpty() ? line.stack().getHoverName() : line.fluid().getHoverName()).getString();
    }

    private static String materialId(Wire.Line line) {
        return (line.fluid().isEmpty() ? BuiltInRegistries.ITEM.getKey(line.stack().getItem())
                : BuiltInRegistries.FLUID.getKey(line.fluid().getFluid())).toString();
    }

    private void materialIcon(Wire.Line line, int x, int y) {
        if (line.fluid().isEmpty()) {
            icon(line.stack(), x, y);
            return;
        }
        var fluid = line.fluid();
        var type = IClientFluidTypeExtensions.of(fluid.getFluid());
        var texture = type.getStillTexture(fluid);
        if (texture != null) {
            g.flush();
            var sprite = minecraft.getTextureAtlas(InventoryMenu.BLOCK_ATLAS).apply(texture);
            int color = type.getTintColor(fluid);
            g.blit(x, y, 0, 16, 16, sprite, (color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f,
                    (color & 255) / 255f, 1);
        } else center("mB", x, y + 4, 16, CYAN);
        tip(displayName(line) + "\n" + materialId(line), x, y, 16, 16);
    }

    private void ledger(List<Wire.Line> lines, int x, int y, int w, int h, boolean claim) {
        int rows = Math.max(1, (h - 2) / 20);
        maxScroll = Math.max(0, lines.size() - rows);
        scroll = Math.clamp(scroll, 0, maxScroll);
        box(x, y, w, h, DARK, EDGE);
        if (lines.isEmpty()) {
            center(claim ? tr("没有可领取的材料", "No materials to claim") : tr("暂无记录", "No entries"),
                    x + 4, y + h / 2 - 4, w - 8, DIM);
            return;
        }
        for (int i = 0; i < Math.min(rows, lines.size() - scroll); i++) {
            int index = i + scroll, yy = y + i * 20 + 1;
            var line = lines.get(index);
            boolean chosen = claim && storeIndex == index;
            boolean active = claim && hover(x, yy, w - 5, 20);
            rect(x + 1, yy, w - 6, 20, chosen ? GUIDE : active ? FACE : i % 2 == 0 ? DARK : BASE);
            if (chosen) rect(x + 1, yy, 2, 20, CYAN);
            materialIcon(line, x + 4, yy + 2);
            String amount = (claim ? "" + line.count() : line.count() + " / " + line.needed())
                    + (line.fluid().isEmpty() ? "" : " mB");
            int length = Math.min(w - 43, font.width(amount));
            label(displayName(line), x + 24, yy + 6, CREAM, w - length - 37);
            label(amount, x + w - length - 9, yy + 6, line.count() < line.needed() ? BRASS : CYAN, length);
            if (claim) click(x + 1, yy, w - 6, 20, b -> { storeIndex = index; quantity.setValue(""); });
        }
        scrollTrack(x + w - 4, y + 1, h - 2, scroll, rows, lines.size(), n -> scroll = n);
    }

    private static String phase(String name) {
        return switch (name) {
            case "POSITIONED" -> tr("材料已付", "Ready");
            case "CHECK" -> tr("正在预检", "Checking");
            case "CONFIG" -> tr("待确认设置", "Check settings");
            case "UNDO" -> tr("正在撤回", "Undoing");
            case "REVERSED" -> tr("已退料，可撤回", "Refund recorded");
            case "RESUME" -> tr("可续打或撤回", "Ready to resume");
            case "RECOVERING" -> tr("正在核对", "Reconciling");
            case "CANCELLING" -> tr("正在取消", "Cancelling");
            case "PRINTING" -> tr("正在打印", "Printing");
            case "PAUSED" -> tr("暂停", "Paused");
            case "MISSING" -> tr("缺少材料", "Missing items");
            case "QUEUED" -> tr("等待施工", "Queued");
            case "COMMITTING" -> tr("实体化中", "Placing blocks");
            case "BLOCKED" -> tr("施工受阻", "Blocked");
            case "DEMOLISHING" -> tr("正在拆除", "Recycling");
            case "BUILDING" -> tr("已登记建筑", "Registered");
            case "QUARANTINED" -> tr("待核查", "Quarantined");
            default -> name;
        };
    }

    private static String jobTitle(Wire.State state) {
        return state.shared() ? tr("协作 · ", "Team · ") + Client.ownerLabel(state) : state.name();
    }

    private void jobs() {
        int w = Math.clamp((right - left) / 3, 95, 146);
        int x = left + w + 6, detail = right - x;
        label(tr("工程  ", "Jobs  ") + tasks.size(), left, top + 5, BRASS, w - 32);
        refreshButton(left + w - 29, 29);
        source(left, bottom - 17, w);
        if (Client.previewing())
            button(left, bottom - 38, w, 17, tr("收起预览", "Clear preview"), false, () -> {
                Client.cancelPreview();
                change(Tab.FILES);
            });
        Wire.State selected = tasks.stream().filter(t -> t.id().equals(jobId)).findFirst().orElse(null);
        if (selected == null && !tasks.isEmpty()) {
            selected = tasks.getFirst();
            jobId = selected.id();
            scroll = 0;
        }
        if (selected == null) {
            box(x, top, detail, bottom - top, DARK, EDGE);
            center(tr("没有进行中的任务", "No active jobs"), x, top + 25, detail, CREAM);
            g.drawWordWrap(font, Component.literal(tr("固定投影后，选择打印并确认支付材料。瞄准已确认的投影即可打印，瞄准已登记的建筑可查看回收信息。",
                    "Place a draft and confirm Print to pay for it. Aim at an active projection to print or a registered building to inspect recovery.")),
                    x + 10, top + 46, detail - 20, MUTED);
            return;
        }
        int rowHeight = Math.clamp((bottom - top - 62) / tasks.size(), 20, 33);
        int capacity = (bottom - top - 62) / rowHeight;
        int start = Math.clamp(tasks.indexOf(selected) - capacity + 1, 0, Math.max(0, tasks.size() - capacity));
        for (int i = start; i < Math.min(start + capacity, tasks.size()); i++) {
            Wire.State task = tasks.get(i);
            int yy = top + 21 + (i - start) * rowHeight;
            boolean current = task == selected;
            box(left, yy, w, rowHeight - 2, current ? GUIDE : hover(left, yy, w, rowHeight) ? FACE : DARK, current ? CYAN : EDGE);
            label(jobTitle(task),
                    left + 5, yy + 5, current ? CYAN : CREAM, w - 10);
            if (rowHeight >= 28) label(phase(task.phase()), left + 5, yy + 16, MUTED, w - 10);
            click(left, yy, w, rowHeight - 2, b -> selectJob(task));
        }
        tip(tr("滚轮切换工程", "Scroll to switch jobs"), left, top + 20, w, bottom - top - 62);
        boolean building = selected.phase().equals("BUILDING");
        label(jobTitle(selected), x, top + 4, CREAM, detail - 92);
        label(phase(selected.phase()), right - 89, top + 4, building ? BRASS : CYAN, 89);
        label(selected.anchor().toShortString() + "  ·  " + selected.dimension(), x, top + 18, MUTED, detail);
        String percent = selected.total() == 0 ? "0%" : selected.done() * 100L / selected.total() + "%";
        meter(x, top + 35, detail - 43, selected.done(), selected.total(), building ? BRASS : CYAN);
        label(percent, right - 36, top + 33, CREAM, 36);
        String summary = building ? tr("有效归属 ", "Tracked ") : tr("施工进度 ", "Progress ");
        String team = !selected.shared() && selected.helpers() == 0 ? "" :
                tr("  ·  所有者 ", "  ·  Owner ") + Client.ownerLabel(selected) + tr("  参与 ", "  Working ") + selected.helpers();
        label(summary + selected.done() + " / " + selected.total() + team, x, top + 47, MUTED, detail);
        String hint = selected.message();
        if (hint.isBlank()) hint = building ? tr("回收前请清空机器与容器", "Empty machines and containers first")
                : tr("瞄准投影，按住使用键打印", "Aim and hold Use to print");
        if (!building && !Client.compatible(selected, tier)) hint = Client.requiredPrinter(selected);
        else if (selected.shared() && !building) hint = tr("瞄准投影协助打印，材料已由部署者支付", "Assist by aiming at the projection. The owner has paid.");
        label(hint, x, top + 60, BRASS, detail);
        tip(hint, x, top + 56, detail, 16);
        label(building ? tr("可回收材料", "Recoverable materials") : tr("已托管 / 需求", "Escrow / required"), x, top + 76, CREAM, detail);
        ledger(costs.getOrDefault(selected.id(), List.of()), x, top + 89, detail, bottom - top - 114, false);
        int half = (detail - 4) / 2;
        Wire.State target = selected;
        int side = x + half + 4, width = detail - half - 4;
        boolean recover = selected.phase().equals("RESUME");
        boolean reversed = selected.phase().equals("REVERSED");
        boolean review = selected.phase().equals("CONFIG") || building && selected.issueCount() > 0;
        if (recover && !target.shared()) {
            button(x, bottom - 18, half, 18, tr("续打", "Resume"), true, !Client.compatible(target, tier) ? null : () -> {
                Wire.send(new Wire.Action("RESUME", target.id()));
                onClose();
            });
        } else if (review && !target.shared()) {
            button(x, bottom - 18, half, 18, tr("查看设置明细", "Settings report"), true,
                    () -> minecraft.setScreen(new OrderScreen(null, target)));
        } else button(x, bottom - 18, half, 18, tr("刷新详情", "Refresh"), false, () -> selectJob(target));
        if (target.shared()) {
            center(tr("仅所有者可管理", "Owner controls"), side, bottom - 13, width, DIM);
        } else if (building || recover || reversed || target.phase().equals("CHECK") || target.phase().equals("DEMOLISHING")) {
            String action = building ? tr("拆除", "Dismantle") : reversed ? tr("撤回剩余工程", "Undo remainder") : recover ? tr("撤回并退款", "Undo and refund") :
                    target.phase().equals("CHECK") ? tr("取消预检", "Cancel check") : tr("停止拆除", "Stop dismantling");
            button(side, bottom - 18, width, 18, action, building, () -> confirmJob(target, building));
        } else if (switch (target.phase()) {
            case "POSITIONED","PRINTING","PAUSED","QUEUED","BLOCKED","COMMITTING","CANCELLING" -> true;
            default -> false;
        }) {
            center(tr("瞄准投影后可长按取消", "Aim at the job to cancel"), side, bottom-13, width, DIM);
        }
    }

    private void selectJob(Wire.State state) {
        jobId = state.id();
        scroll = 0;
        Wire.send(new Wire.Action("DETAIL", jobId));
    }

    private void confirmJob(Wire.State state, boolean building) {
        if (state.shared()) return;
        String body = building ? tr("仅拆除仍有归属的施工单元。创造建筑不退料。确认后无法撤销。",
                "Only tracked units will be removed. Creative builds yield no refund. This is irreversible.")
                : state.phase().equals("DEMOLISHING") ? tr("停止拆除，保留尚未拆除的部分。", "Keep the remaining structure.")
                : tr("撤回未被改动的方块，退还对应材料和未用材料。", "Undo unchanged blocks and refund their materials plus unused stock.");
        confirm(building ? tr("确认拆除建筑", "Dismantle building") : tr("取消打印任务", "Cancel job"),
                state.anchor().toShortString() + "  ·  " + state.name().substring(0, Math.min(16, state.name().length())) + "\n" + body,
                building ? tr("确认拆除", "Dismantle") : tr("确认取消", "Cancel job"), () -> {
                    Wire.send(new Wire.Action(building ? "DEMOLISH" : "CANCEL", state.id()));
                    onClose();
                });
    }

    private void requestStore(int page) {
        if (waitingTicks > 0) {
            searchTicks = 1;
            return;
        }
        searchTicks = 0;
        sendStore("STORE", page, 0);
    }

    private void sendStore(String op, int value, int count) {
        if (waitingTicks > 0 || searchTicks > 0) return;
        waitingTicks = 100;
        Wire.send(new Wire.Action(op, Wire.TARGET, query.getValue().strip(), new BlockPos(count, 0, 0),
                Rotation.NONE, Mirror.NONE, value));
    }

    private void claim(int page) {
        if (waitingTicks > 0 || storeIndex < 0 || searchTicks > 0) return;
        String text = quantity.getValue();
        int count = text.isEmpty() ? 0 : Integer.parseInt(text);
        if (!text.isEmpty() && count == 0) {
            notice(tr("请输入正整数或留空", "Enter a positive number or leave blank"));
            return;
        }
        sendStore("CLAIM", page * 32 + storeIndex, count);
    }

    private void storage(float partial) {
        int w = split - left - 5;
        field(query, left, top, w - 32, partial);
        refreshButton(split - 34, 29);
        tip(tr("按物品或流体注册名、服务端名称搜索", "Find by item or fluid ID or name"), left, top, w - 32, 17);
        int x = split + 6, rw = right - x - 6;
        box(split, top, right - split, bottom - top, DARK, EDGE);
        List<Wire.Line> lines = store == null ? List.of() : store.lines();
        int page = store == null ? 0 : store.done();
        int pages = store == null ? 1 : store.total();
        boolean ready = searchTicks == 0 && waitingTicks == 0;
        ledger(lines, left, top + 21, w, bottom - top - 43, true);
        button(left, bottom - 18, 26, 18, "<", false, ready && page > 0 ? () -> requestStore(page - 1) : null);
        button(left + w - 26, bottom - 18, 26, 18, ">", false,
                ready && page + 1 < pages ? () -> requestStore(page + 1) : null);
        center(ready ? page + 1 + " / " + pages : tr("同步…", "Syncing…"), left + 28, bottom - 13, w - 56, MUTED);
        label(tr("个人回收仓", "Recovery storage"), x, top + 7, BRASS, rw);
        boolean selected = storeIndex >= 0 && storeIndex < lines.size();
        boolean fluid = selected && !lines.get(storeIndex).fluid().isEmpty();
        if (selected) {
            var line = lines.get(storeIndex);
            materialIcon(line, x, top + 25);
            label(displayName(line), x + 20, top + 28, CREAM, rw - 20);
            label(tr("可领  ", "Stored  ") + line.count() + (fluid ? " mB" : ""), x, top + 48, CYAN, rw);
        } else {
            g.drawWordWrap(font, Component.literal(tr("选择材料后输入领取数量。留空领取最大可用量。",
                    "Select an item. Leave count blank for as many as fit.")), x, top + 24, rw, MUTED);
        }
        field(quantity, x, top + 67, rw - 42, partial);
        button(x + rw - 39, top + 67, 39, 17, fluid ? tr("一桶", "Bucket") : tr("一组", "Stack"), false, selected ?
                () -> quantity.setValue(fluid ? "1000" : "" + lines.get(storeIndex).stack().getMaxStackSize()) : null);
        button(x, top + 88, rw, 18, fluid ? tr("装入容器（mB）", "Fill container (mB)") : tr("领取至背包", "Claim"),
                true, ready && selected ? () -> claim(page) : null);
        if (fluid) {
            String hint = tr("背包需有可用容器。余液可留待下次打印。", "Carry a fillable container. Leftovers can be reused.");
            tip(hint, x, top + 66, rw, 42);
            if (bottom - top >= 222) g.drawWordWrap(font, Component.literal(hint), x, top + 111, rw, MUTED);
        }
        rect(x, bottom - 68, rw, 1, EDGE);
        boolean bulk = ready && !lines.isEmpty();
        button(x, bottom - 58, rw, 18, tr("领取本页", "Claim page"), false, bulk ? () -> sendStore("CLAIM", -1, 0) : null);
        button(x, bottom - 36, rw, 18, tr("本页转入主网络", "Page to network"), false, network && bulk ?
                () -> confirm(tr("转入个人主网络", "Transfer to network"),
                        tr("按网络存储规则转入本页材料。规则可能转换或销毁物品，未接收部分保留在回收仓。",
                                "Network rules may convert or discard items. Unaccepted items stay here."),
                        tr("确认转存", "Transfer"), () -> sendStore("NETWORK", -1, 0)) : null);
        center(network ? tr("需本人持有主网络", "Owner only") : tr("超越维度未安装", "No network mod"),
                x, bottom - 13, rw, DIM);
    }

    @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
        if (confirming()) return true;
        int step = dy > 0 ? -1 : dy < 0 ? 1 : 0;
        if (tab == Tab.FILES && x >= split && catalog.selected != null) angle = Math.floorMod(angle + step, 4);
        else if (tab == Tab.JOBS && x < left + Math.clamp((right - left) / 3, 95, 146) && tasks.size() > 1) {
            int i = 0;
            while (i < tasks.size() && !tasks.get(i).id().equals(jobId)) i++;
            selectJob(tasks.get(Math.floorMod(i + step, tasks.size())));
        } else scroll = Math.clamp(scroll + step, 0, maxScroll);
        return true;
    }

    @Override public boolean keyPressed(int key, int scan, int modifiers) {
        if (confirming()) return super.keyPressed(key, scan, modifiers);
        if (tab == Tab.FILES && key == GLFW.GLFW_KEY_BACKSPACE && !query.isFocused() && !folder.isEmpty()) {
            parent(); return true;
        }
        if (key == GLFW.GLFW_KEY_F5) { refresh(); return true; }
        if (key == GLFW.GLFW_KEY_ESCAPE) {
            if (tab == Tab.MATERIALS) { change(Tab.FILES); return true; }
        }
        if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
            if (tab == Tab.STORE) {
                if (quantity.isFocused() && store != null) claim(store.done());
                else requestStore(0);
                return true;
            }
            if (tab == Tab.FILES && catalog.selected != null && catalog.selected.ready()
                    && catalog.selected.blocks <= tier.limit()) {
                equip(catalog.selected.pin());
                return true;
            }
        }
        if (hasControlDown() && key == GLFW.GLFW_KEY_F && query.visible) {
            setFocused(query);
            query.setCursorPosition(query.getValue().length());
            query.setHighlightPos(0);
            return true;
        }
        return super.keyPressed(key, scan, modifiers);
    }
}
