package dev.ghostwright;

import com.moulberry.axiom.clipboard.Placement;
import com.moulberry.axiom.clipboard.Selection;
import com.moulberry.axiom.editor.EditorUI;
import com.moulberry.axiom.render.regions.ChunkedBooleanRegion;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.moulberry.axiom.world_modification.Dispatcher;
import com.moulberry.axiom.world_modification.HistoryEntry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.core.BlockPos;

/** Operations menu backend for the isolated history used by ghost mode. */
public final class GhostOperations {
    private GhostOperations() {}

    public record Recent(int index, HistoryEntry<?> entry) {}

    public static List<Recent> recent() {
        if (!GhostMode.active()) return List.of();
        ArrayList<Recent> result = new ArrayList<>();
        for (int raw = 0; raw < Dispatcher.getHistoryDataCount(); raw++) {
            Dispatcher.HistoryData data = Dispatcher.getHistoryData(raw);
            if (isGhost(data)) result.add(new Recent(raw, data.entry()));
        }
        Collections.reverse(result);
        return List.copyOf(result);
    }

    private static boolean isGhost(Dispatcher.HistoryData data) {
        if (data == null || data.isActiveSelection()) return false;
        Object forwards = data.entry().forwards();
        return forwards instanceof BlockBuffer || forwards instanceof GhostLayer.Change;
    }

    public static int position() {
        if (!GhostMode.active()) return -1;
        int applied = Dispatcher.getHistoryPosition(false);
        if (applied < 0) return -1;
        for (int raw = 0; raw < Dispatcher.getHistoryDataCount(); raw++) {
            Dispatcher.HistoryData data = Dispatcher.getHistoryData(raw);
            if (data != null && !data.isActiveSelection() && data.position() == applied) return raw;
        }
        return applied;
    }
    public static boolean canUndo() { return GhostMode.active() && Dispatcher.getHistoryPosition(false) >= 0; }
    public static boolean canRedo() {
        if (!GhostMode.active()) return false;
        int position = Dispatcher.getHistoryPosition(false);
        for (int raw = 0; raw < Dispatcher.getHistoryDataCount(); raw++) {
            Dispatcher.HistoryData data = Dispatcher.getHistoryData(raw);
            if (isGhost(data) && data.position() > position) return true;
        }
        return false;
    }
    public static void undo() { if (canUndo()) Dispatcher.setHistoryPosition(Dispatcher.getHistoryPosition(false) - 1); }
    public static void redo() { if (canRedo()) Dispatcher.setHistoryPosition(Dispatcher.getHistoryPosition(false) + 1); }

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
        addCells(recent.entry().forwards(), region);
        addCells(recent.entry().backwards(), region);
        Selection.set(region);
        Selection.setShouldRenderSelection(true);
        openEditor();
    }

    private static void addCells(Object payload, ChunkedBooleanRegion region) {
        if (payload instanceof GhostLayer.Change change) {
            for (long packed : change.snapshot().keySet())
                region.add(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed));
        } else if (payload instanceof BlockBuffer buffer) {
            buffer.forEach((x, y, z, state) -> {
                if (state != BlockBuffer.EMPTY_STATE) region.add(x, y, z);
            });
        }
    }

    /** An Axiom import/paste is only a floating preview until pasted; pasting routes it through the ghost layer. */
    public static boolean canConvert() { return GhostMode.active() && Placement.INSTANCE.isPlacing(); }
    public static void convert() { if (canConvert()) Placement.INSTANCE.pastePlacement(); }

    public static void openEditor() {
        if (GhostMode.active()) EditorUI.enable();
    }

}
