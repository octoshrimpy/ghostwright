package dev.ghostwright;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/**
 * The armed tree or mushroom: its editable JSON, and the last placement so a reroll or parameter change regenerates it in
 * place. Generated blocks are committed to the ghost layer as one undoable edit per placement or regeneration.
 */
public final class TreePlacer {
    private TreePlacer() {}

    /** Vanilla features, then the procedural-trees lab species ({@link LabTrees}). */
    public static final List<String> FEATURE_IDS = Stream.concat(Stream.of(
        "oak", "fancy_oak", "birch", "super_birch_bees", "spruce", "pine", "mega_spruce", "mega_pine", "jungle_tree",
        "mega_jungle_tree", "acacia", "dark_oak", "cherry", "mangrove", "tall_mangrove", "pale_oak", "azalea_tree",
        "swamp_oak", "red_poplar", "orange_poplar", "yellow_poplar", "huge_red_mushroom", "huge_brown_mushroom",
        "crimson_fungus_planted", "warped_fungus_planted"), LabTrees.ids().stream()).toList();

    private static final int FLOAT_STEPS_PER_UNIT = 10;
    private static final int RANDOM_FLOAT_STEPS_PER_UNIT = 100;
    private static final int MIN_RANDOM_INTEGER_SPREAD = 2;
    private static final double MIN_RANDOM_FLOAT_SPREAD = 0.2;
    /** Some trees, such as tall mangroves, fail to grow from some seeds even on open ground. */
    private static final int MAX_SEED_ATTEMPTS = 16;

    /** One editable number or boolean in the feature JSON; {@code path} walks object keys and array indices from the root. */
    private static final Set<String> UNLABELED_SEGMENTS = Set.of("data", "value", "distribution");

    public record Param(List<String> path, JsonPrimitive value) {
        /** "foliage_placer.corner_hole_chance" becomes "Foliage corner hole chance"; array indices and "data"/"value" wrappers are dropped. */
        public String label() {
            List<String> words = new ArrayList<>();
            for (String segment : path) {
                if (segment.chars().allMatch(Character::isDigit) || UNLABELED_SEGMENTS.contains(segment)) continue;
                for (String word : segment.replace("_placer", "").split("_"))
                    if (words.isEmpty() || !words.getLast().equals(word)) words.add(word);
            }
            String label = String.join(" ", words);
            return label.isEmpty() ? String.join(".", path) : label.substring(0, 1).toUpperCase(Locale.ROOT) + label.substring(1);
        }

        /** Floats at two decimals at most, so 0.16666667 reads 0.17. */
        public String displayValue() {
            if (!isFloat()) return value.getAsString();
            return new BigDecimal(value.getAsString()).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        }

        public boolean isBoolean() {
            return value.isBoolean();
        }

        /** Floats are stepped by tenths; integers by one. */
        private boolean isFloat() {
            return value.getAsString().contains(".");
        }
    }

    /** {@code originals} holds the pre-tree state of every position any generation of this placement touched. */
    private record Placement(ClientLevel level, String featureId, BlockPos origin, long seed, Map<BlockPos, BlockState> originals) {}

    private record Step(List<String> path, int direction) {}

    private static String armedId;
    private static JsonObject defaultJson;
    private static JsonObject workingJson;
    private static Placement lastPlacement;
    private static final Map<Step, Boolean> stepAllowed = new HashMap<>();
    /** Seed of the next placement, so the preview shows the tree that will be placed. */
    private static long nextSeed;
    private static Map<BlockPos, BlockState> preview = Map.of();

    public static boolean armed() {
        return armedId != null;
    }

    public static String armedId() {
        return armedId;
    }

    /** Arms a feature and hands over its sapling, or disarms it and takes the sapling back when it is already armed. */
    public static void toggle(String id) {
        Inventory inventory = Minecraft.getInstance().player.getInventory();
        if (id.equals(armedId)) {
            disarm();
            TreeSapling.removeAll(inventory);
            return;
        }
        arm(id);
        TreeSapling.give(inventory, id);
    }

