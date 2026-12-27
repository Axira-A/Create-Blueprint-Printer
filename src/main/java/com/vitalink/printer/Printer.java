package com.vitalink.printer;

import com.vitalink.printer.server.ClipboardMenu;
import com.vitalink.printer.server.ServerJobs;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.*;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.registries.*;
import java.util.*;

@Mod(Printer.ID)
public final class Printer {
    public static final String ID="create_blueprint_printer";
    public static ResourceLocation id(String path){return ResourceLocation.fromNamespaceAndPath(ID,path);}
    private static final DeferredRegister.Items ITEMS=DeferredRegister.createItems(ID);
    public static final Map<Tier,DeferredItem<Device>> DEVICES=new EnumMap<>(Tier.class);
    public static final class Device extends Item {
        public final Tier tier;
        Device(Tier t){super(new Properties().stacksTo(1).rarity(Rarity.values()[t.ordinal()]));tier=t;}
        @Override public void appendHoverText(ItemStack stack, TooltipContext ctx,List<Component> lines,TooltipFlag flag){
            var use = Component.keybind("key.use");
            lines.add(Component.translatable("tip."+ID+".open",use,Component.keybind("key.sneak"),use).withColor(0x79dedc));
            lines.add(Component.translatable("tip."+ID+".select",Component.keybind("key."+ID+".cycle"),
                Component.keybind("key.attack")).withColor(0x79dedc));
            lines.add(Component.translatable("tip."+ID+".hold",use).withColor(0xf6c67c));
            lines.add(Component.translatable("tip."+ID+".range",tier.range(),tier.slots()).withColor(0xb7b7bb));
        }
    }
    public Printer(IEventBus bus, ModContainer container) {
        for (Tier t:Tier.values()) DEVICES.put(t,ITEMS.register(t.key(),()->new Device(t)));
        ITEMS.register(bus);
        com.vitalink.printer.compat.Compat.init(bus);
        DeferredRegister<CreativeModeTab> tabs = DeferredRegister.create(Registries.CREATIVE_MODE_TAB, ID);
        tabs.register("printers", () -> CreativeModeTab.builder()
                .title(Component.translatable("itemGroup." + ID))
                .icon(() -> DEVICES.get(Tier.BASIC).get().getDefaultInstance())
                .displayItems((parameters, output) -> {
                    // accept() contributes both to our tab and the global search index.
                    for (Tier tier : Tier.values()) output.accept(DEVICES.get(tier).get());
                    BuiltInRegistries.ITEM.getOptional(id("printing_upgrade")).ifPresent(output::accept);
                }).build());
        tabs.register(bus);
        ClipboardMenu.init(bus);
        bus.addListener(Wire::register);
        ServerJobs.init(bus,container);
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post e)->{
            Wire.tick(e.getServer());
            ServerJobs.tick(e.getServer());
        });
        NeoForge.EVENT_BUS.addListener((ServerStoppedEvent e)->{
            Wire.stop();
            ServerJobs.stop(e.getServer());
        });
        if(FMLEnvironment.dist==Dist.CLIENT) ClientSetup.init(bus);
    }
    private static class ClientSetup {
        static void init(IEventBus bus) {
            com.vitalink.printer.client.ClipboardScreen.init(bus);
            com.vitalink.printer.client.Client.init(bus);
            com.vitalink.printer.client.GunRenderer.init(bus);
            Wire.onState=com.vitalink.printer.client.Client::receive;
            Wire.onBlueprint=com.vitalink.printer.client.Client::receiveBlueprint;
        }
    }
}
