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
    private static BlockPos c1, c2;
    private static int version;

    private GhostSelection() {}

    static int size() { return selected.size(); }
    static boolean hasBox() { return c1 != null && c2 != null; }
    static boolean any() { return c1 != null || c2 != null || !selected.isEmpty(); }
    static LongOpenHashSet cells() { return selected; }

    static void clear() {
        selected.clear();
        c1 = c2 = null;
        version++;
    }

    static final double REACH = 256;

    /** Wand: a writable book held in ghost mode (the ghost inventory is the live one). */
    static boolean wand(Minecraft mc) {
        return GhostMode.active() && mc.player != null && mc.player.getMainHandItem().is(Items.WRITABLE_BOOK);
    }

    /** @param button 0 corner 1, 1 corner 2, 2 extend (middle). */
    static void click(Minecraft mc, int button) {
        HitResult h = mc.hitResult;
        // ponytail: Axiom infinite reach targets past vanilla range, where mc.hitResult misses; cast our own ray
        if (!(h instanceof BlockHitResult) || h.getType() != HitResult.Type.BLOCK) h = mc.player.pick(REACH, 1f, false);
        if (!(h instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK) return;
        BlockPos pos = hit.getBlockPos().immutable();
        if (button == 2) {
            if (!hasBox()) c1 = c2 = pos;
            else {
                BlockPos lo = new BlockPos(Math.min(c1.getX(), c2.getX()), Math.min(c1.getY(), c2.getY()), Math.min(c1.getZ(), c2.getZ()));
                BlockPos hi = new BlockPos(Math.max(c1.getX(), c2.getX()), Math.max(c1.getY(), c2.getY()), Math.max(c1.getZ(), c2.getZ()));
                c1 = new BlockPos(Math.min(lo.getX(), pos.getX()), Math.min(lo.getY(), pos.getY()), Math.min(lo.getZ(), pos.getZ()));
                c2 = new BlockPos(Math.max(hi.getX(), pos.getX()), Math.max(hi.getY(), pos.getY()), Math.max(hi.getZ(), pos.getZ()));
            }
            mc.player.sendOverlayMessage(Component.translatable("ghostwright.selection.extended", c1.toShortString(), c2.toShortString()));
        } else {
            if (button == 0) c1 = pos; else c2 = pos;
            mc.player.sendOverlayMessage(Component.translatable("ghostwright.selection.corner", button + 1, pos.getX(), pos.getY(), pos.getZ()));
        }
        version++;
    }

    /** Add (or remove) every ghost cell inside the box; returns how many changed. */
    static int box(boolean add) {
        if (!hasBox()) return 0;
        int n = apply(GhostLayer.bySection, c1, c2, add, selected);
        version++;
        return n;
    }

    /** Pure logic, inclusive corners in any order. */
    static int apply(Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells, BlockPos a, BlockPos b, boolean add, LongOpenHashSet into) {
        int x0 = Math.min(a.getX(), b.getX()), x1 = Math.max(a.getX(), b.getX());
        int y0 = Math.min(a.getY(), b.getY()), y1 = Math.max(a.getY(), b.getY());
        int z0 = Math.min(a.getZ(), b.getZ()), z1 = Math.max(a.getZ(), b.getZ());
        int n = 0;
        for (var section : cells.values())
            for (var it = section.keySet().iterator(); it.hasNext(); ) {
                long p = it.nextLong();
                int x = BlockPos.getX(p), y = BlockPos.getY(p), z = BlockPos.getZ(p);
                if (x < x0 || x > x1 || y < y0 || y > y1 || z < z0 || z > z1) continue;
                if (add ? into.add(p) : into.remove(p)) n++;
            }
        return n;
    }

    /** Drop selected cells that are no ghost change: gone from the slot, or identical to the server block. */
    static int trim(Minecraft mc) {
        int n = 0;
        for (var it = selected.iterator(); it.hasNext(); ) {
            long p = it.nextLong();
            var section = GhostLayer.bySection.get(SectionPos.blockToSection(p));
            BlockState ghost = section == null ? null : section.get(p);
            if (ghost == null || mc.level != null && ghost == GhostLayer.realState(mc.level, BlockPos.of(p), p)) { it.remove(); n++; }
        }
        version++;
        return n;
    }

    /** The selected cells as a section map (for the book encoder). */
    static Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> subset(
            Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells, LongOpenHashSet only) {
        var out = new Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>>();
        for (var e : cells.long2ObjectEntrySet()) {
            Long2ObjectOpenHashMap<BlockState> keep = null;
            for (var c : e.getValue().long2ObjectEntrySet())
                if (only.contains(c.getLongKey())) {
                    if (keep == null) keep = new Long2ObjectOpenHashMap<>();
                    keep.put(c.getLongKey(), c.getValue());
                }
            if (keep != null) out.put(e.getLongKey(), keep);
        }
        return out;
    }

    // ---- render: one buffer, rebuilt only when the selection or corners change ----

    private static GpuBuffer buf;
    private static StagedVertexBuffer.ExecuteInfo info;
    private static GpuBuffer infoIndex;
    private static int indexCount, builtVersion = -1, ax, ay, az;
    private static boolean builtWand;
    private static long builtStamp;
    private static ByteBufferBuilder bytes;

    static void render(LevelRenderContext ctx) {
        Minecraft mc = Minecraft.getInstance();
        // ponytail: edit highlight rebakes every 10 ticks while the wand is held; hook a GhostLayer version if that shows in a profile
        boolean w = wand(mc);
        long stamp = w && mc.level != null ? mc.level.getGameTime() / 10 : -1;
        if (builtVersion != version || builtWand != w || w && stamp != builtStamp) { builtWand = w; builtStamp = stamp; bake(mc); }
        if (buf == null || !GhostMode.active()) return;
        CameraRenderState cam = ctx.levelState().cameraRenderState;
        RenderSystem.AutoStorageIndexBuffer seq = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        GpuBuffer index = seq.getBuffer(indexCount);
        if (info == null || infoIndex != index) {
            info = new StagedVertexBuffer.ExecuteInfo(buf, index, seq.type(), 0, 0, indexCount, PrimitiveTopology.QUADS);
            infoIndex = index;
        }
        Matrix4fStack stack = RenderSystem.getModelViewStack();
        stack.pushMatrix();
        try {
            stack.set(DeletionRenderer.view(new Matrix4f(), cam.viewRotationMatrix,
                (float) (ax - cam.pos.x), (float) (ay - cam.pos.y), (float) (az - cam.pos.z), true));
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
        if (buf != null) buf.close();
        buf = null;
        info = null;
        indexCount = 0;
        boolean edits = builtWand && mc.player != null;
        if (!any() && !edits) return;
        BlockPos at = c1 != null ? c1 : c2 != null ? c2 : !selected.isEmpty() ? BlockPos.of(selected.iterator().nextLong()) : mc.player.blockPosition();
        ax = Math.floorDiv(at.getX(), ANCHOR_GRID) * ANCHOR_GRID;
        ay = Math.floorDiv(at.getY(), ANCHOR_GRID) * ANCHOR_GRID;
        az = Math.floorDiv(at.getZ(), ANCHOR_GRID) * ANCHOR_GRID;
        if (bytes == null) bytes = new ByteBufferBuilder(1 << 16);
        BufferBuilder bb = new BufferBuilder(bytes, PrimitiveTopology.QUADS, RenderTypes.debugFilledBox().format());
        if (c1 != null || c2 != null) {
            BlockPos a = c1 != null ? c1 : c2, b = c2 != null ? c2 : c1;
            DeletionRenderer.color = 0x18FFFFFF; // box; one corner set draws that single block
            DeletionRenderer.emitFilled(bb, Math.min(a.getX(), b.getX()) - ax, Math.min(a.getY(), b.getY()) - ay, Math.min(a.getZ(), b.getZ()) - az,
                Math.max(a.getX(), b.getX()) + 1 - ax, Math.max(a.getY(), b.getY()) + 1 - ay, Math.max(a.getZ(), b.getZ()) + 1 - az);
        }
        int drawn = 0;
        if (edits) { // wand held: tint every edit near the player, green placed, red broken
            BlockPos me = mc.player.blockPosition();
            for (var section : GhostLayer.bySection.values())
                for (var e : section.long2ObjectEntrySet()) {
                    long p = e.getLongKey();
                    if (selected.contains(p)) continue;
                    BlockPos pos = BlockPos.of(p);
                    if (pos.distManhattan(me) > EDIT_RANGE || drawn++ >= MAX_DRAWN) continue;
                    DeletionRenderer.color = e.getValue().isAir() ? 0x30FF3030 : 0x3030FF30;
                    float x = pos.getX() - ax, y = pos.getY() - ay, z = pos.getZ() - az;
                    DeletionRenderer.emitFilled(bb, x - .005f, y - .005f, z - .005f, x + 1.005f, y + 1.005f, z + 1.005f);
                }
        }
        DeletionRenderer.color = 0x4000FFFF;
        for (var it = selected.iterator(); it.hasNext() && drawn++ < MAX_DRAWN; ) {
            long p = it.nextLong();
            float x = BlockPos.getX(p) - ax, y = BlockPos.getY(p) - ay, z = BlockPos.getZ(p) - az;
            DeletionRenderer.emitFilled(bb, x - .01f, y - .01f, z - .01f, x + 1.01f, y + 1.01f, z + 1.01f);
        }
        try (MeshData mesh = bb.build()) {
            if (mesh == null) return;
            indexCount = mesh.drawState().indexCount();
            buf = RenderSystem.getDevice().createBuffer(LABEL, GpuBuffer.USAGE_VERTEX, mesh.vertexBuffer());
        }
    }
}
