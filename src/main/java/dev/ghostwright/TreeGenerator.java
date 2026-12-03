package dev.ghostwright;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.material.FluidState;

/**
 * Runs a vanilla tree or mushroom feature against a recording stand-in for a world, so its blocks come back as a
 * map instead of landing in the real level. No client classes, so smoke checks can call it.
 */
public final class TreeGenerator {
    private TreeGenerator() {}

    /** Overworld build limits, used when no delegate level says otherwise. */
    private static final int DEFAULT_MIN_Y = -64;
    private static final int DEFAULT_HEIGHT = 384;

    /** Decodes a feature from its worldgen JSON; throws {@link IllegalArgumentException} when the JSON is not a valid feature. */
    public static Feature decode(JsonObject json, RegistryAccess registries) {
        JsonElement inlined = inlineProviderReferences(json.deepCopy());
        return Feature.DIRECT_CODEC.parse(RegistryOps.create(JsonOps.INSTANCE, withStateProviderRegistry(registries)), inlined)
            .getOrThrow(message -> new IllegalArgumentException("Cannot decode feature: " + message));
    }

    /**
     * Features name shared providers such as {@code minecraft:soil_beneath_tree}; those live in the vanilla jar, so they
     * are pasted in where they are referenced.
     */
    private static JsonElement inlineProviderReferences(JsonElement element) {
        if (element instanceof JsonObject object) {
            for (Map.Entry<String, JsonElement> member : object.entrySet()) {
                boolean namedProvider = member.getKey().endsWith("provider") && member.getValue().isJsonPrimitive();
                member.setValue(inlineProviderReferences(namedProvider ? loadProvider(member.getValue().getAsString()) : member.getValue()));
            }
        } else if (element instanceof JsonArray array) {
            for (int index = 0; index < array.size(); index++) array.set(index, inlineProviderReferences(array.get(index)));
        }
        return element;
    }

    private static JsonElement loadProvider(String id) {
        return readJson("/data/" + id.replace(':', '/').replaceFirst("/", "/worldgen/block_state_provider/") + ".json");
    }

    /** The vanilla worldgen JSON of a {@code minecraft:} feature, read from the game jar so it works without a loaded data pack. */
    public static JsonObject loadFeature(String id) {
        return readJson("/data/minecraft/worldgen/feature/" + id + ".json").getAsJsonObject();
    }

