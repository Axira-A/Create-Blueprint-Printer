package com.vitalink.printer.client;

import com.vitalink.printer.Wire;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;

import static com.vitalink.printer.client.Lang.tr;

/** An explicit choice for an imperfect placement. Closing this screen is never consent. */
public class OrderScreen extends Screen {
    public static void receive(Wire.Quote quote) {
        Client.variant(quote.id(),quote.hash());
        if(net.minecraft.client.Minecraft.getInstance().screen instanceof MaterialScreen view) view.update(quote);
    }
    public static void resume(java.util.UUID draft) { MaterialScreen.resume(draft); }
    private final Screen parent;
    private Wire.State state;
    private int left, top, w, rows, scroll;
    private boolean wait;
    private int requestTicks;

    public OrderScreen(Screen parent, Wire.State state) {
        super(Component.literal(tr("蓝图打印", "Blueprint Printer")));
        this.parent = parent;
        this.state = state;
    }

    public boolean accept(Wire.State next) {
        if (!next.id().equals(state.id())) return false;
        if (next.phase().equals("CONFIG") || next.phase().equals("BUILDING") && next.issueCount() > 0) {
            if (next.issuePage() != state.issuePage()) scroll = 0;
            state = next;
            scroll = Math.clamp(scroll, 0, Math.max(0, entries()-rows));
            wait = false;
            rebuildWidgets();
            return true;
        }
        return false;
    }

    private boolean deciding() { return state.phase().equals("CONFIG"); }
    private boolean shortfall() { return state.phase().equals("SHORT"); }
    private int entries() { return shortfall() ? state.lines().size() : state.problems().size(); }

    @Override protected void init() {
        w = Math.min(width-20, 434);
        left = (width-w)/2;
        rows = Math.min(Math.max(2, entries()), Math.max(2, Math.min(11, (height-135)/20)));
        top = (height - (rows*20 + 110)) / 2;
        int bottom = top + rows * 20 + 80;
        if (state.issueCount() > 32) {
            button("<", left+6, bottom-24, 24, () -> page(-1)).active = state.issuePage() > 0 && !wait;
            button(">", left+w-30, bottom-24, 24, () -> page(1)).active = (state.issuePage() + 1)*32 < state.issueCount() && !wait;
        }
        if (deciding()) {
            int buttonWidth = Math.min(138, (w - 20)/2);
            button(tr("撤回并退款","Undo and refund"), width/2-buttonWidth-3, bottom, buttonWidth, () -> choose("CANCEL"));
            button(tr("继续打印","Continue printing"), width/2+3, bottom, buttonWidth, () -> choose("ACCEPT")).active = Client.compatible(state,com.vitalink.printer.Tier.held(minecraft.player));
        } else button(shortfall() || state.phase().equals("REJECTED") ? tr("返回编辑","Back to draft") :
                tr("完成","Done"), width/2-66, bottom, 132, this::onClose);
    }

    private Button button(String label, int x, int y, int w, Runnable action) {
        boolean confirm = deciding() && x > width / 2;
        return addRenderableWidget(new Button(x,y,w,20,Component.literal(label),ignored->action.run(), narration->narration.get()) {
            @Override public void renderWidget(GuiGraphics g, int mx, int my, float partial) {
                int px = getX(), py = getY();
                boolean hot = active && isHoveredOrFocused();
                g.fill(px,py,px+getWidth(),py+20, hot ? 0xFF92E2E3 : confirm ? 0xFFBD8448 : 0xFF52696D);
                g.fill(px+1,py+1,px+getWidth()-1,py+19, !active ? 0xFF1C282E : confirm
                    ? (hot ? 0xFFFFCC82 : 0xFFDFAC64) : (hot ? 0xFF355963 : 0xFF314248));
                g.drawCenteredString(net.minecraft.client.Minecraft.getInstance().font,getMessage(),px+getWidth()/2,py+6,
                    !active ? 0xFF718589 : confirm ? 0xFF372618 : 0xFFEEE4CE);
            }
        });
    }
    private void page(int delta) {
        if (wait) return;
        wait = true;
        requestTicks = 80;
        Wire.send(new Wire.Action("ISSUES", state.id(), state.issuePage()+delta));
    }
    private void choose(String op) {
        Wire.send(new Wire.Action(op, state.id()));
        onClose();
    }

    @Override public void onClose() {
        Client.markProblems(state);
        minecraft.setScreen(parent);
    }
    @Override public void tick() {
        if (wait && --requestTicks <= 0) {
            wait = false;
            rebuildWidgets();
        }
    }
    @Override public boolean isPauseScreen() { return false; }

