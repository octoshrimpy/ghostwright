package dev.ghostwright;

import dev.ghostwright.config.Config;
import dev.ghostwright.render.LayerView;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** With ghost view showing, only blocks the ghost marks for removal or replacement can be broken. */
public final class EasyBreak {
    private EasyBreak() {}

    /** True while ghost blocks show outside ghost mode and the active slot has cells. */
    static boolean viewingGhost() {
        return Config.INSTANCE.showGhostBlocks && !GhostMode.active() && !GhostLayer.bySection.isEmpty();
    }

    public static boolean allows(ClientLevel level, BlockPos pos) {
        if (!Config.INSTANCE.easyBreak || level == null || !viewingGhost()) return true;
        long packed = pos.asLong();
        BlockState ghost = GhostLayer.ghostAt(packed);
        if (ghost == null || !LayerView.shows(packed)) return false;
        BlockState real = GhostLayer.realState(level, pos, packed);
        return !real.isAir() && ghost != real;
    }
}
