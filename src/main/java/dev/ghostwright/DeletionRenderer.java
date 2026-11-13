package dev.ghostwright;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.model.object.chest.ChestModel;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState.ChestMaterialType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.AbstractChestBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CopperChestBlock;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.TrappedChestBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;
import net.minecraft.client.resources.model.geometry.BakedQuad;

/**
 * Red outlines over real blocks that a ghost edit deleted, and (when shown outside ghost mode) translucent
 * real block models (chests via their entity model) where a ghost edit placed a block; model-less states get a
 * map-color box. Three persistent GPU buffers per section (0 outlines+boxes, 1 block models, 2 chests), rebaked only when that section is marked dirty
 * (deletion change, block update, chunk load). The frame path only culls, sorts and draws.
 */
public final class DeletionRenderer {
    // Color is baked into vertices; read from Config at bake time (configChanged rebakes all, including on mode and toggle changes).
    static int color;
    private static final float PAD = 0.004f;    // keep lines off the block faces
    private static final int DELETED_ALPHA = 0x20 << 24;
    private static final int FULL_BRIGHT = 0xF000F0; // ponytail: ghosts ignore world light; sampling level light per quad is the upgrade
    private static final int BAKE_SECTIONS_PER_FRAME = 8;
    private static final int ANCHOR_GRID = 1024;  // vertices are baked relative to this grid to keep float precision
    private static final Supplier<String> LABEL = () -> "ghostwright deletions";

    private static final class Mesh {
        final long section;
        final AABB box;
        final double cx, cy, cz;
        boolean dirty = true;
        final GpuBuffer[] buf = new GpuBuffer[3];
        final int[] indexCount = new int[3];
        final StagedVertexBuffer.ExecuteInfo[] info = new StagedVertexBuffer.ExecuteInfo[3];
        final GpuBuffer[] infoIndex = new GpuBuffer[3];
        int boxes;

        Mesh(long section) {
            this.section = section;
            int minX = SectionPos.sectionToBlockCoord(SectionPos.x(section));
            int minY = SectionPos.sectionToBlockCoord(SectionPos.y(section));
            int minZ = SectionPos.sectionToBlockCoord(SectionPos.z(section));
            box = new AABB(minX, minY, minZ, minX + 16, minY + 16, minZ + 16);
            cx = minX + 8; cy = minY + 8; cz = minZ + 8;
        }

        void free() {
            for (int layer = 0; layer < 3; layer++) {
                if (buf[layer] != null) buf[layer].close();
                buf[layer] = null;
                info[layer] = null;
                indexCount[layer] = 0;
            }
            boxes = 0;
        }
    }

    private static final Long2ObjectOpenHashMap<Mesh> meshes = new Long2ObjectOpenHashMap<>();
    private static final ArrayList<Mesh> list = new ArrayList<>();
    private static int dirtyCount;
    private static long[] order = new long[64];
    private static final Matrix4f modelView = new Matrix4f();
    /** debugFilledBox's VIEW_OFFSET_Z_LAYERING scales the model-view by this. Vanilla vertices are camera-relative so it scales about
     *  the camera; ours are anchor-relative, so pre-scale the translation to keep the scale centred on the camera too. */
    static final float LAYER_SCALE = 1 - 1 / 4096f;

