package com.vitalink.printer.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.vitalink.printer.Blueprint;
import com.vitalink.printer.CopycatSkins;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.neoforge.client.extensions.common.IClientFluidTypeExtensions;

/** A read-only local block view. Never creates/ticks block entities or consults the live level for geometry. */
final class HologramMesh implements BlockGetter, AutoCloseable {
    private static final Direction[] FACES = Direction.values();
    private static final int STRIDE = DefaultVertexFormat.BLOCK.getVertexSize() / 4;
    // ByteBufferBuilder grows geometrically. Bound the CPU-side staging buffer before
    // vertices are appended, even for sections full of very detailed modded blocks.
    private static final int MAX_QUADS = (2 << 20) / (4 * DefaultVertexFormat.POSITION_TEX_COLOR.getVertexSize());
    private static final BlockState PROXY = Blocks.SMOOTH_STONE.defaultBlockState();
    private static final int FAR = Integer.getInteger("blueprintPrinter.lodDistance", 96);
    private static final long LIMIT = Math.clamp(Integer.getInteger("blueprintPrinter.vboMiB", 64), 16, 512) * 1048576L;
    // Preserve room for coarse sections when the visible detail layers fill the cache.
    private static final long DETAIL_LIMIT = LIMIT - LIMIT / 4;
    // One GPU budget across all previews, including old rotations and inactive jobs.
    private static final Map<Layer, Integer> RESIDENT = new LinkedHashMap<>(128, .75f, true);
    private static long bytes, frame;
    static long uploadCount;
    private static long deadline;
    private static int uploads;
    private static boolean lowMemory;

    static long residentBytes() { return bytes; }
    static int residentLayers() { return RESIDENT.size(); }

    final Blueprint blueprint;
    final List<HologramMesh> bodies=new ArrayList<>();
    long lastUsed;
    private final Long2ObjectOpenHashMap<BlockState> cells = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<Section> sections = new Long2ObjectOpenHashMap<>();
    private final Map<BlockState, List<List<BakedQuad>>> models = new IdentityHashMap<>();
    private record SkinKey(BlockState state,Map<String,BlockState> skins) {}
    private final Map<SkinKey,List<List<BakedQuad>>> coated=new LinkedHashMap<>();
    private record FluidSkin(TextureAtlasSprite sprite, int rgb) {}
    private final Map<Fluid, FluidSkin> liquids = new IdentityHashMap<>();
    // Corner bits are x, y, z in Direction ordinal order.
    private static final int[][] CORNERS = {
        {0,1,5,4}, {2,3,7,6}, {2,3,1,0}, {7,6,4,5}, {6,2,0,4}, {3,7,5,1}
    };
    private final RandomSource random = RandomSource.create();
    private final BlockPos.MutableBlockPos neighbor = new BlockPos.MutableBlockPos();
    private int indexed, cachedQuads;
    private Long2ObjectOpenHashMap<Section> previous;
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet changed=new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

    // Transfer GPU ownership only when no other draft needs the old image.
    // Indexing the replacement already walks every cell under the frame budget.
    void reuse(HologramMesh old) {
        if(blueprint.cells().size()!=old.blueprint.cells().size()||bodies.size()!=old.bodies.size())return;
        if(!bodies.isEmpty()){
            for(int i=0;i<bodies.size();i++) bodies.get(i).reuse(old.bodies.get(i));
            return;
        }
        if(old.indexed!=old.blueprint.cells().size())return;
        previous=old.sections.clone();
        old.sections.clear();
        for(var section:previous.values())section.matches=true;
    }
    private void reuseLayers() {
        for(var entry:previous.long2ObjectEntrySet()){
            var key=entry.getLongKey();
            Section old=entry.getValue(),next=sections.get(key);
            if(next==null || !old.matches || next.entries.size()!=old.entries.size()) {
                changed.add(key);
                for(Direction d:FACES)changed.add(SectionPos.offset(key,d));
            }
        }
        for(var entry:previous.long2ObjectEntrySet()){
            var key=entry.getLongKey();
            Section old=entry.getValue(),next=sections.get(key);
            if(changed.contains(key)){
                old.detail.release();old.simple.release();
            }else{
                next.detail=old.detail;next.simple=old.simple;next.forceSimple=old.forceSimple;
            }
        }
        previous=null;changed.clear();
    }
    private AABB bounds;
    private Baking pending;

