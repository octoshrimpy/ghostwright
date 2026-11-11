package dev.ghostwright;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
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
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

/**
 * Red outlines over real blocks that a ghost edit deleted, and (when shown outside ghost mode) translucent
 * boxes tinted by block map color where a ghost edit placed a block.
 * One persistent GPU buffer per section, rebaked only when that section is marked dirty
 * (deletion change, block update, chunk load). The frame path only culls, sorts and draws.
 */
public final class DeletionRenderer {
    // Color and thickness are baked into vertices; read from Config at bake time (configChanged rebakes all, incl. on mode/H toggles).
    private static int color;
    private static float t;                      // half line thickness
    private static final float PAD = 0.004f;    // keep lines off the block faces
    private static final int PLACED_ALPHA = 0x80 << 24;
    private static final int BAKE_SECTIONS_PER_FRAME = 8;
    private static final int ANCHOR_GRID = 1024;  // vertices are baked relative to this grid to keep float precision
    private static final Supplier<String> LABEL = () -> "ghostwright deletions";

    private static final class Mesh {
        final long section;
        final AABB box;
        final double cx, cy, cz;
        boolean dirty = true;
        GpuBuffer buffer;
        int indexCount, boxes;
        StagedVertexBuffer.ExecuteInfo info;
        GpuBuffer infoIndex;

        Mesh(long section) {
            this.section = section;
            int x = SectionPos.sectionToBlockCoord(SectionPos.x(section));
            int y = SectionPos.sectionToBlockCoord(SectionPos.y(section));
            int z = SectionPos.sectionToBlockCoord(SectionPos.z(section));
            box = new AABB(x, y, z, x + 16, y + 16, z + 16);
            cx = x + 8; cy = y + 8; cz = z + 8;
        }

        void free() {
            if (buffer != null) buffer.close();
            buffer = null;
            info = null;
            indexCount = boxes = 0;
        }
    }

    private static final Long2ObjectOpenHashMap<Mesh> meshes = new Long2ObjectOpenHashMap<>();
    private static final ArrayList<Mesh> list = new ArrayList<>();
    private static int dirtyCount;
    private static long[] order = new long[64];
    private static final Matrix4f modelView = new Matrix4f();
    private static final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
    private static ByteBufferBuilder bytes;
    private static int anchorX, anchorY, anchorZ;

    static void markDirty(long section) {
        Mesh m = meshes.get(section);
        if (m == null) {
            m = new Mesh(section);
            meshes.put(section, m);
            list.add(m);
            dirtyCount++;
        } else if (!m.dirty) {
            m.dirty = true;
            dirtyCount++;
        }
    }

    /** ClientLevel block change hook: one hash lookup, nothing else. */
    public static void blockChanged(BlockPos pos) {
        if (meshes.isEmpty()) return;
        Mesh m = meshes.get(SectionPos.blockToSection(pos.asLong()));
        if (m != null && !m.dirty) {
            m.dirty = true;
            dirtyCount++;
        }
    }

    static void chunkLoaded(ClientLevel level, int cx, int cz) {
        if (meshes.isEmpty()) return;
        for (int sy = level.getMinSectionY(); sy <= level.getMaxSectionY(); sy++) {
            Mesh m = meshes.get(SectionPos.asLong(cx, sy, cz));
            if (m != null && !m.dirty) {
                m.dirty = true;
                dirtyCount++;
            }
        }
    }

    /** Color/thickness changed: every mesh is stale. */
    static void configChanged() {
        for (int i = 0; i < list.size(); i++) {
            Mesh m = list.get(i);
            if (!m.dirty) { m.dirty = true; dirtyCount++; }
        }
    }

    // By default outlines show only while ghost mode is off; while on, the deleted blocks are hidden as local air.
    private static boolean outlines() {
        return Config.INSTANCE.showDeletionOutlines && !(Config.INSTANCE.outlinesOnlyOutsideGhost && GhostMode.active());
    }

    /** In ghost mode the ghost blocks are real local blocks, so boxes only draw outside it. */
    private static boolean placements() {
        return Config.INSTANCE.showGhostBlocks && !GhostMode.active();
    }