    @Override public boolean mouseScrolled(double x, double y, double dx, double dy) {
        scroll = Mth.clamp(scroll - (int)Math.signum(dy), 0, Math.max(0,entries()-rows));
        return true;
    }

    @Override public void renderBackground(GuiGraphics g, int mx, int my, float partial) {
        // Screen.render calls this before drawing the buttons. The panel, text and
        // items below must never be included in the vanilla full-screen blur.
    }

    @Override public void render(GuiGraphics g, int mx, int my, float partial) {
        g.fill(0,0,width,height,0xA30C1317);
        int end = top + 110 + rows*20;
        g.fill(left,top,left+w,end,0xFF332820);
        g.fill(left+1,top+1,left+w-1,end-1,0xFFB98347);
        g.fill(left+2,top+2,left+w-2,end-2,0xFF17222B);
        g.fill(left+3,top+3,left+w-3,top+26,0xFF3B3027);
        String title = shortfall() ? tr("材料不足","Missing materials") :
                state.issueCount() > 0 ? tr("需要重新摆放或设置","Reposition or configure") : tr("未能部署","Cannot place");
        String badge = shortfall() ? entries()+tr(" 种短缺"," missing types") :
                state.issueCount()>0 ? state.issueCount()+tr(" 处"," locations") : "";
        g.drawString(font,font.plainSubstrByWidth(title+"   ·   "+state.name(),w-30-font.width(badge)),left+9,top+11,0xFFFFCC76);
        g.drawString(font,badge,left+w-10-font.width(badge),top+11,0xFFF3E5BF);
        String message = shortfall() ? tr("本次未扣料。补齐后可在原投影重新确认。","Nothing charged. Restock and confirm the draft again.") :
                deciding() ? tr("继续将保留结构，并对列出的位置使用安全默认设置。","Continue with safe defaults at the listed positions.") :
                state.issueCount()>0 ? tr("手持打印枪时，本页位置会标黄 60 秒，请重新摆放或设置。","Hold the printer to see this page marked for 60 seconds.") : state.message();
        if (entries() == 0) g.drawWordWrap(font,Component.literal(message),left+10,top+32,w-18,0xFFE1F1F2);
        else g.drawString(font, font.plainSubstrByWidth(message,w-16),left+8,top+33,0xFFE1F1F2);
        for (int i=0; i<rows && i+scroll<entries(); i++) {
            int y = top+49+i*20;
            g.fill(left+6,y,left+w-6,y+19,i%2==0?0xFF243542:0xFF1D2C34);
            if (shortfall()) {
                var line = state.lines().get(i+scroll);
                g.renderItem(line.stack(),left+9,y+1);
                String name = (line.fluid().isEmpty() ? line.stack().getHoverName() : line.fluid().getHoverName()).getString();
                String count = tr("缺 ","Need ") + (line.needed()-line.count()) + (line.fluid().isEmpty() ? "" : " mB");
                g.drawString(font,font.plainSubstrByWidth(name,w-52-font.width(count)),left+30,y+6,0xFFF0F2F4);
                g.drawString(font,count,left+w-12-font.width(count),y+6,0xFFFFAE72);
            } else {
                var issue = state.problems().get(i+scroll);
                var id = ResourceLocation.tryParse(issue.block());
                String block = id == null ? issue.block() : BuiltInRegistries.BLOCK.getOptional(id)
                    .map(b -> b.getName().getString()).orElse(issue.block());
                String coordinates = issue.pos().toShortString();
                String count = " ×" + issue.groupCount();
                g.drawString(font,font.plainSubstrByWidth(block,Math.max(12,w/3-font.width(count)-1))+count,
                        left+10,y+6,0xFFF8DFAC);
                g.drawString(font,font.plainSubstrByWidth(issue.setting(),w-w/3-font.width(coordinates)-34),
                        left+w/3+12,y+6,0xFFFFAE72);
                g.drawString(font,coordinates,left+w-font.width(coordinates)-12,y+6,0xFFB2E3EB);
                if (mx >= left && mx < left+w && my >= y && my < y+20)
                    g.renderTooltip(font,Component.literal(block+count+" · "+issue.block()+" · "+issue.setting()),mx,my);
            }
        }
        if (entries()>rows || state.issueCount()>32) {
            int offset = state.issuePage()*32;
            int total = shortfall() ? state.lines().size() : state.issueCount();
            g.drawCenteredString(font,(offset+scroll+1)+"–"+(offset+Math.min(scroll+rows,entries()))+" / "+total,
                width/2,top+60+rows*20,0xFFA4C2CA);
        }
        super.render(g,mx,my,partial);
    }
}
