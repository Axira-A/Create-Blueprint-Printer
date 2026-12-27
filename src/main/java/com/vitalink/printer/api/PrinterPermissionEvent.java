package com.vitalink.printer.api;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.bus.api.Event;
import net.neoforged.bus.api.ICancellableEvent;

/**
 * Server-thread, cancellable claim hook on NeoForge.EVENT_BUS. Called during preflight and
 * immediately before a write. Listeners should only check permissions and avoid side effects.
 * For removal, state() is the currently registered block rather than the replacement air.
 */
public final class PrinterPermissionEvent extends Event implements ICancellableEvent {
    private final ServerPlayer player;
    private final BlockPos pos;
    private final BlockState state;
    private final boolean removing;
    private final boolean committing;

    public PrinterPermissionEvent(ServerPlayer player,BlockPos pos,BlockState state,boolean removing,boolean committing){
        this.player=player;
        this.pos=pos;
        this.state=state;
        this.removing=removing;
        this.committing=committing;
    }
    public ServerPlayer player(){return player;}
    public BlockPos pos(){return pos;}
    public BlockState state(){return state;}
    public boolean removing(){return removing;}
    public boolean committing(){return committing;}
}
