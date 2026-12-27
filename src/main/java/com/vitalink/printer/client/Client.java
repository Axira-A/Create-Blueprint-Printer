package com.vitalink.printer.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.simibubi.create.AllKeys;
import com.simibubi.create.content.equipment.toolbox.RadialToolboxMenu;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Printer;
import com.vitalink.printer.Tier;
import com.vitalink.printer.Wire;
import com.vitalink.printer.client.library.Library;
import com.vitalink.printer.client.library.QuickSlots;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.Util;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RegisterGuiLayersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.RenderGuiLayerEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.client.gui.VanillaGuiLayers;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

import static com.vitalink.printer.client.Lang.tr;

public final class Client {
    private static final Minecraft MC = Minecraft.getInstance();
    private static final KeyMapping LIBRARY = key("library", GLFW.GLFW_KEY_UNKNOWN);
    private static final KeyMapping TASKS = key("tasks", GLFW.GLFW_KEY_UNKNOWN);
    private static final KeyMapping CYCLE = key("cycle", GLFW.GLFW_KEY_TAB);
    private static final Map<UUID, Job> jobs = new LinkedHashMap<>();
    private static final ProjectionCache files = new ProjectionCache(Client::distance, Holograms::release);
    private static final Map<String, Integer> requests = new LinkedHashMap<>();
    private static final ProgressRing ring = new ProgressRing();
    private static ClientLevel level;
    private static Preview preview;
    private static final List<Preview> drafts = new ArrayList<>();
    private static final List<Wire.State> notices = new ArrayList<>();
    private static UUID cancellingJob;
    private static List<Wire.Problem> marks = List.of();
    private static UUID markedJob;
    private static int markUntil;
    private static int nextCancel;
    private static boolean checkedBinding;
    private static Job looking;
    private static Wire.State inspected;
    private static BlockPos requestedBlock;
    private static UUID held;
    private static boolean pressed, cancelling, pressured;
    private static UUID triggered;
    private static int tick, nextInspect, nextHold;

    private Client() {}

    private static KeyMapping key(String key, int code) {
        return new KeyMapping("key." + Printer.ID + "." + key, KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM,
            code, KeyMapping.CATEGORY_GAMEPLAY);
    }

