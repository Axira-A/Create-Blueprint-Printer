package com.vitalink.printer.server;

import com.vitalink.printer.Blueprint;
import com.vitalink.printer.PhysicalPose;
import com.vitalink.printer.Tier;
import com.vitalink.printer.Wire;
import com.vitalink.printer.server.Materials.Bag;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import net.minecraft.world.entity.LivingEntity;
import java.util.*;
import java.util.concurrent.CompletableFuture;

final class Job {
    enum Stage { CHECK, ACTIVE, QUEUED, COMMIT, BUILDING, DEMOLISH }
    final UUID id, owner;
    final ResourceKey<Level> dimension;
    final Blueprint original;
    final BlockPos anchor;
    final Rotation rotation;
    final Mirror mirror;
    final Tier tier;
    final AABB area;
    final PrintPlan plan;
    final PhysicalPose pose;
    final PhysicalSite physical;
    final boolean legacy;
    final Payments payments = new Payments();
    final Set<UUID> watchers = new HashSet<>();
    final LinkedHashMap<UUID, Integer> helpers = new LinkedHashMap<>();
    final Map<UUID, BlockPos> maidAim = new HashMap<>();
    CompletableFuture<Blueprint> preview;
    int retryPreview, contributorIndex;
    boolean rejected;
    // A request identifies a local draft. The separate, server-derived job ID
    // scopes the material transaction and ownership receipt to this player.
    UUID request;
    final Map<UUID, Bag> previouslyDelivered = new LinkedHashMap<>();
    final Map<String, Bag> receipt = new LinkedHashMap<>();
    List<Wire.Line> shortfall = List.of();
    final List<Wire.Problem> issues = new ArrayList<>();
    private final Map<String,Integer> issueTotals = new HashMap<>();

    void report(Wire.Problem issue) {
        if (physical!=null) issue=new Wire.Problem(issue.block(),physical.project(issue.pos()),issue.setting(),issue.groupCount());
        issues.add(issue);
        issueTotals.merge(issue.block(),1,Integer::sum);
    }

    List<Wire.Problem> issueRows(int page) {
        int start = page * 32, end = Math.min(issues.size(), start + 32);
        var rows = new ArrayList<Wire.Problem>(end-start);
        for (int i=start; i<end; i++) {
            var issue = issues.get(i);
            rows.add(new Wire.Problem(issue.block(),issue.pos(),issue.setting(),issueTotals.getOrDefault(issue.block(),1)));
        }
        return List.copyOf(rows);
    }
    final Map<Integer, Bag> uninstalled = new HashMap<>();
    final it.unimi.dsi.fastutil.ints.IntArrayList repair = new it.unimi.dsi.fastutil.ints.IntArrayList();
    boolean prepaid, undo, decision, resume, migrated, validating;
    int issuePage, verified, prepared, repairs, attempt, activeWorkers;
    int cancelStart = -1, cancelLast = -1, cancelTicks;
    int cancelSlot = -1;
    net.minecraft.world.item.ItemStack cancelDevice;
    int estimateTick, estimateCursor, waitingSince = -1;
    int missingOnUndo;
    boolean unclean, witnessed, reconcilingPrefix;
    // Retain evidence only while a partially built machine could be cancelled.
    final BitSet installedFilters=new BitSet();
    final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap settings=new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
    String priorPhase = "", priorMessage = "";
    long remainingMillis = -1;
    double smoothRate;
    int blockedSince = -1;
    int settleUntil;
    int readyControllers, verifiedControllers;
    int resumeCursor;
    boolean reconciling;
    boolean reversed() {
        return stage != Stage.BUILDING && stage != Stage.DEMOLISH &&
            previouslyDelivered.values().stream().anyMatch(b -> !b.isEmpty());
    }