    HologramMesh(Blueprint blueprint) {
        this.blueprint = blueprint;
        cells.defaultReturnValue(Blocks.AIR.defaultBlockState());
        bounds = new AABB(Vec3.ZERO, Vec3.atLowerCornerOf(blueprint.size()));
        if(blueprint.physical()!=null) {
            bounds=blueprint.physical().localBounds();
            for(var part:blueprint.physical().parts()) {
                var body=new HologramMesh(new Blueprint(blueprint.hash(),"",part.size(),
                    blueprint.cells().subList(part.first(),part.end())));
                body.bounds=part.localBounds();
                bodies.add(body);
            }
        }
    }

    static void beginFrame(boolean pressured) {
        lowMemory = pressured;
        frame++;
        uploads = 0;
        deadline = System.nanoTime() + 1_800_000;
    }

    AABB bounds() { return bounds; }

    @Override public BlockState getBlockState(BlockPos pos) { return cells.get(pos.asLong()); }
    @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
    @Override public BlockEntity getBlockEntity(BlockPos pos) { return null; }
    @Override public int getHeight() { return blueprint.size().getY(); }
    @Override public int getMinBuildHeight() { return 0; }

    // Traverse the actual local voxel shapes, including holes and partial blocks. The outer box is only a broad phase.
    BlockHitResult hit(Placement pose, Vec3 start, Vec3 end) {
        if(!bodies.isEmpty()){
            if(pose.physical()==null)return null;
            BlockHitResult closest=null;
            for(int i=0;i<bodies.size();i++){
                var hit=bodies.get(i).hit(pose.part(blueprint.physical().parts().get(i)),start,end);
                if(hit!=null && (closest==null || hit.getLocation().distanceToSqr(start)<closest.getLocation().distanceToSqr(start)))closest=hit;
            }
            return closest;
        }
        Vec3 a = pose.local(start), b = pose.local(end);
        if (!bounds.contains(a) && bounds.clip(a, b).isEmpty()) return null;
        BlockHitResult local = BlockGetter.traverseBlocks(a, b, this, (view, pos) -> {
            BlockState state = view.getBlockState(pos);
            if (state.isAir()) return null;
            Section section = sections.get(SectionPos.asLong(pos));
            if (section == null || (!section.simple.ready && !section.detail.ready)) return null;
            VoxelShape shape;
            try {
                shape = state.getBlock() instanceof LiquidBlock ? state.getFluidState().getShape(view, pos)
                    : state.getShape(view, pos);
            } catch (RuntimeException unsupported) {
                shape = Shapes.block();
            }
            return (shape.isEmpty() ? Shapes.block() : shape).clip(a, b, pos);
        }, ignored -> null);
        if (local == null) return null;
        Direction face = pose.rotation().rotate(pose.mirror().mirror(local.getDirection()));
        return new BlockHitResult(pose.world(local.getLocation()), face, pose.block(local.getBlockPos()), local.isInside());
    }

    private int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
    private int x1, y1, z1;

    private boolean index() {
        List<Blueprint.Cell> data = blueprint.cells();
        if (indexed == data.size()) return true;
        do {
            Blueprint.Cell cell = data.get(indexed++);
            BlockPos p = cell.pos();
            cells.put(p.asLong(), cell.state());
            long key=SectionPos.asLong(p);
            var section=sections.computeIfAbsent(key, Section::new);
            if(previous!=null){
                var prior=previous.get(key);
                int offset=section.entries.size();
                if(prior==null){
                    if(changed.add(key))for(Direction d:FACES)changed.add(SectionPos.offset(key,d));
                }else if(prior.matches && (offset>=prior.entries.size() || !prior.entries.get(offset).equals(cell)))prior.matches=false;
            }
            section.add(cell);
            x0 = Math.min(x0, p.getX()); y0 = Math.min(y0, p.getY()); z0 = Math.min(z0, p.getZ());
            x1 = Math.max(x1, p.getX() + 1); y1 = Math.max(y1, p.getY() + 1); z1 = Math.max(z1, p.getZ() + 1);
            if (indexed == data.size()) {
                if(previous!=null)reuseLayers();
                bounds = new AABB(x0, y0, z0, x1, y1, z1);
                return true;
            }
        } while ((indexed & 255) != 0 || System.nanoTime() < deadline);
        return false;
    }

