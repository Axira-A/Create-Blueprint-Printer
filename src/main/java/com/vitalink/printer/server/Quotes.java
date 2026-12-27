package com.vitalink.printer.server;

import com.vitalink.printer.*;
import com.vitalink.printer.Wire.Line;
import com.vitalink.printer.Wire.Row;
import com.vitalink.printer.server.Materials.Bag;
import com.vitalink.printer.server.Materials.Key;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.*;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.*;

/** A quote owns no inventory, escrows or world reference. Only an independent POSITION can pay. */
public final class Quotes {
    private Quotes() {}
    private static final int PAGE=24;
    private static final Map<UUID,Session> sessions=new LinkedHashMap<>(16,.75f,true);
    private record Version(Blueprint blueprint,Bag need) {}
    private static final class Session {
        final UUID owner;
        final String dimension;
        final Version original;
        Version current,previous;
        List<Replacements.Group> groups;
        int revision=1,last;
        boolean writing;
        Session(Job job,ServerPlayer player) {
            owner=job.owner;
            dimension=job.dimension.location().toString();
            Bag bill=new Bag();
            bill.putAll(job.plan.need);
            current=original=new Version(job.original,bill);
            last=player.getServer().getTickCount();
        }
        List<Replacements.Group> groups(ServerPlayer player) {
            if(groups==null) groups=Replacements.groups(current.blueprint,player.serverLevel());
            return groups;
        }
        long weight() {
            long n=0;
            for(Version v:new Version[]{original,current==original?null:current,previous==original?null:previous})
                if(v!=null)n+=v.blueprint.bytes().length+104L*v.blueprint.cells().size()+160L*v.need.size();
            return n;
        }
        void change(Version next, List<Replacements.Group> nextGroups) {
            revision++;
            previous=current;
            current=next;
            groups=nextGroups;
        }
    }

    static void clear(){sessions.clear();}
    static void trim(MinecraftServer server) {
        int now=server.getTickCount();
        sessions.values().removeIf(q->now-q.last>12000 || server.getPlayerList().getPlayer(q.owner)==null);
        limit();
    }
    private static void limit() {
        long used=sessions.values().stream().mapToLong(Session::weight).sum();
        var it=sessions.values().iterator();
        while(sessions.size()>1 && (used>160L<<20 || sessions.size()>64)) {used-=it.next().weight();it.remove();}
    }
    static void retain(Job job,ServerPlayer player) {
        sessions.put(job.id,new Session(job,player));
        limit();
    }
    private static boolean privileged(ServerPlayer p){return p.isCreative() || p.hasPermissions(2);}
    static boolean restricted(Job job,ServerPlayer player) {
        if(privileged(player))return false;
        for(var cell:job.original.cells()) if(Replacements.restricted(cell.state().getBlock())) {
            retain(job,player);
            job.shortfall=missing(player,job.id);
            return true;
        }
        return false;
    }
    private static Session session(ServerPlayer p,UUID id) {
        var q=sessions.get(id);
        if(q==null || !q.owner.equals(p.getUUID()) || !q.dimension.equals(p.level().dimension().location().toString())
                || !p.isAlive() || p.isSpectator()) return null;
        q.last=p.getServer().getTickCount();
        return q;
    }
    static Blueprint preview(ServerPlayer player,UUID id) {
        Session q=session(player,id);
        return q==null?null:q.current.blueprint;
    }
    public static List<Line> missing(ServerPlayer player,UUID id) {
        Session q=session(player,id);
        if(q==null)return List.of();
        Bag need=q.current.need;
        return need.lines(Order.availability(ServerJobs.current(),player,need)).stream()
            .filter(line->line.needed()>line.count()).toList();
    }

