package dev.ghostwright;

import dev.ghostwright.render.BakedLayer;
import dev.ghostwright.render.DeletionRenderer;
import dev.ghostwright.render.SectionedCells;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;

/** Box selection of ghost cells in the active slot (the book-export wand). Client-only, nothing is sent. */
public final class GhostSelection {
    static final double REACH = 256;

    // ponytail: only this many selected cells are tinted (the selection itself is unbounded); chunk into per-section meshes to lift it
    private static final int MAX_DRAWN = 4096;
    private static final int EDIT_RANGE = 96;
    private static final int BYTE_BUFFER_INITIAL_SIZE = 1 << 16;
    private static final Supplier<String> LABEL = () -> "ghostwright selection";

    private static final int FIRST_CORNER_BUTTON = 0, SECOND_CORNER_BUTTON = 1, EXTEND_BUTTON = 2;

    private static final int BOX_COLOR = 0x18FFFFFF;
    private static final int BROKEN_EDIT_COLOR = 0x30FF3030;
    private static final int PLACED_EDIT_COLOR = 0x3030FF30;
    private static final int SELECTED_COLOR = 0x4000FFFF;
    private static final float EDIT_PAD = .005f;
    private static final float SELECTED_PAD = .01f;
    private static final int REBAKE_TICKS = 10;

    private static final LongOpenHashSet selected = new LongOpenHashSet();
    private static BlockPos firstCorner, secondCorner;
    private static int version;

    // Render state: one buffer, rebuilt only when the selection or corners change.
    private static final BakedLayer layer = new BakedLayer();
    private static int builtVersion = -1, anchorX, anchorY, anchorZ;
    private static boolean builtWand;
    private static long builtStamp;
    private static ByteBufferBuilder bytes;

    /** Inclusive block bounds. */
    private record BlockBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        static BlockBox spanning(BlockPos cornerA, BlockPos cornerB) {
            return new BlockBox(Math.min(cornerA.getX(), cornerB.getX()), Math.min(cornerA.getY(), cornerB.getY()), Math.min(cornerA.getZ(), cornerB.getZ()),
                Math.max(cornerA.getX(), cornerB.getX()), Math.max(cornerA.getY(), cornerB.getY()), Math.max(cornerA.getZ(), cornerB.getZ()));
        }

        BlockBox including(BlockPos pos) {
            return new BlockBox(Math.min(minX, pos.getX()), Math.min(minY, pos.getY()), Math.min(minZ, pos.getZ()),
                Math.max(maxX, pos.getX()), Math.max(maxY, pos.getY()), Math.max(maxZ, pos.getZ()));
        }

        boolean contains(int x, int y, int z) {
            return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
        }

