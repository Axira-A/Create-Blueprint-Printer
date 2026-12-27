package com.vitalink.printer;

import com.vitalink.printer.client.ClientDecode;
import com.vitalink.printer.client.library.PreviewDecoder;
import com.vitalink.printer.server.ServerJobs;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Mirror;
import net.minecraft.world.level.block.Rotation;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** All session maps are confined to their respective game threads, including in integrated worlds. */
public final class Wire {
    public static final UUID TARGET=new UUID(0,0);
    private static final int CHUNK=28672;
    public record Line(ItemStack stack,long count,long needed,FluidStack fluid){
        public Line(ItemStack stack,long count,long needed){this(stack,count,needed,FluidStack.EMPTY);}
    }
    public record Action(String op,UUID id,String hash,BlockPos anchor,Rotation rotation,Mirror mirror,int value,PhysicalPose pose) implements CustomPacketPayload {
        public Action(String op,UUID id,String hash,BlockPos anchor,Rotation rotation,Mirror mirror,int value) {
            this(op,id,hash,anchor,rotation,mirror,value,null);
        }
        public Action(String op,UUID id){this(op,id,0);}
        public Action(String op,UUID id,int value){this(op,id,value,0);}
        public Action(String op,UUID id,int value,int quantity){this(op,id,"",new BlockPos(quantity,0,0),Rotation.NONE,Mirror.NONE,value);}
        static final Type<Action> TYPE=new Type<>(Printer.id("action"));
        public Type<Action> type(){return TYPE;}
        private Action(RegistryFriendlyByteBuf b) {
            this(b.readUtf(24),b.readUUID(),b.readUtf(128),b.readBlockPos(),b.readEnum(Rotation.class),b.readEnum(Mirror.class),b.readInt(),readPose(b));
        }
        void write(RegistryFriendlyByteBuf b){
            b.writeUtf(op,24); b.writeUUID(id); b.writeUtf(trim(hash,128),128); b.writeBlockPos(anchor);
            b.writeEnum(rotation); b.writeEnum(mirror); b.writeInt(value); writePose(b,pose);
        }
    }
    public record Problem(String block, BlockPos pos, String setting, int groupCount) {
        public Problem(String block, BlockPos pos, String setting) { this(block,pos,setting,1); }
    }
    public record State(UUID id,String hash,String name,String dimension,BlockPos anchor,Rotation rotation,Mirror mirror,
                        Tier tier,String phase,int done,int total,String message,List<Line> lines,
                        boolean shared,String ownerName,int helpers,boolean assisting,
                        long remainingMillis,int cancelTicks,UUID request,int issueCount,int issuePage,
                        List<Problem> problems,PhysicalPose pose) implements CustomPacketPayload {
        public State(UUID id,String hash,String name,String dimension,BlockPos anchor,Rotation rotation,Mirror mirror,
                     Tier tier,String phase,int done,int total,String message,List<Line> lines,
                     boolean shared,String ownerName,int helpers,boolean assisting,long remainingMillis,int cancelTicks,
                     UUID request,int issueCount,int issuePage,List<Problem> problems) {
            this(id,hash,name,dimension,anchor,rotation,mirror,tier,phase,done,total,message,lines,shared,ownerName,helpers,
                assisting,remainingMillis,cancelTicks,request,issueCount,issuePage,problems,null);
        }
        public State(UUID id,String hash,String name,String dimension,BlockPos anchor,Rotation rotation,Mirror mirror,
                     Tier tier,String phase,int done,int total,String message,List<Line> lines,
                     boolean shared,String ownerName,int helpers,boolean assisting){
            this(id,hash,name,dimension,anchor,rotation,mirror,tier,phase,done,total,message,lines,shared,ownerName,helpers,
                assisting,-1,0,id,0,0,List.of());
        }
        public State(UUID id,String hash,String name,String dimension,BlockPos anchor,Rotation rotation,Mirror mirror,
                     Tier tier,String phase,int done,int total,String message,List<Line> lines){
            this(id,hash,name,dimension,anchor,rotation,mirror,tier,phase,done,total,message,lines,false,"",0,false);
        }
        static final Type<State> TYPE=new Type<>(Printer.id("state"));
        public Type<State> type(){return TYPE;}
        private State(RegistryFriendlyByteBuf b){
            this(b.readUUID(),b.readUtf(64),b.readUtf(100),b.readUtf(256),b.readBlockPos(),b.readEnum(Rotation.class),
                b.readEnum(Mirror.class),b.readEnum(Tier.class),b.readUtf(32),b.readInt(),b.readInt(),b.readUtf(512),readLines(b),
                b.readBoolean(),b.readUtf(64),b.readVarInt(),b.readBoolean(),
                b.readLong(),b.readUnsignedByte(),b.readUUID(),b.readVarInt(),b.readVarInt(),readProblems(b),readPose(b));
        }
        static List<Problem> readProblems(RegistryFriendlyByteBuf b) {
            int n=b.readUnsignedByte();
            if (n > 32) throw new IllegalArgumentException("Oversized issue page");
            List<Problem> values=new ArrayList<>(n);
            for(int i=0;i<n;i++) values.add(new Problem(b.readUtf(256),b.readBlockPos(),b.readUtf(384),b.readVarInt()));
            return List.copyOf(values);
        }
        static List<Line> readLines(RegistryFriendlyByteBuf b){
            int n=b.readUnsignedShort();
            if(n>256)throw new IllegalArgumentException("Oversized list");
            List<Line> lines=new ArrayList<>(n);
            for(int i=0;i<n;i++)lines.add(new Line(ItemStack.OPTIONAL_STREAM_CODEC.decode(b),b.readLong(),b.readLong(),FluidStack.OPTIONAL_STREAM_CODEC.decode(b)));
            return lines;
        }
        void write(RegistryFriendlyByteBuf b){
            b.writeUUID(id); b.writeUtf(hash,64); b.writeUtf(trim(name,100),100); b.writeUtf(dimension,256); b.writeBlockPos(anchor);
            b.writeEnum(rotation); b.writeEnum(mirror); b.writeEnum(tier); b.writeUtf(phase,32); b.writeInt(done); b.writeInt(total);
            b.writeUtf(trim(message,512),512);
            int n=Math.min(256,lines.size()); b.writeShort(n);
            for(int i=0;i<n;i++){
                Line l=lines.get(i);
                ItemStack.OPTIONAL_STREAM_CODEC.encode(b,l.stack); b.writeLong(l.count); b.writeLong(l.needed);
                FluidStack.OPTIONAL_STREAM_CODEC.encode(b,l.fluid);
            }
            b.writeBoolean(shared); b.writeUtf(trim(ownerName,64),64); b.writeVarInt(helpers); b.writeBoolean(assisting);
            b.writeLong(remainingMillis); b.writeByte(cancelTicks); b.writeUUID(request);
            b.writeVarInt(issueCount); b.writeVarInt(issuePage); b.writeByte(Math.min(32,problems.size()));
            for(int i=0;i<Math.min(32,problems.size());i++){
                var issue=problems.get(i);
                b.writeUtf(trim(issue.block,256),256); b.writeBlockPos(issue.pos); b.writeUtf(trim(issue.setting,384),384); b.writeVarInt(issue.groupCount);
            }
            writePose(b,pose);
        }
    }
    private static PhysicalPose readPose(RegistryFriendlyByteBuf b) {
        if (!b.readBoolean()) return null;
        double x=b.readDouble(), y=b.readDouble(), z=b.readDouble(), a=b.readDouble(), c=b.readDouble(), d=b.readDouble(), w=b.readDouble();
        if (!(Math.abs(x)<=30000000 && Math.abs(y)<=4096 && Math.abs(z)<=30000000
                && Math.abs(a*a+c*c+d*d+w*w-1)<1e-5)) throw new IllegalArgumentException("Invalid physical pose");
        return new PhysicalPose(x,y,z,a,c,d,w);
    }
    private static void writePose(RegistryFriendlyByteBuf b,PhysicalPose pose) {
        b.writeBoolean(pose!=null);
        if(pose==null) return;
        b.writeDouble(pose.x()).writeDouble(pose.y()).writeDouble(pose.z());
        b.writeDouble(pose.qx()).writeDouble(pose.qy()).writeDouble(pose.qz()).writeDouble(pose.qw());
    }

