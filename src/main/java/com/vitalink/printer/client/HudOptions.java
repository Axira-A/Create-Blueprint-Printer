package com.vitalink.printer.client;

import com.vitalink.printer.client.library.Library;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.ModLoadingContext;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;
import net.neoforged.neoforge.common.ModConfigSpec;

import static com.vitalink.printer.client.Lang.tr;

/** Local display preferences. These never change the number of slots granted by the server. */
public final class HudOptions extends Screen {
    public enum Anchor {
        BOTTOM_CENTER, BOTTOM_LEFT, BOTTOM_RIGHT, TOP_LEFT, TOP_RIGHT;

        String label() {
            return switch (this) {
                case BOTTOM_CENTER -> tr("底部居中", "Bottom centre");
                case BOTTOM_LEFT -> tr("左下", "Bottom left");
                case BOTTOM_RIGHT -> tr("右下", "Bottom right");
                case TOP_LEFT -> tr("左上", "Top left");
                case TOP_RIGHT -> tr("右上", "Top right");
            };
        }
    }

    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();
    public static final ModConfigSpec.EnumValue<Anchor> ANCHOR = BUILDER.defineEnum("anchor", Anchor.BOTTOM_CENTER);
    public static final ModConfigSpec.IntValue SCALE = BUILDER.defineInRange("scalePercent", 100, 50, 150);
    public static final ModConfigSpec.IntValue OPACITY = BUILDER.defineInRange("opacityPercent", 100, 20, 100);
    public static final ModConfigSpec.DoubleValue DURATION = BUILDER.defineInRange("durationSeconds", 2.5, .5, 10);
    public static final ModConfigSpec.BooleanValue LINGER = BUILDER
            .comment("Keep a non-interactive preview for durationSeconds after releasing the selection key.")
            .define("lingerAfterRelease", false);
    public static final ModConfigSpec.BooleanValue ALWAYS = BUILDER.define("alwaysVisible", false);
    static final ModConfigSpec.BooleanValue MIGRATED = BUILDER.define("tabBindingMigrated", false);
    static void completeMigration() {
        MIGRATED.set(true);
        SPEC.save();
    }
    public static final ModConfigSpec.BooleanValue ANIMATE = BUILDER.define("animate", true);
    static final ModConfigSpec.DoubleValue DIAMETER = BUILDER.push("progress")
            .comment("World-space diameter of the progress ring, in blocks.")
            .defineInRange("diameterBlocks", 1.5, .25, 6);
    static final ModConfigSpec.DoubleValue FADE_START = BUILDER.comment("Distance to projection centre at which the ring begins fading.")
            .defineInRange("fadeStartBlocks", 24.0, 0, 255.5);
    static final ModConfigSpec.DoubleValue FADE_END = BUILDER.comment("Distance at which the ring vanishes, at least half a block after fadeStartBlocks.")
            .defineInRange("fadeEndBlocks", 32.0, .5, 256);
    private static final ModConfigSpec SPEC = BUILDER.pop().build();

    static void register() {
        var mod = ModLoadingContext.get().getActiveContainer();
        mod.registerConfig(ModConfig.Type.CLIENT, SPEC);
        mod.registerExtensionPoint(IConfigScreenFactory.class,
                (IConfigScreenFactory) (container, parent) -> new HudOptions(parent));
    }

    private final Screen parent;
    private Anchor position = ANCHOR.get();
    private int scale = SCALE.get(), opacity = OPACITY.get();
    private double duration = DURATION.get();
    private boolean always = ALWAYS.get(), animate = ANIMATE.get(), linger = LINGER.get();

    public HudOptions(Screen parent) {
        super(Component.literal(tr("蓝图打印枪 · 快捷栏显示", "Blueprint Printer · Quick slots")));
        this.parent = parent;
    }

    private void button(int col, int row, String label, Runnable action) {
        int x = width / 2 - 149 + col * 151;
        int y = height / 2 - 59 + row * 24;
        addRenderableWidget(Button.builder(Component.literal(label), b -> {
            action.run();
            if (minecraft.screen == this) rebuildWidgets();
        }).bounds(x, y, 147, 20).build());
    }

    @Override protected void init() {
        button(0, 0, tr("位置  ", "Position  ") + position.label(),
                () -> position = Anchor.values()[(position.ordinal() + 1) % Anchor.values().length]);
        button(1, 0, tr("缩放  ", "Scale  ") + scale + "%", () -> scale = scale >= 150 ? 50 : Math.min(150, scale + 10));
        button(0, 1, tr("不透明度  ", "Opacity  ") + opacity + "%",
                () -> opacity = opacity >= 100 ? 20 : Math.min(100, opacity + 10));
        button(1, 1, tr("显示时间  ", "Duration  ") + duration + " s",
                () -> duration = duration >= 10 ? .5 : Math.floor(duration * 2 + 1) / 2);
        button(0, 2, always ? tr("始终显示", "Always visible") : tr("自动隐藏", "Auto-hide"), () -> always = !always);
        button(1, 2, linger ? tr("松开后短暂停留", "Linger on release") : tr("松开后立即隐藏", "Hide on release"), () -> linger = !linger);
        button(0, 3, animate ? tr("动画开启", "Animations on") : tr("动画关闭", "Animations off"), () -> animate = !animate);
        button(1, 3, tr("恢复默认值", "Reset defaults"), () -> {
            position = ANCHOR.getDefault(); scale = SCALE.getDefault(); opacity = OPACITY.getDefault();
            duration = DURATION.getDefault(); always = ALWAYS.getDefault();
            animate = ANIMATE.getDefault(); linger = LINGER.getDefault();
        });
        button(0, 5, tr("取消", "Cancel"), this::onClose);
        button(1, 5, tr("保存", "Save"), () -> {
            ANCHOR.set(position); SCALE.set(scale); OPACITY.set(opacity); DURATION.set(duration);
            ALWAYS.set(always); ANIMATE.set(animate); LINGER.set(linger);
            SPEC.save();
            onClose();
        });
    }

    @Override public void onClose() {
        if (parent == null) Library.open();
        else minecraft.setScreen(parent);
    }

    @Override public boolean isPauseScreen() { return false; }

    @Override public void render(GuiGraphics g, int x, int y, float partial) {
        super.render(g, x, y, partial);
        g.drawCenteredString(font, title, width / 2, height / 2 - 80, 0xFF83EBFF);
        g.drawCenteredString(font, Client.cycleKey() + tr(" + 滚轮选图，按住时左键确认", " + Scroll, click while held to confirm"),
                width / 2, height / 2 + 42, 0xFFFFDA87);
    }
}