    static void clear() {
        for (Mesh m : list) m.free();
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
            for (int i = 0; i < list.size(); i++) {
                Mesh m = list.get(i);
                if (!m.dirty) { m.dirty = true; dirtyCount++; }
            }
        }

        if (dirtyCount > 0) bakeNearest(level, px, py, pz, maxDistSq);

        // Cull whole sections, then sort the survivors by distance (index packed into the low bits).
        Frustum frustum = cam.cullFrustum;
        if (order.length < list.size()) order = new long[Integer.highestOneBit(list.size()) << 1];
        int n = 0;
        for (int i = 0; i < list.size(); i++) {
            Mesh m = list.get(i);
            if (m.buffer == null) continue;
            double dx = m.cx - px, dy = m.cy - py, dz = m.cz - pz;
            double d = dx * dx + dy * dy + dz * dz;
            if (d > maxDistSq || !frustum.isVisible(m.box)) continue;
            order[n++] = ((long) d << 24) | i;
        }
        if (n == 0) return;
        Arrays.sort(order, 0, n);

        RenderSystem.AutoStorageIndexBuffer seq = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        int maxIndex = 0;
        for (int k = 0; k < n; k++) maxIndex = Math.max(maxIndex, list.get((int) (order[k] & 0xFFFFFF)).indexCount);
        GpuBuffer index = seq.getBuffer(maxIndex);