    /** Short-lived, owner-only quote. Page rows identify server groups, never client-supplied item NBT. */
    public record Row(int group, int block, int flags, String part, Line body, Line skin) {
        public static final int REPLACE=1,COPY=2,RESTRICTED=4;
        public boolean has(int flag) {return (flags&flag)!=0;}
    }
    public record Quote(UUID id,int revision,String hash,int offset,int total,int missing,
                        boolean edited,boolean undo,String message,List<Row> rows) implements CustomPacketPayload {
        static final Type<Quote> TYPE=new Type<>(Printer.id("quotation"));
        public Type<Quote> type(){return TYPE;}
        private Quote(RegistryFriendlyByteBuf b) {
            this(b.readUUID(),b.readInt(),b.readUtf(64),b.readVarInt(),b.readVarInt(),b.readVarInt(),
                b.readBoolean(),b.readBoolean(),b.readUtf(256),readRows(b));
        }
        private static List<Row> readRows(RegistryFriendlyByteBuf b) {
            int n=b.readUnsignedByte();
            if(n>32)throw new IllegalArgumentException("Invalid page");
            List<Row> rows=new ArrayList<>(n);
            for(int i=0;i<n;i++) rows.add(new Row(b.readInt(),b.readInt(),b.readUnsignedByte(),b.readUtf(128),
                line(b),b.readBoolean()?line(b):null));
            return List.copyOf(rows);
        }
        private static Line line(RegistryFriendlyByteBuf b) {
            return new Line(ItemStack.OPTIONAL_STREAM_CODEC.decode(b),b.readLong(),b.readLong(),FluidStack.OPTIONAL_STREAM_CODEC.decode(b));
        }
        private void line(RegistryFriendlyByteBuf b,Line line) {
            ItemStack.OPTIONAL_STREAM_CODEC.encode(b,line.stack);
            b.writeLong(line.count);b.writeLong(line.needed);
            FluidStack.OPTIONAL_STREAM_CODEC.encode(b,line.fluid);
        }
        void write(RegistryFriendlyByteBuf b) {
            b.writeUUID(id);b.writeInt(revision);b.writeUtf(hash,64);b.writeVarInt(offset);b.writeVarInt(total);b.writeVarInt(missing);
            b.writeBoolean(edited);b.writeBoolean(undo);b.writeUtf(trim(message,256),256);b.writeByte(rows.size());
            for(var row:rows) {
                b.writeInt(row.group);b.writeInt(row.block);b.writeByte(row.flags);b.writeUtf(trim(row.part,128),128);
                line(b,row.body);b.writeBoolean(row.skin!=null);if(row.skin!=null)line(b,row.skin);
            }
        }
    }
    private record Part(String hash,String name,int total,int offset,byte[] bytes) implements CustomPacketPayload {
        static final Type<Part> TYPE=new Type<>(Printer.id("part"));
        public Type<Part> type(){return TYPE;}
        private Part(RegistryFriendlyByteBuf b){this(b.readUtf(64),b.readUtf(100),b.readInt(),b.readInt(),b.readByteArray(CHUNK));}
        void write(RegistryFriendlyByteBuf b){
            b.writeUtf(hash,64); b.writeUtf(trim(name,100),100); b.writeInt(total);b.writeInt(offset);b.writeByteArray(bytes);
        }
    }
    static Consumer<State> onState;
    static Consumer<Blueprint> onBlueprint;
    public static void register(RegisterPayloadHandlersEvent event){
        var r=event.registrar("4");
        r.playToClient(Quote.TYPE,StreamCodec.ofMember(Quote::write,Quote::new),
            (q,c)->com.vitalink.printer.client.OrderScreen.receive(q));
        r.playToServer(Action.TYPE, StreamCodec.ofMember(Action::write,Action::new),(a,c)->handle((ServerPlayer)c.player(),a));
        r.playToClient(State.TYPE, StreamCodec.ofMember(State::write,State::new),(s,c)->receiveState(s));
        r.playBidirectional(Part.TYPE,StreamCodec.ofMember(Part::write,Part::new),(p,c)->{
            if(c.player() instanceof ServerPlayer sp)accept(sp,p);else receive(p);
        });
    }
    private static String trim(String s,int n){return s==null?"":s.substring(0,Math.min(s.length(),n));}
    public static void send(Action action){PacketDistributor.sendToServer(action);}
    public static void send(ServerPlayer player,State state){PacketDistributor.sendToPlayer(player,state);}
    public static final ThreadPoolExecutor WORK=new ThreadPoolExecutor(2,2,60,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(12),Thread.ofPlatform().daemon().name("Blueprint reader-",1).factory());
    private static final UploadBuffer.Budget UPLOADS = new UploadBuffer.Budget(64L << 20);

