package dev.ghostwright;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Box select/deselect and subset logic, no client needed. */
public final class GhostSelectionSmoke {
    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var cells = new Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>>();
        BlockPos[] positions = {new BlockPos(0, 64, 0), new BlockPos(5, 66, -3), new BlockPos(-20, 64, 20)};
        for (BlockPos position : positions)
            cells.computeIfAbsent(SectionPos.blockToSection(position.asLong()), key -> new Long2ObjectOpenHashMap<>()).put(position.asLong(), Blocks.STONE.defaultBlockState());
        var selection = new LongOpenHashSet();
        // corners in reverse order, inclusive: catches (5,66,-3) and (0,64,0) only
        require(GhostSelection.apply(cells, new BlockPos(5, 66, 0), new BlockPos(0, 64, -3), true, selection) == 2, "select count");
        require(selection.contains(positions[0].asLong()) && selection.contains(positions[1].asLong()) && !selection.contains(positions[2].asLong()), "select members");
        require(GhostSelection.apply(cells, new BlockPos(5, 66, 0), new BlockPos(0, 64, -3), true, selection) == 0, "re-select is a no-op");
        require(GhostSelection.apply(cells, new BlockPos(0, 0, 0), new BlockPos(1, 100, 1), false, selection) == 1, "deselect count");
        require(selection.size() == 1 && selection.contains(positions[1].asLong()), "deselect members");
        var sub = GhostSelection.subset(cells, selection);
        int cellCount = 0;
        for (var section : sub.values()) cellCount += section.size();
        require(cellCount == 1, "subset size");
        System.out.println("GhostSelectionSmoke ok");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