        modelView.set(cam.viewRotationMatrix).translate((float) (anchorX - px), (float) (anchorY - py), (float) (anchorZ - pz));
        Matrix4fStack stack = RenderSystem.getModelViewStack();
        stack.pushMatrix();
        try {
            stack.set(modelView);
            PreparedRenderType prepared = RenderTypes.debugFilledBox().prepare();
            var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    LABEL, target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
                int drawn = 0;
                for (int k = 0; k < n && drawn < cfg.maxBoxes; k++) {
                    Mesh m = list.get((int) (order[k] & 0xFFFFFF));
                    if (m.info == null || m.infoIndex != index) {
                        m.info = new StagedVertexBuffer.ExecuteInfo(m.buffer, index, seq.type(), 0, 0, m.indexCount, PrimitiveTopology.QUADS);
                        m.infoIndex = index;
                    }
                    prepared.drawFromBuffer(m.info, pass);
                    drawn += m.boxes;
                }
            }
        } finally {
            stack.popMatrix();
        }
    }

    /** Rebuild dirty sections nearest-first, bounded by count and time. */
    private static void bakeNearest(ClientLevel level, double px, double py, double pz, double maxDistSq) {
        long start = System.nanoTime(), budget = (long) (Config.INSTANCE.bakeBudgetMs * 1_000_000L);
        t = Config.INSTANCE.lineThickness * 0.5f;
        for (int done = 0; done < BAKE_SECTIONS_PER_FRAME && dirtyCount > 0; done++) {
            int best = -1;
            double bestD = Double.MAX_VALUE;
            for (int i = 0; i < list.size(); i++) {
                Mesh m = list.get(i);
                if (!m.dirty) continue;
                double dx = m.cx - px, dy = m.cy - py, dz = m.cz - pz;
                double d = dx * dx + dy * dy + dz * dz;
                if (d < bestD) { bestD = d; best = i; }
            }
            if (best < 0) { dirtyCount = 0; return; }
            Mesh m = list.get(best);
            m.dirty = false;
            dirtyCount--;
            if (!bake(level, m)) {
                meshes.remove(m.section);
                int last = list.size() - 1;
                list.set(best, list.get(last));
                list.remove(last);
            }
            if (System.nanoTime() - start > budget) return;
        }
    }

    /** @return false when the section has no ghost edits left and the mesh should be dropped. */
    private static boolean bake(ClientLevel level, Mesh m) {
        m.free();
        Long2ObjectOpenHashMap<BlockState> cells = GhostLayer.bySection.get(m.section);
        if (cells == null) return false;
        // Unloaded chunk: draw nothing for now; the chunk-load hook marks it dirty again.
        if (!level.hasChunk(SectionPos.x(m.section), SectionPos.z(m.section))) return true;
        if (bytes == null) bytes = new ByteBufferBuilder(1 << 16);
        BufferBuilder bb = new BufferBuilder(bytes, PrimitiveTopology.QUADS, RenderTypes.debugFilledBox().format());
        int boxes = 0;
        int outlineColor = Config.INSTANCE.outlineColor;
        boolean outlines = outlines(), placements = placements();
        for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            Long2ObjectMap.Entry<BlockState> e = it.next();
            BlockState ghost = e.getValue();
            boolean deletion = ghost.isAir();
            if (deletion ? !outlines : !placements) continue;
            long packed = e.getLongKey();
            cursor.set(packed);
            if (GhostLayer.realState(level, cursor, packed) == ghost) continue; // real world already matches
            float x = cursor.getX() - anchorX, y = cursor.getY() - anchorY, z = cursor.getZ() - anchorZ;
            if (deletion) { color = outlineColor; emitBox(bb, x - PAD, y - PAD, z - PAD, x + 1 + PAD, y + 1 + PAD, z + 1 + PAD); }
            else {
                // ponytail: flat map-color boxes, not real block models; upgrade by baking the block model into a translucent buffer
                color = PLACED_ALPHA | ghost.getMapColor(level, cursor).col;
                emitFilled(bb, x - PAD, y - PAD, z - PAD, x + 1 + PAD, y + 1 + PAD, z + 1 + PAD);
            }
            boxes++;
        }
        try (MeshData mesh = bb.build()) {
            if (mesh == null) return true;
            m.indexCount = mesh.drawState().indexCount();
            m.buffer = RenderSystem.getDevice().createBuffer(LABEL, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer());
            m.boxes = boxes;
        }
        return true;
    }

    private static void emitFilled(VertexConsumer c, float x0, float y0, float z0, float x1, float y1, float z1) {
        quad(c, x0, y0, z0, x1, y0, z0, x1, y1, z0, x0, y1, z0);
        quad(c, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1);
        quad(c, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1);
        quad(c, x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1);
        quad(c, x0, y0, z0, x0, y1, z0, x0, y1, z1, x0, y0, z1);
        quad(c, x1, y0, z0, x1, y1, z0, x1, y1, z1, x1, y0, z1);
    }

    private static void emitBox(VertexConsumer c, float x0, float y0, float z0, float x1, float y1, float z1) {
        for (int i = 0; i < 4; i++) {
            float a = (i & 1) == 0 ? y0 : y1, b = (i & 2) == 0 ? z0 : z1;
            edgeX(c, x0, x1, a, b);
            a = (i & 1) == 0 ? x0 : x1;
            edgeY(c, y0, y1, a, b);
            b = (i & 2) == 0 ? y0 : y1;
            edgeZ(c, z0, z1, a, b);
        }
    }

    // Each edge is two crossed thin quads, emitted in both windings so culling never hides them.
    private static void edgeX(VertexConsumer c, float x0, float x1, float y, float z) {
        quad(c, x0, y - t, z, x1, y - t, z, x1, y + t, z, x0, y + t, z);
        quad(c, x0, y, z - t, x1, y, z - t, x1, y, z + t, x0, y, z + t);
    }

    private static void edgeY(VertexConsumer c, float y0, float y1, float x, float z) {
        quad(c, x - t, y0, z, x + t, y0, z, x + t, y1, z, x - t, y1, z);
        quad(c, x, y0, z - t, x, y0, z + t, x, y1, z + t, x, y1, z - t);
    }

    private static void edgeZ(VertexConsumer c, float z0, float z1, float x, float y) {
        quad(c, x - t, y, z0, x + t, y, z0, x + t, y, z1, x - t, y, z1);
        quad(c, x, y - t, z0, x, y + t, z0, x, y + t, z1, x, y - t, z1);
    }

    private static void quad(VertexConsumer c, float ax, float ay, float az, float bx, float by, float bz,
                             float cx, float cy, float cz, float dx, float dy, float dz) {
        c.addVertex(ax, ay, az).setColor(color);
        c.addVertex(bx, by, bz).setColor(color);
        c.addVertex(cx, cy, cz).setColor(color);
        c.addVertex(dx, dy, dz).setColor(color);
        c.addVertex(dx, dy, dz).setColor(color);
        c.addVertex(cx, cy, cz).setColor(color);
        c.addVertex(bx, by, bz).setColor(color);
        c.addVertex(ax, ay, az).setColor(color);
    }
}
