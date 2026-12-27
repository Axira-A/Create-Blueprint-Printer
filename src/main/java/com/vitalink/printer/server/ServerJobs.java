package com.vitalink.printer.server;

import com.vitalink.printer.Blueprint;
import com.vitalink.printer.Tier;
import com.vitalink.printer.Wire;
import com.vitalink.printer.server.Job.Stage;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.UuidArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;

import java.io.IOException;
import java.util.*;

/** Server-thread entry points. No job, material account, or authority lives in the handheld item. */
public final class ServerJobs {
    private static JobBook book;
    static JobBook current() { return book; }

    private static JobConfig.Limits limits(Tier tier) {
        return JobConfig.SPEC == null || !JobConfig.SPEC.isLoaded() ? null : JobConfig.LIMITS.get(tier);
    }
    public static int range(Tier tier, int fallback) {
        var v = limits(tier);
        return v == null ? fallback : v.range().get();
    }
    public static int speed(Tier tier, int fallback) {
        var v = limits(tier);
        return v == null || tier == Tier.CREATIVE ? fallback : v.speed().get();
    }
    public static int limit(Tier tier, int fallback) {
        var v = limits(tier);
        return v == null ? fallback : v.blocks().get();
    }
    public static int jobs(Tier tier, int fallback) {
        var v = limits(tier);
        return v == null ? fallback : v.tasks().get();
    }

    public static void init(IEventBus modBus, ModContainer container) {
        container.registerConfig(ModConfig.Type.SERVER, JobConfig.SPEC);
        SiteReceipts.register(modBus);
        if (net.neoforged.fml.ModList.get().isLoaded("beyonddimensions")) NetworkProof.register(modBus);
        NeoForge.EVENT_BUS.addListener((ServerStartedEvent event) -> {
            MinecraftServer server = event.getServer();
            book = JobBook.open(server);
            new Scheduler(server, book).restore();
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.entity.player.PlayerEvent.PlayerLoggedInEvent event) -> {
            if (book != null && event.getEntity() instanceof ServerPlayer player) {
                try { book.local.reconcile(book, player); }
                catch (RuntimeException | LinkageError failure) { JobBook.LOG.error("Could not reconcile player printer receipts",failure); }
            }
        });
        NeoForge.EVENT_BUS.addListener((ServerStoppingEvent event) -> {
            if (book != null) book.stopping = true;
        });
        NeoForge.EVENT_BUS.addListener(ServerJobs::commands);
    }

    public static void stop(MinecraftServer server) {
        if (book == null) return;
        try {
            Quotes.clear();
            NetworkReview.detach(book);
            book.journal.close(book.stopping && !book.isDirty());
        } catch (IOException ex) {
            JobBook.LOG.error("Could not close printer journal", ex);
        } finally {
            book = null;
        }
    }

    static JobBook.Claim claim(net.minecraft.world.level.Level level, BlockPos pos) {
        return book == null || !(level instanceof ServerLevel server) ? null : book.find(server, pos);
    }

    public static void tick(MinecraftServer server) {
        if (book != null && !book.stopping && server.getTickCount()%100==0) Quotes.trim(server);
        if (book != null && !book.stopping && !book.lost.isEmpty() && server.getTickCount()%5==0)
            SiteReceipts.poll(book,server);
        if (book != null && !book.stopping && server.getTickCount()%100==0) book.local.poll(book,server);
        if (book != null && !book.stopping && !book.observers.isEmpty() && server.getTickCount() % 5 == 0)
            NetworkReview.poll(book, server);
        if (book != null && !book.work.isEmpty() && !book.stopping) {
            if (server.getTickCount() % 10 == 0) Helpers.refresh(server, book);
            new Scheduler(server, book).run();
        }
    }

    static void notice(ServerPlayer player, String message) {
        player.displayClientMessage(Component.literal(Messages.forPlayer(player, Objects.requireNonNullElse(message, "施工受阻"))), true);
    }