    void recovered(String status) {
        if (reversed()) {
            resume=true;
            decision=false;
            set("REVERSED","检测到已退还的材料，可安全撤回剩余工程");
        } else if (decision) set("CONFIG","部分设置未还原，请查看明细");
        else set("RESUME",status);
    }
    boolean active() { return !resume && !decision && !reconciling && !quarantine && !rejected; }
    Map<Materials.Key, Long> cost(int index) {
        var planned = plan.units.get(index).recipe().cost();
        var returned = uninstalled.get(index);
        if (returned == null) return planned;
        var net = new Bag();
        net.putAll(planned);
        net.mergeAll(returned, -1);
        return net;
    }
    final Bag escrow = new Bag(), recoverable = new Bag(), refunds = new Bag();
    final BitSet valid = new BitSet(), holes = new BitSet();
    int aheadLimit = -1, scanAhead;
    Stage stage = Stage.CHECK;
    String phase = "POSITIONED", message = "";
    boolean compiled, quarantine;
    int cursor, checked, done, live, credit, lastSent, retry, refillAt, lastLogic;
    long aimingUntil;
    int[] savedProgress;
    Bag savedPrice;

    Job(UUID id, UUID owner, ResourceKey<Level> dimension, Blueprint original, BlockPos anchor,
        Rotation rotation, Mirror mirror, Tier tier) {
        this(id,owner,dimension,original,anchor,rotation,mirror,tier,
            original.physical()==null?null:original.physical().pose(anchor,rotation),false);
    }

    Job(UUID id, UUID owner, ResourceKey<Level> dimension, Blueprint original, BlockPos anchor,
        Rotation rotation, Mirror mirror, Tier tier, PhysicalPose pose) {
        this(id,owner,dimension,original,anchor,rotation,mirror,tier,pose,false);
    }

    private Job(UUID id, UUID owner, ResourceKey<Level> dimension, Blueprint original, BlockPos anchor,
                Rotation rotation, Mirror mirror, Tier tier, PhysicalPose pose, boolean legacy) {
        this.legacy = legacy;
        this.plan = new PrintPlan(legacy);
        this.id = id;
        this.request = id;
        this.owner = owner;
        this.dimension = dimension;
        this.original = original;
        this.anchor = anchor;
        this.rotation = rotation;
        this.mirror = mirror;
        this.tier = tier;
        this.pose = pose;
        if ((pose==null)!=(original.physical()==null)) throw new IllegalArgumentException("物理蓝图姿态缺失");
        this.physical = pose==null?null:new PhysicalSite(this);
        BlockPos end = StructureTemplate.transform(original.size().offset(-1, -1, -1), mirror,
            rotation, BlockPos.ZERO).offset(anchor);
        this.area = physical==null?AABB.encapsulatingFullBlocks(anchor, end):original.physical().bounds(pose);
    }

    boolean authorized(ServerPlayer player) {
        return owner.equals(player.getUUID()) && dimension.equals(player.level().dimension()) && player.isAlive()
            && !player.isSpectator() && player.getAbilities().mayBuild
            && (tier != Tier.CREATIVE || player.isCreative() || player.hasPermissions(2));
    }

    boolean nearby(ServerPlayer player) {
        double range = JobConfig.LIMITS.get(tier).range().get();
        if (!authorized(player)) return false;
        if (physical!=null && stage==Stage.BUILDING) return physical.nearby(player,range);
        return area.distanceToSqr(player.getEyePosition()) <= range * range;
    }

    boolean aimed(ServerPlayer player) {
        if (Tier.held(player) != tier || !nearby(player) || !compiled) return false;
        return aimed(player, tier, null);
    }

