package dev.ghostwright.axiom;

import dev.ghostwright.GhostMode;

import dev.ghostwright.GhostLayer;
import dev.ghostwright.Ghostwright;

import com.moulberry.axiom.clipboard.Placement;
import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.render.regions.ChunkedBooleanRegion;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.moulberry.axiom.world_modification.BlockOrBiomeBuffer;
import com.moulberry.axiom.world_modification.Dispatcher;
import com.moulberry.axiom.world_modification.HistoryEntry;
import dev.ghostwright.GhostOperations.Recent;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.state.BlockState;

/** Everything typed against Axiom. Loaded only when Axiom is installed; see {@link GhostOperations#AXIOM}. */
public final class AxiomOperations {
    private AxiomOperations() {}

    private static final int UNKNOWN_BYTES = 0;
    private static final int ESTIMATED_BYTES_PER_SNAPSHOT_CELL = 24;

    private static boolean broken;

    /** A ghost discard, carried through Axiom's undo stack but never through its world-write path. */
    public record Change(Long2ObjectOpenHashMap<BlockState> snapshot, boolean discard) implements BlockOrBiomeBuffer {}

    /** A ghost entity edit, carried through Axiom's undo stack but never through its world-write path. */
    public record EntityChange(Runnable action) implements BlockOrBiomeBuffer {}

    /**
     * Called from the Dispatcher mixin instead of letting Axiom touch the world. The edit is already cancelled, so
     * if BlockBuffer's API changed (LinkageError) the edit is dropped with a warning; nothing reaches the world.
     */
    public static void redirect(BlockBuffer buffer) {
        try {
            redirectToGhostLayer(buffer);
        } catch (LinkageError exception) {
            if (!broken) Ghostwright.LOG.warn("Axiom BlockBuffer API changed; ghost edits are dropped", exception);
            broken = true;
            var player = Minecraft.getInstance().player;
            if (player != null) player.sendOverlayMessage(Component.translatable("ghostwright.axiom_incompatible"));
        }
    }

