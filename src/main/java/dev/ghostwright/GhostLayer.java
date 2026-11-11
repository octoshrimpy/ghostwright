package dev.ghostwright;

import com.buildprint.api.BuildprintBlueprints;
import net.fabricmc.loader.api.FabricLoader;
import com.buildprint.schematic.LoadedSchematic;
import com.buildprint.schematic.SchematicManager;
import it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The ghost layer, per world+dimension, grouped by section: every position a ghost edit changed, mapped to the
 * state used for local editing (air = deletion). While ghost mode is active, it is applied to the client level as
 * local blocks with the server's real block parked in a stash, so Axiom reads ghost blocks exactly like real ones.
 * Outside ghost mode, the layer is storage for the editing session and Buildprint's owner-filtered blueprint overlay
 * is the only visual representation, controlled by {@link Config#showGhostBlocks}.
 * Axiom and Buildprint are both optional: without Buildprint nothing shows outside ghost mode.
 */
public final class GhostLayer {
    private static final String OWNER = "ghostwright";
    private static final String AIR = "minecraft:air";
    static final Path DIR = FabricLoader.getInstance().getConfigDir().resolve("ghostwright");

    /** section key -> (packed block position -> ghost state there). Main thread only. */
    static final Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> bySection = new Long2ObjectOpenHashMap<>();
    private static String loadedKey;
    private static boolean unsaved;
    private static int saveTimer;

    /** Starts true when Buildprint isn't installed, which turns every call into it off. */
    private static boolean buildprintBroken = GhostLayer.class.getClassLoader()
        .getResource("com/buildprint/api/BuildprintBlueprints.class") == null;

    /**
     * Vanilla placing/breaking and Axiom's single-block capabilities predict a change into the client level.
     * The caller cancels that mutation after this method returns true; the history push applies the ghost state.
     * Without Axiom, {@link LocalHistory} takes its place.
     */
    public static boolean predicted(ClientLevel level, BlockPos pos, BlockState state) {
        if (!GhostMode.active() || level == null || Minecraft.getInstance().level != level
            || !level.hasChunkAt(pos) || level.isOutsideBuildHeight(pos)) return false;
        ensureLoaded(Minecraft.getInstance());
        BlockState before = level.getBlockState(pos);
        if (before == state) return false;
        String description = Component.translatable(state.isAir() ? "ghostwright.history.break" : "ghostwright.history.place").getString();
        ArrayList<BlockPos> at = new ArrayList<>(List.of(pos));
        ArrayList<BlockState> was = new ArrayList<>(List.of(before)), now = new ArrayList<>(List.of(state));
        reshapeNeighbours(level, pos, state, at, was, now);
        if (GhostOperations.AXIOM) AxiomOperations.pushBlocks(at, was, now, description);
        else LocalHistory.push(description, () -> setBlocks(at, was), () -> setBlocks(at, now));
        return true;
    }

    /**
     * Vanilla's neighbour shape updates, which the cancelled prediction skipped: the other door half, pane and
     * fence connections. Recorded in the same history entry so undo reverts them together.
     */
    // ponytail: one level deep and reads the old block at pos for face checks; walls next to a new full block may not connect
    static void reshapeNeighbours(ClientLevel level, BlockPos pos, BlockState state,
                                  List<BlockPos> at, List<BlockState> was, List<BlockState> now) {
        for (Direction d : Direction.values()) {
            BlockPos n = pos.relative(d);
            if (!level.hasChunkAt(n) || level.isOutsideBuildHeight(n)) continue;
            BlockState old = level.getBlockState(n);
            BlockState shaped = old.updateShape(level, level, n, d.getOpposite(), pos, state, level.getRandom());
            if (shaped == old) continue;
            at.add(n); was.add(old); now.add(shaped);
        }
    }

    private static void setBlocks(List<BlockPos> at, List<BlockState> states) {
        for (int i = 0; i < at.size(); i++) setBlock(at.get(i), states.get(i));
    }

    /** One ghost edit outside Axiom's buffers. */
    private static void setBlock(BlockPos pos, BlockState state) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (!GhostMode.active() || level == null) return;
        String previousKey = loadedKey;
        ensureLoaded(mc);
        if (previousKey != null && !previousKey.equals(loadedKey)) return;
        String written = edit(level, pos.asLong(), pos, state);
        blueprint(mc, new int[]{pos.getX(), pos.getY(), pos.getZ()}, new String[]{written});
    }

    public static Long2ObjectOpenHashMap<BlockState> nearbyChanges(net.minecraft.world.phys.Vec3 center, int radius) {
        if (radius < 1 || radius > 64) throw new IllegalArgumentException("radius must be between 1 and 64");
        Long2ObjectOpenHashMap<BlockState> result = new Long2ObjectOpenHashMap<>();
        scanNearby(center, radius, result);
        return result;
    }

    public static int nearbyCount(net.minecraft.world.phys.Vec3 center, int radius) {
        if (radius < 1 || radius > 64) throw new IllegalArgumentException("radius must be between 1 and 64");
        return scanNearby(center, radius, null);
    }

    private static int scanNearby(net.minecraft.world.phys.Vec3 center, int radius,
                                  Long2ObjectOpenHashMap<BlockState> result) {
        int loX = (int)Math.floor(center.x - radius - 1), hiX = (int)Math.floor(center.x + radius);
        int loY = (int)Math.floor(center.y - radius - 1), hiY = (int)Math.floor(center.y + radius);
        int loZ = (int)Math.floor(center.z - radius - 1), hiZ = (int)Math.floor(center.z + radius);
        double limit = (double)radius * radius;
        int count = 0;
        for (int sx = SectionPos.blockToSectionCoord(loX); sx <= SectionPos.blockToSectionCoord(hiX); sx++)
            for (int sy = SectionPos.blockToSectionCoord(loY); sy <= SectionPos.blockToSectionCoord(hiY); sy++)
                for (int sz = SectionPos.blockToSectionCoord(loZ); sz <= SectionPos.blockToSectionCoord(hiZ); sz++) {
                    Long2ObjectOpenHashMap<BlockState> cells = bySection.get(SectionPos.asLong(sx, sy, sz));
                    if (cells == null) continue;
                    for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext();) {
                        var e = it.next(); long packed = e.getLongKey();
                        double dx = BlockPos.getX(packed) + .5 - center.x, dy = BlockPos.getY(packed) + .5 - center.y, dz = BlockPos.getZ(packed) + .5 - center.z;
                        if (dx * dx + dy * dy + dz * dz <= limit) {
                            count++;
                            if (result != null) result.put(e.getLongKey(), e.getValue());
                        }
                    }
                }
        return count;
    }

    public static int discardNearby(ClientLevel expectedLevel, net.minecraft.world.phys.Vec3 center, int radius) {
        if (radius < 1 || radius > 64) throw new IllegalArgumentException("radius must be between 1 and 64");
        Minecraft mc = Minecraft.getInstance();
        if (!GhostMode.active() || expectedLevel == null || mc.level != expectedLevel) return 0;
        ensureLoaded(mc);
        Long2ObjectOpenHashMap<BlockState> snapshot = nearbyChanges(center, radius);
        if (snapshot.isEmpty()) return 0;
        String description = Component.translatable("ghostwright.history.discard", snapshot.size()).getString();
        if (GhostOperations.AXIOM) AxiomOperations.pushDiscard(snapshot, BlockPos.containing(center), description);
        else LocalHistory.push(description, () -> applyChange(snapshot, false), () -> applyChange(snapshot, true));
        return snapshot.size();
    }

    public static void applyChange(Long2ObjectOpenHashMap<BlockState> snapshot, boolean discard) {
        if (!GhostMode.active()) return;
        Minecraft mc = Minecraft.getInstance(); ClientLevel level = mc.level;
        if (level == null) return;
        String previousKey = loadedKey;
        ensureLoaded(mc);
        if (previousKey != null && !previousKey.equals(loadedKey)) return;
        for (var it = snapshot.long2ObjectEntrySet().fastIterator(); it.hasNext();) {
            var e = it.next(); long packed = e.getLongKey(); long section = SectionPos.blockToSection(packed);
            if (discard) {
                Long2ObjectOpenHashMap<BlockState> cells = bySection.get(section);
                if (cells != null && cells.remove(packed) != null) {
                    if (cells.isEmpty()) bySection.remove(section); changed(section);
                }
                unapply(level, packed);
                Session.broadcast(packed, null);
            } else {
                bySection.computeIfAbsent(section, k -> new Long2ObjectOpenHashMap<>()).put(packed, e.getValue());
                changed(section); apply(level, packed, e.getValue());
                Session.broadcast(packed, e.getValue());
            }
        }
        int[] xyz = new int[snapshot.size() * 3]; String[] states = new String[snapshot.size()]; int i = 0;
        for (var it = snapshot.long2ObjectEntrySet().fastIterator(); it.hasNext();) {
            var e = it.next(); long packed = e.getLongKey();
            xyz[i * 3] = BlockPos.getX(packed); xyz[i * 3 + 1] = BlockPos.getY(packed); xyz[i * 3 + 2] = BlockPos.getZ(packed);
            states[i++] = discard ? AIR : (e.getValue().isAir() ? AIR : BlockStateParser.serialize(e.getValue()));
        }
        blueprint(mc, xyz, states);
    }

    /** Record an edit and return its blueprint state. */
    static String edit(ClientLevel level, long packed, BlockPos pos, BlockState state) {
        BlockState real = realState(level, pos, packed);
        long section = SectionPos.blockToSection(packed);
        if (state == real) {
            Long2ObjectOpenHashMap<BlockState> cells = bySection.get(section);
            if (cells != null && cells.remove(packed) != null) {
                if (cells.isEmpty()) bySection.remove(section);
                changed(section);
            }
            unapply(level, packed);
            Session.broadcast(packed, null);
            return AIR;
        }
        if (bySection.computeIfAbsent(section, k -> new Long2ObjectOpenHashMap<>()).put(packed, state) != state) changed(section);
        apply(level, packed, state);
        Session.broadcast(packed, state);
        return state.isAir() ? AIR : BlockStateParser.serialize(state);
    }

    /** Dimension only: linked peers share a server by construction, and each client names that server differently. */
    static int keyHash() {
        ClientLevel level = Minecraft.getInstance().level;
        return level == null ? 0 : level.dimension().identifier().toString().hashCode();
    }

    /** A peer's edits (null state = back to the real block): same as a local edit, minus the rebroadcast. */
    static void remote(long[] packed, BlockState[] states) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;
        ensureLoaded(mc);
        IntArrayList xyz = new IntArrayList();
        ArrayList<String> out = new ArrayList<>();
        for (int i = 0; i < packed.length; i++) {
            long p = packed[i], section = SectionPos.blockToSection(p);
            BlockState s = states[i];
            if (s == null) {
                Long2ObjectOpenHashMap<BlockState> cells = bySection.get(section);
                if (cells != null && cells.remove(p) != null) {
                    if (cells.isEmpty()) bySection.remove(section);
                    changed(section);
                }
                unapply(level, p);
            } else {
                if (bySection.computeIfAbsent(section, k -> new Long2ObjectOpenHashMap<>()).put(p, s) != s) changed(section);
                if (GhostMode.active()) apply(level, p, s);
            }
            xyz.add(BlockPos.getX(p)); xyz.add(BlockPos.getY(p)); xyz.add(BlockPos.getZ(p));
            out.add(s == null || s.isAir() ? AIR : BlockStateParser.serialize(s));
        }
        blueprint(mc, xyz.toIntArray(), out.toArray(String[]::new));
    }

    static void blueprint(Minecraft mc, int[] xyz, String[] states) {
        if (states.length == 0 || buildprintBroken) return;
        try {
            String[] prev = BuildprintBlueprints.set(OWNER, Config.INSTANCE.blueprintName(), xyz, states);
            previewShown.clear(); // the write may reset visibility
            updatePreview();
            if (prev == null && mc.player != null) {
                String why = BuildprintBlueprints.problem(OWNER);
                mc.player.sendOverlayMessage(Component.translatable("ghostwright.blueprint_failed", why == null ? "?" : Component.translatable(why)));
            }
        } catch (LinkageError e) {
            // Buildprint API renamed/re-signed: stop calling it for the rest of the session.
            buildprintBroken = true;
            Ghostwright.LOG.warn("Buildprint API changed; blueprint writes disabled", e);
            if (mc.player != null) mc.player.sendSystemMessage(Component.translatable("ghostwright.buildprint_incompatible"));
        }
    }

    /** Visibility last set per schematic id; setVisible every tick made Buildprint lag while the preview showed. */
    // ponytail: never pruned, one entry per Ghostwright schematic id
    private static final Int2BooleanOpenHashMap previewShown = new Int2BooleanOpenHashMap();

    private static void updatePreview() {
        if (buildprintBroken) return;
        try {
            boolean visible = !GhostMode.active() && Config.INSTANCE.showGhostBlocks;
            for (LoadedSchematic schematic : SchematicManager.all()) {
                if (!OWNER.equals(schematic.owner())) continue;
                if (previewShown.containsKey(schematic.id()) && previewShown.get(schematic.id()) == visible) continue;
                schematic.setVisible(visible);
                previewShown.put(schematic.id(), visible);
            }
        } catch (LinkageError e) {
            if (!buildprintBroken) Ghostwright.LOG.warn("Buildprint schematic API changed; preview updates disabled", e);
            buildprintBroken = true;
        }
    }

    /** Whether a local layer write is in progress; prediction hooks must not record it as an edit. */
    public static boolean applyingLocalState() {
        return applyingLocalState;
    }

    /** Diagnostics: a non-ghost write is changing a position we hold a ghost block at. */
    public static void diagOverwrite(ClientLevel level, BlockPos pos, BlockState state, int flags) {
        if (level != stashLevel || applyingLocalState) return;
        long packed = pos.asLong();
        if (!stash.containsKey(packed)) return;
        Long2ObjectOpenHashMap<BlockState> cells = bySection.get(SectionPos.blockToSection(packed));
        BlockState ghost = cells == null ? null : cells.get(packed);
        if (ghost == null || ghost == state) return;
        Diag.log("ghost block overwritten at " + pos.toShortString() + ": ghost=" + ghost + " new=" + state + " flags=" + flags, new Throwable());
    }

    private static void stashReal(ClientLevel level, BlockPos pos, long packed) {
        if (stash.containsKey(packed)) return; // already holding the server's block
        stash.put(packed, level.getBlockState(pos));
        BlockEntity be = level.getBlockEntity(pos);
        if (be != null) stashBe.put(packed, be);
    }

    // --- Local application: ghost states become client-local blocks; the real state waits in the stash. ---

    private static final int LOCAL_FLAGS = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE; // no neighbor shape updates
    private static final Long2ObjectOpenHashMap<BlockState> stash = new Long2ObjectOpenHashMap<>();
    private static final Long2ObjectOpenHashMap<BlockEntity> stashBe = new Long2ObjectOpenHashMap<>();
    /** The level the stash belongs to; a new level (respawn, dimension change) invalidates it. */
    private static ClientLevel stashLevel;
    private static boolean applyingLocalState;
    private static void bind(ClientLevel level) {
        if (level == stashLevel) return;
        dropStash();
        stashLevel = level;
    }

    /** The server's state at pos, looking through our local blocks. */
    static BlockState realState(ClientLevel level, BlockPos pos, long packed) {
        bind(level);
        BlockState s = stash.get(packed);
        return s != null ? s : level.getBlockState(pos);
    }

    /** Collision state while local ghost blocks are applied; other levels remain untouched. */
    public static BlockState collisionState(CollisionGetter level, BlockGetter chunk, BlockPos pos) {
        BlockState current = chunk.getBlockState(pos);
        if (GhostMode.active() && level == stashLevel && !current.isAir()) {
            BlockState real = stash.get(pos.asLong());
            if (real != null) return real;
        }
        return current;
    }

    private static void apply(ClientLevel level, long packed, BlockState local) {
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
    private static void unapply(ClientLevel level, long packed) {
        if (level == null) return;
        bind(level);
        BlockState real = stash.remove(packed);
        BlockEntity be = stashBe.remove(packed);
        if (real == null) return;
        BlockPos pos = BlockPos.of(packed);
        if (!level.hasChunkAt(pos)) return;
        applyingLocalState = true;
        try {
            level.setBlock(pos, real, LOCAL_FLAGS);
            if (be != null && real.hasBlockEntity()) {
                be.clearRemoved();
                level.setBlockEntity(be);
            }
        } finally {
            applyingLocalState = false;
        }
    }

    /** Make the level match the layer while editing; outside ghost mode restore every local overlay. */
    static void sync(ClientLevel level, boolean ghostMode) {
        if (level == null) return;
        bind(level);
        if (!ghostMode) {
            restoreAll(level);
            updatePreview();
            return;
        }
        for (Long2ObjectOpenHashMap<BlockState> cells : bySection.values()) {
            for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                Long2ObjectMap.Entry<BlockState> e = it.next();
                apply(level, e.getLongKey(), e.getValue());
            }
        }
        updatePreview();
    }

    /** Show-ghost-blocks option flipped; only Buildprint visibility changes. */
    static void refresh() {
        updatePreview();
    }


    /** Put every real block back (config clear). */
    private static void restoreAll(ClientLevel level) {
        for (long packed : stash.keySet().toLongArray()) unapply(level, packed);
        stash.clear();
        stashBe.clear();
    }

    /** Disconnect / level already gone: nothing to restore into. */
    static void dropStash() {
        stash.clear();
        stashBe.clear();
        stashLevel = null;
    }

    /** Server update for a position we show locally: record it as the new real state and keep the ghost block. */
    public static boolean interceptServerUpdate(ClientLevel level, BlockPos pos, BlockState state) {
        bind(level);
        if (stash.isEmpty()) return false;
        long packed = pos.asLong();
        if (!stash.containsKey(packed)) return false;
        stash.put(packed, state);
        stashBe.remove(packed);
        return true;
    }

    /** Chunk (re)loaded: its fresh real states replace the stash and the active layer is applied again. */
    static void chunkLoaded(ClientLevel level, int cx, int cz) {
        if (!GhostMode.active() || bySection.isEmpty()) return;
        bind(level);
        for (int sy = level.getMinSectionY(); sy <= level.getMaxSectionY(); sy++) {
            Long2ObjectOpenHashMap<BlockState> cells = bySection.get(SectionPos.asLong(cx, sy, cz));
            if (cells == null) continue;
            for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                Long2ObjectMap.Entry<BlockState> e = it.next();
                long packed = e.getLongKey();
                stash.remove(packed);
                stashBe.remove(packed);
                apply(level, packed, e.getValue());
            }
        }
    }

    private static void changed(long section) {
        unsaved = true;
        DeletionRenderer.markDirty(section);
    }

    // --- Persistence: config/ghostwright/<world>_<dimension>.ghost ---

    static void ensureLoaded(Minecraft mc) {
        String key = worldKey(mc);
        if (key == null || key.equals(loadedKey)) return;
        AxiomBridge.clearGhostHistory();
        LocalHistory.clear();
        unload();
        loadedKey = key;
        Path file = DIR.resolve(key + ".ghost");
        Path legacy = DIR.resolve(key + ".bin"); // before placements existed: a bare list of deleted positions
        try {
            if (Files.exists(file)) read(file);
            else if (Files.exists(legacy)) {
                readLegacy(legacy);
                unsaved = !bySection.isEmpty(); // rewritten as .ghost on the next save
            }
        } catch (IOException e) {
            Ghostwright.LOG.warn("Could not read {}", file, e);
        }
        for (long section : bySection.keySet()) DeletionRenderer.markDirty(section);
        sync(mc.level, GhostMode.active());
    }

    private static void put(long packed, BlockState state) {
        bySection.computeIfAbsent(SectionPos.blockToSection(packed), k -> new Long2ObjectOpenHashMap<>()).put(packed, state);
    }

    private static void readLegacy(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            BlockState air = Blocks.AIR.defaultBlockState();
            for (int n = in.readInt(); n > 0; n--) put(in.readLong(), air);
        }
    }

    private static void read(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            BlockState[] palette = new BlockState[in.readInt()];
            for (int i = 0; i < palette.length; i++) {
                String s = in.readUTF();
                try {
                    palette[i] = BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, s, false).blockState();
                } catch (CommandSyntaxException e) {
                    Ghostwright.LOG.warn("Dropping unknown ghost block {} from {}", s, file);
                }
            }
            for (int n = in.readInt(); n > 0; n--) {
                long packed = in.readLong();
                BlockState state = palette[in.readInt()];
                if (state != null) put(packed, state);
            }
        }
    }

    /** Invitee side of a new link: back this dimension's layer up beside its file, then clear it for the inviter's. */
    // ponytail: Buildprint keeps the old cells outside ghost mode; it has no clear call
    static void adoptPeer(Minecraft mc, String peer) {
        if (mc.level == null) return;
        ensureLoaded(mc);
        if (bySection.isEmpty()) return;
        save();
        Path file = DIR.resolve(loadedKey + ".ghost");
        try {
            Files.copy(file, DIR.resolve(loadedKey + ".ghost.before-link"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Ghostwright.LOG.warn("Could not back up {}; keeping it and merging instead", file, e);
            return;
        }
        AxiomBridge.clearGhostHistory();
        LocalHistory.clear();
        clearCurrentWorld(mc);
        Link.say(Component.literal("Using " + peer + "'s ghost blocks; yours are saved in " + loadedKey + ".ghost.before-link"));
    }

    /** Forget every ghost edit recorded for the current world+dimension (config screen button). */
    static void clearCurrentWorld(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null) return;
        ensureLoaded(mc);
        restoreAll(level);
        bySection.clear();
        unsaved = true;
        save();
        DeletionRenderer.clear();
    }

    static void unload() {
        dropStash();
        save();
        bySection.clear();
        loadedKey = null;
        DeletionRenderer.clear();
    }

    static void tick(Minecraft mc) {
        if (mc.level == null) return;
        ensureLoaded(mc); // follows dimension changes
        updatePreview(); // Buildprint may finish loading schematics asynchronously
        if (unsaved && ++saveTimer >= 100) save();
    }

    private static void save() {
        saveTimer = 0;
        if (!unsaved || loadedKey == null) return;
        unsaved = false;
        Path file = DIR.resolve(loadedKey + ".ghost");
        Path legacy = DIR.resolve(loadedKey + ".bin");
        try {
            Files.createDirectories(DIR);
            Files.deleteIfExists(legacy);
            if (bySection.isEmpty()) {
                Files.deleteIfExists(file);
                return;
            }
            ArrayList<String> names = new ArrayList<>();
            Object2IntOpenHashMap<BlockState> index = new Object2IntOpenHashMap<>();
            index.defaultReturnValue(-1);
            int n = 0;
            for (Long2ObjectOpenHashMap<BlockState> cells : bySection.values()) {
                n += cells.size();
                for (BlockState s : cells.values()) {
                    if (index.putIfAbsent(s, names.size()) == -1) names.add(BlockStateParser.serialize(s));
                }
            }
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                out.writeInt(names.size());
                for (String s : names) out.writeUTF(s);
                out.writeInt(n);
                for (Long2ObjectOpenHashMap<BlockState> cells : bySection.values()) {
                    for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                        Long2ObjectMap.Entry<BlockState> e = it.next();
                        out.writeLong(e.getLongKey());
                        out.writeInt(index.getInt(e.getValue()));
                    }
                }
            }
        } catch (IOException e) {
            Ghostwright.LOG.warn("Could not write {}", file, e);
        }
    }

    private static String worldKey(Minecraft mc) {
        String world = serverKey(mc);
        return world == null ? null : (world + "_" + mc.level.dimension().identifier()).replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /** World/server part of the key (no dimension), file-name safe. */
    static String serverKey(Minecraft mc) {
        if (mc.level == null) return null;
        String world = mc.getSingleplayerServer() != null
            ? "sp_" + mc.getSingleplayerServer().getWorldData().getLevelName()
            : mc.getCurrentServer() != null ? "mp_" + mc.getCurrentServer().ip : "unknown";
        return world.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
