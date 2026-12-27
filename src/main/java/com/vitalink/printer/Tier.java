package com.vitalink.printer;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

public enum Tier {
    BASIC(20,16384,32,3,1), PRECISION(100,65536,64,6,2),
    ADVANCED(500,262144,128,9,3), CREATIVE(0,524288,256,9,3);
    private final int speed,limit,range,slots,jobs;
    Tier(int speed,int limit,int range,int slots,int jobs) {
        this.speed=speed; this.limit=limit; this.range=range; this.slots=slots; this.jobs=jobs;
    }
    public String key(){return name().toLowerCase(java.util.Locale.ROOT)+"_blueprint_printer";}
    public int speed(){return com.vitalink.printer.server.ServerJobs.speed(this,speed);}
    public int limit(){return com.vitalink.printer.server.ServerJobs.limit(this,limit);}
    public int range(){return com.vitalink.printer.server.ServerJobs.range(this,range);}
    public int slots(){return slots;}
    public int jobs(){return com.vitalink.printer.server.ServerJobs.jobs(this,jobs);}
    public static Tier of(ItemStack stack) {
        return stack.getItem() instanceof Printer.Device d ? d.tier : null;
    }
    public static Tier held(Player player) {
        Tier t=of(player.getMainHandItem());
        return t==null ? of(player.getOffhandItem()) : t;
    }
}
