package com.vitalink.printer.compat;

import com.vitalink.printer.Printer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.entity.LivingEntity;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** Only spectators tracking this maid need the visual endpoint. No blueprint or inventory data. */
record MaidPulse(int actor, BlockPos target) implements CustomPacketPayload {
    private static final Type<MaidPulse> TYPE = new Type<>(Printer.id("maid_pulse"));

    @Override public Type<MaidPulse> type() { return TYPE; }

    static void init(IEventBus bus) {
        bus.addListener((RegisterPayloadHandlersEvent event) -> event.registrar("1").playToClient(TYPE,
                StreamCodec.composite(ByteBufCodecs.VAR_INT, MaidPulse::actor,
                        BlockPos.STREAM_CODEC, MaidPulse::target, MaidPulse::new),
                (pulse, ctx) -> MaidBeamRenderer.receive(pulse)));
        if (FMLEnvironment.dist == Dist.CLIENT) MaidBeamRenderer.init();
    }

    static void send(LivingEntity maid, BlockPos target) {
        PacketDistributor.sendToPlayersTrackingEntity(maid, new MaidPulse(maid.getId(), target));
    }
}