    /** Return false until there is a representation for every visible section. */
    boolean collect(Placement pose, Frustum frustum, Vec3 camera, List<VertexBuffer> visible) {
        if (indexed < blueprint.cells().size() && (System.nanoTime() >= deadline || !index())) return false;
        boolean ready = true;
        if (pending != null && System.nanoTime() < deadline && uploads < 3) bake();
        for (Section section : sections.values()) {
            if (!pose.equals(section.lastPose)) {
                section.lastPose = pose;
                section.world = pose.world(section.local).inflate(1);
            }
            if (!frustum.isVisible(section.world)) continue;
            boolean far = section.forceSimple || section.detail.retry > frame || section.entries.size() >= 128 &&
                (lowMemory && !section.detail.ready || section.world.distanceToSqr(camera) > (double) FAR * FAR);
            Layer desired = far ? section.simple : section.detail;
            Layer fallback = far ? section.detail : section.simple;
            if (!desired.ready && pending == null && System.nanoTime() < deadline && uploads < 3 && frame >= desired.retry) {
                pending = new Baking(section, desired, far);
                bake();
            }
            Layer chosen = desired.ready ? desired : fallback;
            if (!chosen.ready) ready = false;
            if (chosen.vbo != null) {
                chosen.lastUse = frame;
                RESIDENT.get(chosen);
                visible.add(chosen.vbo);
            }
        }
        return ready;
    }

    private void bake() {
        boolean more = false;
        try {
            more = !pending.step();
        } finally {
            if (!more) {
                pending.close();
                pending = null;
            }
        }
    }

    private static final class Section {
        final List<Blueprint.Cell> entries = new ArrayList<>();
        Layer detail = new Layer(), simple = new Layer();
        boolean matches;
        // One bit per coarsened 2x2x2 cell. Testing only its lower corner
        // makes visibility depend on the parity of the source coordinates.
        final long[] occupied = new long[8];
        static int offset(BlockPos p) {
            return (p.getX() & 14) >> 1 | (p.getZ() & 14) << 2 | (p.getY() & 14) << 5;
        }
        void add(Blueprint.Cell cell) {
            entries.add(cell);
            int n = offset(cell.pos());
            occupied[n >> 6] |= 1L << (n & 63);
        }
        boolean filled(BlockPos p) {
            int n = offset(p);
            return (occupied[n >> 6] & 1L << (n & 63)) != 0L;
        }

        final AABB local;
        Placement lastPose;
        AABB world;
        boolean forceSimple;

        Section(long packed) {
            int x = SectionPos.x(packed) << 4, y = SectionPos.y(packed) << 4, z = SectionPos.z(packed) << 4;
            local = new AABB(x, y, z, x + 16, y + 16, z + 16);
        }
    }

    private static final class Layer {
        VertexBuffer vbo;
        boolean ready;
        long lastUse, retry;

        void upload(MeshData mesh, boolean simple) {
            if (mesh == null) {
                ready = true;
                return;
            }
            int size = Math.max(4096, mesh.vertexBuffer().remaining());
            long limit = simple ? LIMIT : DETAIL_LIMIT;
            while (bytes + size > limit && !RESIDENT.isEmpty()) {
                Layer oldest = RESIDENT.keySet().iterator().next();
                if (oldest.lastUse >= frame - 1) break;
                oldest.release();
            }
            if (bytes + size > limit) {
                // Avoid evicting visible data and recompiling the same sections every frame.
                mesh.close();
                retry = frame + 180;
                return;
            }
            VertexBuffer created = new VertexBuffer(VertexBuffer.Usage.STATIC);
            try {
                created.bind();
                created.upload(mesh);
                vbo = created;
                uploadCount++;
            } finally {
                VertexBuffer.unbind();
                if (vbo == null) created.close();
            }
            bytes += size;
            RESIDENT.put(this, size);
            lastUse = frame;
            ready = true;
            uploads++;
        }

        void release() {
            if (vbo != null) {
                bytes -= RESIDENT.remove(this);
                vbo.close();
                vbo = null;
            }
            ready = false;
        }
    }

    /** Split even a single dense section over frames. Only the final upload needs a contiguous buffer. */
    private final class Baking implements AutoCloseable {
        final Section section;
        final Layer target;
        final boolean simple;
        final ByteBufferBuilder storage = new ByteBufferBuilder(65536);
        final BufferBuilder buffer = new BufferBuilder(storage, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX_COLOR);
        final boolean[] reduced;
        int cursor, emitted;

        Baking(Section section, Layer target, boolean simple) {
            this.section = section;
            this.target = target;
            this.simple = simple;
            reduced = simple ? new boolean[512] : null;
        }