    static Matrix4f view(Matrix4f out, Matrix4f rot, float tx, float ty, float tz, boolean layered) {
        float scale = layered ? LAYER_SCALE : 1;
        return out.set(rot).translate(tx * scale, ty * scale, tz * scale);
    }
    private static final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private static final ByteBufferBuilder[] bytes = new ByteBufferBuilder[3];
    private static ModelBlockRenderer blockRenderer;
    private static final ChestModel[] chestModels = new ChestModel[3];
    private static final PoseStack pose = new PoseStack();
    private static BufferBuilder blockBuilder;
    private static int blockQuads;
    private static boolean inflate;               // ghost replaces a real block: push faces off it so they don't z-fight
    private static final float LIFT = 0.002f;    // blocks each face moves out along its own normal
    private static final BlockQuadOutput BLOCK_OUT = (blockX, blockY, blockZ, quad, quadInfo) -> {
        for (int corner = 0; corner < 4; corner++) quadInfo.setColor(corner, quadInfo.getColor(corner) & 0xFFFFFF | Config.INSTANCE.ghostOpacity << 24);
        quadInfo.setLightCoords(FULL_BRIGHT);
        if (inflate) quad = new BakedQuad(lift(quad, 0), lift(quad, 1), lift(quad, 2), lift(quad, 3),
                quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(), quad.direction(), quad.materialInfo());
        blockBuilder.putBlockBakedQuad(blockX, blockY, blockZ, quad, quadInfo);
        blockQuads++;
    };
    private static int anchorX, anchorY, anchorZ;

    /** Vertex {@code corner} moved LIFT along the quad's face normal: a constant offset, independent of where the face sits. */
    static Vector3f lift(BakedQuad quad, int corner) {
        return new Vector3f(quad.direction().getUnitVec3f()).mul(LIFT).add(quad.position(corner));
    }

    static void markDirty(long section) {
        Mesh mesh = meshes.get(section);
        if (mesh == null) {
            mesh = new Mesh(section);
            meshes.put(section, mesh);
            list.add(mesh);
            dirtyCount++;
        } else {
            markMeshDirty(mesh);
        }
    }

    private static void markMeshDirty(Mesh mesh) {
        if (mesh.dirty) return;
        mesh.dirty = true;
        dirtyCount++;
    }

    /** ClientLevel block change hook: one hash lookup, nothing else. */
    public static void blockChanged(BlockPos pos) {
        if (meshes.isEmpty()) return;
        Mesh mesh = meshes.get(SectionPos.blockToSection(pos.asLong()));
        if (mesh != null) markMeshDirty(mesh);
    }

    static void chunkLoaded(ClientLevel level, int cx, int cz) {
        if (meshes.isEmpty()) return;
        for (int sy = level.getMinSectionY(); sy <= level.getMaxSectionY(); sy++) {
            Mesh mesh = meshes.get(SectionPos.asLong(cx, sy, cz));
            if (mesh != null) markMeshDirty(mesh);
        }
    }

    /** Color changed: every mesh is stale. */
    static void configChanged() {
        for (Mesh mesh : list) markMeshDirty(mesh);
    }

    // Deletions follow the show-ghost-blocks toggle like placements; by default only outside ghost mode, where the deleted blocks are hidden as local air. A held book always shows its own.
    private static boolean outlines() {
        return GhostBook.preview != null || Config.INSTANCE.showDeletionOutlines && Config.INSTANCE.showGhostBlocks
            && !(Config.INSTANCE.outlinesOnlyOutsideGhost && GhostMode.active());
    }

    /** In ghost mode the slot's blocks are real local blocks, so only a held book's preview draws there. */
    private static boolean placements() {
        return GhostBook.preview != null || Config.INSTANCE.showGhostBlocks && !GhostMode.active();
    }

    static void clear() {
        for (Mesh mesh : list) mesh.free();
        meshes.clear();
        list.clear();
        dirtyCount = 0;
    }