    /** Starts a feature with its default parameters. */
    private static void arm(String id) {
        armedId = id;
        defaultJson = LabTrees.isLab(id) ? null : TreeGenerator.loadFeature(id); // lab trees are baked: no parameters
        workingJson = defaultJson == null ? null : defaultJson.deepCopy();
        stepAllowed.clear();
        rollPreview();
    }

    public static void disarm() {
        armedId = null;
        defaultJson = null;
        workingJson = null;
        preview = Map.of();
    }

    /** Leaving ghost mode disarms; the last placement is also forgotten once its level is gone. */
    public static void tick(Minecraft minecraft) {
        if (!GhostMode.active()) {
            disarm();
            lastPlacement = null;
        } else if (lastPlacement != null && lastPlacement.level != minecraft.level) lastPlacement = null;
    }

    /** "huge_red_mushroom" becomes "Huge Red Mushroom". */
    public static String displayName(String id) {
        StringBuilder name = new StringBuilder();
        for (String word : id.replace(LabTrees.PREFIX, "").replace("_planted", "").split("_"))
            name.append(name.isEmpty() ? "" : " ").append(word.substring(0, 1).toUpperCase(Locale.ROOT)).append(word.substring(1));
        return name.toString();
    }

    // --- Preview ---

    /** The tree the next right-click places on open ground; empty when it cannot grow with these parameters. */
    public static Map<BlockPos, BlockState> preview() {
        return preview;
    }

    private static void rollPreview() {
        try {
            for (int attempt = 0; attempt < MAX_SEED_ATTEMPTS; attempt++) {
                nextSeed = RandomSource.create().nextLong();
                updatePreview();
                if (!preview.isEmpty()) return;
            }
        } catch (RuntimeException rejected) {
            preview = Map.of();
            Ghostwright.LOG.warn("Could not preview {}", armedId, rejected);
        }
    }

    private static void updatePreview() {
        if (LabTrees.isLab(armedId)) preview = LabTrees.blocks(armedId, nextSeed, BlockPos.ZERO);
        else preview = TreeGenerator.generatePreview(Minecraft.getInstance().level.registryAccess(), workingJson, nextSeed);
    }

    // --- Placing ---

    /** A tree sapling places its tree; one left over from an earlier session arms its feature first. */
    public static boolean useSapling(ClientLevel level, ItemStack stack, BlockHitResult hit) {
        String featureId = TreeSapling.featureOf(stack);
        if (featureId == null) return false;
        if (!featureId.equals(armedId)) arm(featureId);
        placeAt(level, hit.getBlockPos().relative(hit.getDirection()));
        return true;
    }

    public static boolean holdingSapling(Player player) {
        return armedId != null && armedId.equals(TreeSapling.featureOf(player.getMainHandItem()));
    }

    /** Grows the armed feature at {@code origin}, as a sapling there would, with the previewed seed, then previews a new one. */
    private static void placeAt(ClientLevel level, BlockPos origin) {
        Placement placement = new Placement(level, armedId, origin.immutable(), nextSeed, new HashMap<>());
        if (commitReportingFailure(placement, "ghostwright.history.tree")) rollPreview();
    }

    /** A feature that refuses the spot or rejects its parameters is reported to the player instead of thrown into the game loop. */
    private static boolean commitReportingFailure(Placement placement, String historyKey) {
        Component failure;
        try {
            if (commit(placement, historyKey)) return true;
            failure = Component.translatable("ghostwright.tree.blocked");
        } catch (RuntimeException rejected) {
            failure = Component.translatable("ghostwright.tree.failed", String.valueOf(rejected.getMessage()));
        }
        Minecraft.getInstance().player.sendOverlayMessage(failure);
        return false;
    }

    /** Rolls a new preview, and regenerates the last placement with a new seed of its own. */
    public static void reroll() {
        rollPreview();
        if (lastPlacement == null || !lastPlacement.featureId.equals(armedId)) return;
        Placement last = lastPlacement;
        commitReportingFailure(new Placement(last.level, last.featureId, last.origin, RandomSource.create().nextLong(), last.originals),
            "ghostwright.history.tree_regenerate");
    }

