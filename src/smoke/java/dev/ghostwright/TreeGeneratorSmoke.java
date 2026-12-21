package dev.ghostwright;

import static dev.ghostwright.SmokeSupport.require;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Trees generate into a recording map from vanilla worldgen JSON, and a parameter edit changes the result. */
public final class TreeGeneratorSmoke {
    private static final BlockPos ORIGIN = new BlockPos(0, 0, 0);
    private static final long SEED = 1234L;
    /** These read block tags, which only a loaded world has. */
    private static final Set<String> NEEDS_TAGS = Set.of("mangrove", "tall_mangrove", "huge_red_mushroom", "huge_brown_mushroom");

    public static void main(String[] args) throws Exception {
        SmokeSupport.bootstrap(Files.createTempDirectory("ghostwright-smoke"));
        RegistryAccess registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);

        TreePlacer.Param holeChance = new TreePlacer.Param(List.of("foliage_placer", "corner_hole_chance"), new JsonPrimitive(0.16666667));
        require(holeChance.label().equals("Foliage corner hole chance") && holeChance.displayValue().equals("0.17"), "param label " + holeChance.label() + ": " + holeChance.displayValue());
        TreePlacer.Param branches = new TreePlacer.Param(List.of("branch_count", "distribution", "0", "data"), new JsonPrimitive(1));
        require(branches.label().equals("Branch count") && branches.displayValue().equals("1"), "param label " + branches.label());

        JsonObject oak = TreeGenerator.loadFeature("oak");
        Map<BlockPos, BlockState> oakBlocks = generate(registries, oak);
        require(count(oakBlocks, Blocks.OAK_LOG) > 0, "oak places logs");
        require(count(oakBlocks, Blocks.OAK_LEAVES) > 0, "oak places leaves");

        JsonObject tallerOak = oak.deepCopy();
        JsonObject trunkPlacer = tallerOak.getAsJsonObject("trunk_placer");
        trunkPlacer.addProperty("base_height", trunkPlacer.get("base_height").getAsInt() + 3);
        require(count(generate(registries, tallerOak), Blocks.OAK_LOG) > count(oakBlocks, Blocks.OAK_LOG), "taller trunk has more logs");

        require(count(generate(registries, TreeGenerator.loadFeature("spruce")), Blocks.SPRUCE_LOG) > 0, "spruce places logs");
        require(count(generate(registries, TreeGenerator.loadFeature("fancy_oak")), Blocks.OAK_LOG) > 0, "fancy oak places logs");
        RandomSource random = RandomSource.create(SEED);
        for (int roll = 0; roll < 1000; roll++) {
            int height = randomValue("5", random).getAsInt();
            require(height >= 3 && height <= 7, "integers stay near the default");
            double chance = randomValue("0.9", random).getAsDouble();
            require(chance >= 0.45 && chance <= 1, "chances stay within 0-1");
            require(randomValue("0", random).getAsInt() >= 0, "zero never turns negative");
        }

        for (String id : TreePlacer.FEATURE_IDS) {
            require(TreeSapling.itemFor(id) != Items.AIR, id + " has a sapling");
            if (NEEDS_TAGS.contains(id)) continue;
            if (LabTrees.isLab(id)) {
                Map<BlockPos, BlockState> tree = LabTrees.blocks(id, SEED, ORIGIN);
                require(tree.size() > 10 && tree.containsKey(ORIGIN), id + " grows from its origin");
                require(tree.values().stream().noneMatch(BlockState::isAir), id + " has only known blocks");
                continue;
            }
            Map<BlockPos, BlockState> preview = TreeGenerator.generatePreview(registries, TreeGenerator.loadFeature(id), SEED);
            require(!preview.isEmpty(), id + " has a preview");
            require(preview.equals(TreeGenerator.generatePreview(registries, TreeGenerator.loadFeature(id), SEED)), id + " preview repeats for a seed");
        }
        require(LabTrees.ids().size() >= 70 && LabTrees.ids().contains("lab/coast_live_oak"), "lab trees load: " + LabTrees.ids().size());
        System.out.println("PASS: tree generator");
    }

    private static JsonPrimitive randomValue(String defaultValue, RandomSource random) {
        JsonPrimitive value = JsonParser.parseString(defaultValue).getAsJsonPrimitive();
        return TreePlacer.randomValue(new TreePlacer.Param(List.of("value"), value), random);
    }

    private static Map<BlockPos, BlockState> generate(RegistryAccess registries, JsonObject json) {
        return TreeGenerator.generate(TreeGeneratorSmoke::ground, null, registries, json, SEED, ORIGIN);
    }

    /** Grass at y=-1, dirt below it, air above. */
    private static BlockState ground(BlockPos pos) {
        if (pos.getY() == -1) return Blocks.GRASS_BLOCK.defaultBlockState();
        return pos.getY() < -1 ? Blocks.DIRT.defaultBlockState() : Blocks.AIR.defaultBlockState();
    }

    private static long count(Map<BlockPos, BlockState> blocks, Block block) {
        return blocks.values().stream().filter(state -> state.is(block)).count();
    }
}