        boolean step() {
            while (cursor < section.entries.size()) {
                Blueprint.Cell cell = section.entries.get(cursor++);
                BlockPos p = cell.pos();
                if (simple) {
                    int offset = Section.offset(p);
                    if (!reduced[offset]) {
                        reduced[offset] = true;
                        emit(new BlockPos(p.getX() & ~1, p.getY() & ~1, p.getZ() & ~1), PROXY, 2);
                    }
                } else {
                    if(cell.state().is(Blocks.LIGHT)||cell.state().is(Blocks.BARRIER)){
                        marker(p,cell.state());
                    } else if(!cell.nbt().isEmpty()&&CopycatSkins.isCopycat(cell.state())){
                        emit(p,cell.state(),1,coatedModel(cell));
                    } else emit(p, cell.state(), 1);
                }
                if (emitted > MAX_QUADS) {
                    // Discard this partial buffer. A compact section is rebuilt on the next frame.
                    section.forceSimple = true;
                    if (simple) target.retry = Long.MAX_VALUE;
                    return true;
                }
                if ((cursor & 31) == 0 && System.nanoTime() >= deadline) return false;
            }
            target.upload(buffer.build(), simple);
            return true;
        }

        private void emit(BlockPos p, BlockState state, int scale) {
            if (state.getBlock() instanceof LiquidBlock && fluid(p, state.getFluidState())) return;
            emit(p,state,scale,model(state));
        }
        private void marker(BlockPos p,BlockState state){
            var item=state.getBlock().asItem().getDefaultInstance();
            var mc=Minecraft.getInstance();
            var sprite=mc.getItemRenderer().getModel(item,mc.level,null,0).getParticleIcon();
            for(Direction side:FACES){
                for(int i=0;i<4;i++){
                    int bit=CORNERS[side.ordinal()][i];
                    buffer.addVertex(p.getX()+.18f+.64f*(bit&1),p.getY()+.18f+.64f*((bit>>1)&1),
                        p.getZ()+.18f+.64f*(bit>>2)).setUv(i==0||i==3?sprite.getU0():sprite.getU1(),
                        i<2?sprite.getV0():sprite.getV1()).setColor(255,255,255,255);
                }
            }
            emitted+=6;
        }
        private void emit(BlockPos p,BlockState state,int scale,List<List<BakedQuad>> model){
            for (Direction side : FACES) {
                List<BakedQuad> face = model.get(side.ordinal());
                if (face.isEmpty()) continue;
                neighbor.set(p).move(side, scale);
                if (simple) {
                    Section other = sections.get(SectionPos.asLong(neighbor));
                    if (other == null || !other.filled(neighbor)) draw(p,face,scale);
                    continue;
                }
                try {
                    if (!Block.shouldRenderFace(state, HologramMesh.this, p, side, neighbor)) continue;
                } catch (RuntimeException ignored) {
                    // Some modded face-visibility implementations require a real Level.
                }
                draw(p, face, scale);
            }
            draw(p, model.get(6), scale);
        }

        private boolean fluid(BlockPos p, FluidState fluid) {
            FluidSkin skin = liquids.get(fluid.getType());
            if (skin == null) {
                var ext = IClientFluidTypeExtensions.of(fluid);
                var id = ext.getStillTexture();
                if (id == null) return false;
                var sprite = Minecraft.getInstance().getTextureAtlas(InventoryMenu.BLOCK_ATLAS).apply(id);
                skin = new FluidSkin(sprite, ext.getTintColor());
                if (liquids.size() < 64) liquids.put(fluid.getType(), skin);
            }
            var sprite = skin.sprite();
            float height = fluid.getHeight(HologramMesh.this, p);
            for (Direction side : FACES) {
                neighbor.set(p).move(side);
                var adjacent = getFluidState(neighbor);
                if (fluid.getType().isSame(adjacent.getType()) && (!side.getAxis().isHorizontal()
                        || adjacent.getHeight(HologramMesh.this, neighbor) >= height)) continue;
                if (++emitted > MAX_QUADS) return true;
                for (int i = 0; i < 4; i++) {
                    int corner = CORNERS[side.ordinal()][i];
                    buffer.addVertex(p.getX() + (corner & 1), p.getY() + ((corner >> 1) & 1) * height,
                            p.getZ() + (corner >> 2))
                        .setUv(i == 0 || i == 3 ? sprite.getU0() : sprite.getU1(), i < 2 ? sprite.getV0() : sprite.getV1())
                        .setColor(skin.rgb() | 0xff000000);
                }
            }
            return true;
        }

