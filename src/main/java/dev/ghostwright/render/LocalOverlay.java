package dev.ghostwright.render;

import dev.ghostwright.Diag;
import dev.ghostwright.GhostLayer;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/** Ghost states applied to the client level as local blocks; the server's real block waits in the stash. */
public final class LocalOverlay {
    private static final int LOCAL_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE; // no neighbor shape updates
    private static final Long2ObjectOpenHashMap<BlockState> stash = new Long2ObjectOpenHashMap<>();
    private static final Long2ObjectOpenHashMap<BlockEntity> stashedBlockEntities = new Long2ObjectOpenHashMap<>();
    /** The level the stash belongs to; a new level (respawn, dimension change) invalidates it. */
    private static ClientLevel stashLevel;
    private static boolean applyingLocalState;

    private LocalOverlay() {}

    /** Whether a local layer write is in progress; prediction hooks must not record it as an edit. */
    public static boolean applyingLocalState() {
        return applyingLocalState;
    }

    public static void bind(ClientLevel level) {
        if (level == stashLevel) return;
        dropStash();
        stashLevel = level;
    }

    /** The server's state at pos, looking through our local blocks. */
    public static BlockState realState(ClientLevel level, BlockPos pos, long packed) {
        bind(level);
        BlockState stashed = stash.get(packed);
        return stashed != null ? stashed : level.getBlockState(pos);
    }

    /** Diagnostics: a non-ghost write is changing a position we hold a ghost block at. */
    public static void diagOverwrite(ClientLevel level, BlockPos pos, BlockState state, int flags) {
        if (level != stashLevel || applyingLocalState) return;
        long packed = pos.asLong();
        if (!stash.containsKey(packed)) return;
        BlockState ghost = GhostLayer.bySection.cellAt(packed);
        if (ghost == null || ghost == state) return;
        Diag.log("ghost block overwritten at " + pos.toShortString() + ": ghost=" + ghost + " new=" + state + " flags=" + flags, new Throwable());
    }

    private static void stashReal(ClientLevel level, BlockPos pos, long packed) {
        if (stash.containsKey(packed)) return; // already holding the server's block
        stash.put(packed, level.getBlockState(pos));
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (blockEntity != null) stashedBlockEntities.put(packed, blockEntity);
    }

    public static void apply(ClientLevel level, long packed, BlockState local) {
        BlockPos pos = BlockPos.of(packed);
        if (level == null || !level.hasChunkAt(pos)) return;
        bind(level);
        BlockState current = level.getBlockState(pos);
        stashReal(level, pos, packed); // first overlay here: the world still holds the server's block
        if (current != local) {
            applyingLocalState = true;
            try {
                level.setBlock(pos, local, LOCAL_FLAGS);
            } finally {
                applyingLocalState = false;
            }
        }
    }

    public static void unapply(ClientLevel level, long packed) {
        if (level == null) return;
        bind(level);
        BlockState real = stash.remove(packed);
        BlockEntity blockEntity = stashedBlockEntities.remove(packed);
        if (real == null) return;
        BlockPos pos = BlockPos.of(packed);
        if (!level.hasChunkAt(pos)) return;
        applyingLocalState = true;
        try {
            level.setBlock(pos, real, LOCAL_FLAGS);
            if (blockEntity != null && real.hasBlockEntity()) {
                blockEntity.clearRemoved();
                level.setBlockEntity(blockEntity);
            }
        } finally {
            applyingLocalState = false;
        }
    }

    /** Put every real block back. */
    public static void restoreAll(ClientLevel level) {
        for (long packed : stash.keySet().toLongArray()) unapply(level, packed);
        stash.clear();
        stashedBlockEntities.clear();
    }

    /** Disconnect / level already gone: nothing to restore into. */
    public static void dropStash() {
        stash.clear();
        stashedBlockEntities.clear();
        stashLevel = null;
    }

    /** Forget the stashed real block at a position whose chunk was just reloaded with fresh server data. */
    public static void forget(long packed) {
        stash.remove(packed);
        stashedBlockEntities.remove(packed);
    }

    /** Server update for a position we show locally: record it as the new real state and keep the ghost block. */
    public static boolean interceptServerUpdate(ClientLevel level, BlockPos pos, BlockState state) {
        bind(level);
        if (stash.isEmpty()) return false;
        long packed = pos.asLong();
        if (!stash.containsKey(packed)) return false;
        stash.put(packed, state);
        stashedBlockEntities.remove(packed);
        return true;
    }
}
