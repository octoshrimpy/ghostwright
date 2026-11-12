package dev.ghostwright;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

/** Box selection of ghost cells in the active slot (the book-export wand). Client-only, nothing is sent. */
final class GhostSelection {
    // ponytail: only this many selected cells are tinted (the selection itself is unbounded); chunk into per-section meshes to lift it
    private static final int MAX_DRAWN = 4096;
    private static final int ANCHOR_GRID = 1024;
    private static final int EDIT_RANGE = 96;
    private static final Supplier<String> LABEL = () -> "ghostwright selection";
    private static final LongOpenHashSet selected = new LongOpenHashSet();
    private static BlockPos firstCorner, secondCorner;
    private static int version;

    private GhostSelection() {}

    static int size() { return selected.size(); }
    static boolean hasBox() { return firstCorner != null && secondCorner != null; }
    static boolean any() { return firstCorner != null || secondCorner != null || !selected.isEmpty(); }
    static LongOpenHashSet cells() { return selected; }

    static void clear() {
        selected.clear();
        firstCorner = secondCorner = null;
        version++;
    }

    static final double REACH = 256;

    /** Wand: a writable book held in ghost mode (the ghost inventory is the live one). */
    static boolean wand(Minecraft mc) {
        return GhostMode.active() && mc.player != null && mc.player.getMainHandItem().is(Items.WRITABLE_BOOK);
    }