        private void draw(BlockPos p, List<BakedQuad> quads, int scale) {
            if ((emitted += quads.size()) > MAX_QUADS) return;
            for (BakedQuad q : quads) {
                int shade = switch (q.getDirection()) {
                    case UP -> 255;
                    case DOWN -> 142;
                    case NORTH, SOUTH -> 220;
                    default -> 185;
                };
                int[] data = q.getVertices();
                for (int v = 0; v < 4 * STRIDE; v += STRIDE) {
                    buffer.addVertex(p.getX() + scale * Float.intBitsToFloat(data[v]),
                            p.getY() + scale * Float.intBitsToFloat(data[v + 1]),
                            p.getZ() + scale * Float.intBitsToFloat(data[v + 2]))
                        .setUv(Float.intBitsToFloat(data[v + 4]), Float.intBitsToFloat(data[v + 5]))
                        .setColor(shade, shade, shade, 255);
                }
            }
        }

        @Override public void close() { storage.close(); }
    }

    private static final class Plus {
        static void add(ModelData.Builder builder,Map<String,BlockState> materials){
            var single=materials.get("default");
            if(single!=null) {
                builder.with(com.copycatsplus.copycats.foundation.copycat.model.neoforge.CopycatModelNeoForge.MATERIAL_PROPERTY,single);
                materials=Map.of("material",single);
            }
            builder.with(com.copycatsplus.copycats.foundation.copycat.model.neoforge.CopycatModelNeoForge.MATERIALS_PROPERTY,materials);
        }
    }
    private List<List<BakedQuad>> coatedModel(Blueprint.Cell cell){
        var state=cell.state();
        try{
            var skins=CopycatSkins.materials(state,cell.nbt());
            if(skins.isEmpty())return model(state);
            var key=new SkinKey(state,skins);
            var cached=coated.get(key);
            if(cached!=null)return cached;
            var builder=ModelData.builder();
            if(skins.containsKey("default")) builder.with(
                com.simibubi.create.content.decoration.copycat.CopycatModel.MATERIAL_PROPERTY,skins.get("default"));
            if(net.neoforged.fml.ModList.get().isLoaded("copycats"))Plus.add(builder,skins);
            var result=model(state,builder.build());
            if(coated.size()<96&&cachedQuads<4096) {
                coated.put(key,result);
                for(var side:result)cachedQuads+=side.size();
            }
            return result;
        }catch(RuntimeException|LinkageError unsupported){return model(state);}
    }
    private List<List<BakedQuad>> model(BlockState state) {return model(state,ModelData.EMPTY);}
    private List<List<BakedQuad>> model(BlockState state,ModelData data) {
        var cached = data==ModelData.EMPTY ? models.get(state):null;
        if (cached != null) return cached;
        List<List<BakedQuad>> faces = new ArrayList<>(7);
        int count = 0;
        try {
            var model = Minecraft.getInstance().getBlockRenderer().getBlockModel(state);
            for (int i = 0; i < 7; i++) {
                random.setSeed(42);
                var quads = model.getQuads(state, i == 6 ? null : FACES[i], random, data, null);
                faces.add(quads);
                count += quads.size();
                if (count > 96) break;
            }
        } catch (RuntimeException unsupported) {
            count = 0;
        }
        if (count == 0 || count > 96) {
            if (state != PROXY) {
                var fallback = model(PROXY);
                if (data==ModelData.EMPTY && models.size() < 128) models.put(state, fallback);
                return fallback;
            }
            faces.clear();
            count = 0;
        }
        while (faces.size() < 7) faces.add(List.of());
        if (data==ModelData.EMPTY && (state == PROXY || (models.size() < 128 && cachedQuads + count <= 2048))) {
            cachedQuads += count;
            models.put(state, faces);
        }
        return faces;
    }

    @Override public void close() {
        if(previous!=null) {
            for(Section section:previous.values()){section.detail.release();section.simple.release();}
            previous=null;
        }
        bodies.forEach(HologramMesh::close);
        if (pending != null) pending.close();
        pending = null;
        for (Section s : sections.values()) {
            s.detail.release();
            s.simple.release();
        }
        sections.clear();
        cells.clear();
        models.clear();
        coated.clear();
        liquids.clear();
    }
}
