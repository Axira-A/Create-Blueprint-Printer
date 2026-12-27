package com.vitalink.printer.client;
import net.minecraft.client.Minecraft;
public final class Lang {
    public static String tr(String zh, String en) {
        return Minecraft.getInstance().getLanguageManager().getSelected().startsWith("zh") ? zh : en;
    }
}