    // The same physical item may fund several combinations or non-replaceable accessories.
    // Partition each quantity once, while the actual receipt always uses the aggregate key.
    private static Line consume(Bag need,Bag have,Block b,int count) {
        if(b.asItem()==Items.AIR)return new Line(ItemStack.EMPTY,0,0);
        var k=new Key(b.asItem().getDefaultInstance());
        long n=Math.min(need.count(k),count), amount=Math.min(have.count(k),n);
        need.add(k,-n); have.add(k,-amount);
        return new Line(k.sample(),amount,n);
    }
    private static int blockId(Block b){return BuiltInRegistries.BLOCK.getId(b);}
    private static boolean shortOf(Line l){return l!=null && l.count()<l.needed();}
    private static boolean issue(Row r){return r.has(Row.RESTRICTED)||shortOf(r.body())||shortOf(r.skin());}
    private record Report(List<Row> rows,int missing) {}
    private static Report rows(ServerPlayer p,Session q) {
        Bag need=new Bag();need.putAll(q.current.need);
        Bag have=Order.availability(ServerJobs.current(),p,need);
        // Several multipart rows can describe the same paid frame or material.
        Set<Key> shortKeys=new HashSet<>();
        need.forEach((key,required)->{if(have.count(key)<required)shortKeys.add(key);});
        int noItem=0;
        List<Row> result=new ArrayList<>();
        var groups=q.groups(p);
        for(int i=0;i<groups.size();i++) {
            var g=groups.get(i);
            boolean blocked=Replacements.restricted(g.body())&&!privileged(p);
            if(!g.replaceable()&&!g.copycat()&&!blocked)continue;
            if(blocked) {
                if(g.body().asItem()==Items.AIR)noItem++;
                else shortKeys.add(new Key(g.body().asItem().getDefaultInstance()));
            }
            int flags=(g.replaceable()||!g.skins().isEmpty()?Row.REPLACE:0)|(g.copycat()?Row.COPY:0)|(blocked?Row.RESTRICTED:0);
            Line body=consume(need,have,g.body(),g.count());
            if(body.needed()==0&&!blocked&&!g.copycat())continue;
            if(g.skins().isEmpty())result.add(new Row(i,blockId(g.body()),flags,"",body,null));
            for(var skin:g.skins()) {
                Line mat=consume(need,have,skin.block(),skin.count());
                result.add(new Row(i,blockId(g.body()),flags,skin.part(),body,mat));
            }
        }
        for(Line line:need.lines(have))result.add(new Row(-1,-1,0,"",line,null));
        result.sort(Comparator.comparing(r->!issue(r)));
        return new Report(result,shortKeys.size()+noItem);
    }

