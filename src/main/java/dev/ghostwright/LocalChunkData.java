package dev.ghostwright;

import com.moulberry.axiom.world_modification.ChunkDataConsumer;
import com.moulberry.axiom.world_modification.CompressedBlockEntity;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.io.ByteArrayOutputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * Axiom reads blocks for copy, move and paste by asking the server (a packet that ghost mode must never send, and
 * whose answer would be the real world anyway). In ghost mode the request is answered from the client level instead,
 * which holds the ghost blocks. Mirrors what Axiom's own server handler returns.
 */
public final class LocalChunkData {
    private LocalChunkData() {}

    /**
     * @param blockEntities packed block positions whose block entity data is wanted
     * @param sections      section coordinates packed with BlockPos.asLong (x, y, z are section coordinates)
     * @param entitiesInSections also return every block entity inside the requested sections
     */
    public static void answer(LongSet blockEntities, LongSet sections, boolean entitiesInSections, ChunkDataConsumer consumer) {
        Long2ObjectOpenHashMap<CompressedBlockEntity> bes = new Long2ObjectOpenHashMap<>();
        Long2ObjectOpenHashMap<PalettedContainer<BlockState>> states = new Long2ObjectOpenHashMap<>();
        try {
            ClientLevel level = Minecraft.getInstance().level;
            if (level != null) collect(level, blockEntities, sections, entitiesInSections, bes, states);
        } catch (LinkageError | RuntimeException e) {
            // Axiom/Minecraft internals changed: still complete the request so the tool doesn't wait for a reply
            // that will never come.
            Ghostwright.LOG.warn("Could not read chunk data for Axiom; answering with nothing", e);
            bes.clear();
            states.clear();
        }
        consumer.accept(bes, states);
    }

    private static void collect(ClientLevel level, LongSet blockEntities, LongSet sections, boolean entitiesInSections,
                                Long2ObjectMap<CompressedBlockEntity> bes, Long2ObjectMap<PalettedContainer<BlockState>> states) {
        ByteArrayOutputStream scratch = new ByteArrayOutputStream();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (LongIterator it = blockEntities.iterator(); it.hasNext(); ) {
            long packed = it.nextLong();
            BlockEntity be = level.getBlockEntity(pos.set(packed));
            if (be != null) bes.put(packed, CompressedBlockEntity.compress(be.saveWithoutMetadata(level.registryAccess()), scratch));
        }
        for (LongIterator it = sections.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            int sx = BlockPos.getX(key), sy = BlockPos.getY(key), sz = BlockPos.getZ(key);
            if (!level.hasChunk(sx, sz)) continue;
            LevelChunk chunk = level.getChunk(sx, sz);
            int index = chunk.getSectionIndexFromSectionY(sy);
            if (index < 0 || index >= chunk.getSectionsCount()) continue;
            LevelChunkSection section = chunk.getSection(index);
            if (section.hasOnlyAir()) {
                states.put(key, null); // Axiom's convention for an empty section
                continue;
            }
            PalettedContainer<BlockState> container = section.getStates();
            states.put(key, container.copy());
            if (!entitiesInSections || !section.maybeHas(BlockState::hasBlockEntity)) continue;
            for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                if (!container.get(x, y, z).hasBlockEntity()) continue;
                pos.set(sx * 16 + x, sy * 16 + y, sz * 16 + z);
                BlockEntity be = chunk.getBlockEntity(pos);
                if (be != null) bes.put(pos.asLong(), CompressedBlockEntity.compress(be.saveWithoutMetadata(level.registryAccess()), scratch));
            }
        }
    }
}