    private static class Out {
        final String hash, name;
        final byte[] raw;
        int offset;
        UUID job;
        Out(Blueprint b,UUID id){this(b);job=id;}
        Out(Blueprint b){hash=b.hash();name=b.name();raw=b.bytes();}
        boolean pump(Consumer<Part> to){
            for(int n=0;n<3&&offset<raw.length;n++){
                int end=Math.min(offset+CHUNK,raw.length);
                to.accept(new Part(hash,name,raw.length,offset,Arrays.copyOfRange(raw,offset,end)));
                offset=end;
            }
            return offset>=raw.length;
        }
    }
    private static final class Session {
        int tick,actions,started=-200,window,reads;
        Action position;
        UploadBuffer incoming;
        int lastPart;
        boolean busy;

        void release() {
            if (incoming != null) incoming.close();
            incoming = null;
            busy = false;
        }

        final Deque<Out> queue=new ArrayDeque<>();
        final Map<String,String> known=new LinkedHashMap<>();
    }
    private static final Map<UUID,Session> sessions=new HashMap<>();
    private static final Map<String,Blueprint> cache=new LinkedHashMap<>(32,.75f,true);
    private static long cost(Blueprint b){return b.bytes().length+96L*b.cells().size();}
    private static void cache(Blueprint b){
        cache.put(b.hash(),b);
        while(cache.values().stream().mapToLong(Wire::cost).sum()>(96L<<20))cache.remove(cache.keySet().iterator().next());
    }
    private static void handle(ServerPlayer p,Action a) {
        Session s=sessions.computeIfAbsent(p.getUUID(),k->new Session());
        int now=p.getServer().getTickCount();
        if(now!=s.tick){s.tick=now;s.actions=0;}
        if(++s.actions>12||!p.isAlive())return;
        if(now-s.window>=20){s.window=now;s.reads=0;}
        if(!a.op.equals("STOP")&&!a.op.equals("HOLD")&&++s.reads>32)return;
        if(a.op.equals("POSITION")){
            if ((s.busy || s.incoming != null) && s.position != null && a.id.equals(s.position.id)) return;
            if (ServerJobs.replay(p, a)) return;
            if(s.busy || now-s.started<12 || Tier.held(p)==null || !a.hash.matches("[0-9a-f]{64}")) {
                ServerJobs.rejectPlacement(p,a,"蓝图正在传输或请求过快，请稍后重试");
                return;
            }
            if (s.incoming != null) {
                s.release();
                ServerJobs.rejectPlacement(p, s.position, "旧的上传已被新请求取代");
            }
            s.lastPart=s.started=now;
            Blueprint bp=s.known.containsKey(a.hash)?cache.get(a.hash):null;
            if(bp!=null){
                ServerJobs.position(p,a,new Blueprint(bp.hash(),s.known.get(a.hash),bp.size(),bp.cells(),bp.bytes(),bp.physical()));
                return;
            }
            s.position=a; s.incoming=new UploadBuffer(UPLOADS,a.hash,CHUNK);
            PacketDistributor.sendToPlayer(p,new Part(a.hash,"",0,0,new byte[0]));
        } else if(a.op.equals("FETCH")){
            if(a.hash.length()!=64)return;
            Blueprint b=ServerJobs.blueprint(p,a.id);
            if(b==null || !a.hash.equals(b.hash()) || s.queue.size()>=6) {
                unavailable(p,a.hash);
            } else if(s.queue.stream().noneMatch(x->x.hash.equals(b.hash()))) {
                s.queue.add(new Out(b,a.id));
            }
        } else ServerJobs.handle(p,a);
    }
    private static void unavailable(ServerPlayer p,String hash) {
        // A newer edit or a team change invalidated this version mid-transfer.
        PacketDistributor.sendToPlayer(p,new Part(hash,"",-1,0,new byte[0]));
    }
    private static void accept(ServerPlayer p,Part part) {
        Session s=sessions.get(p.getUUID());
        if(s==null||s.incoming==null||s.busy)return;
        MinecraftServer server=p.getServer();
        try {
            byte[] bytes=s.incoming.append(part.hash,part.total,part.offset,part.bytes);
            s.lastPart=server.getTickCount();
            if(bytes==null)return;
            Action placement=s.position; s.busy=true;
            WORK.execute(()->{
                try{
                    Blueprint b=Blueprint.read(part.name,bytes);
                    if(!b.hash().equals(part.hash))throw new IOException("Hash mismatch");
                    server.execute(()->{
                        s.release();
                        if(server.getPlayerList().getPlayer(p.getUUID())!=p||s!=sessions.get(p.getUUID()))return;
                        if(s.known.size()>=64)s.known.remove(s.known.keySet().iterator().next());
                        s.known.put(b.hash(),b.name());cache(b);
                        ServerJobs.position(p,placement,b);
                    });
                }catch(Exception ex){
                    server.execute(()->{
                        s.release();
                        if(server.getPlayerList().getPlayer(p.getUUID())==p && s==sessions.get(p.getUUID()))
                            ServerJobs.rejectPlacement(p, placement, Objects.toString(ex.getMessage(),"文件不可用"));
                    });
                }
            });
        } catch(IOException|RejectedExecutionException e) {
            s.release();
            ServerJobs.rejectPlacement(p,s.position,"蓝图上传失败，请稍后重试");
        }
    }
    public static void tick(MinecraftServer server){
        sessions.entrySet().removeIf(entry->{
            ServerPlayer p=server.getPlayerList().getPlayer(entry.getKey());
            Session s=entry.getValue();
            if(p==null) {
                s.release();
                return true;
            }
            if(!s.busy && s.incoming!=null && server.getTickCount()-s.lastPart>600) {
                s.release();
                ServerJobs.rejectPlacement(p,s.position,"蓝图上传超时，请重新确认");
            }
            if(!s.queue.isEmpty()) {
                Out out=s.queue.peek();
                Blueprint current=ServerJobs.blueprint(p,out.job);
                if(current==null || !out.hash.equals(current.hash())) {
                    s.queue.remove();
                    unavailable(p,out.hash);
                } else if(out.pump(part->PacketDistributor.sendToPlayer(p,part)))s.queue.remove();
            }
            return false;
        });
    }
    static void stop(){
        sessions.values().forEach(Session::release);
        sessions.clear();
        cache.clear();
    }