    boolean aimed(LivingEntity player, Tier held, BlockPos aim) {
        if (!compiled || held == null || player.isRemoved() || !player.isAlive()
            || !player.level().dimension().equals(dimension)) return false;
        double range = JobConfig.LIMITS.get(held).range().get();
        Vec3 start = player.getEyePosition();
        Vec3 end = aim == null ? start.add(player.getLookAngle().scale(range)) : Vec3.atCenterOf(aim);
        if (area.distanceToSqr(start) > range * range || aim != null && start.distanceToSqr(end) > range * range) return false;
        if (physical!=null) return physical.aimed(player,start,end);
        return BlockGetter.traverseBlocks(start, end, plan, (view, pos) -> {
            var level = player.level();
            if (!level.isLoaded(pos)) return Boolean.FALSE;
            var live = level.getBlockState(pos);
            var cell = view.occupied.get(pos.asLong());
            if (!live.isAir() && live.getShape(level, pos).clip(start, end, pos) != null) {
                if (cell == null || stage != Stage.COMMIT || !WorldWork.matches(cell.state(), live)) return Boolean.FALSE;
                var claim = ServerJobs.claim(player.level(), pos);
                return claim != null && claim.job() == this;
            }
            if (cell == null) return null;
            VoxelShape shape;
            try {
                shape = cell.state().getBlock() instanceof net.minecraft.world.level.block.LiquidBlock
                    ? cell.state().getFluidState().getShape(view, pos) : cell.state().getShape(view, pos);
            } catch (RuntimeException unsupported) {
                shape = Shapes.block();
            }
            return (shape.isEmpty() ? Shapes.block() : shape).clip(start, end, pos) == null ? null : Boolean.TRUE;
        }, ignored -> Boolean.FALSE);
    }

    int total() { return compiled ? plan.printableTotal() : original.cells().size(); }

    void set(String next, String detail) {
        if (!next.equals(phase) || !detail.equals(message)) {
            phase = next;
            message = detail;
            lastSent = Integer.MIN_VALUE / 2;
        }
    }

    void send(ServerPlayer target, int tick, boolean detail) {
        if (target == null) return;
        sendOne(target, detail);
        if (!detail && target.getUUID().equals(owner)) {
            lastSent = tick;
            Helpers.broadcast(this, target, tick);
        }
    }

    void sendOne(ServerPlayer target, boolean detail) {
        boolean shared = !target.getUUID().equals(owner);
        Blueprint view = shared ? Helpers.preview(this, target) : original;
        if (view == null) return;
        boolean building = stage == Stage.BUILDING;
        List<Wire.Line> lines = List.of();
        if (!shared && phase.equals("SHORT")) lines = shortfall;
        else if (building) lines = recoverable.lines(recoverable);
        else if (detail || phase.equals("MISSING")) lines = plan.need.lines(escrow);
        String info = message;
        if (tier == Tier.CREATIVE && building) info = "创造建筑无材料返还";
        if (quarantine) info = "工程账目未能核对，已保护现场" + (message.isBlank() ? "" : " · " + message);
        int count = shared ? 0 : issues.size();
        int page = Math.clamp(issuePage, 0, Math.max(0, count - 1) / 32);
        int value = building ? live : stage == Stage.DEMOLISH ? total() - live : done;
        var deployer = shared ? target.getServer().getPlayerList().getPlayer(owner) : target;
        if (deployer == null) return;
        Wire.send(target, new Wire.State(id, view.hash(), view.name(), dimension.location().toString(),
            anchor, rotation, mirror, tier, quarantine ? "QUARANTINED" : phase, value, total(), Messages.forPlayer(target,info), lines,
            shared, deployer.getGameProfile().getName(), activeWorkers, shared && helpers.containsKey(target.getUUID()),
            remainingMillis, cancelTicks, shared ? id : request, count, page,
            count == 0 ? List.of() : issueRows(page),pose));
    }

