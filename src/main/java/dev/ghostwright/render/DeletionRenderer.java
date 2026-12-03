package dev.ghostwright.render;

import dev.ghostwright.AnchorGrid;
import dev.ghostwright.GhostBook;
import dev.ghostwright.GhostLayer;
import dev.ghostwright.GhostMode;
import dev.ghostwright.config.Config;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.object.chest.ChestModel;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.blockentity.ChestRenderer;
import net.minecraft.client.renderer.blockentity.state.ChestRenderState.ChestMaterialType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.AbstractChestBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CopperChestBlock;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.TrappedChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;

/**
 * Red outlines over real blocks that a ghost edit deleted, and (when shown outside ghost mode) translucent
 * real block models (chests via their entity model) where a ghost edit placed a block; model-less states get a
 * map-color box. Three persistent GPU buffers per section ({@link #BOX_LAYER}, {@link #BLOCK_MODEL_LAYER},
 * {@link #CHEST_LAYER}), rebaked only when that section is marked dirty (deletion change, block update, chunk
 * load). The frame path only culls, sorts and draws.
 */
public final class DeletionRenderer {
    private static final int LAYER_COUNT = 3;
    /** Outlines and map-color boxes. */
    private static final int BOX_LAYER = 0;
    private static final int BLOCK_MODEL_LAYER = 1;
    private static final int CHEST_LAYER = 2;

    private static final int ALPHA_SHIFT = 24;
    private static final int RGB_MASK = 0xFFFFFF;
    private static final int DELETED_ALPHA = 0x20 << ALPHA_SHIFT;
    /** Thickness of the edge bars drawn for the wrong-state frame. */
    private static final float FRAME_EDGE = 0.05f;
    private static final int FULL_BRIGHT = 0xF000F0; // ponytail: ghosts ignore world light; sampling level light per quad is the upgrade
    private static final float PAD = 0.004f;    // keep lines off the block faces
    private static final float LIFT = 0.002f;    // blocks each face moves out along its own normal
    private static final int BAKE_SECTIONS_PER_FRAME = 8;
    private static final int LAYER_BUFFER_INITIAL_SIZE = 1 << 16;
    private static final int INITIAL_SORT_KEY_CAPACITY = 64;
    /** Margin past the outline distance so sections do not pop at the edge. */
    private static final double DISTANCE_MARGIN = 14;
    private static final Supplier<String> LABEL = () -> "ghostwright deletions";

    /** Sort keys pack the squared distance above the mesh's index in the list. */
    private static final int KEY_INDEX_BITS = 24;
    private static final long KEY_INDEX_MASK = (1L << KEY_INDEX_BITS) - 1;

    /** debugFilledBox's VIEW_OFFSET_Z_LAYERING scales the model-view by this. Vanilla vertices are camera-relative so it scales about
     *  the camera; ours are anchor-relative, so pre-scale the translation to keep the scale centred on the camera too. */
    static final float LAYER_SCALE = 1 - 1 / 4096f;

    private static final class Mesh {
        final long section;
        final AABB box;
        final double centerX, centerY, centerZ;
        boolean dirty = true;
        final BakedLayer[] layers = new BakedLayer[LAYER_COUNT];
        int boxes;

        Mesh(long section) {
            this.section = section;
            int minX = SectionPos.sectionToBlockCoord(SectionPos.x(section));
            int minY = SectionPos.sectionToBlockCoord(SectionPos.y(section));
            int minZ = SectionPos.sectionToBlockCoord(SectionPos.z(section));
            int size = SectionPos.SECTION_SIZE;
            box = new AABB(minX, minY, minZ, minX + size, minY + size, minZ + size);
            centerX = minX + size / 2; centerY = minY + size / 2; centerZ = minZ + size / 2;
            for (int layer = 0; layer < LAYER_COUNT; layer++) layers[layer] = new BakedLayer();
        }

