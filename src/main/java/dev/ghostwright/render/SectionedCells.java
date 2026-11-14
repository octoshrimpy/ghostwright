package dev.ghostwright.render;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;

/** Ghost cells grouped by section: section key -> (packed block position -> state there). */
public final class SectionedCells extends Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> {
    public interface CellVisitor {
        void visit(long packed, BlockState state);
    }

    /** Returns the state previously at {@code packed}, or null. */
    public BlockState putCell(long packed, BlockState state) {
        return computeIfAbsent(SectionPos.blockToSection(packed), section -> new Long2ObjectOpenHashMap<>()).put(packed, state);
    }

    /** The state at {@code packed}, or null when there is no cell there. */
    public BlockState cellAt(long packed) {
        Long2ObjectOpenHashMap<BlockState> cells = get(SectionPos.blockToSection(packed));
        return cells == null ? null : cells.get(packed);
    }

    /** Drops a section once its last cell is gone. Returns whether a cell was removed. */
    public boolean removeCell(long packed) {
        long section = SectionPos.blockToSection(packed);
        Long2ObjectOpenHashMap<BlockState> cells = get(section);
        if (cells == null || cells.remove(packed) == null) return false;
        if (cells.isEmpty()) remove(section);
        return true;
    }

    /** Merge {@code cells} in, overwriting overlapping positions. */
    public void mergeCells(Long2ObjectOpenHashMap<BlockState> cells) {
        for (var iterator = cells.long2ObjectEntrySet().fastIterator(); iterator.hasNext(); ) {
            var entry = iterator.next();
            putCell(entry.getLongKey(), entry.getValue());
        }
    }

    public void mergeAll(SectionedCells other) {
        for (Long2ObjectOpenHashMap<BlockState> cells : other.values()) mergeCells(cells);
    }

    public int cellCount() {
        int count = 0;
        for (Long2ObjectOpenHashMap<BlockState> cells : values()) count += cells.size();
        return count;
    }

    public void forEachCell(CellVisitor visitor) {
        for (Long2ObjectOpenHashMap<BlockState> cells : values()) {
            for (var iterator = cells.long2ObjectEntrySet().fastIterator(); iterator.hasNext(); ) {
                var entry = iterator.next();
                visitor.visit(entry.getLongKey(), entry.getValue());
            }
        }
    }

    /** Every cell in one position -> state map. */
    public Long2ObjectOpenHashMap<BlockState> flatten() {
        Long2ObjectOpenHashMap<BlockState> flat = new Long2ObjectOpenHashMap<>();
        for (Long2ObjectOpenHashMap<BlockState> cells : values()) flat.putAll(cells);
        return flat;
    }
}
