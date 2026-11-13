package dev.ghostwright;

import com.buildprint.api.BuildprintBlueprints;
import net.fabricmc.loader.api.FabricLoader;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.Direction;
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
import net.minecraft.world.phys.Vec3;

/**
 * The ghost layer, per world+dimension, grouped by section: every position a ghost edit changed, mapped to the
 * state used for local editing (air = deletion). While ghost mode is active, it is applied to the client level as
 * local blocks with the server's real block parked in a stash, so Axiom reads ghost blocks exactly like real ones.
 * Outside ghost mode, the layer is storage for the editing session; {@link DeletionRenderer} draws it when
 * {@link Config#showGhostBlocks} is on. Edits are also recorded to a Buildprint blueprint when that mod is present.
 * Axiom and Buildprint are both optional.
 */
public final class GhostLayer {
    private static final String OWNER = "ghostwright";
    private static final String AIR = "minecraft:air";
    static final Path DIR = FabricLoader.getInstance().getConfigDir().resolve("ghostwright");

    /** section key -> (packed block position -> ghost state there). Main thread only. */
    static final Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> bySection = new Long2ObjectOpenHashMap<>();
    /** Merged cells of every inactive slot; filled only while "view all slots" is on. Display only, never edited. */
    static final Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> inactiveSlotCells = new Long2ObjectOpenHashMap<>();
    private static boolean inactiveSlotCellsLoaded;
    private static String loadedKey;
    /** Active slot of the loaded world. Slot 1 is the original `<key>.ghost`; others are `<key>.s<N>.ghost`. */
    // ponytail: 9 slots, one active; the others stay unloaded files on disk. Raise MAX_SLOT / add a name list to grow.
    static final int MAX_SLOT = 9;
    private static int slot = 1;
    /** packed position -> millis of its last edit this session. Not persisted: edits from before a restart count as old. */
    private static final Long2LongOpenHashMap stamps = new Long2LongOpenHashMap();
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
        for (Direction direction : Direction.values()) {
            BlockPos neighbour = pos.relative(direction);
            if (!level.hasChunkAt(neighbour) || level.isOutsideBuildHeight(neighbour)) continue;
            BlockState old = level.getBlockState(neighbour);
            BlockState shaped = old.updateShape(level, level, neighbour, direction.getOpposite(), pos, state, level.getRandom());
            if (shaped == old) continue;
            at.add(neighbour); was.add(old); now.add(shaped);
        }
    }

    private static void setBlocks(List<BlockPos> at, List<BlockState> states) {
        for (int index = 0; index < at.size(); index++) setBlock(at.get(index), states.get(index));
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

    private static void requireValidRadius(int radius) {
        if (radius < 1 || radius > 64) throw new IllegalArgumentException("radius must be between 1 and 64");
    }

    public static Long2ObjectOpenHashMap<BlockState> nearbyChanges(Vec3 center, int radius) {
        requireValidRadius(radius);
        Long2ObjectOpenHashMap<BlockState> result = new Long2ObjectOpenHashMap<>();
        scanNearby(center, radius, result);
        return result;
    }

    public static int nearbyCount(Vec3 center, int radius) {
        requireValidRadius(radius);
        return scanNearby(center, radius, null);
    }

    private static int scanNearby(Vec3 center, int radius,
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
                        var entry = it.next(); long packed = entry.getLongKey();
                        double dx = BlockPos.getX(packed) + .5 - center.x, dy = BlockPos.getY(packed) + .5 - center.y, dz = BlockPos.getZ(packed) + .5 - center.z;
                        if (dx * dx + dy * dy + dz * dz <= limit) {
                            count++;
                            if (result != null) result.put(entry.getLongKey(), entry.getValue());
                        }
                    }
                }
        return count;
    }

    public static int discardNearby(ClientLevel expectedLevel, Vec3 center, int radius) {
        requireValidRadius(radius);
        Minecraft mc = Minecraft.getInstance();
        if (!GhostMode.active() || expectedLevel == null || mc.level != expectedLevel) return 0;
        ensureLoaded(mc);
        return discard(nearbyChanges(center, radius), BlockPos.containing(center), "ghostwright.history.discard");
    }

    /** Undoably discard every ghost change in the active slot. */
    public static int discardSlot(ClientLevel expectedLevel, BlockPos origin) {
        Minecraft mc = Minecraft.getInstance();
        if (!GhostMode.active() || expectedLevel == null || mc.level != expectedLevel) return 0;
        ensureLoaded(mc);
        Long2ObjectOpenHashMap<BlockState> snapshot = new Long2ObjectOpenHashMap<>();
        for (Long2ObjectOpenHashMap<BlockState> cells : bySection.values()) snapshot.putAll(cells);
        return discard(snapshot, origin, "ghostwright.history.discard_slot");
    }

    private static int discard(Long2ObjectOpenHashMap<BlockState> snapshot, BlockPos origin, String descriptionKey) {
        if (snapshot.isEmpty()) return 0;
        String description = Component.translatable(descriptionKey, snapshot.size()).getString();
        if (GhostOperations.AXIOM) AxiomOperations.pushDiscard(snapshot, origin, description);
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
            var entry = it.next(); long packed = entry.getLongKey(); long section = SectionPos.blockToSection(packed);
            if (discard) {
                removeCell(section, packed);
                unapply(level, packed);
                Session.broadcast(packed, null);
            } else {
                put(bySection, packed, entry.getValue());
                stamps.put(packed, System.currentTimeMillis());
                changed(section); apply(level, packed, entry.getValue());
                Session.broadcast(packed, entry.getValue());
            }
        }
        int[] xyz = new int[snapshot.size() * 3]; String[] states = new String[snapshot.size()]; int index = 0;
        for (var it = snapshot.long2ObjectEntrySet().fastIterator(); it.hasNext();) {
            var entry = it.next(); long packed = entry.getLongKey();
            xyz[index * 3] = BlockPos.getX(packed); xyz[index * 3 + 1] = BlockPos.getY(packed); xyz[index * 3 + 2] = BlockPos.getZ(packed);
            states[index++] = discard ? AIR : serialize(entry.getValue());
        }
        blueprint(mc, xyz, states);
    }

    /** Record an edit and return its blueprint state. */
    static String edit(ClientLevel level, long packed, BlockPos pos, BlockState state) {
        BlockState real = realState(level, pos, packed);
        long section = SectionPos.blockToSection(packed);
        if (state == real) {
            removeCell(section, packed);
            unapply(level, packed);
            Session.broadcast(packed, null);
            return AIR;
        }
        if (put(bySection, packed, state) != state) changed(section);
        stamps.put(packed, System.currentTimeMillis());
        apply(level, packed, state);
        Session.broadcast(packed, state);
        return serialize(state);
    }

    private static String serialize(BlockState state) {
        return state.isAir() ? AIR : BlockStateParser.serialize(state);
    }

    private static void removeCell(long section, long packed) {
        Long2ObjectOpenHashMap<BlockState> cells = bySection.get(section);
        if (cells != null && cells.remove(packed) != null) {
            if (cells.isEmpty()) bySection.remove(section);
            changed(section);
        }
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
        for (int index = 0; index < packed.length; index++) {
            long position = packed[index], section = SectionPos.blockToSection(position);
            BlockState state = states[index];
            if (state == null) {
                removeCell(section, position);
                unapply(level, position);
            } else {
                if (put(bySection, position, state) != state) changed(section);
                stamps.put(position, System.currentTimeMillis());
                if (GhostMode.active()) apply(level, position, state);
            }
            xyz.add(BlockPos.getX(position)); xyz.add(BlockPos.getY(position)); xyz.add(BlockPos.getZ(position));
            out.add(state == null ? AIR : serialize(state));
        }
        blueprint(mc, xyz.toIntArray(), out.toArray(String[]::new));
    }

    static void blueprint(Minecraft mc, int[] xyz, String[] states) {
        if (states.length == 0 || buildprintBroken) return;
        try {
            String[] previous = BuildprintBlueprints.set(OWNER, Config.INSTANCE.blueprintName(), xyz, states);
            if (previous == null && mc.player != null) {
                String why = BuildprintBlueprints.problem(OWNER);
                mc.player.sendOverlayMessage(Component.translatable("ghostwright.blueprint_failed", why == null ? "?" : Component.translatable(why)));
            }
        } catch (LinkageError error) {
            // Buildprint API renamed/re-signed: stop calling it for the rest of the session.
            buildprintBroken = true;
            Ghostwright.LOG.warn("Buildprint API changed; blueprint writes disabled", error);
            if (mc.player != null) mc.player.sendSystemMessage(Component.translatable("ghostwright.buildprint_incompatible"));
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
        BlockEntity blockEntity = level.getBlockEntity(pos);
        if (blockEntity != null) stashBe.put(packed, blockEntity);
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

    /** The planned state at a position in the active slot, or null when the slot has no cell there. */
    static BlockState ghostAt(long packed) {
        Long2ObjectOpenHashMap<BlockState> cells = bySection.get(SectionPos.blockToSection(packed));
        return cells == null ? null : cells.get(packed);
    }

    /** Cells to draw in a section: the active slot's, plus the other slots' when "view all slots" is on. The active slot wins where they overlap. */
    static Long2ObjectOpenHashMap<BlockState> viewCells(long section) {
        Long2ObjectOpenHashMap<BlockState> active = bySection.get(section);
        Long2ObjectOpenHashMap<BlockState> inactive = inactiveSlotCells.get(section);
        if (inactive == null) return active;
        if (active == null) return inactive;
        Long2ObjectOpenHashMap<BlockState> merged = new Long2ObjectOpenHashMap<>(inactive);
        merged.putAll(active);
        return merged;
    }

    /** Config toggle hook: reload the inactive slots only when the setting actually flipped. */
    static void viewSettingChanged() {
        if (Config.INSTANCE.showAllSlots != inactiveSlotCellsLoaded) refreshInactiveSlotCells();
    }

    /** Re-read the other slots' files (or drop them when the view is off) and redraw every section either side touches. */
    static void refreshInactiveSlotCells() {
        LongOpenHashSet affected = new LongOpenHashSet(inactiveSlotCells.keySet());
        inactiveSlotCells.clear();
        inactiveSlotCellsLoaded = Config.INSTANCE.showAllSlots && loadedKey != null;
        if (inactiveSlotCellsLoaded) {
            for (int slotNumber = 1; slotNumber <= MAX_SLOT; slotNumber++) {
                Path file = slotFile(loadedKey, slotNumber);
                if (slotNumber == slot || !Files.exists(file)) continue;
                Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells = new Long2ObjectOpenHashMap<>();
                try {
                    read(file, cells);
                } catch (IOException exception) {
                    Ghostwright.LOG.warn("Could not read {}", file, exception);
                    continue;
                }
                for (var section : cells.long2ObjectEntrySet()) {
                    for (var entry : section.getValue().long2ObjectEntrySet()) put(inactiveSlotCells, entry.getLongKey(), entry.getValue());
                }
            }
            affected.addAll(inactiveSlotCells.keySet());
        }
        for (long section : affected) DeletionRenderer.markDirty(section);
    }

    /** The server's state at pos, looking through our local blocks. */
    static BlockState realState(ClientLevel level, BlockPos pos, long packed) {
        bind(level);
        BlockState stashed = stash.get(packed);
        return stashed != null ? stashed : level.getBlockState(pos);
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
            DeletionRenderer.configChanged(); // placements are drawn only outside ghost mode
            return;
        }
        for (Long2ObjectOpenHashMap<BlockState> cells : bySection.values()) {
            for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                Long2ObjectMap.Entry<BlockState> entry = it.next();
                apply(level, entry.getLongKey(), entry.getValue());
            }
        }
        DeletionRenderer.configChanged();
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
                Long2ObjectMap.Entry<BlockState> entry = it.next();
                long packed = entry.getLongKey();
                stash.remove(packed);
                stashBe.remove(packed);
                apply(level, packed, entry.getValue());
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
        slot = readSlot(key);
        Path file = slotFile(key, slot);
        Path legacy = DIR.resolve(key + ".bin"); // legacy format: a bare list of deleted positions
        try {
            if (Files.exists(file)) read(file, bySection);
            else if (slot == 1 && Files.exists(legacy)) {
                readLegacy(legacy, bySection);
                unsaved = !bySection.isEmpty(); // rewritten as .ghost on the next save
            }
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not read {}", file, exception);
        }
        for (long section : bySection.keySet()) DeletionRenderer.markDirty(section);
        refreshInactiveSlotCells();
        sync(mc.level, GhostMode.active());
    }

    /** Returns the state previously at {@code packed}, or null. */
    private static BlockState put(Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> into, long packed, BlockState state) {
        return into.computeIfAbsent(SectionPos.blockToSection(packed), key -> new Long2ObjectOpenHashMap<>()).put(packed, state);
    }

    private static void readLegacy(Path file, Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> into) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            BlockState air = Blocks.AIR.defaultBlockState();
            for (int remaining = in.readInt(); remaining > 0; remaining--) put(into, in.readLong(), air);
        }
    }

    private static void read(Path file, Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> into) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            read(in, into, file);
        }
    }

    static void read(InputStream raw, Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> into, Object source) throws IOException {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(raw))) {
            int size = in.readInt();
            if (size < 0 || size > 1 << 20) throw new IOException("bad palette size " + size);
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
                if (state != null) put(into, packed, state);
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
        Path file = slotFile(loadedKey, slot);
        try {
            Files.copy(file, DIR.resolve(file.getFileName() + ".before-link"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not back up {}; keeping it and merging instead", file, exception);
            return;
        }
        AxiomBridge.clearGhostHistory();
        LocalHistory.clear();
        clearCurrentWorld(mc);
        Link.say(Component.literal("Using " + peer + "'s ghost blocks; yours are saved in " + file.getFileName() + ".before-link"));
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
        LayerView.reset();
        dropStash();
        save();
        bySection.clear();
        inactiveSlotCells.clear();
        inactiveSlotCellsLoaded = false;
        stamps.clear();
        loadedKey = null;
        DeletionRenderer.clear();
    }

    static void tick(Minecraft mc) {
        if (mc.level == null) return;
        ensureLoaded(mc); // follows dimension changes
        if (unsaved && ++saveTimer >= 100) save();
    }

    private static void save() {
        saveTimer = 0;
        if (!unsaved || loadedKey == null) return;
        unsaved = false;
        Path file = slotFile(loadedKey, slot);
        Path legacy = DIR.resolve(loadedKey + ".bin");
        try {
            Files.createDirectories(DIR);
            write(file, bySection);
            if (slot == 1) Files.deleteIfExists(legacy);
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not write {}", file, exception);
        }
    }

    private static void write(Path file, Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> sections) throws IOException {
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
    static void write(OutputStream raw, Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> sections) throws IOException {
        ArrayList<String> names = new ArrayList<>();
        Object2IntOpenHashMap<BlockState> index = new Object2IntOpenHashMap<>();
        index.defaultReturnValue(-1);
        int cellCount = 0;
        for (Long2ObjectOpenHashMap<BlockState> cells : sections.values()) {
            cellCount += cells.size();
            for (BlockState state : cells.values()) {
                if (index.putIfAbsent(state, names.size()) == -1) names.add(BlockStateParser.serialize(state));
            }
        }
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(raw))) {
            out.writeInt(names.size());
            for (String name : names) out.writeUTF(name);
            out.writeInt(cellCount);
            for (Long2ObjectOpenHashMap<BlockState> cells : sections.values()) {
                for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                    Long2ObjectMap.Entry<BlockState> entry = it.next();
                    out.writeLong(entry.getLongKey());
                    out.writeInt(index.getInt(entry.getValue()));
                }
            }
        }
    }

    // --- Slots ---

    static int slot() { return slot; }

    private static Path slotFile(String key, int slotNumber) {
        return DIR.resolve(slotNumber == 1 ? key + ".ghost" : key + ".s" + slotNumber + ".ghost");
    }

    /** The active slot is remembered per world+dimension in `<key>.slot`. */
    private static int readSlot(String key) {
        try {
            return Math.clamp(Integer.parseInt(Files.readString(DIR.resolve(key + ".slot")).trim()), 1, MAX_SLOT);
        } catch (IOException | NumberFormatException exception) {
            return 1;
        }
    }

    /** Ghost edits made at or after {@code since} (epoch millis) that are still in the active layer. */
    static Long2ObjectOpenHashMap<BlockState> changedSince(long since) {
        Long2ObjectOpenHashMap<BlockState> result = new Long2ObjectOpenHashMap<>();
        for (Long2ObjectOpenHashMap<BlockState> cells : bySection.values())
            for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                var entry = it.next();
                if (stamps.get(entry.getLongKey()) >= since) result.put(entry.getLongKey(), entry.getValue());
            }
        return result;
    }

    /** A slot's cells: the live layer for the active slot, else read from its file. */
    static Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> slotCells(Minecraft mc, int slotNumber) throws IOException {
        ensureLoaded(mc);
        if (slotNumber == slot) return bySection;
        Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> cells = new Long2ObjectOpenHashMap<>();
        Path file = slotFile(loadedKey, slotNumber);
        if (Files.exists(file)) read(file, cells);
        return cells;
    }

    /** Merge book cells into slot {@code slotNumber}; the active slot is edited live (outside ghost mode nothing is applied until it is entered). */
    static boolean importCells(Minecraft mc, int slotNumber, Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> incoming) {
        try {
            if (slotNumber != slot) {
                var other = slotCells(mc, slotNumber);
                for (var cells : incoming.values()) merge(other, cells);
                Files.createDirectories(DIR);
                write(slotFile(loadedKey, slotNumber), other);
                refreshInactiveSlotCells();
                return true;
            }
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not import into slot {}", slotNumber, exception);
            return false;
        }
        AxiomBridge.clearGhostHistory();
        LocalHistory.clear();
        IntArrayList xyz = new IntArrayList();
        ArrayList<String> out = new ArrayList<>();
        for (var cells : incoming.values())
            for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
                var entry = it.next();
                long position = entry.getLongKey();
                put(bySection, position, entry.getValue());
                changed(SectionPos.blockToSection(position));
                stamps.put(position, System.currentTimeMillis());
                if (GhostMode.active()) apply(mc.level, position, entry.getValue());
                xyz.add(BlockPos.getX(position)); xyz.add(BlockPos.getY(position)); xyz.add(BlockPos.getZ(position));
                out.add(serialize(entry.getValue()));
            }
        blueprint(mc, xyz.toIntArray(), out.toArray(String[]::new));
        return true;
    }

    /** Merge {@code cells} into {@code into}, overwriting overlapping positions. */
    static void merge(Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> into, Long2ObjectOpenHashMap<BlockState> cells) {
        for (var it = cells.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            var entry = it.next();
            put(into, entry.getLongKey(), entry.getValue());
        }
    }

    /** Move cells out of the active layer into another slot's file (their real blocks come back here). Returns the count. */
    // ponytail: not undoable (history is cleared) and Buildprint keeps the moved cells; move them back to undo
    static int moveToSlot(Minecraft mc, int target, Long2ObjectOpenHashMap<BlockState> cells) {
        ensureLoaded(mc);
        if (target == slot || target < 1 || target > MAX_SLOT || cells.isEmpty() || !Session.ALL.isEmpty()) return 0;
        Path file = slotFile(loadedKey, target);
        Long2ObjectOpenHashMap<Long2ObjectOpenHashMap<BlockState>> other = new Long2ObjectOpenHashMap<>();
        try {
            if (Files.exists(file)) read(file, other);
            merge(other, cells);
            Files.createDirectories(DIR);
            write(file, other);
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not move into {}", file, exception);
            return 0;
        }
        refreshInactiveSlotCells();
        AxiomBridge.clearGhostHistory();
        LocalHistory.clear();
        for (long packed : cells.keySet().toLongArray()) {
            removeCell(SectionPos.blockToSection(packed), packed);
            unapply(mc.level, packed);
        }
        return cells.size();
    }

    /** Make {@code target} the active slot: save this one, put the real blocks back, load and apply the other. */
    // ponytail: blocked while linked (the link syncs the active slot only); undo history is cleared on every switch
    static boolean switchSlot(Minecraft mc, int target) {
        ensureLoaded(mc);
        if (target == slot || target < 1 || target > MAX_SLOT || mc.level == null || loadedKey == null || !Session.ALL.isEmpty()) return false;
        GhostSelection.clear();
        String key = loadedKey;
        try {
            Files.createDirectories(DIR);
            Files.writeString(DIR.resolve(key + ".slot"), Integer.toString(target));
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not remember the active slot", exception);
        }
        restoreAll(mc.level);
        unload(); // saves the old slot
        ensureLoaded(mc); // reads the new one, clears history, re-applies in ghost mode
        return true;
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
