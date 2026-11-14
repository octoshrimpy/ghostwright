package dev.ghostwright.render;

import dev.ghostwright.GhostEntities;
import dev.ghostwright.GhostLayer;
import dev.ghostwright.config.Config;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntSortedSet;
import it.unimi.dsi.fastutil.ints.IntRBTreeSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Optional single-Y-level view of the ghost cells, for building layer by layer. Runtime only, never saved. */
public final class LayerView {
    private LayerView() {}

    private static boolean enabled;
    private static IntArrayList levels = new IntArrayList();
    private static int index;
    /** The Y shown when the view was last turned off, so turning it back on returns to that layer. */
    private static int lastShownY = Integer.MIN_VALUE;

    public static boolean enabled() {
        return enabled;
    }

    public static int currentY() {
        return levels.getInt(index);
    }

    /** 1-based position of the shown level among the levels that hold cells. */
    public static int position() {
        return index + 1;
    }

    public static int levelCount() {
        return levels.size();
    }

    /** True when the cell at this position belongs to the shown layer (always true with the view off). */
    public static boolean shows(long packed) {
        return !enabled || BlockPos.getY(packed) == currentY();
    }

    public static void toggle() {
        if (enabled) {
            lastShownY = currentY();
            enabled = false;
        } else {
            collectLevels(lastShownY);
            if (levels.isEmpty()) return;
            enabled = true;
        }
        DeletionRenderer.configChanged();
    }

    /** Moves to the next level that holds cells, clamping at the ends. */
    public static void step(int direction) {
        if (!enabled) return;
        collectLevels(currentY());
        if (levels.isEmpty()) {
            reset();
            return;
        }
        int shownY = currentY();
        int nearest = direction > 0 ? levels.size() - 1 : 0;
        for (int candidate = 0; candidate < levels.size(); candidate++) {
            int candidateY = levels.getInt(candidate);
            if (direction > 0 ? candidateY > shownY : candidateY < shownY) {
                nearest = candidate;
                if (direction > 0) break;
            }
        }
        index = nearest;
        DeletionRenderer.configChanged();
    }

    /** Back to the all-layers view without touching the renderer; callers that change slots rebuild it anyway. */
    public static void reset() {
        if (enabled) lastShownY = currentY();
        enabled = false;
        levels = new IntArrayList();
        index = 0;
    }

    /** Rebuilds the level list and keeps showing keepY if it still holds cells, else the lowest level. */
    private static void collectLevels(int keepY) {
        IntSortedSet distinct = new IntRBTreeSet();
        for (Long2ObjectOpenHashMap<BlockState> cells : GhostLayer.bySection.values()) addLevels(distinct, cells);
        if (Config.INSTANCE.showAllSlots)
            for (Long2ObjectOpenHashMap<BlockState> cells : GhostLayer.inactiveSlotCells.values()) addLevels(distinct, cells);
        GhostEntities.addLevels(distinct);
        levels = new IntArrayList(distinct);
        int found = levels.indexOf(keepY);
        index = found >= 0 ? found : 0;
    }

    private static void addLevels(IntSortedSet into, Long2ObjectOpenHashMap<BlockState> cells) {
        for (long packed : cells.keySet()) into.add(BlockPos.getY(packed));
    }
}