    public static void render(LevelRenderContext ctx) {
        Config cfg = Config.INSTANCE;
        if (list.isEmpty() || !outlines() && !placements()) return;
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return;
        CameraRenderState cam = ctx.levelState().cameraRenderState;
        double px = cam.pos.x, py = cam.pos.y, pz = cam.pos.z;
        double maxDist = cfg.outlineDistance + 14;
        double maxDistSq = maxDist * maxDist;

        int ax = Math.floorDiv((int) Math.floor(px), ANCHOR_GRID) * ANCHOR_GRID;
        int ay = Math.floorDiv((int) Math.floor(py), ANCHOR_GRID) * ANCHOR_GRID;
        int az = Math.floorDiv((int) Math.floor(pz), ANCHOR_GRID) * ANCHOR_GRID;
        if (ax != anchorX || ay != anchorY || az != anchorZ) {
            anchorX = ax; anchorY = ay; anchorZ = az;
            for (Mesh mesh : list) markMeshDirty(mesh);
        }

        if (dirtyCount > 0) bakeNearest(level, px, py, pz, maxDistSq);

        // Cull whole sections, then sort the survivors by distance (index packed into the low bits).
        Frustum frustum = cam.cullFrustum;
        if (order.length < list.size()) order = new long[Integer.highestOneBit(list.size()) << 1];
        int visibleCount = 0;
        for (int meshIndex = 0; meshIndex < list.size(); meshIndex++) {
            Mesh mesh = list.get(meshIndex);
            if (mesh.buf[0] == null && mesh.buf[1] == null && mesh.buf[2] == null) continue;
            double dx = mesh.cx - px, dy = mesh.cy - py, dz = mesh.cz - pz;
            double distanceSq = dx * dx + dy * dy + dz * dz;
            if (distanceSq > maxDistSq || !frustum.isVisible(mesh.box)) continue;
            order[visibleCount++] = ((long) distanceSq << 24) | meshIndex;
        }
        if (visibleCount == 0) return;
        Arrays.sort(order, 0, visibleCount);

        RenderSystem.AutoStorageIndexBuffer seq = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        int maxIndex = 0;
        for (int sorted = 0; sorted < visibleCount; sorted++) for (int count : list.get((int) (order[sorted] & 0xFFFFFF)).indexCount) maxIndex = Math.max(maxIndex, count);
        GpuBuffer index = seq.getBuffer(maxIndex);

        float tx = (float) (anchorX - px), ty = (float) (anchorY - py), tz = (float) (anchorZ - pz);
        Matrix4fStack stack = RenderSystem.getModelViewStack();
        stack.pushMatrix();
        try {
            stack.set(view(modelView, cam.viewRotationMatrix, tx, ty, tz, true));
            PreparedRenderType boxes = RenderTypes.debugFilledBox().prepare();
            stack.set(view(modelView, cam.viewRotationMatrix, tx, ty, tz, false));
            // Sections are drawn farthest-first so alpha blending composes back to front (order inside a section is unsorted).
            PreparedRenderType[] prepared = {boxes, RenderTypes.translucentMovingBlock().prepare(),
                    RenderTypes.entityTranslucent(Sheets.ENDER_CHEST_LOCATION.atlasLocation()).prepare()};
            var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    LABEL, target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
                int drawn = 0, drawCount = 0;
                while (drawCount < visibleCount && drawn < cfg.maxBoxes) drawn += list.get((int) (order[drawCount++] & 0xFFFFFF)).boxes;
                for (int sorted = drawCount - 1; sorted >= 0; sorted--) {
                    Mesh mesh = list.get((int) (order[sorted] & 0xFFFFFF));
                    for (int layer = 0; layer < 3; layer++) {
                        if (mesh.buf[layer] == null) continue;
                        if (mesh.info[layer] == null || mesh.infoIndex[layer] != index) {
                            mesh.info[layer] = new StagedVertexBuffer.ExecuteInfo(mesh.buf[layer], index, seq.type(), 0, 0, mesh.indexCount[layer], PrimitiveTopology.QUADS);
                            mesh.infoIndex[layer] = index;
                        }
                        prepared[layer].drawFromBuffer(mesh.info[layer], pass);
                    }
                }
            }
        } finally {
            stack.popMatrix();
        }
    }

    /** Rebuild dirty sections nearest-first, bounded by count and time. */
    private static void bakeNearest(ClientLevel level, double px, double py, double pz, double maxDistSq) {
        long start = System.nanoTime(), budget = (long) (Config.INSTANCE.bakeBudgetMs * 1_000_000L);
        for (int done = 0; done < BAKE_SECTIONS_PER_FRAME && dirtyCount > 0; done++) {
            int best = -1;
            double bestDistanceSq = Double.MAX_VALUE;
            for (int meshIndex = 0; meshIndex < list.size(); meshIndex++) {
                Mesh candidate = list.get(meshIndex);
                if (!candidate.dirty) continue;
                double dx = candidate.cx - px, dy = candidate.cy - py, dz = candidate.cz - pz;
                double distanceSq = dx * dx + dy * dy + dz * dz;
                if (distanceSq < bestDistanceSq) { bestDistanceSq = distanceSq; best = meshIndex; }
            }
            if (best < 0) { dirtyCount = 0; return; }
            Mesh mesh = list.get(best);
            mesh.dirty = false;
            dirtyCount--;
            if (!bake(level, mesh)) {
                meshes.remove(mesh.section);
                int last = list.size() - 1;
                list.set(best, list.get(last));
                list.remove(last);
            }
            if (System.nanoTime() - start > budget) return;
        }
    }

    /** @return false when the section has no ghost edits left and the mesh should be dropped. */
    private static boolean bake(ClientLevel level, Mesh mesh) {
        mesh.free();
        Long2ObjectOpenHashMap<BlockState> cells = GhostBook.preview != null ? GhostBook.preview.get(mesh.section) : GhostLayer.viewCells(mesh.section);
        if (cells == null) return false;
        // Unloaded chunk: draw nothing for now; the chunk-load hook marks it dirty again.
        if (!level.hasChunk(SectionPos.x(mesh.section), SectionPos.z(mesh.section))) return true;
        BufferBuilder[] bbs = new BufferBuilder[3];
        for (int layer = 0; layer < 3; layer++) if (bytes[layer] == null) bytes[layer] = new ByteBufferBuilder(1 << 16);
        BufferBuilder bb = bbs[0] = new BufferBuilder(bytes[0], PrimitiveTopology.QUADS, RenderTypes.debugFilledBox().format());
        blockBuilder = bbs[1] = new BufferBuilder(bytes[1], PrimitiveTopology.QUADS, RenderTypes.translucentMovingBlock().format());
        BufferBuilder chestBuilder = bbs[2] = new BufferBuilder(bytes[2], PrimitiveTopology.QUADS,
                RenderTypes.entityTranslucent(Sheets.ENDER_CHEST_LOCATION.atlasLocation()).format());
        var models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        int boxes = 0;
        int outlineColor = Config.INSTANCE.outlineColor;
        boolean outlines = outlines(), placements = placements();
        for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            Long2ObjectMap.Entry<BlockState> entry = it.next();
            BlockState ghost = entry.getValue();
            boolean deletion = ghost.isAir();
            if (deletion ? !outlines : !placements) continue;
            long packed = entry.getLongKey();
            if (GhostBook.preview == null && !LayerView.shows(packed)) continue;
            cursor.set(packed);
            BlockState real = GhostLayer.realState(level, cursor, packed);
            if (real == ghost) continue; // real world already matches
            float blockX = cursor.getX() - anchorX, blockY = cursor.getY() - anchorY, blockZ = cursor.getZ() - anchorZ;
            boolean replacesRealBlock = !real.isAir();
            if (deletion || replacesRealBlock && outlines) {
                // quad() emits both windings and the box shows front+back faces: ~4 alpha layers stack, so keep this low.
                // A replacement gets the same red box as a deletion, read as "remove this, then place the ghost".
                color = DELETED_ALPHA | outlineColor & 0xFFFFFF;
                emitFilled(bb, blockX - PAD, blockY - PAD, blockZ - PAD, blockX + 1 + PAD, blockY + 1 + PAD, blockZ + 1 + PAD);
            }
            if (deletion) {
                boxes++;
                continue;
            }
            if (ghost.getBlock() instanceof AbstractChestBlock<?>) bakeChest(chestBuilder, ghost, blockX, blockY, blockZ);
            else {
                blockQuads = 0;
                inflate = replacesRealBlock;
                if (blockRenderer == null) blockRenderer = new ModelBlockRenderer(false, true, Minecraft.getInstance().getBlockColors());
                // Exact BlockState model; face culling checks the real world only, so touching ghosts both draw their shared faces.
                blockRenderer.tesselateBlock(BLOCK_OUT, blockX, blockY, blockZ, level, cursor, ghost, models.get(ghost), ghost.getSeed(cursor));
                if (blockQuads == 0) {
                    // ponytail: states with no block model (beds, banners, shulkers, skulls, fluids) get flat map-color boxes;
                    // upgrade is driving their block-entity renderers (like bakeChest does for chests) into a translucent buffer
                    color = Config.INSTANCE.ghostOpacity << 24 | ghost.getMapColor(level, cursor).col;
                    emitFilled(bb, blockX - PAD, blockY - PAD, blockZ - PAD, blockX + 1 + PAD, blockY + 1 + PAD, blockZ + 1 + PAD);
                }
            }
            boxes++;
        }
        mesh.boxes = boxes;
        for (int layer = 0; layer < 3; layer++) {
            try (MeshData built = bbs[layer].build()) {
                if (built == null) continue;
                mesh.indexCount[layer] = built.drawState().indexCount();
                mesh.buf[layer] = RenderSystem.getDevice().createBuffer(LABEL, GpuBuffer.USAGE_VERTEX, built.vertexBuffer());
            }
        }
        return true;
    }

    /** Chests have an empty block model and are drawn by their entity renderer, so bake the same ChestModel closed, translucent. */
    private static void bakeChest(BufferBuilder chestBuilder, BlockState state, float blockX, float blockY, float blockZ) {
        ChestType type = state.hasProperty(ChestBlock.TYPE) ? state.getValue(ChestBlock.TYPE) : ChestType.SINGLE;
        Minecraft mc = Minecraft.getInstance();
        ChestModel model = chestModels[type.ordinal()];
        if (model == null) model = chestModels[type.ordinal()] = new ChestModel(mc.getEntityModels().bakeLayer(ChestRenderer.LAYERS.select(type)));
        model.setupAnim(0f);
        Block block = state.getBlock();
        // ponytail: christmas texture ignored; ChestRenderer.xmasTextures() is the hook
        ChestMaterialType material = block instanceof CopperChestBlock copperChest ? ChestMaterialType.valueOf("COPPER_" + copperChest.getState().name())
                : block instanceof EnderChestBlock ? ChestMaterialType.ENDER_CHEST
                : block instanceof TrappedChestBlock ? ChestMaterialType.TRAPPED : ChestMaterialType.REGULAR;
        pose.pushPose();
        pose.translate(blockX, blockY, blockZ);
        pose.mulPose(ChestRenderer.modelTransformation(state.getValue(ChestBlock.FACING)));
        model.renderToBuffer(pose, mc.getAtlasManager().get(Sheets.chooseSprite(material, type)).wrap(chestBuilder), FULL_BRIGHT, OverlayTexture.NO_OVERLAY, Config.INSTANCE.ghostOpacity << 24 | 0xFFFFFF);
        pose.popPose();
    }

    static void emitFilled(VertexConsumer consumer, float x0, float y0, float z0, float x1, float y1, float z1) {
        quad(consumer, x0, y0, z0, x1, y0, z0, x1, y1, z0, x0, y1, z0);
        quad(consumer, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1);
        quad(consumer, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1);
        quad(consumer, x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1);
        quad(consumer, x0, y0, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1);
        quad(consumer, x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1);
    }

    private static void quad(VertexConsumer consumer, float ax, float ay, float az, float bx, float by, float bz,
                             float cx, float cy, float cz, float dx, float dy, float dz) {
        consumer.addVertex(ax, ay, az).setColor(color);
        consumer.addVertex(bx, by, bz).setColor(color);
        consumer.addVertex(cx, cy, cz).setColor(color);
        consumer.addVertex(dx, dy, dz).setColor(color);
        consumer.addVertex(dx, dy, dz).setColor(color);
        consumer.addVertex(cx, cy, cz).setColor(color);
        consumer.addVertex(bx, by, bz).setColor(color);
        consumer.addVertex(ax, ay, az).setColor(color);
    }
}