        BlockPos minCorner() { return new BlockPos(minX, minY, minZ); }
        BlockPos maxCorner() { return new BlockPos(maxX, maxY, maxZ); }
    }

    private GhostSelection() {}

    public static int size() { return selected.size(); }
    public static boolean hasBox() { return firstCorner != null && secondCorner != null; }
    public static boolean any() { return firstCorner != null || secondCorner != null || !selected.isEmpty(); }
    static LongOpenHashSet cells() { return selected; }

    public static void clear() {
        selected.clear();
        firstCorner = secondCorner = null;
        version++;
    }

    /** Wand: a writable book held in ghost mode (the ghost inventory is the live one). */
    static boolean wand(Minecraft mc) {
        return GhostMode.active() && mc.player != null && mc.player.getMainHandItem().is(Items.WRITABLE_BOOK);
    }

    /** @param button 0 corner 1, 1 corner 2, 2 extend (middle). */
    static void click(Minecraft mc, int button) {
        HitResult hitResult = mc.hitResult;
        // ponytail: Axiom infinite reach targets past vanilla range, where mc.hitResult misses; cast our own ray
        if (hitResult == null || hitResult.getType() != HitResult.Type.BLOCK) hitResult = mc.player.pick(REACH, 1f, false);
        if (!(hitResult instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;
        BlockPos pos = hit.getBlockPos().immutable();
        if (button == EXTEND_BUTTON) {
            if (!hasBox()) {
                firstCorner = secondCorner = pos;
            } else {
                BlockBox extended = BlockBox.spanning(firstCorner, secondCorner).including(pos);
                firstCorner = extended.minCorner();
                secondCorner = extended.maxCorner();
            }
            mc.player.sendOverlayMessage(Component.translatable("ghostwright.selection.extended", firstCorner.toShortString(), secondCorner.toShortString()));
        } else {
            if (button == FIRST_CORNER_BUTTON) firstCorner = pos; else secondCorner = pos;
            mc.player.sendOverlayMessage(Component.translatable("ghostwright.selection.corner", button + 1, pos.getX(), pos.getY(), pos.getZ()));
        }
        version++;
    }

    /** Add (or remove) every ghost cell inside the box; returns how many changed. */
    public static int box(boolean add) {
        if (!hasBox()) return 0;
        int changed = apply(GhostLayer.bySection, firstCorner, secondCorner, add, selected);
        version++;
        return changed;
    }

    /** Pure logic, inclusive corners in any order. */
    static int apply(SectionedCells cells, BlockPos cornerA, BlockPos cornerB, boolean add, LongOpenHashSet into) {
        BlockBox box = BlockBox.spanning(cornerA, cornerB);
        int changed = 0;
        for (var section : cells.values())
            for (var iterator = section.keySet().iterator(); iterator.hasNext(); ) {
                long packed = iterator.nextLong();
                if (!box.contains(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed))) continue;
                if (add ? into.add(packed) : into.remove(packed)) changed++;
            }
        return changed;
    }

    /** Drop selected cells that are no ghost change: gone from the slot, or identical to the server block. */
    public static int trim(Minecraft mc) {
        int removed = 0;
        for (var iterator = selected.iterator(); iterator.hasNext(); ) {
            long packed = iterator.nextLong();
            BlockState ghost = GhostLayer.bySection.cellAt(packed);
            if (ghost == null || mc.level != null && ghost == GhostLayer.realState(mc.level, BlockPos.of(packed), packed)) { iterator.remove(); removed++; }
        }
        version++;
        return removed;
    }

    /** The selected cells as a section map (for the book encoder). */
    static SectionedCells subset(SectionedCells cells, LongOpenHashSet only) {
        SectionedCells out = new SectionedCells();
        for (var sectionEntry : cells.long2ObjectEntrySet())
            for (var cellEntry : sectionEntry.getValue().long2ObjectEntrySet())
                if (only.contains(cellEntry.getLongKey())) out.putCell(cellEntry.getLongKey(), cellEntry.getValue());
        return out;
    }

    // --- Render ---

    static void render(LevelRenderContext context) {
        Minecraft mc = Minecraft.getInstance();
        // ponytail: edit highlight rebakes every REBAKE_TICKS ticks while the wand is held; hook a GhostLayer version if that shows in a profile
        boolean wandHeld = wand(mc);
        long stamp = wandHeld && mc.level != null ? mc.level.getGameTime() / REBAKE_TICKS : -1;
        if (builtVersion != version || builtWand != wandHeld || wandHeld && stamp != builtStamp) { builtWand = wandHeld; builtStamp = stamp; bake(mc); }
        if (layer.isEmpty() || !GhostMode.active()) return;
        CameraRenderState camera = context.levelState().cameraRenderState;
        RenderSystem.AutoStorageIndexBuffer sequentialIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer indexBuffer = sequentialIndices.getBuffer(layer.indexCount());
        Matrix4fStack stack = RenderSystem.getModelViewStack();
        stack.pushMatrix();
        try {
            stack.set(DeletionRenderer.view(new Matrix4f(), camera.viewRotationMatrix,
                (float) (anchorX - camera.pos.x), (float) (anchorY - camera.pos.y), (float) (anchorZ - camera.pos.z), true));
            try (RenderPass pass = BakedLayer.openMainTargetPass(LABEL)) {
                layer.draw(RenderTypes.debugFilledBox().prepare(), pass, indexBuffer, sequentialIndices);
            }
        } finally {
            stack.popMatrix();
        }
    }

    private static void bake(Minecraft mc) {
        builtVersion = version;
        layer.free();
        boolean edits = builtWand && mc.player != null;
        if (!any() && !edits) return;
        BlockPos at = firstCorner != null ? firstCorner : secondCorner != null ? secondCorner : !selected.isEmpty() ? BlockPos.of(selected.iterator().nextLong()) : mc.player.blockPosition();
        anchorX = AnchorGrid.snap(at.getX());
        anchorY = AnchorGrid.snap(at.getY());
        anchorZ = AnchorGrid.snap(at.getZ());
        if (bytes == null) bytes = new ByteBufferBuilder(BYTE_BUFFER_INITIAL_SIZE);
        BufferBuilder builder = new BufferBuilder(bytes, PrimitiveTopology.QUADS, RenderTypes.debugFilledBox().format());
        bakeBox(builder);
        int drawn = edits ? bakeNearbyEdits(builder, mc.player.blockPosition()) : 0;
        bakeSelectedCells(builder, drawn);
        try (MeshData mesh = builder.build()) {
            if (mesh == null) return;
            layer.upload(mesh, LABEL);
        }
    }

    /** One corner set draws that single block. */
    private static void bakeBox(BufferBuilder builder) {
        if (firstCorner == null && secondCorner == null) return;
        BlockBox box = BlockBox.spanning(firstCorner != null ? firstCorner : secondCorner, secondCorner != null ? secondCorner : firstCorner);
        DeletionRenderer.emitFilled(builder, BOX_COLOR, box.minX() - anchorX, box.minY() - anchorY, box.minZ() - anchorZ,
            box.maxX() + 1 - anchorX, box.maxY() + 1 - anchorY, box.maxZ() + 1 - anchorZ);
    }

    /** Wand held: tint every edit near the player, green placed, red broken. Returns how many were drawn. */
    private static int bakeNearbyEdits(BufferBuilder builder, BlockPos player) {
        int drawn = 0;
        for (var section : GhostLayer.bySection.values())
            for (var entry : section.long2ObjectEntrySet()) {
                long packed = entry.getLongKey();
                if (selected.contains(packed)) continue;
                BlockPos pos = BlockPos.of(packed);
                if (pos.distManhattan(player) > EDIT_RANGE || drawn++ >= MAX_DRAWN) continue;
                int color = entry.getValue().isAir() ? BROKEN_EDIT_COLOR : PLACED_EDIT_COLOR;
                emitPaddedCell(builder, color, packed, EDIT_PAD);
            }
        return drawn;
    }

    private static void bakeSelectedCells(BufferBuilder builder, int alreadyDrawn) {
        int drawn = alreadyDrawn;
        for (var iterator = selected.iterator(); iterator.hasNext() && drawn++ < MAX_DRAWN; )
            emitPaddedCell(builder, SELECTED_COLOR, iterator.nextLong(), SELECTED_PAD);
    }

    private static void emitPaddedCell(BufferBuilder builder, int color, long packed, float pad) {
        float cellX = BlockPos.getX(packed) - anchorX, cellY = BlockPos.getY(packed) - anchorY, cellZ = BlockPos.getZ(packed) - anchorZ;
        DeletionRenderer.emitFilled(builder, color, cellX - pad, cellY - pad, cellZ - pad, cellX + 1 + pad, cellY + 1 + pad, cellZ + 1 + pad);
    }
}
