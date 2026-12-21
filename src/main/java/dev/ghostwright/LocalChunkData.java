package dev.ghostwright;

import com.moulberry.axiom.world_modification.ChunkDataConsumer;
import com.moulberry.axiom.world_modification.DataStatus;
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
    private static final int SECTION_SIZE = 16;
    private LocalChunkData() {}

    /**
     * @param blockEntities packed block positions whose block entity data is wanted
     * @param sections      section coordinates packed with BlockPos.asLong (x, y, z are section coordinates)
     * @param entitiesInSections also return every block entity inside the requested sections
     */
    public static void answer(LongSet blockEntities, LongSet sections, boolean entitiesInSections, ChunkDataConsumer consumer) {
        Long2ObjectOpenHashMap<CompressedBlockEntity> blockEntityData = new Long2ObjectOpenHashMap<>();
        Long2ObjectOpenHashMap<PalettedContainer<BlockState>> states = new Long2ObjectOpenHashMap<>();
        try {
            ClientLevel level = Minecraft.getInstance().level;
            if (level != null) collect(level, blockEntities, sections, entitiesInSections, blockEntityData, states);
        } catch (LinkageError | RuntimeException exception) {
            // Axiom/Minecraft internals changed: still complete the request so the tool doesn't wait for a reply
            // that will never come.
            Ghostwright.LOG.warn("Could not read chunk data for Axiom; answering with nothing", exception);
            blockEntityData.clear();
            states.clear();
        }
        consumer.accept(DataStatus.SUCCESS, blockEntityData, states);
    }

    private static void collect(ClientLevel level, LongSet blockEntities, LongSet sections, boolean entitiesInSections,
                                Long2ObjectMap<CompressedBlockEntity> blockEntityData, Long2ObjectMap<PalettedContainer<BlockState>> states) {
        ByteArrayOutputStream scratch = new ByteArrayOutputStream();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (LongIterator iterator = blockEntities.iterator(); iterator.hasNext(); ) {
            long packed = iterator.nextLong();
            BlockEntity blockEntity = level.getBlockEntity(pos.set(packed));
            if (blockEntity != null) blockEntityData.put(packed, CompressedBlockEntity.compress(blockEntity.saveWithoutMetadata(level.registryAccess()), scratch));
        }
        for (LongIterator iterator = sections.iterator(); iterator.hasNext(); ) {
            long key = iterator.nextLong();
            int sectionX = BlockPos.getX(key), sectionY = BlockPos.getY(key), sectionZ = BlockPos.getZ(key);
            if (!level.hasChunk(sectionX, sectionZ)) continue;
            LevelChunk chunk = level.getChunk(sectionX, sectionZ);
            int index = chunk.getSectionIndexFromSectionY(sectionY);
            if (index < 0 || index >= chunk.getSectionsCount()) continue;
            LevelChunkSection section = chunk.getSection(index);
            if (section.hasOnlyAir()) {
                states.put(key, null); // Axiom's convention for an empty section
                continue;
            }
            PalettedContainer<BlockState> container = section.getStates();
            states.put(key, container.copy());
            if (!entitiesInSections || !section.maybeHas(BlockState::hasBlockEntity)) continue;
            for (int localY = 0; localY < SECTION_SIZE; localY++) for (int localZ = 0; localZ < SECTION_SIZE; localZ++) for (int localX = 0; localX < SECTION_SIZE; localX++) {
                if (!container.get(localX, localY, localZ).hasBlockEntity()) continue;
                pos.set(sectionX * SECTION_SIZE + localX, sectionY * SECTION_SIZE + localY, sectionZ * SECTION_SIZE + localZ);
                BlockEntity blockEntity = chunk.getBlockEntity(pos);
                if (blockEntity != null) blockEntityData.put(pos.asLong(), CompressedBlockEntity.compress(blockEntity.saveWithoutMetadata(level.registryAccess()), scratch));
            }
        }
    }
}
