package com.vitalink.printer.compat;

import dev.ftb.mods.ftbteams.api.FTBTeamsAPI;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;
import top.theillusivec4.curios.api.CuriosApi;

import java.util.List;
import java.util.UUID;

/** Optional types are deliberately confined to separate classes. All inventory access is server-side. */
public final class Compat {
    private static final boolean BACKPACKS = loaded("sophisticatedbackpacks") && loaded("sophisticatedcore");
    private static final boolean MAIDS = loaded("touhou_little_maid");
    private static final boolean CURIOS = loaded("curios");
    private static final boolean TEAMS = loaded("ftbteams");

    private Compat() {}

    private static boolean loaded(String mod) { return ModList.get().isLoaded(mod); }

    public static void init(IEventBus bus) {
        if (BACKPACKS) BackpackSupply.init(bus);
        if (MAIDS) MaidPulse.init(bus);
    }

    public static boolean sameTeam(ServerPlayer first, ServerPlayer second) {
        if (first.getTeam() != null && first.getTeam() == second.getTeam()) return true;
        return TEAMS && Teams.sameTeam(first, second);
    }

    public record Backpack(UUID id,IItemHandler slots) {}

    public static List<Backpack> backpackSources(LivingEntity actor) {
        if (!BACKPACKS || actor.level().isClientSide) return List.of();
        return BackpackSupply.find(actor, CURIOS ? Curios.equipped(actor) : null, maidInventory(actor));
    }

    public static List<IItemHandler> backpacks(LivingEntity actor) {
        return backpackSources(actor).stream().map(Backpack::slots).toList();
    }

    /** Only access the physical storage while the owner has this upgraded pack. */
    @Nullable
    public static UUID backpackCursor(ServerPlayer player, UUID id, @Nullable UUID stamp) {
        if (!BACKPACKS || backpackSources(player).stream().noneMatch(b->b.id().equals(id))) return null;
        return BackpackSupply.cursor(player.getUUID(),id,stamp);
    }

    @Nullable
    public static IItemHandler maidInventory(LivingEntity actor) {
        return MAIDS && !actor.level().isClientSide ? MaidExtension.inventory(actor) : null;
    }

    public static boolean ownedMaid(ServerPlayer owner, LivingEntity actor) {
        return MAIDS && owner != null && actor != null && owner.level() == actor.level()
                && owner.isAlive() && !owner.isSpectator() && actor.isAlive() && MaidExtension.ownedBy(owner, actor);
    }

    private static final class Teams {
        static boolean sameTeam(ServerPlayer first, ServerPlayer second) {
            var api = FTBTeamsAPI.api();
            return api.isManagerLoaded() && api.getManager().arePlayersInSameTeam(first.getUUID(), second.getUUID());
        }
    }

    private static final class Curios {
        @Nullable
        static IItemHandler equipped(LivingEntity actor) {
            var inventory = CuriosApi.getCuriosInventory(actor);
            return inventory.isPresent() ? inventory.get().getEquippedCurios() : null;
        }
    }
}