    private static JsonElement readJson(String resourcePath) {
        try (InputStream stream = TreeGenerator.class.getResourceAsStream(resourcePath)) {
            if (stream == null) throw new IllegalArgumentException("Missing resource " + resourcePath);
            return JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /**
     * The state-provider registry comes from a data pack, which a multiplayer client never loads, yet the feature codec
     * insists it exists. An empty one is enough because the feature JSON carries its providers inline.
     */
    private static RegistryAccess withStateProviderRegistry(RegistryAccess registries) {
        if (registries.lookup(Registries.BLOCK_STATE_PROVIDER).isPresent()) return registries;
        MappedRegistry<BlockStateProvider> empty = new MappedRegistry<>(Registries.BLOCK_STATE_PROVIDER, Lifecycle.stable());
        empty.freeze();
        List<Registry<?>> all = new ArrayList<>(registries.registries().<Registry<?>>map(RegistryAccess.RegistryEntry::value).toList());
        all.add(empty);
        return new RegistryAccess.ImmutableRegistryAccess(all);
    }

    /**
     * The blocks the feature places at {@code origin}, in placement order; empty when the feature refuses the spot.
     * {@code baseReader} supplies the blocks the feature sees; {@code delegate} (nullable) answers every other world query.
     */
    public static Map<BlockPos, BlockState> generate(Function<BlockPos, BlockState> baseReader, LevelAccessor delegate,
                                                     RegistryAccess registries, JsonObject json, long seed, BlockPos origin) {
        Feature feature = decode(json, registries);
        Map<BlockPos, BlockState> writes = new LinkedHashMap<>();
        RandomSource random = RandomSource.create(seed);
        WorldGenLevel level = (WorldGenLevel) Proxy.newProxyInstance(WorldGenLevel.class.getClassLoader(),
            new Class<?>[] {WorldGenLevel.class}, new RecordingLevel(baseReader, delegate, registries, writes, seed, random));
        // the chunk generator is null: trees and mushrooms never touch it
        boolean placed = feature.place(level, null, random, origin.immutable());
        return placed ? writes : Map.of();
    }

    /** The feature grown on flat open ground, without the ground itself. Roots below the surface are left out. */
    public static Map<BlockPos, BlockState> generatePreview(RegistryAccess registries, JsonObject json, long seed) {
        BlockState ground = previewGround(json), air = Blocks.AIR.defaultBlockState();
        Map<BlockPos, BlockState> writes = generate(pos -> pos.getY() < 0 ? ground : air, null, registries, json, seed, BlockPos.ZERO);
        Map<BlockPos, BlockState> visible = new LinkedHashMap<>(writes);
        visible.entrySet().removeIf(write -> write.getKey().getY() < 0 || write.getValue().isAir());
        return visible;
    }

    /** Huge fungi name the only block they grow on; everything else accepts grass. */
    private static BlockState previewGround(JsonObject json) {
        JsonElement base = json.get("valid_base_block");
        if (base == null) return Blocks.GRASS_BLOCK.defaultBlockState();
        String id = base.isJsonPrimitive() ? base.getAsString() : base.getAsJsonObject().get("Name").getAsString();
        return BuiltInRegistries.BLOCK.getValue(Identifier.parse(id)).defaultBlockState();
    }

    /** Answers block reads from the base overlaid with the writes so far, and records every write instead of performing it. */
    private record RecordingLevel(Function<BlockPos, BlockState> baseReader, LevelAccessor delegate,
                                  RegistryAccess registries, Map<BlockPos, BlockState> writes, long seed, RandomSource random) implements InvocationHandler {
        private BlockState stateAt(BlockPos pos) {
            BlockState written = writes.get(pos);
            return written != null ? written : baseReader.apply(pos);
        }

        @Override
        @SuppressWarnings("unchecked")
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getBlockState": return stateAt((BlockPos) args[0]);
                case "getFluidState": return stateAt((BlockPos) args[0]).getFluidState();
                case "isStateAtPosition": return ((Predicate<BlockState>) args[1]).test(stateAt((BlockPos) args[0]));
                case "isFluidAtPosition": return ((Predicate<FluidState>) args[1]).test(stateAt((BlockPos) args[0]).getFluidState());
                case "setBlock", "setBlockAndUpdate": return record((BlockPos) args[0], (BlockState) args[1]);
                case "removeBlock", "destroyBlock": return record((BlockPos) args[0], stateAt((BlockPos) args[0]).getFluidState().createLegacyBlock());
                case "ensureCanWrite": return true;
                case "addFreshEntity": return false;
                case "getBlockEntity": return method.getReturnType() == Optional.class ? Optional.empty() : null;
                case "getSeed": return seed;
                case "getRandom": return random;
                case "registryAccess": return registries;
                case "getMinY": return delegate != null ? delegate.getMinY() : DEFAULT_MIN_Y;
                case "getHeight": if (args == null) return delegate != null ? delegate.getHeight() : DEFAULT_HEIGHT; // else heightmap query
                    return passThrough(proxy, method, args);
                case "hashCode": return System.identityHashCode(proxy);
                case "equals": return proxy == args[0];
                case "toString": return "RecordingLevel";
                default: return passThrough(proxy, method, args);
            }
        }

        private boolean record(BlockPos pos, BlockState state) {
            writes.put(pos.immutable(), state);
            return true;
        }

        /**
         * Void calls are side effects (ticks, sounds, particles, events) and are dropped. Defaults run on the stand-in so
         * their reads see the overlay; abstract queries go to the delegate.
         */
        private Object passThrough(Object proxy, Method method, Object[] args) throws Throwable {
            if (method.getReturnType() == void.class) return null;
            if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
            if (delegate != null && method.getDeclaringClass().isInstance(delegate)) {
                try {
                    return method.invoke(delegate, args);
                } catch (InvocationTargetException failure) {
                    throw failure.getCause();
                }
            }
            throw new UnsupportedOperationException("RecordingLevel does not support " + method);
        }
    }
}
