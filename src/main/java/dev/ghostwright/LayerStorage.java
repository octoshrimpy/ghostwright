package dev.ghostwright;

import dev.ghostwright.render.SectionedCells;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Slot files under config/ghostwright: `<key>.ghost` for slot 1, `<key>.s<N>.ghost` for the others, and the
 * remembered active slot in `<key>.slot`.
 */
public final class LayerStorage {
    static final Path DIR = FabricLoader.getInstance().getConfigDir().resolve("ghostwright");
    private static final int MAX_PALETTE_SIZE = 1 << 20;

    private LayerStorage() {}

    static Path slotFile(String key, int slotNumber) {
        return DIR.resolve(slotNumber == 1 ? key + ".ghost" : key + ".s" + slotNumber + ".ghost");
    }

    /** Ghost entities of a slot, saved beside its blocks as compressed NBT. */
    static Path entityFile(String key, int slotNumber) {
        return DIR.resolve(slotNumber == 1 ? key + ".entities" : key + ".s" + slotNumber + ".entities");
    }

    /** Legacy format: a bare list of deleted positions. */
    static Path legacyFile(String key) {
        return DIR.resolve(key + ".bin");
    }

    private static Path activeSlotFile(String key) {
        return DIR.resolve(key + ".slot");
    }

    /** The active slot is remembered per world+dimension. */
    static int readActiveSlot(String key) {
        try {
            return Math.clamp(Integer.parseInt(Files.readString(activeSlotFile(key)).trim()), 1, GhostLayer.MAX_SLOT);
        } catch (IOException | NumberFormatException exception) {
            return 1;
        }
    }

    static void writeActiveSlot(String key, int slotNumber) throws IOException {
        Files.createDirectories(DIR);
        Files.writeString(activeSlotFile(key), Integer.toString(slotNumber));
    }

    static void readLegacy(Path file, SectionedCells into) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            BlockState air = Blocks.AIR.defaultBlockState();
            for (int remaining = in.readInt(); remaining > 0; remaining--) into.putCell(in.readLong(), air);
        }
    }

    static void read(Path file, SectionedCells into) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            read(in, into, file);
        }
    }

    /** All or nothing: {@code into} is untouched when the data is cut short or corrupt. */
    static void read(InputStream raw, SectionedCells into, Object source) throws IOException {
        SectionedCells decoded = new SectionedCells();
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(raw))) {
            int size = in.readInt();
            if (size < 0 || size > MAX_PALETTE_SIZE) throw new IOException("bad palette size " + size);
            BlockState[] palette = new BlockState[size];
            for (int index = 0; index < palette.length; index++) {
                String name = in.readUTF();
                try {
                    palette[index] = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, name, false).blockState();
                } catch (CommandSyntaxException exception) {
                    Ghostwright.LOG.warn("Dropping unknown ghost block {} from {}", name, source);
                }
            }
            for (int remaining = in.readInt(); remaining > 0; remaining--) {
                long packed = in.readLong();
                int paletteIndex = in.readInt();
                if (paletteIndex < 0 || paletteIndex >= palette.length) throw new IOException("bad palette index " + paletteIndex + " in " + source);
                BlockState state = palette[paletteIndex];
                if (state != null) decoded.putCell(packed, state);
            }
        }
        into.mergeAll(decoded);
    }

    /** An empty layer deletes the file. */
    static void write(Path file, SectionedCells sections) throws IOException {
        if (sections.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }
        // Write beside the file and swap it in, so a crash mid-save leaves the old slot intact.
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try (OutputStream raw = Files.newOutputStream(temporary)) {
            write(raw, sections);
        }
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Palette + cells, the on-disk slot format. Closes {@code raw}. */
    static void write(OutputStream raw, SectionedCells sections) throws IOException {
        ArrayList<String> names = new ArrayList<>();
        Object2IntOpenHashMap<BlockState> index = new Object2IntOpenHashMap<>();
        index.defaultReturnValue(-1);
        for (var cells : sections.values()) {
            for (BlockState state : cells.values()) {
                if (index.putIfAbsent(state, names.size()) == -1) names.add(BlockStateParser.serialize(state));
            }
        }
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(raw))) {
            out.writeInt(names.size());
            for (String name : names) out.writeUTF(name);
            out.writeInt(sections.cellCount());
            for (var cells : sections.values()) {
                for (var iterator = cells.long2ObjectEntrySet().fastIterator(); iterator.hasNext(); ) {
                    Long2ObjectMap.Entry<BlockState> entry = iterator.next();
                    out.writeLong(entry.getLongKey());
                    out.writeInt(index.getInt(entry.getValue()));
                }
            }
        }
    }

    private static final String ENTITIES_TAG = "entities";

    static List<CompoundTag> readEntities(Path file) throws IOException {
        if (!Files.exists(file)) return List.of();
        return NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap()).getListOrEmpty(ENTITIES_TAG).compoundStream().toList();
    }

    /** An empty list deletes the file. */
    static void writeEntities(Path file, List<CompoundTag> entities) throws IOException {
        if (entities.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }
        ListTag list = new ListTag();
        list.addAll(entities);
        CompoundTag root = new CompoundTag();
        root.put(ENTITIES_TAG, list);
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        NbtIo.writeCompressed(root, temporary);
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