    CompoundTag save(HolderLookup.Provider registry) {
        var tag = new CompoundTag();
        tag.putInt("ledgerVersion", legacy ? 0 : 2);
        if (pose!=null) {
            tag.put("pose",pose.save());
            tag.put("physical",physical.save());
        }
        tag.putUUID("request", request);
        tag.putBoolean("prepaid", prepaid);
        tag.putBoolean("witnessed",witnessed);
        if (!installedFilters.isEmpty()) tag.putLongArray("installedFilters",installedFilters.toLongArray());
        if (!settings.isEmpty()) {
            long[] pairs=new long[settings.size()*2];
            int index=0;
            for (var entry:settings.long2LongEntrySet()) {
                pairs[index++]=entry.getLongKey();
                pairs[index++]=entry.getLongValue();
            }
            tag.putLongArray("machineSettings",pairs);
        }
        tag.putBoolean("undo", undo);
        tag.putBoolean("decision", decision);
        tag.putBoolean("resume", resume);
        tag.putLong("remainingMillis", remainingMillis);
        tag.putInt("credit", credit);
        var sources = new CompoundTag();
        receipt.forEach((kind, amounts) -> sources.put(kind, amounts.save(registry)));
        tag.put("receipt", sources);
        tag.put("previouslyDelivered",LocalReceipts.bags(previouslyDelivered,registry));
        var extras = new CompoundTag();
        uninstalled.forEach((index, bag) -> extras.put(Integer.toString(index), bag.save(registry)));
        tag.put("uninstalled", extras);
        var warnings = new net.minecraft.nbt.ListTag();
        for (var issue : issues) {
            CompoundTag line = new CompoundTag();
            line.putString("block", issue.block());
            line.putLong("pos", issue.pos().asLong());
            line.putString("setting", issue.setting());
            warnings.add(line);
        }
        tag.put("issues", warnings);
        payments.save(tag, registry);
        tag.putUUID("id", id);
        tag.putUUID("owner", owner);
        tag.putString("hash", original.hash());
        tag.putString("name", original.name());
        tag.putString("dimension", dimension.location().toString());
        tag.putLong("anchor", anchor.asLong());
        tag.putString("rotation", rotation.name());
        tag.putString("mirror", mirror.name());
        tag.putString("tier", tier.name());
        tag.putString("stage", stage.name());
        tag.putBoolean("quarantine", quarantine);
        if (quarantine) tag.putString("reason", message.substring(0, Math.min(message.length(), 512)));
        tag.putInt("cursor", cursor);
        tag.putInt("done", done);
        tag.putLongArray("valid", valid.toLongArray());
        if (!holes.isEmpty()) tag.putLongArray("holes",holes.toLongArray());
        tag.put("escrow", escrow.save(registry));
        tag.put("refunds", refunds.save(registry));
        if (stage != Stage.CHECK) {
            tag.put("cost", (savedPrice != null ? savedPrice : plan.need).save(registry));
            tag.putIntArray("progress", savedProgress != null ? savedProgress : plan.progress());
        }
        return tag;
    }