    // The client owns one upload and one requested download. Closing the world drops the
    // owning Future instead of leaving a callback with a decoded blueprint in a static queue.
    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(30);
    private static Action pending;
    private static Out upload;
    private static long uploadDeadline;
    private static Download download;

    private static final class Download {
        final String hash;
        String name;
        byte[] data;
        int offset;
        long deadline = System.nanoTime() + TIMEOUT;
        FutureTask<Blueprint> result;

        Download(String hash) { this.hash = hash; }

        boolean add(Part part) {
            if (part.offset != offset || part.total <= 0 || part.total > Blueprint.MAX_BYTES ||
                part.bytes.length != Math.min(CHUNK, part.total - offset)) return false;
            if (data == null) {
                data = new byte[part.total];
                name = part.name;
            } else if (data.length != part.total) return false;
            System.arraycopy(part.bytes, 0, data, offset, part.bytes.length);
            offset += part.bytes.length;
            deadline = System.nanoTime() + TIMEOUT;
            return true;
        }

        void decode() {
            result = new FutureTask<>(() -> {
                try (var permit = ClientDecode.acquire()) {
                    if (ClientDecode.lowMemory()) return null;
                    Blueprint b = PreviewDecoder.decode(name, data, Thread.currentThread()::isInterrupted);
                    return hash.equals(b.hash()) ? b : null;
                }
            });
            WORK.execute(result);
        }
    }

