package dev.ghostwright;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The procedural-trees lab species, baked by its {@code tools/bake.py ghost} into fixed variants (no parameters). Ids
 * are {@code lab/<species>}. No client classes, so smoke checks can call it.
 */
public final class LabTrees {
    private LabTrees() {}

    public static final String PREFIX = "lab/";
    private static final String RESOURCE = "/ghostwright/lab_trees.bin.gz";

    private record Block(int x, int y, int z, int state) {}

    private static List<String> ids;
    private static Map<String, List<Block[]>> variants;
    private static String[] stateNames;
    private static BlockState[] states;

    public static boolean isLab(String id) {
        return id.startsWith(PREFIX);
    }

    public static synchronized List<String> ids() {
        load();
        return ids;
    }

    /** One variant, chosen by {@code seed}, rooted at {@code origin}; the lowest trunk block sits on it. */
    public static Map<BlockPos, BlockState> blocks(String id, long seed, BlockPos origin) {
        List<Block[]> all = variants(id);
        Block[] tree = all.get(Math.floorMod(seed, all.size()));
        Map<BlockPos, BlockState> out = new LinkedHashMap<>();
        for (Block block : tree) out.put(origin.offset(block.x, block.y, block.z), state(block.state));
        return out;
    }

    /** The sapling of the tree's most used log or stem, or an oak sapling. */
    public static Item sapling(String id) {
        Map<String, Integer> logs = new HashMap<>();
        for (Block block : variants(id).getFirst()) {
            String name = stateNames[block.state].replaceFirst("\\[.*", "");
            if (name.endsWith("_log") || name.endsWith("_stem")) logs.merge(name.replaceFirst("_(log|stem)$", ""), 1, Integer::sum);
        }
        String wood = logs.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse("oak").replace("stripped_", "");
        Item sapling = BuiltInRegistries.ITEM.getValue(net.minecraft.resources.Identifier.withDefaultNamespace(wood + "_sapling"));
        return sapling == Items.AIR ? Items.OAK_SAPLING : sapling;
    }

    private static synchronized List<Block[]> variants(String id) {
        load();
        List<Block[]> all = variants.get(id);
        if (all == null) throw new IllegalArgumentException("No lab tree " + id);
        return all;
    }

    private static synchronized BlockState state(int index) {
        if (states[index] == null) {
            try {
                states[index] = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, stateNames[index], false).blockState();
            } catch (CommandSyntaxException unknown) { // a block newer or older than this game: leave a gap
                Ghostwright.LOG.warn("Lab trees: unknown block state {}", stateNames[index]);
                states[index] = Blocks.AIR.defaultBlockState();
            }
        }
        return states[index];
    }

    private static void load() {
        if (variants != null) return;
        Map<String, List<Block[]>> read = new LinkedHashMap<>();
        try (InputStream raw = LabTrees.class.getResourceAsStream(RESOURCE)) {
            if (raw == null) throw new IllegalStateException("Missing " + RESOURCE);
            DataInputStream in = new DataInputStream(new GZIPInputStream(raw));
            if (in.readInt() != 0x50545231) throw new IllegalStateException(RESOURCE + " is not PTR1");
            stateNames = new String[in.readUnsignedShort()];
            for (int i = 0; i < stateNames.length; i++) stateNames[i] = in.readUTF();
            states = new BlockState[stateNames.length];
            while (true) {
                String kind;
                try {
                    kind = in.readUTF();
                } catch (EOFException end) {
                    break;
                }
                in.readUnsignedByte(); // size class, always 0 here
                in.readUnsignedByte(); // variant, in order
                Block[] tree = new Block[in.readUnsignedShort()];
                for (int i = 0; i < tree.length; i++) tree[i] = new Block(in.readByte(), in.readUnsignedByte(), in.readByte(), in.readUnsignedShort());
                read.computeIfAbsent(PREFIX + kind.substring(kind.indexOf('/') + 1), k -> new ArrayList<>()).add(tree);
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        variants = read;
        ids = List.copyOf(read.keySet());
    }
}