    private static void redirectToGhostLayer(BlockBuffer buffer) {
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null) return;
        GhostLayer.ensureLoaded(minecraft);
        IntArrayList coordinates = new IntArrayList(); // x, y, z per edited block
        ArrayList<String> states = new ArrayList<>();
        BlockPos.MutableBlockPos scratchPosition = new BlockPos.MutableBlockPos();
        buffer.forEach((blockX, blockY, blockZ, state) -> {
            if (state == BlockBuffer.EMPTY_STATE) return;
            coordinates.add(blockX);
            coordinates.add(blockY);
            coordinates.add(blockZ);
            states.add(GhostLayer.edit(level, BlockPos.asLong(blockX, blockY, blockZ), scratchPosition.set(blockX, blockY, blockZ), state));
        });
        GhostLayer.blueprint(minecraft, coordinates.toIntArray(), states.toArray(String[]::new));
    }

    /** The history push applies the ghost state. */
    public static void pushBlocks(List<BlockPos> positions, List<BlockState> before, List<BlockState> after, String description) {
        BlockBuffer forwards = new BlockBuffer(), backwards = new BlockBuffer();
        for (int index = 0; index < positions.size(); index++) {
            BlockPos position = positions.get(index);
            forwards.set(position.getX(), position.getY(), position.getZ(), after.get(index));
            backwards.set(position.getX(), position.getY(), position.getZ(), before.get(index));
        }
        Dispatcher.push(new HistoryEntry<BlockOrBiomeBuffer>(forwards, backwards, positions.getFirst().immutable(),
            description, UNKNOWN_BYTES, HistoryEntry.MODIFIER_CAN_BE_UNDONE_INGAME, null));
    }

    public static void pushDiscard(Long2ObjectOpenHashMap<BlockState> snapshot, BlockPos center, String description) {
        Dispatcher.push(new HistoryEntry<BlockOrBiomeBuffer>(new Change(snapshot, true), new Change(snapshot, false),
            center, description, snapshot.size() * ESTIMATED_BYTES_PER_SNAPSHOT_CELL, HistoryEntry.MODIFIER_CAN_BE_UNDONE_INGAME, null));
    }

    /** The history push runs {@code redo}; undo and redo then replay the actions through the Dispatcher mixin. */
    public static void pushEntityChange(Runnable undo, Runnable redo, BlockPos center, String description) {
        Dispatcher.push(new HistoryEntry<BlockOrBiomeBuffer>(new EntityChange(redo), new EntityChange(undo),
            center, description, UNKNOWN_BYTES, HistoryEntry.MODIFIER_CAN_BE_UNDONE_INGAME, null));
    }

    /** Whether Axiom's editor has a text field focused. */
    public static boolean typing() {
        return EditorUI.isEnabled() && EditorUI.getIO().getWantTextInput();
    }

    /** A history slot as Axiom lists it; {@code index} is the raw slot, which differs from {@code data.position()}. */
    private record HistoryRow(int index, Dispatcher.HistoryData data) {}

    /** Every real (non-selection) history slot, ghost or not. */
    private static List<HistoryRow> historyRows() {
        List<HistoryRow> rows = new ArrayList<>();
        for (int index = 0; index < Dispatcher.getHistoryDataCount(); index++) {
            Dispatcher.HistoryData data = Dispatcher.getHistoryData(index);
            if (data != null && !data.isActiveSelection()) rows.add(new HistoryRow(index, data));
        }
        return rows;
    }

    private static List<HistoryRow> ghostRows() {
        return historyRows().stream().filter(row -> isGhost(row.data)).toList();
    }

    public static List<Recent> recent() {
        if (!GhostMode.active()) return List.of();
        ArrayList<Recent> result = new ArrayList<>();
        for (HistoryRow row : ghostRows()) result.add(new Recent(row.index, row.data.entry(), row.data.entry().description()));
        Collections.reverse(result);
        return List.copyOf(result);
    }

    private static boolean isGhost(Dispatcher.HistoryData data) {
        if (data == null || data.isActiveSelection()) return false;
        Object forwards = data.entry().forwards();
        return forwards instanceof BlockBuffer || forwards instanceof Change || forwards instanceof EntityChange;
    }

    public static int position() {
        if (!GhostMode.active()) return -1;
        int applied = Dispatcher.getHistoryPosition(false);
        if (applied < 0) return -1;
        for (HistoryRow row : historyRows()) if (row.data.position() == applied) return row.index;
        return applied;
    }

    public static boolean canUndo() {
        return GhostMode.active() && Dispatcher.getHistoryPosition(false) >= 0;
    }

    public static boolean canRedo() {
        if (!GhostMode.active()) return false;
        int position = Dispatcher.getHistoryPosition(false);
        for (HistoryRow row : ghostRows()) if (row.data.position() > position) return true;
        return false;
    }

    public static void undo() {
        if (canUndo()) Dispatcher.setHistoryPosition(Dispatcher.getHistoryPosition(false) - 1);
    }

    public static void redo() {
        if (canRedo()) Dispatcher.setHistoryPosition(Dispatcher.getHistoryPosition(false) + 1);
    }

    public static void undoFrom(int historyIndex) {
        if (!GhostMode.active() || historyIndex < 0 || historyIndex >= Dispatcher.getHistoryDataCount()) return;
        Dispatcher.HistoryData data = Dispatcher.getHistoryData(historyIndex);
        if (!isGhost(data) || data.position() > Dispatcher.getHistoryPosition(false)) return;
        Dispatcher.setHistoryPosition(data.position() - 1);
    }

    public static boolean canEdit(Recent recent) {
        if (!GhostMode.active() || recent == null || recent.entry() == null
            || recent.index() < 0 || recent.index() >= Dispatcher.getHistoryDataCount()) return false;
        Dispatcher.HistoryData data = Dispatcher.getHistoryData(recent.index());
        return isGhost(data) && data.entry() == recent.entry()
            && data.position() <= Dispatcher.getHistoryPosition(false);
    }

    public static void edit(Recent recent) {
        if (!canEdit(recent)) return;
        ChunkedBooleanRegion region = new ChunkedBooleanRegion();
        HistoryEntry<?> entry = (HistoryEntry<?>) recent.entry();
        addCells(entry.forwards(), region);
        addCells(entry.backwards(), region);
        Selection.set(region);
        Selection.setShouldRenderSelection(true);
        openEditor();
    }

    private static void addCells(Object payload, ChunkedBooleanRegion region) {
        if (payload instanceof Change change) {
            for (long packed : change.snapshot().keySet())
                region.add(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed));
        } else if (payload instanceof BlockBuffer buffer) {
            buffer.forEach((blockX, blockY, blockZ, state) -> {
                if (state != BlockBuffer.EMPTY_STATE) region.add(blockX, blockY, blockZ);
            });
        }
    }

    /** An Axiom import/paste is only a floating preview until pasted; pasting routes it through the ghost layer. */
    public static boolean canConvert() {
        return GhostMode.active() && Placement.INSTANCE.isPlacing();
    }

    public static void convert() {
        if (canConvert()) Placement.INSTANCE.pastePlacement();
    }

    public static void openEditor() {
        if (GhostMode.active()) EditorUI.enable();
    }
}