    public static void init(IEventBus modBus) {
        HudOptions.register();
        Library.init(modBus);
        Holograms.init(modBus);
        modBus.addListener((RegisterKeyMappingsEvent e) -> {
            e.register(LIBRARY);
            e.register(TASKS);
            e.register(CYCLE);
        });
        modBus.addListener((RegisterGuiLayersEvent e) -> {
            e.registerAbove(VanillaGuiLayers.CROSSHAIR, Printer.id("progress"), (graphics, delta) -> hud(graphics));
            // Reserve a consistent strip for prompts while holding a printer.
            // Focused chat keeps vanilla coordinates for links and scrolling.
            e.wrapLayer(VanillaGuiLayers.CHAT, chat -> (graphics, delta) -> {
                if (MC.screen!=null || MC.options.hideGui || tier()==null) {
                    chat.render(graphics,delta);
                    return;
                }
                graphics.pose().pushPose();
                try {
                    int inset = Math.max(editing() ? 74 : 35, QuickSlots.chatInset());
                    graphics.pose().translate(0, -Math.min(inset, graphics.guiHeight()-84), 0);
                    chat.render(graphics,delta);
                } finally { graphics.pose().popPose(); }
            });
        });
        var events = NeoForge.EVENT_BUS;
        events.addListener(Client::tick);
        events.addListener(Client::render);
        events.addListener(net.neoforged.bus.api.EventPriority.HIGHEST, Client::scroll);
        events.addListener(net.neoforged.bus.api.EventPriority.HIGHEST, Client::interact);
        events.addListener((ScreenEvent.Opening event) -> {
            // The default Create toolbox and schematic menu share Left Alt. Prefer the
            // active placement only when the actual bindings still coincide.
            if ((preview != null || looking != null || selecting()) && tier() != null && event.getCurrentScreen() == null
                    && event.getNewScreen() instanceof RadialToolboxMenu
                    && AllKeys.TOOL_MENU.getKeybind().same(AllKeys.TOOLBELT.getKeybind()))
                event.setCanceled(true);
        });
        events.addListener((RenderGuiLayerEvent.Pre event) -> {
            if (event.getName().equals(VanillaGuiLayers.TAB_LIST) && selecting()) event.setCanceled(true);
        });
        events.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> clear());
    }

    private static void clear() { clear(true); }
    private static void clear(boolean disconnect) {
        Wire.resetClient();
        MaterialScreen.reset();
        jobs.clear();
        requests.clear();
        ring.reset();
        preview = null;
        looking = null;
        held = null;
        inspected = null;
        requestedBlock = null;
        pressed = cancelling = pressured = false;
        cancellingJob = null;
        if (disconnect) {
            drafts.clear();
            files.clear();
        } else {
            // Keep only immutable models used by personal drafts across a
            // dimension transition. All world-bound meshes are discarded.
            files.trimIdle();
        }
        notices.clear();
        markedJob = null;
        marks = List.of();
        triggered = null;
        tick = nextInspect = nextHold = 0;
        level = null;
        Holograms.reset();
        Library.reset();
    }

    public static void equip(Blueprint bp) {
        Tier tier = tier();
        if (tier == null || bp.cells().size() > tier.limit()) return;
        stop();
        looking = null;
        // Do not drop a different local draft just to make a new preview fit.
        if (!files.put(bp, -1) || drafts.size() >= 64) {
            MC.player.displayClientMessage(Component.literal(tr("投影缓存已满，请先取消部分草稿", "Projection budget full. Remove a draft first.")), true);
            return;
        }
        Blueprint shared = files.get(bp.hash());
        // Identical files can have different names. Keep the selected name for the upload.
        if (!bp.name().equals(shared.name()))
            shared = new Blueprint(shared.hash(), bp.name(), shared.size(), shared.cells(), shared.bytes(),shared.physical());
        preview = new Preview(shared, tier);
        inspected = null;
        pressed = MC.options.keyUse.isDown();
        triggered = null;
    }

    public static void cancelPreview() {
        if (preview != null && preview.request != null) return;
        drafts.remove(preview);
        preview = null;
    }
    static void placed(Preview draft) {
        if (!drafts.contains(draft)) drafts.add(draft);
    }
    static void follow(Preview draft) {
        drafts.remove(draft);
        preview = draft;
    }
    public static boolean editing() { return preview != null && preview.positioned && !selecting(); }
    static Preview draft(java.util.UUID id) {
        for(var d:drafts) if(id.equals(d.quote)&&d.here()) return d;
        return null;
    }
    static void variant(java.util.UUID id, String hash) {
        var d=draft(id);
        if(d==null||hash.isEmpty())return;
        if(hash.equals(d.blueprint.hash())){d.pendingVariant=null;return;}
        if(!hash.equals(d.pendingVariant)){
            d.pendingVariant=hash;
            d.fetchAttempts=0;
        }
        if(files.contains(hash)) receiveVariant(d,files.get(hash));
        else if(Wire.downloading()==null && !pressured){
            if(d.fetchAttempts>=3){
                d.pendingVariant=null;
                MC.player.displayClientMessage(Component.literal(tr("替换预览未能同步，保留原投影。请刷新清单。",
                    "Preview unavailable. Kept this draft. Refresh the materials list.")),true);
            } else if(Wire.fetch(id,hash)) d.fetchAttempts++;
        }
    }
    private static void receiveVariant(Preview d,Blueprint bp){
        Blueprint old=d.blueprint;
        d.blueprint=bp;
        if(!files.put(bp,-1)) {
            d.blueprint=old;
            d.pendingVariant=null;
            MC.player.displayClientMessage(Component.literal(tr("投影缓存不足，请关闭部分草稿","Free some projection memory")),true);
            return;
        }
        if(distance(old.hash())==Double.POSITIVE_INFINITY)Holograms.variant(old.hash(),bp);
        d.pendingVariant=null;
        d.conflicts.clear();d.cursor=0;
        files.trimIdle();
    }
    static int draftCount() { return drafts.size(); }
    static Preview activeDraft() { return preview; }
    static boolean selecting() { return MC.screen == null && tier() != null && down(CYCLE); }
    static boolean menuDown() { return down(AllKeys.TOOL_MENU.getKeybind()); }

    // Query the actual binding too. Vanilla and Create may both be listening
    // to the key, and the first wheel callback can precede the client tick.
    private static boolean down(KeyMapping mapping) {
        var key = mapping.getKey();
        return !mapping.isUnbound() && mapping.isConflictContextAndModifierActive() &&
            (mapping.isDown() || key.getType() == InputConstants.Type.KEYSYM && MC.isWindowActive()
                && InputConstants.isKeyDown(MC.getWindow().getWindow(), key.getValue()));
    }

    private static void migrateBinding() {
        if (checkedBinding) return;
        checkedBinding = true;
        if (HudOptions.MIGRATED.get()) return;
        if (CYCLE.getKey().getType() == InputConstants.Type.KEYSYM && CYCLE.getKey().getValue() == GLFW.GLFW_KEY_LEFT_ALT
            && CYCLE.getKeyModifier() == net.neoforged.neoforge.client.settings.KeyModifier.NONE) {
            CYCLE.setKeyModifierAndCode(net.neoforged.neoforge.client.settings.KeyModifier.NONE,
                InputConstants.Type.KEYSYM.getOrCreate(GLFW.GLFW_KEY_TAB));
            KeyMapping.resetMapping();
            MC.options.save();
        }
        HudOptions.completeMigration();
    }
    public static boolean previewing() { return preview != null; }
    public static String cycleKey() { return label(CYCLE); }
    private static String label(KeyMapping key) {
        if (key.getKeyModifier() != net.neoforged.neoforge.client.settings.KeyModifier.NONE)
            return key.getTranslatedKeyMessage().getString();
        return switch (key.getKey().getName()) {
            case "key.keyboard.tab" -> "TAB";
            case "key.keyboard.left.alt" -> "Alt";
            case "key.keyboard.left.control" -> "Ctrl";
            case "key.mouse.left" -> tr("左键", "Left click");
            case "key.mouse.right" -> tr("右键", "Right click");
            default -> key.getTranslatedKeyMessage().getString();
        };
    }
    public static boolean compatible(Wire.State state, Tier held) {
        if (held == null) return false;
        return state.shared() ? held != Tier.CREATIVE && state.tier() != Tier.CREATIVE : held == state.tier();
    }

    public static String requiredPrinter(Wire.State state) {
        return state.shared() ? tr("协助他人需使用生存打印枪", "Use a survival printer to assist")
                : tr("请换用", "Equip ") + Printer.DEVICES.get(state.tier()).get().getDescription().getString();
    }
    public static boolean rotateProjection(double x,double y) {
        if(MC.screen!=null || preview==null || !MC.isWindowActive() || tier()==null || !adjusting() || selecting()
            || !preview.here() || !preview.rotating() || menuDown())return false;
        preview.rotate(x,y);
        return true;
    }

    static boolean adjusting() {
        return down(AllKeys.CTRL_MODIFIER.getKeybind());
    }
    public static String ownerLabel(Wire.State state) {
        String text = state.ownerName();
        if (text == null || text.isBlank()) return tr("队友", "Teammate");
        StringBuilder result = new StringBuilder(16);
        for (int i = 0; i < text.length() && result.length() < 16; i++) {
            char c = text.charAt(i);
            if (c == '§') { i++; continue; }
            if (c == '_' || Character.isLetterOrDigit(c)) result.append(c);
        }
        return result.isEmpty() ? tr("队友", "Teammate") : result.toString();
    }
    public static boolean printing() {
        if (looking == null || !looking.state.id().equals(triggered) || MC.screen != null || !MC.options.keyUse.isDown())
            return false;
        return "PRINTING".equals(looking.state.phase()) && held != null || Util.getMillis() < looking.flashUntil;
    }

    public static Collection<Wire.State> states() {
        List<Wire.State> result = new ArrayList<>();
        if (inspected != null) result.add(inspected);
        for (Job job : jobs.values()) if (!job.complete()) result.add(job.state);
        return result;
    }

    public static Wire.State target() { return looking == null ? inspected : looking.state; }

    static long cacheBytes() { return files.bytes(); }
    static int cacheEntries() { return files.size(); }

    private static double distance(String hash) {
        if (preview != null && hash.equals(preview.blueprint.hash())) return -1;
        for (var draft : drafts) if (hash.equals(draft.blueprint.hash())) return -1;
        double nearest = Double.POSITIVE_INFINITY;
        for (Job job : jobs.values()) {
            if (!hash.equals(job.state.hash()) || job.complete()) continue;
            if (job == looking || job.state.id().equals(held)) return -1;
            nearest = Math.min(nearest, job.distance());
        }
        return nearest;
    }

    public static void receiveBlueprint(Blueprint bp) {
        for(var d:drafts)if(bp.hash().equals(d.pendingVariant))receiveVariant(d,bp);
        for (Job job : jobs.values()) if (bp.hash().equals(job.state.hash())) job.describe(bp);
        boolean requested = requests.containsKey(bp.hash());
        double priority = requested ? distance(bp.hash()) : -1;
        if (requested && !Double.isFinite(priority)) {
            if (inspected == null || !inspected.hash().equals(bp.hash())) return;
            priority = Double.MAX_VALUE;
        }
        if (files.put(bp, priority)) requests.remove(bp.hash());
    }

    public static void receive(Wire.State state) {
        if (Wire.TARGET.equals(state.id()) || state.phase().equals("STORE") || state.phase().equals("SOURCE")) {
            Library.receive(state);
            return;
        }
        if (MC.level == null || !"REMOVED".equals(state.phase())
                && !MC.level.dimension().location().toString().equals(state.dimension())) return;
        if (inspected != null && state.id().equals(inspected.id())) inspected = null;
        if (!state.shared()) {
            Preview draft = null;
            for (var candidate : drafts) if (state.request().equals(candidate.request)) { draft = candidate; break; }
            boolean check = "CHECK".equals(state.phase());
            boolean rejected = "REJECTED".equals(state.phase()) || "SHORT".equals(state.phase());
            if (draft != null) {
                if (check) draft.server = state.id();
                else if (rejected || "REMOVED".equals(state.phase())) {
                    draft.release();
                    if("SHORT".equals(state.phase()))draft.quote=state.id();
                }
                else {
                    drafts.remove(draft);
                    if (preview == draft) preview = null;
                }
            }
            if (state.id().equals(markedJob) && ("REMOVED".equals(state.phase()) ||
                    "UNDO".equals(state.phase()) || "DEMOLISHING".equals(state.phase()))) marks = List.of();
            boolean inDialog = MC.screen instanceof OrderScreen dialog && dialog.accept(state);
            if (rejected) {
                var removed = jobs.remove(state.id());
                if (removed == looking) looking = null;
                queueNotice(state);
                Library.receive(state);
                return;
            }
            Job prior = jobs.get(state.id());
            if (!inDialog && "CONFIG".equals(state.phase()) && (prior == null || !state.phase().equals(prior.state.phase())))
                queueNotice(state);
            if ("COMPLETED".equals(state.phase()) && state.issueCount() > 0) queueNotice(state);
        }
        switch (state.phase()) {
            case "REMOVED", "CANCELLED", "RECYCLED" -> {
                Job removed = jobs.remove(state.id());
                if (removed != null && looking == removed) {
                    looking = null;
                    if (removed.state.shared()) ring.reset();
                }
                if (state.id().equals(triggered)) triggered = null;
                if (state.id().equals(held)) stop();
                if (removed != null && removed.state.shared()) {
                    String hash = removed.state.hash();
                    if (!hash.equals(Wire.downloading())) requests.remove(hash);
                    if (distance(hash) == Double.POSITIVE_INFINITY) files.trimIdle();
                }
            }
            case "BUILDING" -> {
                jobs.remove(state.id());
                if (requestedBlock != null) inspected = state;
            }
            default -> {
                Job job = jobs.computeIfAbsent(state.id(), ignored -> new Job());
                job.update(state);
                Blueprint bp = files.get(state.hash());
                if (bp != null && job.area == null) job.describe(bp);
            }
        }
        Library.receive(state);
    }

    static void markProblems(Wire.State state) {
        if (state.shared() || state.problems().isEmpty() || level == null ||
                !level.dimension().location().toString().equals(state.dimension())) return;
        marks = state.problems();
        markedJob = state.id();
        markUntil = tick + 20 * 60;
    }

    private static void queueNotice(Wire.State state) {
        notices.removeIf(previous -> previous.id().equals(state.id()));
        if (notices.size() < 32) notices.add(state);
    }

    private static void fetch(Wire.State state) {
        String hash = state.hash();
        if (hash.isEmpty() || requests.getOrDefault(hash, 0) > tick) return;
        if (Wire.fetch(state)) requests.put(hash, tick + 300);
    }

    private static void fetchNearest() {
        if (Wire.downloading() != null || preview != null || MC.screen != null || pressured) return;
        Job nearest = null;
        double distance = Double.POSITIVE_INFINITY;
        for (Job job : jobs.values()) {
            String hash = job.state.hash();
            if (job.complete() || hash.isEmpty() || files.contains(hash) || requests.containsKey(hash)) continue;
            double d = job.distance();
            if (d < distance && (job.bytes == 0 || files.canFit(job.bytes, d))) {
                nearest = job;
                distance = d;
            }
        }
        if (nearest != null) fetch(nearest.state);
    }

    private static void checkMemory() {
        pressured = ClientDecode.lowMemory();
        if (pressured) files.trimIdle();
    }

    private static Tier tier() {
        return MC.player == null || MC.level == null || MC.player.isSpectator() ? null : Tier.held(MC.player);
    }

    private static void tick(ClientTickEvent.Post event) {
        if (MC.level != level) {
            clear(false);
            level = MC.level;
        }
        if (level == null || MC.player == null) return;
        migrateBinding();
        for (Preview draft : drafts)
            if (draft.request != null && draft.server == null && !Wire.uploading() && Util.getMillis() - draft.submitted > 30_000)
                draft.release();
        if (MC.screen == null && !notices.isEmpty()) {
            var state=notices.removeFirst();
            MC.setScreen(state.phase().equals("SHORT") ? new MaterialScreen(state) : new OrderScreen(null,state));
        }
        String downloading = Wire.downloading();
        Wire.clientTick((MC.screen == null || MC.screen instanceof MaterialScreen) && !pressured);
        // A timeout must not let the same nearest file starve every other job.
        if (downloading != null && Wire.downloading() == null) requests.replace(downloading, tick + 300);
        if (MC.isPaused()) return;
        tick++;
        if (tick % 20 == 0) {
            requests.entrySet().removeIf(e -> e.getValue() <= tick && !e.getKey().equals(Wire.downloading()));
            Holograms.prune();
            checkMemory();
            // A quote may arrive after Escape or wait behind a teammate's download.
            if(!pressured && (MC.screen == null || MC.screen instanceof MaterialScreen))
                for(var d:drafts) if(d.pendingVariant!=null && d.here() && Wire.downloading()==null)
                    variant(d.quote,d.pendingVariant);
        }
        if (tick == 2) Wire.send(new Wire.Action("LIST", Wire.TARGET));
        if (!jobs.isEmpty()) {
            long now = Util.getMillis();
            jobs.values().removeIf(job -> job.complete() && now - job.changed > 430);
            if (tick % 5 == 0) fetchNearest();
        }
        Tier tier = tier();
        while (LIBRARY.consumeClick()) if (tier != null && MC.screen == null) Library.open();
        while (TASKS.consumeClick()) if (tier != null && MC.screen == null) Library.jobs();
        boolean choosing = selecting();
        QuickSlots.tick(MC.screen == null && MC.player.isAlive() && !MC.options.hideGui ? tier : null, choosing);
        if (tier == null || MC.screen != null || !MC.player.isAlive() || !MC.isWindowActive()) {
            if (preview != null && preview.positioned) preview = null;
            endCancel();
            stop();
            triggered = null;
            pressed = MC.options.keyUse.isDown();
            if (tier == null) {
                looking = null;
                inspected = null;
                requestedBlock = null;
                ring.reset();
            }
            return;
        }
        if (!MC.options.keyAttack.isDown()) cancelling = false;
        if (choosing) {
            stop();
            endCancel();
            triggered = null;
            return;
        }
        if (!MC.options.keyUse.isDown()) {
            endCancel();
            pressed = false;
            triggered = null;
            stop();
        }
        if (cancellingJob != null) {
            if (!menuDown() || looking == null || !looking.canCancel(tier) || !cancellingJob.equals(looking.state.id()))
                endCancel();
            else if (tick >= nextCancel) pulseCancel();
        }
        if (preview != null) {
            stop();
            preview.tick(tier);
            looking = null;
            return;
        }
        if (triggered != null) {
            if (looking == null || !looking.canPrint(tier) || !triggered.equals(looking.state.id())) {
                stop();
            } else {
                UUID id = looking.state.id();
                if (!id.equals(held)) {
                    stop();
                    held = id;
                    nextHold = tick;
                }
                if (tick >= nextHold) {
                    Wire.send(new Wire.Action("HOLD", id));
                    nextHold = tick + 4;
                }
            }
        }
        inspect(tier);
    }

    private static void inspect(Tier tier) {
        BlockPos at = null;
        if (looking == null && MC.player.pick(tier.range(), 1, false) instanceof BlockHitResult hit
            && hit.getType() == HitResult.Type.BLOCK) at = hit.getBlockPos();
        if (at == null || !at.equals(requestedBlock)) {
            inspected = null;
            requestedBlock = null;
        }
        if (!pressured && inspected != null && tick >= nextInspect + 2 && !files.contains(inspected.hash()))
            fetch(inspected);
        if (at == null || tick < nextInspect || requestedBlock != null && (inspected == null || tick < nextInspect + 600)) return;
        requestedBlock = at.immutable();
        nextInspect = tick + 6;
        Wire.send(new Wire.Action("INSPECT", Wire.TARGET, "", requestedBlock, Rotation.NONE, Mirror.NONE, 0));
    }

    private static void stop() {
        if (held != null && MC.getConnection() != null) Wire.send(new Wire.Action("STOP", held));
        held = null;
    }

    private static void pulseCancel() {
        Wire.send(new Wire.Action("CANCEL_HOLD", cancellingJob));
        nextCancel = tick + 2;
    }

    private static void endCancel() {
        if (cancellingJob != null && MC.getConnection() != null) Wire.send(new Wire.Action("CANCEL_STOP", cancellingJob));
        cancellingJob = null;
    }

    private static void scroll(InputEvent.MouseScrollingEvent event) {
        Tier tier = tier();
        if (tier == null || MC.screen != null) return;
        if (selecting()) {
            // Consume before touching I/O, including fractional or horizontal
            // scrolling, a missing file, an empty hotbar or a busy decoder.
            event.setCanceled(true);
            if (event.getScrollDeltaY() != 0) Library.cycle(event.getScrollDeltaY() > 0 ? -1 : 1);
        } else if (preview != null && (menuDown() || adjusting())) {
            event.setCanceled(true);
            if (event.getScrollDeltaY() != 0) preview.scroll(event.getScrollDeltaY() > 0 ? 1 : -1, tier.range());
        }
    }

    private static void interact(InputEvent.InteractionKeyMappingTriggered event) {
        Tier tier = tier();
        if (tier == null || MC.screen != null) return;
        if (event.isAttack() && (selecting() || preview != null || cancelling)) {
            event.setCanceled(true);
            event.setSwingHand(false);
            if (!cancelling && selecting()) Library.confirm(tier);
            cancelling = true;
            return;
        }
        if (!event.isUseItem()) return;
        event.setCanceled(true);
        event.setSwingHand(false);
        // Minecraft repeats use every four ticks. Position and confirm must be distinct clicks.
        if (pressed || selecting()) return;
        pressed = true;
        if (preview != null) {
            preview.use();
        } else if (looking != null && !MC.player.isShiftKeyDown() && menuDown() && looking.canCancel(tier)) {
            stop();
            cancellingJob = looking.state.id();
            pulseCancel();
        } else if (looking != null && !MC.player.isShiftKeyDown() && looking.state.phase().equals("REVERSED")) {
            Library.jobs();
        } else if (looking != null && !MC.player.isShiftKeyDown() && looking.state.phase().equals("RESUME") && compatible(looking.state,tier)) {
            Wire.send(new Wire.Action("RESUME", looking.state.id()));
        } else if (looking != null && !MC.player.isShiftKeyDown() && looking.state.phase().equals("CONFIG")) {
            MC.setScreen(new OrderScreen(null, looking.state));
        } else if (looking != null && !MC.player.isShiftKeyDown() && looking.canPrint(tier)) {
            triggered = looking.state.id();
        } else if (target() != null || MC.player.isShiftKeyDown()) {
            Library.jobs();
        } else {
            Library.open();
        }
    }

    private static void aim(RenderLevelStageEvent event, Tier tier) {
        looking = null;
        if (preview != null && preview.positioned && !(preview.physical() && adjusting()
            && (preview.rotating() || preview.selection==1))) preview = null;
        if (preview != null || selecting() || jobs.isEmpty() && drafts.isEmpty()) {
            ring.hide(event);
            return;
        }
        float partial = event.getPartialTick().getGameTimeDeltaPartialTick(true);
        Vec3 from = MC.player.getEyePosition(partial);
        Vec3 direction = MC.player.getViewVector(partial);
        Vec3 to = from.add(direction.scale(tier.range()));
        HitResult world = MC.player.pick(tier.range(), partial, false);
        double occlusion = world.getType() == HitResult.Type.MISS ? tier.range() : from.distanceTo(world.getLocation());
        double nearest = tier.range() + .001;
        Vec3 contact = null;
        for (var draft : drafts) {
            if (!draft.here() || draft.server != null) continue;
            HologramMesh mesh = Holograms.find(draft.blueprint.hash());
            if (mesh == null) continue;
            var hit = mesh.hit(draft.pose, from, to);
            if (hit == null) continue;
            double distance = from.distanceTo(hit.getLocation());
            if (distance > occlusion + .01 || distance >= nearest) continue;
            preview = draft;
            draft.face = hit.getDirection();
            nearest = distance;
        }
        for (Job job : jobs.values()) {
            HologramMesh mesh = Holograms.find(job.state.hash());
            if (mesh == null) continue;
            BlockHitResult block = mesh.hit(job.pose, from, to);
            if (block == null) continue;
            double distance = from.distanceTo(block.getLocation());
            if (distance > occlusion + .01 || distance >= nearest) continue;
            looking = job;
            preview = null;
            contact = block.getLocation();
            nearest = distance;
        }
        if (looking == null) ring.hide(event);
        else {
            Vec3 centre = looking.pose.physical()!=null?looking.pose.physical().center():looking.pose.world(Holograms.find(looking.state.hash()).bounds().getCenter());
            ring.update(event, looking.state, centre);
            if (printing() && !MC.options.hideGui && MC.options.getCameraType().isFirstPerson())
                Holograms.beam(event, contact);
        }
    }

    private static void render(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_PARTICLES || level == null
                || MC.screen != null && !(MC.screen instanceof MaterialScreen)) return;
        Tier tier = tier();
        HologramMesh.beginFrame(pressured);
        if (tier != null) {
            if (preview != null && !preview.positioned)
                Holograms.draw(event, preview.blueprint, preview.pose, "FREE", 0, 0, 1, preview.conflicts);
            for (var draft : drafts) {
                if (!draft.here() || draft.server != null) continue;
                Holograms.draw(event, draft.blueprint, draft.pose, draft == preview ? "FREE" : "DRAFT", 0, 0,
                    draft == preview ? 1 : .78f, draft == preview ? draft.conflicts : List.of());
            }
        }
        long now = Util.getMillis();
        for (Job job : jobs.values()) {
            Blueprint bp = files.get(job.state.hash());
            if (bp == null) continue;
            float fade = Mth.clamp((now - job.changed) / 420f, 0, 1);
            float progress = job.visualProgress(now);
            if ("DEMOLISHING".equals(job.state.phase())) progress = 1 - progress;
            Holograms.draw(event, bp, job.pose, job.state.phase(), progress, (1 - fade) * (1 - fade),
                job.complete() ? 1 - fade : 1, List.of());
        }
        if (tier == null || MC.screen != null) return;
        if (!marks.isEmpty()) {
            if (tick > markUntil) marks = List.of();
            else Holograms.mark(event, marks, tier.range());
        }
        aim(event, tier);
        if (!MC.options.hideGui && inspected != null && requestedBlock != null && looking == null && preview == null)
            Holograms.outline(event, new Placement(inspected), files.get(inspected.hash()), requestedBlock);
    }

    private static void hud(GuiGraphics graphics) {
        if (MC.screen != null || MC.options.hideGui || tier() == null) return;
        boolean visibleCancel = ring.render(graphics);
        QuickSlots.draw(graphics);
        if (editing()) preview.hud(graphics);
        String use = label(MC.options.keyUse);
        String alt = label(AllKeys.TOOL_MENU.getKeybind());
        if (!selecting() && preview != null) {
            if (preview.request != null) tips(graphics, tr("正在校验蓝图", "Checking blueprint"));
            else if (!preview.positioned) tips(graphics, use + tr("部署", " to place"));
            else tips(graphics, alt + tr("+滚轮切换功能", "+Scroll to select a tool"),
                    label(AllKeys.CTRL_MODIFIER.getKeybind()) + (preview.rotating()?tr("+移动鼠标旋转","+Mouse to rotate"):tr("+滚轮调整", "+Scroll to adjust")),
                    use + tr("确认", " to confirm"));
        } else if (!selecting() && looking != null) {
            var state = looking.state;
            String cancel = alt + tr("+长按", "+Hold ") + use + tr("取消打印", " to cancel");
            if (!compatible(state, tier())) tips(graphics, requiredPrinter(state));
            else switch (state.phase()) {
                case "CANCELLING" -> {
                    tips(graphics, tr("正在取消打印", "Cancelling print"));
                    // Large projections may extend well beyond the HUD. Keep
                    // hold feedback visible without pinning the world reticle.
                    if (!visibleCancel) {
                        int y = tipTop(graphics) + 12;
                        graphics.fill(7, y, 77, y + 4, 0xDC291D07);
                        graphics.fill(8, y + 1, 8 + 68 * Math.clamp(state.cancelTicks(), 0, 40) / 40, y + 3, 0xFFFFDB36);
                    }
                }
                case "UNDO", "DEMOLISHING", "RECOVERING", "CHECK" -> tips(graphics, state.message());
                case "REVERSED" -> tips(graphics, tr("材料已退还", "Materials already returned"),
                        use + tr("在任务列表中撤回剩余工程", " to undo the remaining work in Tasks"));
                case "RESUME" -> tips(graphics, use + tr("续打", " to resume"), tr("在任务列表中可撤回", "Undo in Tasks"));
                case "CONFIG" -> tips(graphics, use + tr("查看未还原的配置", " for settings requiring attention"));
                case "COMMITTING","QUEUED","BLOCKED" -> {
                    if (state.shared()) tips(graphics, state.message());
                    else tips(graphics, state.message(), cancel);
                }
                case "COMPLETED" -> tips(graphics, tr("打印完成", "Print complete"));
                default -> {
                    String print = tr("长按", "Hold ") + use;
                    if (state.shared()) tips(graphics, print + tr("协助打印", " to assist") + " · " + ownerLabel(state));
                    else tips(graphics, print + tr("打印", " to print"), cancel);
                }
            }
        } else if (!selecting() && inspected != null) tips(graphics, use + tr("查看回收", " to inspect"));
        else tips(graphics, cycleKey() + tr("+滚轮通过快捷栏选择蓝图，", "+Scroll to choose a blueprint,"),
            label(MC.options.keyAttack) + tr("确认。", " to confirm."));
    }

    private static int tipTop(GuiGraphics g) { return g.guiHeight() - (g.guiWidth() < 520 ? 66 : 62); }

    private static void tips(GuiGraphics g, String... lines) {
        // The origin never moves with either the carousel or the selected tool.
        // Keep both wide prompt lines above the armour row at high GUI scales.
        float scale = g.guiWidth() < 520 ? .75f : 1f;
        int width = (int) ((g.guiWidth() - 14) / scale);
        g.pose().pushPose();
        g.pose().translate(7, tipTop(g), 0);
        g.pose().scale(scale, scale, 1);
        for (int i = 0; i < lines.length; i++)
            g.drawString(MC.font, MC.font.plainSubstrByWidth(lines[i], width), 0, i * 11, 0xFFF8F7ED, true);
        g.pose().popPose();
    }

    private static final class Job {
        Wire.State state;
        long bytes;
        AABB area;
        Placement pose;
        long changed, updated, flashUntil;
        float previous;

        void describe(Blueprint bp) {
            bytes = ProjectionCache.cost(bp);
            area = bp.physical()!=null&&pose.physical()!=null?bp.physical().bounds(pose.physical()):pose.world(new AABB(Vec3.ZERO, Vec3.atLowerCornerOf(bp.size())));
        }

        double distance() {
            Vec3 eye = MC.player.getEyePosition();
            return area != null ? area.distanceToSqr(eye) : state.anchor().distToCenterSqr(eye);
        }

        void update(Wire.State value) {
            long now = Util.getMillis();
            // Tiny and creative prints can go straight to the queue without a PRINTING packet.
            if (value.id().equals(held) && state != null && !state.phase().equals(value.phase())
                && (value.phase().equals("QUEUED") || value.phase().equals("COMMITTING") || value.phase().equals("COMPLETED")))
                flashUntil = now + 260;
            if (state == null || !state.phase().equals(value.phase())) changed = now;
            if (state == null || state.done() != value.done()) {
                previous = state == null ? 0 : visualProgress(now);
                updated = now;
            }
            state = value;
            pose = new Placement(value);
        }

        boolean complete() { return state.phase().equals("COMPLETED"); }

        boolean canCancel(Tier tier) {
            return !state.shared() && compatible(state, tier) && switch (state.phase()) {
                case "POSITIONED", "PAUSED", "PRINTING", "QUEUED", "COMMITTING", "BLOCKED", "CANCELLING" -> true;
                default -> false;
            };
        }

        boolean canPrint(Tier tier) {
            return compatible(state, tier) && switch (state.phase()) {
                case "POSITIONED", "PAUSED", "MISSING", "PRINTING", "BLOCKED" -> true;
                default -> false;
            };
        }

        float progress() { return Mth.clamp(state.done() / (float) Math.max(1, state.total()), 0, 1); }

        float visualProgress(long now) {
            return Mth.lerp(Mth.clamp((now - updated) / 380f, 0f, 1f), previous, progress());
        }
    }
}