    private static UUID transaction(ServerPlayer owner, Wire.Action action) {
        return UUID.nameUUIDFromBytes((owner.getUUID() + "/" + action.id()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public static void rejectPlacement(ServerPlayer player, Wire.Action action, String reason) {
        if (action == null) return;
        Tier tier = Tier.held(player);
        Wire.send(player, new Wire.State(transaction(player, action), action.hash().length() > 64 ? "" : action.hash(),
            "蓝图", player.level().dimension().location().toString(), action.anchor(), action.rotation(), action.mirror(),
            tier == null ? Tier.BASIC : tier, "REJECTED", 0, 0, Messages.forPlayer(player, reason), java.util.List.of(),
            false, "", 0, false, -1, 0, action.id(), 0, 0, java.util.List.of()));
    }

    /** A repeated v3 request must observe the existing order, even during the upload cooldown. */
    public static boolean replay(ServerPlayer player, Wire.Action action) {
        if (book == null || book.stopping) return false;
        UUID id = transaction(player, action);
        var prior = book.jobs.get(id);
        if (prior != null) {
            if (prior.owner.equals(player.getUUID())) prior.sendOne(player, false);
            return true;
        }
        if(Quotes.preview(player,id)!=null) {
            rejectPlacement(player,action,"请在材料清单确认或重新提交草稿");
            return true;
        }
        if (!book.closed.contains(id)) return false;
        rejectPlacement(player, action, "该笔打印已结束");
        return true;
    }

    public static void position(ServerPlayer player, Wire.Action action, Blueprint blueprint) {
        Tier tier = Tier.held(player);
        if (book == null || book.stopping || tier == null || player.isSpectator() || !player.isAlive()
                || !blueprint.hash().equals(action.hash())) {
            rejectPlacement(player, action, "请手持打印枪重新确认");
            return;
        }
        if (replay(player, action)) return;
        UUID transaction = transaction(player, action);
        var limits = JobConfig.LIMITS.get(tier);
        UUID owner = player.getUUID();
        if (blueprint.cells().size() > limits.blocks().get()) {
            rejectPlacement(player, action, "蓝图超出当前等级的规模限制");
            return;
        }
        var account = book.account(owner);
        if (account.storage.size() >= JobConfig.CAPACITY.get()) {
            rejectPlacement(player, action, "请先清理已满的回收仓");
            return;
        }
        if (book.full(blueprint) || book.work.stream().filter(Job::active).count() >= JobConfig.GLOBAL.get()) {
            rejectPlacement(player, action, "服务器施工容量已满");
            return;
        }
        int count = 0;
        for (Job job : book.work) {
            if (!job.owner.equals(owner)) continue;
            if (job.original.hash().equals(blueprint.hash()) && job.anchor.equals(action.anchor())
                && job.rotation == action.rotation() && job.mirror == action.mirror()
                && job.dimension.equals(player.level().dimension())) {
                rejectPlacement(player, action, "相同位置已有这份蓝图的工程");
                job.send(player, player.getServer().getTickCount(), false);
                return;
            }
            if (!job.resume && !job.quarantine) count++;
        }
        if (count >= limits.tasks().get()) {
            rejectPlacement(player, action, "已达到当前等级任务上限");
            return;
        }
        if ((blueprint.physical()==null)!=(action.pose()==null)
                || blueprint.physical()!=null && (action.mirror()!=net.minecraft.world.level.block.Mirror.NONE
                    || blueprint.physical().mixed() && !blueprint.physical().pose(action.anchor(),action.rotation()).equals(action.pose()))) {
            rejectPlacement(player,action,"无效的物理蓝图姿态");
            return;
        }
        Job job;
        try {
            job = new Job(transaction, owner, player.level().dimension(), blueprint,
                action.anchor(), action.rotation(), action.mirror(), tier, action.pose());
        } catch(IllegalArgumentException | IllegalStateException error) {
            rejectPlacement(player,action,error.getMessage());
            return;
        }
        job.request = action.id();
        if (!job.nearby(player)) {
            rejectPlacement(player, action, "超出范围或无权限");
            return;
        }
        job.set("CHECK", "正在校验");
        book.add(job);
        job.send(player, player.getServer().getTickCount(), false);
    }

    public static Blueprint blueprint(ServerPlayer player, UUID id) {
        Job job = book == null ? null : book.jobs.get(id);
        if (job == null) return Quotes.preview(player,id);
        if (!job.dimension.equals(player.level().dimension())) return null;
        return job.owner.equals(player.getUUID()) ? job.original : Helpers.preview(job, player);
    }

    public static void handle(ServerPlayer player, Wire.Action action) {
        if (book == null || book.stopping || player.isSpectator()) return;
        MinecraftServer server = player.getServer();
        UUID owner = player.getUUID();
        int tick = server.getTickCount();
        String op = action.op();
        if(op.startsWith("Q_")) { Quotes.handle(player,action); return; }
        if (op.equals("LIST")) {
            Warehouse.source(player, book.account(owner));
            for (Job job : book.jobs.values()) if ((job.owner.equals(owner) || job.watchers.contains(owner)) && job.stage != Stage.BUILDING
                && job.dimension.equals(player.level().dimension())) job.sendOne(player, false);
            return;
        }
        if (op.equals("STORE") || op.equals("CLAIM") || op.equals("SOURCE") || op.equals("NETWORK")) {
            Warehouse.handle(book, player, action);
            return;
        }
        if (op.equals("INSPECT")) {
            inspect(player, action.anchor(), tick);
            return;
        }
        Job job = book.jobs.get(action.id());
        if (job == null || !job.dimension.equals(player.level().dimension())) return;
        if (!job.owner.equals(owner) && (!(op.equals("DETAIL") || op.equals("HOLD") || op.equals("STOP"))
            || Helpers.preview(job, player) == null)) return;
        if (op.equals("DETAIL")) {
            job.send(player, tick, true);
            return;
        }
        if (job.quarantine) return;
        if (book.local.waiting(job.id) && !op.equals("ISSUES")) {
            if (job.owner.equals(owner) && !op.equals("HOLD") && !op.equals("STOP")) notice(player, LocalReceipts.WAITING);
            return;
        }
        try {
            switch (op) {
                case "STOP" -> {
                    if (job.owner.equals(owner)) job.aimingUntil = 0;
                    else if (job.helpers.remove(owner) != null) job.lastSent = -1;
                }
                case "HOLD" -> Helpers.hold(book, job, player, tick);
                case "CANCEL_HOLD" -> Cancellation.pulse(job, player, tick);
                case "CANCEL_STOP" -> Cancellation.stop(job);
                case "RESUME" -> new Scheduler(server, book).resume(job, player);
                case "ISSUES" -> {
                    job.issuePage = Math.clamp(action.value(), 0, Math.max(0, job.issues.size() - 1) / 32);
                    job.sendOne(player, true);
                }
                case "ACCEPT" -> {
                    if (job.decision && !job.reconciling && !job.reversed() && job.stage == Stage.COMMIT && job.nearby(player) && Tier.held(player) == job.tier) {
                        job.decision = false;
                        job.resume = false;
                        new Scheduler(server, book).finish(job, player);
                    }
                }
                case "CANCEL" -> {
                    if ((job.resume || job.decision || job.stage == Stage.CHECK || job.stage == Stage.DEMOLISH)
                            && job.authorized(player)) new Scheduler(server, book).cancel(job, player);
                }
                case "DEMOLISH" -> {
                    var account = book.account(owner);
                    if (job.stage != Stage.BUILDING || !job.nearby(player) || Tier.held(player) == null
                        || !job.id.equals(account.inspection) || tick - account.inspectTick > 1200) {
                        notice(player, "请重新瞄准并检查建筑");
                        return;
                    }
                    if (new Scheduler(server, book).locked(job)) {
                        notice(player, "等待当前施工任务结束");
                        return;
                    }
                    account.inspection = null;
                    book.journal.record(job.id, owner, "DEMOLISH " + job.original.hash());
                    job.stage = Stage.DEMOLISH;
                    job.checked = 0;
                    job.cursor = job.plan.units.size();
                    job.set("DEMOLISHING", "正在拆除");
                    job.send(player, tick, false);
                    book.work.addLast(job);
                    book.setDirty();
                }
            }
        } catch (RuntimeException | LinkageError ex) {
            new Scheduler(server, book).fail(job, player, ex);
        }
    }

    private static void inspect(ServerPlayer player, BlockPos pos, int tick) {
        Tier tier = Tier.held(player);
        var level = player.serverLevel();
        if (tier == null || !level.isLoaded(pos)) return;
        var claim = book.find(level, pos);
        if (claim == null) return;
        Job job = claim.job();
        if (job.stage != Stage.BUILDING || !job.owner.equals(player.getUUID())) return;
        double range = JobConfig.LIMITS.get(tier).range().get();
        var eye = player.getEyePosition();
        if (new AABB(pos).inflate(.35).clip(eye, eye.add(player.getLookAngle().scale(range))).isEmpty()) return;
        var account = book.account(job.owner);
        account.inspection = job.id;
        account.inspectTick = tick;
        job.send(player, tick, true);
    }

    /** Invoked from a transformed Minecraft class, so this callback must remain public. */
    public static void changed(ServerLevel level, BlockPos pos, BlockState before, BlockState after, boolean moving) {
        if (book == null || book.claims.isEmpty() || !level.getServer().isSameThread()) return;
        var claim = book.find(level, pos);
        if (claim == null || !moving && WorldWork.sameMaterial(before, after)) return;
        Job job = claim.job();
        try {
            book.journal.first(job.id, job.owner, "INVALIDATE");
        } catch (RuntimeException ex) {
            job.quarantine = true;
            JobBook.LOG.error("Cannot journal ownership change {}", job.id, ex);
        }
        SiteReceipts.changed(level,job,pos);
        book.invalidate(job, claim.index());
        if (job.stage == Stage.BUILDING && job.live == 0 && !job.quarantine) book.remove(job);
    }

    private static void commands(RegisterCommandsEvent event) {
        var root = Commands.literal("blueprintprinter").requires(s -> s.hasPermission(2));
        event.getDispatcher().register(root
            .then(Commands.literal("audit").executes(ctx -> {
                if (book == null) return 0;
                for (var line : book.audit())
                    ctx.getSource().sendSuccess(() -> Component.literal(line), false);
                return 1;
            }))
            .then(Commands.literal("releaseReviewed").then(Commands.argument("id", UuidArgument.uuid()).executes(ctx -> {
                if (book == null) return 0;
                UUID id = UuidArgument.getUuid(ctx, "id");
                Job j = book.jobs.get(id);
                if (j != null && j.quarantine && j.compiled) {
                    j.quarantine = false;
                    if (j.stage != Stage.BUILDING && !book.work.contains(j)) book.work.addLast(j);
                } else if (book.accounts.containsKey(id) && book.account(id).quarantine) {
                    book.account(id).quarantine = false;
                } else return 0;
                book.setDirty();
                JobBook.LOG.warn("{} manually released printer record {}", ctx.getSource().getTextName(), id);
                ctx.getSource().sendSuccess(() -> Component.literal("已解除隔离 " + id), true);
                return 1;
            }))));
    }
}