    public static void reset() {
        if (defaultJson == null) return; // lab tree: nothing to reset
        workingJson = defaultJson.deepCopy();
        stepAllowed.clear();
        updatePreview();
        regenerateLast();
    }

    private static void regenerateLast() {
        if (lastPlacement == null || !lastPlacement.featureId.equals(armedId)) return;
        commit(lastPlacement, "ghostwright.history.tree_regenerate");
    }

    /**
     * Generates the placement and pushes it to the ghost layer. Positions an earlier generation of the same placement
     * covered and this one does not are put back to their original state.
     */
    private static boolean commit(Placement placement, String historyKey) {
        Map<BlockPos, BlockState> generated = LabTrees.isLab(placement.featureId) ? growLab(placement)
            : TreeGenerator.generate(position -> readBase(placement, position), placement.level,
                placement.level.registryAccess(), workingJson, placement.seed, placement.origin);
        if (generated.isEmpty()) return false;
        for (BlockPos position : generated.keySet()) placement.originals.computeIfAbsent(position, placement.level::getBlockState);
        Map<BlockPos, BlockState> changes = new LinkedHashMap<>();
        for (Map.Entry<BlockPos, BlockState> original : placement.originals.entrySet())
            changes.put(original.getKey(), generated.getOrDefault(original.getKey(), original.getValue()));
        String description = Component.translatable(historyKey, displayName(placement.featureId)).getString();
        lastPlacement = placement;
        return GhostLayer.placeFeature(placement.level, changes, description);
    }

    /** A baked lab tree, like a sapling growing: only air and replaceable blocks (grass, snow) give way. */
    private static Map<BlockPos, BlockState> growLab(Placement placement) {
        Map<BlockPos, BlockState> grown = LabTrees.blocks(placement.featureId, placement.seed, placement.origin);
        grown.keySet().removeIf(position -> !readBase(placement, position).canBeReplaced());
        return grown;
    }

    /** The level as it was before this placement: its own earlier blocks read as the originals they replaced. */
    private static BlockState readBase(Placement placement, BlockPos position) {
        BlockState original = placement.originals.get(position);
        return original != null ? original : placement.level.getBlockState(position);
    }

    // --- Parameters ---

    /** Every number and boolean in the armed feature's JSON. */
    public static List<Param> params() {
        List<Param> params = new ArrayList<>();
        if (workingJson != null) collectParams(workingJson, List.of(), params);
        return params;
    }

    private static void collectParams(JsonElement element, List<String> path, List<Param> into) {
        if (element instanceof JsonObject object) {
            for (Map.Entry<String, JsonElement> member : object.entrySet()) collectParams(member.getValue(), append(path, member.getKey()), into);
        } else if (element instanceof JsonArray array) {
            for (int index = 0; index < array.size(); index++) collectParams(array.get(index), append(path, String.valueOf(index)), into);
        } else if (element instanceof JsonPrimitive primitive && (primitive.isNumber() || primitive.isBoolean())) into.add(new Param(path, primitive));
    }

    private static List<String> append(List<String> path, String step) {
        List<String> longer = new ArrayList<>(path);
        longer.add(step);
        return longer;
    }

    /** Moves a number one step, or flips a boolean ({@code direction} is ignored for those); a value the feature rejects is undone. */
    public static void step(Param param, int direction) {
        setLeaf(param.path, stepped(param, direction));
        try {
            updatePreview();
            regenerateLast();
        } catch (RuntimeException rejected) {
            setLeaf(param.path, param.value);
            updatePreview();
            stepAllowed.put(new Step(param.path, direction), false);
        }
    }

