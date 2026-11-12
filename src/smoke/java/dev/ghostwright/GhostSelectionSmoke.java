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
        BlockPos[] in = {new BlockPos(0, 64, 0), new BlockPos(5, 66, -3), new BlockPos(-20, 64, 20)};
        for (BlockPos p : in)
            cells.computeIfAbsent(SectionPos.blockToSection(p.asLong()), k -> new Long2ObjectOpenHashMap<>()).put(p.asLong(), Blocks.STONE.defaultBlockState());
        var sel = new LongOpenHashSet();
        // corners in reverse order, inclusive: catches (5,66,-3) and (0,64,0) only
        require(GhostSelection.apply(cells, new BlockPos(5, 66, 0), new BlockPos(0, 64, -3), true, sel) == 2, "select count");
        require(sel.contains(in[0].asLong()) && sel.contains(in[1].asLong()) && !sel.contains(in[2].asLong()), "select members");
        require(GhostSelection.apply(cells, new BlockPos(5, 66, 0), new BlockPos(0, 64, -3), true, sel) == 0, "re-select is a no-op");
        require(GhostSelection.apply(cells, new BlockPos(0, 0, 0), new BlockPos(1, 100, 1), false, sel) == 1, "deselect count");
        require(sel.size() == 1 && sel.contains(in[1].asLong()), "deselect members");
        var sub = GhostSelection.subset(cells, sel);
        int n = 0;
        for (var s : sub.values()) n += s.size();
        require(n == 1, "subset size");
        System.out.println("GhostSelectionSmoke ok");
    }

    private static void require(boolean c, String m) {
        if (!c) throw new AssertionError(m);
    }
}