    static Job read(CompoundTag tag, Blueprint original, HolderLookup.Provider registry) {
        Job job = new Job(tag.getUUID("id"), tag.getUUID("owner"),
            ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(tag.getString("dimension"))), original,
            BlockPos.of(tag.getLong("anchor")), Rotation.valueOf(tag.getString("rotation")),
            Mirror.valueOf(tag.getString("mirror")), Tier.valueOf(tag.getString("tier")),
            tag.contains("pose")?PhysicalPose.read(tag.getCompound("pose")):null,tag.getInt("ledgerVersion") == 0);
        if (job.physical!=null) job.physical.read(tag.getCompound("physical"));
        job.payments.load(tag, registry);
        LocalReceipts.readBags(tag.getCompound("previouslyDelivered"),job.previouslyDelivered,registry);
        job.migrated = !tag.hasUUID("request");
        if (!job.migrated) job.request = tag.getUUID("request");
        job.prepaid = tag.getBoolean("prepaid");
        job.witnessed = tag.getBoolean("witnessed");
        job.installedFilters.or(BitSet.valueOf(tag.getLongArray("installedFilters")));
        long[] pairs=tag.getLongArray("machineSettings");
        for (int i=0;i+1<pairs.length;i+=2) job.settings.put(pairs[i],pairs[i+1]);
        job.undo = tag.getBoolean("undo");
        job.resume = tag.getBoolean("resume");
        job.decision = tag.getBoolean("decision");
        job.remainingMillis = tag.contains("remainingMillis") ? tag.getLong("remainingMillis") : -1;
        job.credit = tag.getInt("credit");
        var sources = tag.getCompound("receipt");
        for (String kind : sources.getAllKeys()) {
            var amounts = new Bag();
            amounts.load(sources.getList(kind, Tag.TAG_COMPOUND), registry);
            job.receipt.put(kind, amounts);
        }
        var extras = tag.getCompound("uninstalled");
        for (String index : extras.getAllKeys()) {
            var amounts = new Bag();
            amounts.load(extras.getList(index, Tag.TAG_COMPOUND), registry);
            job.uninstalled.put(Integer.parseInt(index), amounts);
        }
        for (var entry : tag.getList("issues", Tag.TAG_COMPOUND)) {
            var item = (CompoundTag)entry;
            job.report(new Wire.Problem(item.getString("block"), BlockPos.of(item.getLong("pos")), item.getString("setting")));
        }
        job.stage = Stage.valueOf(tag.getString("stage"));
        job.quarantine = tag.getBoolean("quarantine");
        if (job.quarantine) job.message = tag.getString("reason");
        job.cursor = tag.getInt("cursor");
        job.done = tag.getInt("done");
        job.valid.or(BitSet.valueOf(tag.getLongArray("valid")));
        job.holes.or(BitSet.valueOf(tag.getLongArray("holes")));
        job.escrow.load(tag.getList("escrow", Tag.TAG_COMPOUND), registry);
        job.refunds.load(tag.getList("refunds", Tag.TAG_COMPOUND), registry);
        if (job.stage != Stage.CHECK) {
            job.savedPrice = new Bag();
            job.savedPrice.load(tag.getList("cost", Tag.TAG_COMPOUND), registry);
            job.savedProgress = tag.getIntArray("progress");
        }
        job.phase = switch (job.stage) {
            case CHECK -> "POSITIONED";
            case ACTIVE -> "PAUSED";
            case QUEUED -> "QUEUED";
            case COMMIT -> "COMMITTING";
            case BUILDING -> "BUILDING";
            case DEMOLISH -> "DEMOLISHING";
        };
        if (job.migrated && job.stage != Stage.BUILDING || job.quarantine) job.resume = true;
        if (job.decision || job.resume || job.reversed()) job.recovered("保留现场，可续打或撤回");
        else if (job.undo) job.set("UNDO", "正在撤回");
        return job;
    }

    void validateRestore() {
        if (savedPrice == null) return;
        if (!plan.need.equals(savedPrice) || valid.length() > plan.units.size() || cursor > plan.units.size() || cursor < 0)
            throw new IllegalStateException("Blueprint costs or structure changed");
        if (holes.intersects(valid) || holes.length()>plan.units.size())
            throw new IllegalStateException("Invalid construction gap");
        if (done < 0 || done > total()) throw new IllegalStateException("Invalid progress");
        if ((stage == Stage.ACTIVE || stage == Stage.QUEUED) && tier != Tier.CREATIVE
            && prepaid && !escrow.equals(plan.need)) throw new IllegalStateException("Insufficient escrow");
        if ((stage == Stage.ACTIVE || stage == Stage.QUEUED) && tier != Tier.CREATIVE && !prepaid
            && plan.restore(savedProgress, escrow) != done) throw new IllegalStateException("Unbalanced escrow");
        if (legacy && payments.due.isEmpty() && (stage == Stage.ACTIVE || stage == Stage.QUEUED))
            escrow.forEach((key, amount) -> payments.migrate(owner, key, amount));
        payments.restore(this);
        savedPrice = null;
        savedProgress = null;
    }
}