    /** Whether the feature accepts the value one step away. Asked every frame, so answers are kept until a parameter changes. */
    public static boolean canStep(Param param, int direction) {
        return stepAllowed.computeIfAbsent(new Step(param.path, direction), step -> {
            JsonObject edited = workingJson.deepCopy();
            writeLeaf(edited, param.path, stepped(param, direction));
            try {
                TreeGenerator.decode(edited, Minecraft.getInstance().level.registryAccess());
                return true;
            } catch (RuntimeException rejected) {
                return false;
            }
        });
    }

    private static JsonPrimitive stepped(Param param, int direction) {
        if (param.isBoolean()) return new JsonPrimitive(!param.value.getAsBoolean());
        if (param.isFloat())
            return new JsonPrimitive((Math.round(param.value.getAsDouble() * FLOAT_STEPS_PER_UNIT) + direction) / (double) FLOAT_STEPS_PER_UNIT);
        return new JsonPrimitive(param.value.getAsLong() + direction);
    }

    /**
     * Gives every parameter a random value near its default, so repeated presses do not drift; a value the feature
     * rejects, or cannot grow with, is undone. The last placement follows as one edit.
     */
    public static void randomize() {
        if (defaultJson == null) { // lab tree: no parameters, so a new variant is the closest thing
            reroll();
            return;
        }
        List<Param> defaults = new ArrayList<>();
        collectParams(defaultJson, List.of(), defaults);
        RandomSource random = RandomSource.create();
        for (Param param : defaults) {
            JsonPrimitive previous = child(parentOf(workingJson, param.path), param.path.getLast()).getAsJsonPrimitive();
            setLeaf(param.path, randomValue(param, random));
            if (!previewGrows()) setLeaf(param.path, previous);
        }
        rollPreview();
        if (lastPlacement != null && lastPlacement.featureId.equals(armedId))
            commitReportingFailure(lastPlacement, "ghostwright.history.tree_regenerate");
    }

    private static boolean previewGrows() {
        try {
            updatePreview();
            return !preview.isEmpty();
        } catch (RuntimeException rejected) {
            return false;
        }
    }

    /** Within half of the default either way; never negative unless the default is, and a 0-1 float stays in 0-1. */
    static JsonPrimitive randomValue(Param param, RandomSource random) {
        if (param.isBoolean()) return new JsonPrimitive(random.nextBoolean());
        if (param.isFloat()) {
            double value = param.value.getAsDouble();
            double spread = Math.max(MIN_RANDOM_FLOAT_SPREAD, Math.abs(value) / 2);
            double low = value < 0 ? value - spread : Math.max(0, value - spread);
            double high = value >= 0 && value <= 1 ? Math.min(1, value + spread) : value + spread;
            double picked = low + random.nextDouble() * (high - low);
            return new JsonPrimitive(Math.round(picked * RANDOM_FLOAT_STEPS_PER_UNIT) / (double) RANDOM_FLOAT_STEPS_PER_UNIT);
        }
        int value = param.value.getAsInt();
        int spread = Math.max(MIN_RANDOM_INTEGER_SPREAD, Math.abs(value) / 2);
        int low = value < 0 ? value - spread : Math.max(0, value - spread);
        return new JsonPrimitive(low + random.nextInt(value + spread - low + 1));
    }

    private static JsonElement parentOf(JsonObject root, List<String> path) {
        JsonElement parent = root;
        for (String step : path.subList(0, path.size() - 1)) parent = child(parent, step);
        return parent;
    }

    private static void setLeaf(List<String> path, JsonPrimitive value) {
        stepAllowed.clear();
        writeLeaf(workingJson, path, value);
    }

    private static void writeLeaf(JsonObject root, List<String> path, JsonPrimitive value) {
        JsonElement parent = parentOf(root, path);
        String last = path.getLast();
        if (parent instanceof JsonObject object) object.add(last, value);
        else ((JsonArray) parent).set(Integer.parseInt(last), value);
    }

    private static JsonElement child(JsonElement parent, String step) {
        return parent instanceof JsonObject object ? object.get(step) : ((JsonArray) parent).get(Integer.parseInt(step));
    }
}