        boolean hasAnyLayer() {
            for (BakedLayer layer : layers) if (!layer.isEmpty()) return true;
            return false;
        }

        double distanceSquaredTo(double x, double y, double z) {
            double deltaX = centerX - x, deltaY = centerY - y, deltaZ = centerZ - z;
            return deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ;
        }

        void free() {
            for (BakedLayer layer : layers) layer.free();
            boxes = 0;
        }
    }

    private static final Long2ObjectOpenHashMap<Mesh> meshes = new Long2ObjectOpenHashMap<>();
    private static final ArrayList<Mesh> meshList = new ArrayList<>();
    private static int dirtyCount;
    private static long[] sortedVisibleKeys = new long[INITIAL_SORT_KEY_CAPACITY];
    private static final Matrix4f modelView = new Matrix4f();
    private static int anchorX, anchorY, anchorZ;

    // Bake scratch state, shared with BLOCK_OUT while a section is being baked.
    private static final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private static final ByteBufferBuilder[] layerBytes = new ByteBufferBuilder[LAYER_COUNT];
    private static ModelBlockRenderer blockRenderer;
    /** Only supplies the no-fog buffer; the game keeps its own instance private. */
    private static FogRenderer fogRenderer;
    private static final ChestModel[] chestModels = new ChestModel[3];
    private static final PoseStack pose = new PoseStack();
    private static BufferBuilder blockBuilder;
    private static int blockQuads;
    private static boolean inflate;               // ghost replaces a real block: push faces off it so they don't z-fight
    private static final BlockQuadOutput BLOCK_OUT = (blockX, blockY, blockZ, quad, quadInfo) -> {
        for (int corner = 0; corner < 4; corner++) quadInfo.setColor(corner, quadInfo.getColor(corner) & RGB_MASK | Config.INSTANCE.ghostOpacity << ALPHA_SHIFT);
        quadInfo.setLightCoords(FULL_BRIGHT);
        if (inflate) quad = new BakedQuad(lift(quad, 0), lift(quad, 1), lift(quad, 2), lift(quad, 3),
                quad.packedUV0(), quad.packedUV1(), quad.packedUV2(), quad.packedUV3(), quad.direction(), quad.materialInfo());
        blockBuilder.putBlockBakedQuad(blockX, blockY, blockZ, quad, quadInfo);
        blockQuads++;
    };

    private DeletionRenderer() {}

    public static Matrix4f view(Matrix4f out, Matrix4f rotation, float translateX, float translateY, float translateZ, boolean layered) {
        float scale = layered ? LAYER_SCALE : 1;
        return out.set(rotation).translate(translateX * scale, translateY * scale, translateZ * scale);
    }

    /** Vertex {@code corner} moved LIFT along the quad's face normal: a constant offset, independent of where the face sits. */
    static Vector3f lift(BakedQuad quad, int corner) {
        return new Vector3f(quad.direction().getUnitVec3f()).mul(LIFT).add(quad.position(corner));
    }

    private static long packKey(double distanceSquared, int meshIndex) {
        return ((long) distanceSquared << KEY_INDEX_BITS) | meshIndex;
    }

    private static int meshIndexOf(long key) {
        return (int) (key & KEY_INDEX_MASK);
    }

    // --- Dirty tracking ---