    /** @param button 0 corner 1, 1 corner 2, 2 extend (middle). */
    static void click(Minecraft mc, int button) {
        HitResult hitResult = mc.hitResult;
        // ponytail: Axiom infinite reach targets past vanilla range, where mc.hitResult misses; cast our own ray
        if (!(hitResult instanceof BlockHitResult) || hitResult.getType() != HitResult.Type.BLOCK) hitResult = mc.player.pick(REACH, 1f, false);
        if (!(hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;
        BlockPos pos = hit.getBlockPos().immutable();
        if (button == 2) {
            if (!hasBox()) firstCorner = secondCorner = pos;
            else {
                BlockPos lo = new BlockPos(Math.min(firstCorner.getX(), secondCorner.getX()), Math.min(firstCorner.getY(), secondCorner.getY()), Math.min(firstCorner.getZ(), secondCorner.getZ()));
                BlockPos hi = new BlockPos(Math.max(firstCorner.getX(), secondCorner.getX()), Math.max(firstCorner.getY(), secondCorner.getY()), Math.max(firstCorner.getZ(), secondCorner.getZ()));
                firstCorner = new BlockPos(Math.min(lo.getX(), pos.getX()), Math.min(lo.getY(), pos.getY()), Math.min(lo.getZ(), pos.getZ()));
                secondCorner = new BlockPos(Math.max(hi.getX(), pos.getX()), Math.max(hi.getY(), pos.getY()), Math.max(hi.getZ(), pos.getZ()));
            }
            mc.player.sendOverlayMessage(Component.translatable("ghostwright.selection.extended", firstCorner.toShortString(), secondCorner.toShortString()));
        } else {
            if (button == 0) firstCorner = pos; else secondCorner = pos;
            mc.player.sendOverlayMessage(Component.translatable("ghostwright.selection.corner", button + 1, pos.getX(), pos.getY(), pos.getZ()));
        }
        version++;
    }

    /** Add (or remove) every ghost cell inside the box; returns how many changed. */
    static int box(boolean add) {
        if (!hasBox()) return 0;
        int changed = apply(GhostLayer.bySection, firstCorner, secondCorner, add, selected);
        version++;
        return changed;
    }

    /** Pure logic, inclusive corners in any order. */
    static int apply(Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells, BlockPos cornerA, BlockPos cornerB, boolean add, LongOpenHashSet into) {
        int minX = Math.min(cornerA.getX(), cornerB.getX()), maxX = Math.max(cornerA.getX(), cornerB.getX());
        int minY = Math.min(cornerA.getY(), cornerB.getY()), maxY = Math.max(cornerA.getY(), cornerB.getY());
        int minZ = Math.min(cornerA.getZ(), cornerB.getZ()), maxZ = Math.max(cornerA.getZ(), cornerB.getZ());
        int changed = 0;
        for (var section : cells.values())
            for (var iterator = section.keySet().iterator(); iterator.hasNext(); ) {
                long packed = iterator.nextLong();
                int cellX = BlockPos.getX(packed), cellY = BlockPos.getY(packed), cellZ = BlockPos.getZ(packed);
                if (cellX < minX || cellX > maxX || cellY < minY || cellY > maxY || cellZ < minZ || cellZ > maxZ) continue;
                if (add ? into.add(packed) : into.remove(packed)) changed++;
            }
        return changed;
    }

    /** Drop selected cells that are no ghost change: gone from the slot, or identical to the server block. */
    static int trim(Minecraft mc) {
        int removed = 0;
        for (var iterator = selected.iterator(); iterator.hasNext(); ) {
            long packed = iterator.nextLong();
            var section = GhostLayer.bySection.get(SectionPos.blockToSection(packed));
            BlockState ghost = section == null ? null : section.get(packed);
            if (ghost == null || mc.level != null && ghost == GhostLayer.realState(mc.level, BlockPos.of(packed), packed)) { iterator.remove(); removed++; }
        }
        version++;
        return removed;
    }

    /** The selected cells as a section map (for the book encoder). */
    static Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> subset(
            Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells, LongOpenHashSet only) {
        var out = new Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>>();
        for (var sectionEntry : cells.long2ObjectEntrySet()) {
            Long2ObjectOpenHashMap<BlockState> keep = null;
            for (var cellEntry : sectionEntry.getValue().long2ObjectEntrySet())
                if (only.contains(cellEntry.getLongKey())) {
                    if (keep == null) keep = new Long2ObjectOpenHashMap<>();
                    keep.put(cellEntry.getLongKey(), cellEntry.getValue());
                }
            if (keep != null) out.put(sectionEntry.getLongKey(), keep);
        }
        return out;
    }

    // ---- render: one buffer, rebuilt only when the selection or corners change ----

    private static GpuBuffer selectionBuffer;
    private static StagedVertexBuffer.ExecuteInfo info;
    private static GpuBuffer infoIndex;
    private static int indexCount, builtVersion = -1, anchorX, anchorY, anchorZ;
    private static boolean builtWand;
    private static long builtStamp;
    private static ByteBufferBuilder bytes;

    static void render(LevelRenderContext context) {
        Minecraft mc = Minecraft.getInstance();
        // ponytail: edit highlight rebakes every 10 ticks while the wand is held; hook a GhostLayer version if that shows in a profile
        boolean wandHeld = wand(mc);
        long stamp = wandHeld && mc.level != null ? mc.level.getGameTime() / 10 : -1;
        if (builtVersion != version || builtWand != wandHeld || wandHeld && stamp != builtStamp) { builtWand = wandHeld; builtStamp = stamp; bake(mc); }
        if (selectionBuffer == null || !GhostMode.active()) return;
        CameraRenderState camera = context.levelState().cameraRenderState;
        RenderSystem.AutoStorageIndexBuffer sequentialIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer index = sequentialIndices.getBuffer(indexCount);
        if (info == null || infoIndex != index) {
            info = new StagedVertexBuffer.ExecuteInfo(selectionBuffer, index, sequentialIndices.type(), 0, 0, indexCount, PrimitiveTopology.QUADS);
            infoIndex = index;
        }
        Matrix4fStack stack = RenderSystem.getModelViewStack();
        stack.pushMatrix();
        try {
            stack.set(DeletionRenderer.view(new Matrix4f(), camera.viewRotationMatrix,
                (float) (anchorX - camera.pos.x), (float) (anchorY - camera.pos.y), (float) (anchorZ - camera.pos.z), true));
            var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    LABEL, target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
                RenderTypes.debugFilledBox().prepare().drawFromBuffer(info, pass);
            }
        } finally {
            stack.popMatrix();
        }
    }

    private static void bake(Minecraft mc) {
        builtVersion = version;
        if (selectionBuffer != null) selectionBuffer.close();
        selectionBuffer = null;
        info = null;
        indexCount = 0;
        boolean edits = builtWand && mc.player != null;
        if (!any() && !edits) return;
        BlockPos at = firstCorner != null ? firstCorner : secondCorner != null ? secondCorner : !selected.isEmpty() ? BlockPos.of(selected.iterator().nextLong()) : mc.player.blockPosition();
        anchorX = Math.floorDiv(at.getX(), ANCHOR_GRID) * ANCHOR_GRID;
        anchorY = Math.floorDiv(at.getY(), ANCHOR_GRID) * ANCHOR_GRID;
        anchorZ = Math.floorDiv(at.getZ(), ANCHOR_GRID) * ANCHOR_GRID;
        if (bytes == null) bytes = new ByteBufferBuilder(1 << 16);
        BufferBuilder builder = new BufferBuilder(bytes, PrimitiveTopology.QUADS, RenderTypes.debugFilledBox().format());
        if (firstCorner != null || secondCorner != null) {
            BlockPos cornerA = firstCorner != null ? firstCorner : secondCorner, cornerB = secondCorner != null ? secondCorner : firstCorner;
            DeletionRenderer.color = 0x18FFFFFF; // box; one corner set draws that single block
            DeletionRenderer.emitFilled(builder, Math.min(cornerA.getX(), cornerB.getX()) - anchorX, Math.min(cornerA.getY(), cornerB.getY()) - anchorY, Math.min(cornerA.getZ(), cornerB.getZ()) - anchorZ,
                Math.max(cornerA.getX(), cornerB.getX()) + 1 - anchorX, Math.max(cornerA.getY(), cornerB.getY()) + 1 - anchorY, Math.max(cornerA.getZ(), cornerB.getZ()) + 1 - anchorZ);
        }
        int drawn = 0;
        if (edits) { // wand held: tint every edit near the player, green placed, red broken
            BlockPos me = mc.player.blockPosition();
            for (var section : GhostLayer.bySection.values())
                for (var entry : section.long2ObjectEntrySet()) {
                    long packed = entry.getLongKey();
                    if (selected.contains(packed)) continue;
                    BlockPos pos = BlockPos.of(packed);
                    if (pos.distManhattan(me) > EDIT_RANGE || drawn++ >= MAX_DRAWN) continue;
                    DeletionRenderer.color = entry.getValue().isAir() ? 0x30FF3030 : 0x3030FF30;
                    float cellX = pos.getX() - anchorX, cellY = pos.getY() - anchorY, cellZ = pos.getZ() - anchorZ;
                    DeletionRenderer.emitFilled(builder, cellX - .005f, cellY - .005f, cellZ - .005f, cellX + 1.005f, cellY + 1.005f, cellZ + 1.005f);
                }
        }
        DeletionRenderer.color = 0x4000FFFF;
        for (var iterator = selected.iterator(); iterator.hasNext() && drawn++ < MAX_DRAWN; ) {
            long packed = iterator.nextLong();
            float cellX = BlockPos.getX(packed) - anchorX, cellY = BlockPos.getY(packed) - anchorY, cellZ = BlockPos.getZ(packed) - anchorZ;
            DeletionRenderer.emitFilled(builder, cellX - .01f, cellY - .01f, cellZ - .01f, cellX + 1.01f, cellY + 1.01f, cellZ + 1.01f);
        }
        try (MeshData mesh = builder.build()) {
            if (mesh == null) return;
            indexCount = mesh.drawState().indexCount();
            selectionBuffer = RenderSystem.getDevice().createBuffer(LABEL, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer());
        }
    }
}
