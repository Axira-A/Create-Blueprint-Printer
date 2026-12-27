package com.vitalink.printer.client;

import com.vitalink.printer.Wire;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import java.util.*;
import static com.vitalink.printer.client.Lang.tr;

/** Server-priced material list. Closing it never places or pays for a structure. */
final class MaterialScreen extends OrderScreen {
    private static Wire.State suspended;
    static void reset(){ suspended=null; }
    public static void resume(UUID id) {
        var state=suspended;
        suspended=null;
        var mc=Minecraft.getInstance();
        if(state!=null && state.id().equals(id) && Client.draft(id)!=null && mc.player!=null && mc.player.isAlive())
            mc.setScreen(new MaterialScreen(state));
    }
    private record Area(int x,int y,int w,int h,Runnable click) {
        boolean contains(double mx,double my){return mx>=x&&mx<x+w&&my>=y&&my<y+h;}
    }
    private final List<Area> buttons=new ArrayList<>();
    private final Wire.State order;
    private Wire.Quote page;
    private Wire.Row popup;
    private int revision,scroll,rows,waiting,group=-1;
    private String part="";
    private GuiGraphics gui;
    private int mx,my;
    private Component tooltip;
    private boolean choosing(){return page!=null && page.missing()<0;}
    MaterialScreen(Wire.State state){super(null,state);order=state;}
    @Override protected void init() {
        if(page==null) request("Q_READ",0);
    }
    private void request(String op,int arg) {
        if(waiting>0)return;
        waiting=100;
        buttons.clear();
        Wire.send(new Wire.Action(op,order.id(),part,new BlockPos(group,0,arg),Rotation.NONE,Mirror.NONE,revision));
    }
    private void back(){popup=null;request("Q_READ",0);}
    @Override public void onClose() {
        if(popup!=null){popup=null;buttons.clear();return;}
        if(choosing()){waiting=0;back();return;}
        minecraft.setScreen(null);
    }
    void update(Wire.Quote next) {
        if(!order.id().equals(next.id()))return;
        waiting=0;popup=null;scroll=0;
        revision=next.revision();
        page=next;
        buttons.clear();

    }
    @Override public void tick() {
        if(waiting>0)waiting--;
    }
    @Override public boolean mouseScrolled(double x,double y,double dx,double dy) {
        if(page==null || popup!=null || waiting>0)return true;
        int delta=dy>0?-1:1;
        if((scroll==0&&delta<0&&page.offset()>0) ||
           (scroll+rows>=page.rows().size()&&delta>0&&page.offset()+page.rows().size()<page.total()))
            go(delta);
        else scroll=Mth.clamp(scroll+delta,0,Math.max(0,page.rows().size()-rows));
        return true;
    }
    private void go(int delta){request(choosing()?"Q_LIST":"Q_READ",page.offset()/24+delta);}
    @Override public boolean mouseClicked(double x,double y,int button) {
        if(button==1){onClose();return true;}
        if(button!=0)return false;
        for(var area:buttons)if(area.contains(x,y)){area.click.run();return true;}
        return true;
    }
    private void center(String text,int x,int y,int color){gui.drawCenteredString(font,text,x,y,color);}
    private void btn(int x,int y,int w,int h,String name,boolean gold,Runnable action) {
        var area=new Area(x,y,w,h,action);
        boolean active=action!=null && waiting==0, hover=active&&area.contains(mx,my);
        int bg=!active?0xff243039:gold?(hover?0xffffde83:0xffedb945):(hover?0xff406675:0xff314753);
        gui.fill(x,y,x+w,y+h,hover?0xfffbe8bf:gold&&active?0xffad762b:0xff54707d);
        gui.fill(x+1,y+1,x+w-1,y+h-1,bg);
        center(font.plainSubstrByWidth(name,w-4),x+w/2,y+(h-8)/2,!active?0xff728588:gold?0xff392509:0xffebe4ce);
        if(active)buttons.add(area);
    }
    private String name(Wire.Line l,int block) {
        if(!l.fluid().isEmpty())return l.fluid().getHoverName().getString();
        if(!l.stack().isEmpty())return l.stack().getHoverName().getString();
        return block>=0?BuiltInRegistries.BLOCK.byId(block).getName().getString():tr("未设置","None");
    }
    private void item(Wire.Line l,int x,int y,int w,int block,String part) {
        if(!l.stack().isEmpty())gui.renderItem(l.stack(),x,y);
        else center("◇",x+8,y+5,0xffaccad3);
        String label=name(l,block);
        String units=l.fluid().isEmpty()?"":" mB";
        String amount=l.needed()!=0?l.count()+"/"+l.needed()+units:
            l.stack().isEmpty()?tr("未设置","None"):tr("共用","Shared");
        gui.drawString(font,font.plainSubstrByWidth(label,w-19),x+19,y,0xffebe7d5);
        gui.drawString(font,font.plainSubstrByWidth(amount,w-19),x+19,y+10,l.count()<l.needed()?0xffffb683:0xff8ae3bf);
        if(mx>=x&&mx<x+w&&my>=y&&my<y+20 && (mx<x+18 || font.width(label)>w-19 || !part.isBlank() || font.width(amount)>w-19))tooltip=Component.literal(label+"  "+amount+(part.isBlank()?"":"  ·  "+part));
    }
    private void pick(Wire.Row r,String selected) {
        group=r.group();part=selected;popup=null;request("Q_LIST",0);
    }
    private void row(Wire.Row r,int x,int y,int w) {
        int right=x+w;
        if(r.skin()!=null) {
            int half=(w-108)/2;
            item(r.body(),x+3,y+3,half,r.block(),"");
            item(r.skin(),x+half+4,y+3,half,-1,r.part());
        } else item(r.body(),x+3,y+3,w-109,r.block(),"");
        if(choosing()) {
            btn(right-54,y+3,50,18,tr("选用","Use"),true,()->request("Q_APPLY",r.block()));
            return;
        }
        boolean blocked=r.has(Wire.Row.RESTRICTED), enough=!blocked && r.body().count()>=r.body().needed();
        String lack=blocked?tr("无权限","Locked"):enough?tr("已备齐","Ready"):tr("缺 ","–")+(r.body().needed()-r.body().count());
        int sx=right-79;
        if(r.skin()!=null){
            center(lack,sx,y+3,enough?0xff8ae3bf:0xffffb878);
            if(r.skin().stack().isEmpty())center(tr("选材质","Skin"),sx,y+14,0xff9fc5d5);
            else if(r.skin().needed()==0)center(tr("共用","Shared"),sx,y+14,0xff9fc5d5);
            else if(r.skin().count()>=r.skin().needed())center(tr("已备齐","Ready"),sx,y+14,0xff8ae3bf);
            else center(tr("缺 ","–")+(r.skin().needed()-r.skin().count()),sx,y+14,0xffffb878);
        } else center(font.plainSubstrByWidth(lack,54),sx,y+9,enough?0xff8ae3bf:0xffffb878);
        if(r.has(Wire.Row.REPLACE))btn(right-49,y+3,46,18,tr("替换","Swap"),true,()->{
            if(r.has(Wire.Row.COPY)&&r.skin()!=null){popup=r;buttons.clear();}
            else pick(r,"");
        });
    }
    @Override public void render(GuiGraphics g,int mouseX,int mouseY,float partial){
        gui=g;mx=mouseX;my=mouseY;
        buttons.clear();tooltip=null;
        int w=Math.min(width-12,336);
        rows=Math.clamp((height-116)/25,2,10);
        if(page!=null)rows=Math.min(rows,Math.max(2,page.rows().size()));
        int h=rows*25+106,x=(width-w)/2,y=(height-h)/2,right=x+w,bottom=y+h;
        g.fill(0,0,width,height,0xa30c1317);
        g.fill(x,y,right,bottom,0xffc09152);
        g.fill(x+2,y+2,right-2,bottom-2,0xff17232b);
        g.fill(x+3,y+3,right-3,y+25,0xff3a3029);
        String title=choosing()?tr("选择替换材料","Select material"):tr("打印材料确认","Print materials");
        g.drawString(font,font.plainSubstrByWidth(title+"  ·  "+order.name(),w-104),x+9,y+10,0xffffce79);
        if(page!=null && !choosing())center(page.missing()==0?tr("材料齐全","Ready"):page.missing()+tr(" 项待补齐"," missing"),
            right-47,y+10,page.missing()==0?0xff8ae3bf:0xffeee2c9);
        String info=waiting>0?tr("正在核对库存…","Checking stock…"):page==null?tr("请刷新清单","Refresh list"):
            !page.message().isBlank()?page.message():choosing()?tr("可用数量 / 整行需要量","Available / entire row"):
            tr("持有 / 需要　·　确认前不扣料","Available / required · Unpaid");
        g.drawString(font,font.plainSubstrByWidth(info,w-22),x+8,y+32,0xffafdae1);
        if(mx>=x&&mx<right&&my>=y+26&&my<y+43)tooltip=Component.literal(info);
        if(page!=null)for(int i=0;i<rows && scroll+i<page.rows().size();i++){
            int yy=y+45+i*25;
            g.fill(x+6,yy,right-6,yy+24,i%2==0?0xff243541:0xff1e2c35);
            row(page.rows().get(scroll+i),x+6,yy,w-12);
        }
        int sy=bottom-56;
        if(page!=null && page.total()>0) {
            btn(x+7,sy,19,16,"<",false,page.offset()>0?()->go(-1):null);
            btn(x+103,sy,19,16,">",false,page.offset()+page.rows().size()<page.total()?()->go(1):null);
            center((page.offset()+scroll+1)+"–"+(page.offset()+Math.min(scroll+rows,page.rows().size()))+"/"+page.total(),x+65,sy+4,0xff9fc5d5);
        }
        if(!choosing()){
            btn(right-166,sy,45,16,tr("撤销","Undo"),false,page!=null&&page.undo()?()->request("Q_UNDO",0):null);
            btn(right-118,sy,57,16,tr("恢复原图","Reset"),false,page!=null&&page.edited()?()->request("Q_RESET",0):null);
        }
        btn(right-58,sy,51,16,tr("刷新","Reload"),false,()->request(choosing()?"Q_LIST":"Q_READ",0));
        if(!choosing())btn(x+7,bottom-32,108,23,tr("复制至剪切板","Clipboard"),false,page!=null&&page.missing()>0&&revision>0?()->{
            suspended=order;request("Q_CLIP",0);
        }:null);
        btn(right-168,bottom-32,63,23,tr("返回","Back"),false,this::onClose);
        var draft=Client.draft(order.id());
        boolean ready=page!=null&&page.missing()==0&&draft!=null&&draft.pendingVariant==null
                &&draft.blueprint.hash().equals(page.hash())&&!Wire.uploading();
        if(!choosing())btn(right-102,bottom-32,95,23,tr("确认打印","Print"),true,ready?()->{
            if(draft.submit())minecraft.setScreen(null);
        }:null);
        if(popup!=null){
            tooltip=null;buttons.clear();
            g.fill(0,0,width,height,0xb00c1317);
            int dx=width/2-86,dy=height/2-49;
            g.fill(dx,dy,dx+172,dy+98,0xffc09152);
            g.fill(dx+2,dy+2,dx+170,dy+96,0xff17232b);
            center(font.plainSubstrByWidth(name(popup.body(),popup.block())+" · "+popup.part(),154),width/2,dy+9,0xfff6d696);
            btn(dx+8,dy+23,156,21,tr("替换伪装方块","Change copycat block"),true,()->pick(popup,""));
            btn(dx+8,dy+47,156,21,tr("替换伪装材料","Change material"),true,()->pick(popup,popup.part()));
            btn(dx+8,dy+71,156,19,tr("返回","Back"),false,this::onClose);
        }
        if(tooltip!=null)g.renderTooltip(font,tooltip,mx,my);
        gui=null;
    }
}