    public static void markDirty(long section) {
        Mesh mesh = meshes.get(section);
        if (mesh == null) {
            mesh = new Mesh(section);
            meshes.put(section, mesh);
            meshList.add(mesh);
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

    public static void chunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        if (meshes.isEmpty()) return;
        for (int sectionY = level.getMinSectionY(); sectionY <= level.getMaxSectionY(); sectionY++) {
            Mesh mesh = meshes.get(SectionPos.asLong(chunkX, sectionY, chunkZ));
            if (mesh != null) markMeshDirty(mesh);
        }
    }

    /** Color changed: every mesh is stale. */
    public static void configChanged() {
        for (Mesh mesh : meshList) markMeshDirty(mesh);
    }

    public static void clear() {
        for (Mesh mesh : meshList) mesh.free();
        meshes.clear();
        meshList.clear();
        dirtyCount = 0;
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

    // --- Frame path: cull, sort, draw ---

    public static void render(LevelRenderContext context) {
        if (meshList.isEmpty() || !outlines() && !placements()) return;
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return;
        CameraRenderState camera = context.levelState().cameraRenderState;
        double cameraX = camera.pos.x, cameraY = camera.pos.y, cameraZ = camera.pos.z;
        double maxDistance = Config.INSTANCE.outlineDistance + DISTANCE_MARGIN;
        double maxDistanceSquared = maxDistance * maxDistance;

        rebaseIfAnchorMoved(cameraX, cameraY, cameraZ);
        if (dirtyCount > 0) bakeNearest(level, cameraX, cameraY, cameraZ, maxDistanceSquared);

        int visibleCount = sortVisibleMeshes(camera, maxDistanceSquared);
        if (visibleCount == 0) return;
        drawSortedMeshes(camera, visibleCount);
    }

    private static void rebaseIfAnchorMoved(double cameraX, double cameraY, double cameraZ) {
        int newAnchorX = AnchorGrid.snap((int) Math.floor(cameraX));
        int newAnchorY = AnchorGrid.snap((int) Math.floor(cameraY));
        int newAnchorZ = AnchorGrid.snap((int) Math.floor(cameraZ));
        if (newAnchorX == anchorX && newAnchorY == anchorY && newAnchorZ == anchorZ) return;
        anchorX = newAnchorX; anchorY = newAnchorY; anchorZ = newAnchorZ;
        for (Mesh mesh : meshList) markMeshDirty(mesh);
    }

    /** Cull whole sections, then sort the survivors by distance (index packed into the low bits). Returns how many survived. */
    private static int sortVisibleMeshes(CameraRenderState camera, double maxDistanceSquared) {
        Frustum frustum = camera.cullFrustum;
        if (sortedVisibleKeys.length < meshList.size()) sortedVisibleKeys = new long[Integer.highestOneBit(meshList.size()) << 1];
        int visibleCount = 0;
        for (int meshIndex = 0; meshIndex < meshList.size(); meshIndex++) {
            Mesh mesh = meshList.get(meshIndex);
            if (!mesh.hasAnyLayer()) continue;
            double distanceSquared = mesh.distanceSquaredTo(camera.pos.x, camera.pos.y, camera.pos.z);
            if (distanceSquared > maxDistanceSquared || !frustum.isVisible(mesh.box)) continue;
            sortedVisibleKeys[visibleCount++] = packKey(distanceSquared, meshIndex);
        }
        Arrays.sort(sortedVisibleKeys, 0, visibleCount);
        return visibleCount;
    }

    private static Mesh sortedMesh(int sortedPosition) {
        return meshList.get(meshIndexOf(sortedVisibleKeys[sortedPosition]));
    }

    private static void drawSortedMeshes(CameraRenderState camera, int visibleCount) {
        RenderSystem.AutoStorageIndexBuffer sequentialIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        int largestIndexCount = 0;
        for (int sorted = 0; sorted < visibleCount; sorted++)
            for (BakedLayer layer : sortedMesh(sorted).layers) largestIndexCount = Math.max(largestIndexCount, layer.indexCount());
        GpuBuffer indexBuffer = sequentialIndices.getBuffer(largestIndexCount);

        float translateX = (float) (anchorX - camera.pos.x), translateY = (float) (anchorY - camera.pos.y), translateZ = (float) (anchorZ - camera.pos.z);
        Matrix4fStack stack = RenderSystem.getModelViewStack();
        GpuBufferSlice worldFog = RenderSystem.getShaderFog();
        if (fogRenderer == null) fogRenderer = new FogRenderer();
        stack.pushMatrix();
        try {
            // Shaders measure fog from the vertex origin, which here is the anchor and not the camera.
            RenderSystem.setShaderFog(fogRenderer.getBuffer(FogRenderer.FogMode.NONE));
            stack.set(view(modelView, camera.viewRotationMatrix, translateX, translateY, translateZ, true));
            PreparedRenderType boxes = RenderTypes.debugFilledBox().prepare();
            stack.set(view(modelView, camera.viewRotationMatrix, translateX, translateY, translateZ, false));
            PreparedRenderType[] renderTypes = new PreparedRenderType[LAYER_COUNT];
            renderTypes[BOX_LAYER] = boxes;
            renderTypes[BLOCK_MODEL_LAYER] = RenderTypes.translucentMovingBlock().prepare();
            renderTypes[CHEST_LAYER] = RenderTypes.entityTranslucent(Sheets.ENDER_CHEST_LOCATION.atlasLocation()).prepare();
            try (RenderPass pass = BakedLayer.openMainTargetPass(LABEL)) {
                // Sections are drawn farthest-first so alpha blending composes back to front (order inside a section is unsorted).
                int drawSectionCount = countSectionsWithinBoxBudget(visibleCount);
                for (int sorted = drawSectionCount - 1; sorted >= 0; sorted--) {
                    Mesh mesh = sortedMesh(sorted);
                    for (int layer = 0; layer < LAYER_COUNT; layer++) {
                        if (mesh.layers[layer].isEmpty()) continue;
                        mesh.layers[layer].draw(renderTypes[layer], pass, indexBuffer, sequentialIndices);
                    }
                }
            }
        } finally {
            stack.popMatrix();
            RenderSystem.setShaderFog(worldFog);
        }
    }

    /** Nearest sections first, until their boxes reach the configured cap. */
    private static int countSectionsWithinBoxBudget(int visibleCount) {
        int drawnBoxes = 0, sectionCount = 0;
        while (sectionCount < visibleCount && drawnBoxes < Config.INSTANCE.maxBoxes) drawnBoxes += sortedMesh(sectionCount++).boxes;
        return sectionCount;
    }

    // --- Baking ---

    /** Rebuild dirty sections nearest-first, bounded by count and time. */
    private static void bakeNearest(ClientLevel level, double cameraX, double cameraY, double cameraZ, double maxDistanceSquared) {
        long start = System.nanoTime(), budget = (long) (Config.INSTANCE.bakeBudgetMs * 1_000_000L);
        for (int done = 0; done < BAKE_SECTIONS_PER_FRAME && dirtyCount > 0; done++) {
            int nearestIndex = -1;
            double nearestDistanceSquared = Double.MAX_VALUE;
            for (int meshIndex = 0; meshIndex < meshList.size(); meshIndex++) {
                Mesh candidate = meshList.get(meshIndex);
                if (!candidate.dirty) continue;
                double distanceSquared = candidate.distanceSquaredTo(cameraX, cameraY, cameraZ);
                if (distanceSquared < nearestDistanceSquared) { nearestDistanceSquared = distanceSquared; nearestIndex = meshIndex; }
            }
            if (nearestIndex < 0) { dirtyCount = 0; return; }
            Mesh mesh = meshList.get(nearestIndex);
            mesh.dirty = false;
            dirtyCount--;
            if (!bake(level, mesh)) {
                meshes.remove(mesh.section);
                int last = meshList.size() - 1;
                meshList.set(nearestIndex, meshList.get(last));
                meshList.remove(last);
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
        BufferBuilder[] builders = createLayerBuilders();
        mesh.boxes = bakeCells(level, cells, builders);
        uploadLayers(mesh, builders);
        return true;
    }

    private static BufferBuilder[] createLayerBuilders() {
        for (int layer = 0; layer < LAYER_COUNT; layer++)
            if (layerBytes[layer] == null) layerBytes[layer] = new ByteBufferBuilder(LAYER_BUFFER_INITIAL_SIZE);
        BufferBuilder[] builders = new BufferBuilder[LAYER_COUNT];
        builders[BOX_LAYER] = new BufferBuilder(layerBytes[BOX_LAYER], PrimitiveTopology.QUADS, RenderTypes.debugFilledBox().format());
        blockBuilder = builders[BLOCK_MODEL_LAYER] = new BufferBuilder(layerBytes[BLOCK_MODEL_LAYER], PrimitiveTopology.QUADS, RenderTypes.translucentMovingBlock().format());
        builders[CHEST_LAYER] = new BufferBuilder(layerBytes[CHEST_LAYER], PrimitiveTopology.QUADS,
                RenderTypes.entityTranslucent(Sheets.ENDER_CHEST_LOCATION.atlasLocation()).format());
        return builders;
    }

    /** Bakes every visible cell into the layer builders. Returns how many cells were drawn. */
    private static int bakeCells(ClientLevel level, Long2ObjectOpenHashMap<BlockState> cells, BufferBuilder[] builders) {
        int drawnCells = 0;
        boolean outlines = outlines(), placements = placements();
        for (var iterator = cells.long2ObjectEntrySet().fastIterator(); iterator.hasNext(); ) {
            Long2ObjectMap.Entry<BlockState> entry = iterator.next();
            BlockState ghost = entry.getValue();
            boolean deletion = ghost.isAir();
            if (deletion ? !outlines : !placements) continue;
            long packed = entry.getLongKey();
            if (GhostBook.preview == null && !LayerView.shows(packed)) continue;
            cursor.set(packed);
            BlockState real = GhostLayer.realState(level, cursor, packed);
            if (real == ghost) continue; // real world already matches
            bakeCell(level, builders, ghost, real, outlines);
            drawnCells++;
        }
        return drawnCells;
    }

    /** Bakes the ghost at {@link #cursor}, which differs from {@code real}. */
    private static void bakeCell(ClientLevel level, BufferBuilder[] builders, BlockState ghost, BlockState real, boolean outlines) {
        float blockX = cursor.getX() - anchorX, blockY = cursor.getY() - anchorY, blockZ = cursor.getZ() - anchorZ;
        boolean deletion = ghost.isAir();
        boolean replacesRealBlock = !real.isAir();
        if (deletion || replacesRealBlock && outlines) {
            // quad() emits both windings and the box shows front+back faces: ~4 alpha layers stack, so keep this low.
            // A replacement gets the same red box as a deletion, read as "remove this, then place the ghost";
            // the right block in the wrong state (facing, half, ...) gets its own color, and optionally a frame
            // instead of a box so it differs by shape too, not only by color.
            boolean wrongStateOnly = !deletion && real.getBlock() == ghost.getBlock();
            if (wrongStateOnly && Config.INSTANCE.wrongStateAsFrame) {
                emitPaddedFrame(builders[BOX_LAYER], Config.INSTANCE.wrongStateColor, blockX, blockY, blockZ);
            } else {
                int rgb = wrongStateOnly ? Config.INSTANCE.wrongStateColor : Config.INSTANCE.outlineColor;
                emitPaddedBox(builders[BOX_LAYER], DELETED_ALPHA | rgb & RGB_MASK, blockX, blockY, blockZ);
            }
        }
        if (deletion) return;
        if (ghost.getBlock() instanceof AbstractChestBlock<?>) {
            bakeChest(builders[CHEST_LAYER], ghost, blockX, blockY, blockZ);
            return;
        }
        blockQuads = 0;
        inflate = replacesRealBlock;
        if (blockRenderer == null) blockRenderer = new ModelBlockRenderer(false, true, Minecraft.getInstance().getBlockColors());
        var models = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        // Exact BlockState model; face culling checks the real world only, so touching ghosts both draw their shared faces.
        blockRenderer.tesselateBlock(BLOCK_OUT, blockX, blockY, blockZ, level, cursor, ghost, models.get(ghost), ghost.getSeed(cursor));
        if (blockQuads == 0) {
            // ponytail: states with no block model (beds, banners, shulkers, skulls, fluids) get flat map-color boxes;
            // upgrade is driving their block-entity renderers (like bakeChest does for chests) into a translucent buffer
            int mapColorBox = Config.INSTANCE.ghostOpacity << ALPHA_SHIFT | ghost.getMapColor(level, cursor).col;
            emitPaddedBox(builders[BOX_LAYER], mapColorBox, blockX, blockY, blockZ);
        }
    }

    private static void uploadLayers(Mesh mesh, BufferBuilder[] builders) {
        for (int layer = 0; layer < LAYER_COUNT; layer++) {
            try (MeshData built = builders[layer].build()) {
                if (built == null) continue;
                mesh.layers[layer].upload(built, LABEL);
            }
        }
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
        model.renderToBuffer(pose, mc.getAtlasManager().get(Sheets.chooseSprite(material, type)).wrap(chestBuilder), FULL_BRIGHT, OverlayTexture.NO_OVERLAY, Config.INSTANCE.ghostOpacity << ALPHA_SHIFT | RGB_MASK);
        pose.popPose();
    }

    // --- Geometry ---

    private static void emitPaddedBox(VertexConsumer consumer, int color, float blockX, float blockY, float blockZ) {
        emitFilled(consumer, color, blockX - PAD, blockY - PAD, blockZ - PAD, blockX + 1 + PAD, blockY + 1 + PAD, blockZ + 1 + PAD);
    }

    /** The twelve edges of the block as thin bars, each a small filled box. */
    private static void emitPaddedFrame(VertexConsumer consumer, int color, float blockX, float blockY, float blockZ) {
        float low = -PAD, high = 1 + PAD, inner = high - FRAME_EDGE;
        float[] edgeStarts = {low, inner};
        for (float first : edgeStarts) for (float second : edgeStarts) {
            emitFilled(consumer, color, blockX + low, blockY + first, blockZ + second,
                blockX + high, blockY + first + FRAME_EDGE, blockZ + second + FRAME_EDGE); // along X
            emitFilled(consumer, color, blockX + first, blockY + low, blockZ + second,
                blockX + first + FRAME_EDGE, blockY + high, blockZ + second + FRAME_EDGE); // along Y
            emitFilled(consumer, color, blockX + first, blockY + second, blockZ + low,
                blockX + first + FRAME_EDGE, blockY + second + FRAME_EDGE, blockZ + high); // along Z
        }
    }

    public static void emitFilled(VertexConsumer consumer, int color, float x0, float y0, float z0, float x1, float y1, float z1) {
        quad(consumer, color, x0, y0, z0, x1, y0, z0, x1, y1, z0, x0, y1, z0);
        quad(consumer, color, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1);
        quad(consumer, color, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1);
        quad(consumer, color, x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1);
        quad(consumer, color, x0, y0, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1);
        quad(consumer, color, x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1);
    }

    /** Emitted with both windings so the quad shows from either side. */
    private static void quad(VertexConsumer consumer, int color,
                             float firstX, float firstY, float firstZ, float secondX, float secondY, float secondZ,
                             float thirdX, float thirdY, float thirdZ, float fourthX, float fourthY, float fourthZ) {
        consumer.addVertex(firstX, firstY, firstZ).setColor(color);
        consumer.addVertex(secondX, secondY, secondZ).setColor(color);
        consumer.addVertex(thirdX, thirdY, thirdZ).setColor(color);
        consumer.addVertex(fourthX, fourthY, fourthZ).setColor(color);
        consumer.addVertex(fourthX, fourthY, fourthZ).setColor(color);
        consumer.addVertex(thirdX, thirdY, thirdZ).setColor(color);
        consumer.addVertex(secondX, secondY, secondZ).setColor(color);
        consumer.addVertex(firstX, firstY, firstZ).setColor(color);
    }
}