    private static void addCandidate(Map<Block,Long> counts,ItemStack stack,long count) {
        if(count<=0 || !(stack.getItem() instanceof BlockItem bi) || bi.getBlock().asItem()!=bi
            || !ItemStack.isSameItemSameComponents(stack,bi.getDefaultInstance())) return;
        counts.merge(bi.getBlock(),count,Long::sum);
    }
    static List<Row> candidates(ServerPlayer p,UUID id,int index,String part) {
        Session q=session(p,id);
        return q==null?List.of():candidates(p,q,index,part,null);
    }
    private static List<Row> candidates(ServerPlayer p,Session q,int index,String part,Block only) {
        var g=q.groups(p).get(index);
        if(!part.isEmpty()&&g.skins().stream().noneMatch(s->s.part().equals(part)))
            throw new IllegalArgumentException("材质部件不存在");
        var account=ServerJobs.current().account(p.getUUID());
        Map<Block,Long> stock=new LinkedHashMap<>();
        var supply=new Supplies(account,p);
        for(int source=0;source<supply.sources.size();source++){
            var h=supply.sources.get(source);
            for(int i=0;i<h.getSlots();i++){
                ItemStack stack=h.getStackInSlot(i);
                if(!(stack.getItem() instanceof BlockItem bi) || only!=null && bi.getBlock()!=only)continue;
                addCandidate(stock,stack,supply.extractable(source,i,stack,stack.getCount()));
            }
        }
        boolean network=account.source!=1 && !account.quarantine && Materials.networkId(p)>=0;
        if(network) {
            if(only==null) Materials.networkItems(p,stack->{
                if(stack.getItem() instanceof BlockItem bi)stock.putIfAbsent(bi.getBlock(),0L);
            });
            else stock.putIfAbsent(only,0L);
        }
        List<Row> choices=new ArrayList<>();
        for(var entry:stock.entrySet()) {
            Block b=entry.getKey();
            if(b.asItem()==Items.AIR || Replacements.restricted(b)&&!privileged(p)
                    || !Replacements.candidate(p.level(),g,part,b))continue;
            int cost=Replacements.cost(g,part,b);
            var k=new Key(b.asItem().getDefaultInstance());
            long reserve=Math.max(0,q.current.need.count(k)-Replacements.previousCost(g,part,b));
            long free=entry.getValue()-reserve;
            if(network)free+=Materials.simulate(p,k,Math.max(0,cost-free));
            if(cost<1 || free<cost)continue;
            choices.add(new Row(index,blockId(b),0,part,new Line(k.sample(),free,cost),null));
        }
        return choices;
    }
    private static void bill(Bag total,Block b,long count) {
        if(count>0 && b.asItem()!=Items.AIR)total.add(new Key(b.asItem().getDefaultInstance()),count);
    }
    private static Bag subtotal(List<Replacements.Group> groups){
        Bag out=new Bag();
        for(var g:groups) if(g.replaceable()||g.copycat()||Replacements.restricted(g.body())) {
            bill(out,g.body(),g.count());
            for(var m:g.skins())bill(out,m.block(),m.count());
        }
        return out;
    }
    private static void replace(ServerPlayer p,UUID id,Session q,int index,String part,int target) {
        Block b=BuiltInRegistries.BLOCK.byId(target);
        if(b==null || blockId(b)!=target || b==Blocks.AIR || candidates(p,q,index,part,b).isEmpty())
            throw new IllegalArgumentException("库存或材料已变化，请重新选择");
        var old=q.groups(p);
        var task=Replacements.prepare(p.level(),q.current.blueprint,old.get(index),part,b,null);
        var server=p.getServer();
        var future=java.util.concurrent.CompletableFuture.supplyAsync(()->{
            try { return task.call(); }
            catch(Exception e){throw new java.util.concurrent.CompletionException(e);}
        },Wire.WORK);
        q.writing=true;
        future.whenCompleteAsync((changed,error)->{
            q.writing=false;
            if(server.getPlayerList().getPlayer(q.owner)!=p || session(p,id)!=q)return;
            String message="";
            try {
                if(error!=null)throw new IllegalArgumentException(Objects.toString(error.getCause()==null?
                    error.getMessage():error.getCause().getMessage(),"无法保存替换"));
                commitVariant(p,q,old,changed);
            } catch(RuntimeException|LinkageError failure) {
                message=Objects.toString(failure.getMessage(),"无法应用替换");
            }
            report(p,id,q,0,message);
        },server);
    }
    private static void commitVariant(ServerPlayer p,Session q,List<Replacements.Group> old,Blueprint changed){
        var next=Replacements.groups(changed,p.level());
        Bag amount=new Bag();
        amount.putAll(q.current.need);
        Bag removed=subtotal(old);
        removed.forEach((key,n)->amount.add(key,-Math.min(n,amount.count(key))));
        amount.mergeAll(subtotal(next),1);
        q.change(new Version(changed,amount),next);
        limit();
    }
    private static void send(ServerPlayer p, UUID id,Session q,List<Row> all,int page,int missing,String message) {
        int offset=Math.clamp(page,0,Math.max(0,all.size()-1)/PAGE)*PAGE;
        var rows=all.subList(offset,Math.min(all.size(),offset+PAGE));
        PacketDistributor.sendToPlayer(p,new Wire.Quote(id,q==null?0:q.revision,q==null?"":q.current.blueprint.hash(),
            offset,all.size(),missing,q!=null&&q.original!=q.current,q!=null&&q.previous!=null,message,List.copyOf(rows)));
    }
    static void handle(ServerPlayer p,Wire.Action a) {
        Session q=session(p,a.id());
        if(q==null){send(p,a.id(),null,List.of(),0,1,"清单已过期，请回到投影重新确认");return;}
        int group=a.anchor().getX(), target=a.anchor().getZ();
        if(q.writing)return;
        String message="";
        try {
            if(a.value()!=q.revision&&!a.op().equals("Q_READ"))throw new IllegalArgumentException("材料清单已更新");
            switch(a.op()) {
                case "Q_LIST" -> {
                    var list=candidates(p,a.id(),group,a.hash());
                    send(p,a.id(),q,list,target,-1,list.isEmpty()?"没有数量足够的兼容材料":"");
                    return;
                }
                case "Q_CLIP" -> {
                    ClipboardMenu.open(p,a.id());
                    if(p.containerMenu!=p.inventoryMenu)return;
                }
                case "Q_RESET" -> { if(q.current!=q.original)q.change(q.original,null); }
                case "Q_UNDO" -> { if(q.previous!=null)q.change(q.previous,null); }
                case "Q_APPLY" -> {replace(p,a.id(),q,group,a.hash(),target);return;}
                case "Q_READ" -> {}
                default -> {return;}
            }
        } catch(RuntimeException|LinkageError ex) {
            message=Objects.toString(ex.getMessage(),"替换失败，请重新选择");
        }
        report(p,a.id(),q,a.op().equals("Q_READ")?target:0,message);
    }
    private static void report(ServerPlayer p,UUID id,Session q,int page,String message) {
        try {
            Report view=rows(p,q);
            send(p,id,q,view.rows(),page,view.missing(),message);
        } catch(RuntimeException|LinkageError error) {
            send(p,id,null,List.of(),0,1,"无法读取材料清单，请重新部署");
            JobBook.LOG.error("Could not prepare materials for {}",id,error);
        }
    }
}