    public static int clientTransfers() {
        return (upload != null ? 1 : 0) + (download != null ? 1 : 0);
    }

    public static String downloading() {
        return download == null ? null : download.hash;
    }

    public static boolean fetch(State state) {
        return fetch(state.id(),state.hash());
    }
    public static boolean fetch(UUID id,String hash) {
        if (download != null || hash.isEmpty()) return false;
        download = new Download(hash);
        send(new Action("FETCH",id,hash,BlockPos.ZERO,Rotation.NONE,Mirror.NONE,0));
        return true;
    }

    public static boolean uploading() { return upload != null; }
    public static void upload(Blueprint b,Action placement){
        pending=placement;
        upload=new Out(b);
        uploadDeadline = System.nanoTime() + TIMEOUT;
        send(placement);
    }

    private static void receiveState(State state) {
        // A cache hit on the server returns the placement directly, without a Part request.
        if (pending != null && pending.id.equals(state.request) && !state.shared) {
            pending = null;
            upload = null;
        }
        onState.accept(state);
    }

    public static void clientTick() { clientTick(true); }

    public static void clientTick(boolean allowDecode) {
        long now = System.nanoTime();
        if (upload != null) {
            if (now - uploadDeadline >= 0) {
                pending = null;
                upload = null;
            } else if (pending == null && upload.pump(PacketDistributor::sendToServer)) upload = null;
        }
        Download current = download;
        if (current == null) return;
        if (now - current.deadline >= 0) {
            cancelDownload();
            return;
        }
        if (current.result == null) {
            if (allowDecode && current.data != null && current.offset == current.data.length) {
                try {
                    current.decode();
                } catch (RejectedExecutionException busy) {
                    download = null;
                }
            }
        } else if (current.result.isDone()) {
            download = null;
            try {
                Blueprint b = current.result.get();
                if (b != null) onBlueprint.accept(b);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof Error error) throw error;
                // A failed transfer will be retried by the client after its cooldown.
            }
        }
    }

    private static void cancelDownload() {
        if (download != null && download.result != null) {
            download.result.cancel(true);
            WORK.remove(download.result);
        }
        download = null;
    }

    public static void resetClient() {
        pending = null;
        upload = null;
        cancelDownload();
    }

    private static void receive(Part p){
        if(p.total==-1) {
            if(download!=null && download.hash.equals(p.hash))cancelDownload();
            return;
        }
        if(p.total==0) {
            if(pending!=null&&pending.hash().equals(p.hash)) pending = null;
            return;
        }
        if (download == null || download.result != null || !download.hash.equals(p.hash)) return;
        if (!download.add(p)) download = null;
    }
}
