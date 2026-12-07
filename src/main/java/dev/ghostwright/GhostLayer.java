package dev.ghostwright;

import dev.ghostwright.axiom.AxiomBridge;
import dev.ghostwright.axiom.AxiomOperations;
import dev.ghostwright.config.Config;
import dev.ghostwright.coop.Link;
import dev.ghostwright.coop.Session;
import dev.ghostwright.render.DeletionRenderer;
import dev.ghostwright.render.LayerView;
import dev.ghostwright.render.LocalOverlay;
import dev.ghostwright.render.SectionedCells;

import com.buildprint.api.BuildprintBlueprints;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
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
    private static final int MAX_RADIUS = 64;
    private static final int SAVE_INTERVAL_TICKS = 100;
    static final Path DIR = LayerStorage.DIR;
    // ponytail: 9 slots, one active; the others stay unloaded files on disk. Raise MAX_SLOT / add a name list to grow.
    public static final int MAX_SLOT = 9;

    /** The active slot's cells. Main thread only. */
    public static final SectionedCells bySection = new SectionedCells();
    /** Merged cells of every inactive slot; filled only while "view all slots" is on. Display only, never edited. */
    public static final SectionedCells inactiveSlotCells = new SectionedCells();
    private static boolean inactiveSlotCellsLoaded;
    private static String loadedKey;
    /** Active slot of the loaded world. Slot 1 is the original `<key>.ghost`; others are `<key>.s<N>.ghost`. */
    private static int slot = 1;
    /** packed position -> millis of its last edit this session. Not persisted: edits from before a restart count as old. */
    private static final Long2LongOpenHashMap stamps = new Long2LongOpenHashMap();
    private static boolean unsaved;
    private static int saveTimer;

    /** A layer that could not be written when its world unloaded; retried on autosave, and reloaded instead of its file. */
    private record PendingSave(SectionedCells cells, Path entityFile, List<CompoundTag> entities) {}
    // ponytail: memory only; pending layers are lost if the game quits before the disk recovers
    private static final Map<Path, PendingSave> pendingSaves = new HashMap<>();

    /** Starts true when Buildprint isn't installed, which turns every call into it off. */
    private static boolean buildprintBroken = GhostLayer.class.getClassLoader()
        .getResource("com/buildprint/api/BuildprintBlueprints.class") == null;

    private GhostLayer() {}

    // --- Prediction: vanilla and Axiom edits become ghost edits ---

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
        ArrayList<BlockPos> positions = new ArrayList<>(List.of(pos));
        ArrayList<BlockState> statesBefore = new ArrayList<>(List.of(before)), statesAfter = new ArrayList<>(List.of(state));
        reshapeNeighbours(level, pos, state, positions, statesBefore, statesAfter);
        FluidSpread.addFlow(level, pos, before, state, positions, statesBefore, statesAfter);
        if (GhostOperations.AXIOM) AxiomOperations.pushBlocks(positions, statesBefore, statesAfter, description);
        else LocalHistory.push(description, () -> setBlocks(positions, statesBefore), () -> setBlocks(positions, statesAfter));
        return true;
    }

    /**
     * Commits a generated feature as one undoable ghost edit; {@code changes} maps each position to the state it should
     * end up in. Unloaded and out-of-height positions and ones already in that state are skipped.
     */
    public static boolean placeFeature(ClientLevel level, Map<BlockPos, BlockState> changes, String description) {
        if (!GhostMode.active() || level == null || Minecraft.getInstance().level != level) return false;
        ensureLoaded(Minecraft.getInstance());
        ArrayList<BlockPos> positions = new ArrayList<>();
        ArrayList<BlockState> statesBefore = new ArrayList<>(), statesAfter = new ArrayList<>();
        for (Map.Entry<BlockPos, BlockState> change : changes.entrySet()) {
            BlockPos pos = change.getKey();
            if (!level.hasChunkAt(pos) || level.isOutsideBuildHeight(pos)) continue;
            BlockState before = level.getBlockState(pos);
            if (before == change.getValue()) continue;
            positions.add(pos); statesBefore.add(before); statesAfter.add(change.getValue());
        }
        if (positions.isEmpty()) return false;
        if (GhostOperations.AXIOM) AxiomOperations.pushBlocks(positions, statesBefore, statesAfter, description);
        else LocalHistory.push(description, () -> setBlocks(positions, statesBefore), () -> setBlocks(positions, statesAfter));
        return true;
    }

    /**
     * Vanilla's neighbour shape updates, which the cancelled prediction skipped: the other door half, pane and
     * fence connections. Recorded in the same history entry so undo reverts them together.
     */
    // ponytail: one level deep and reads the old block at pos for face checks; walls next to a new full block may not connect
    static void reshapeNeighbours(ClientLevel level, BlockPos pos, BlockState state,
                                  List<BlockPos> positions, List<BlockState> statesBefore, List<BlockState> statesAfter) {
        for (Direction direction : Direction.values()) {
            BlockPos neighbour = pos.relative(direction);
            if (!level.hasChunkAt(neighbour) || level.isOutsideBuildHeight(neighbour)) continue;
            BlockState old = level.getBlockState(neighbour);
            BlockState shaped = old.updateShape(level, level, neighbour, direction.getOpposite(), pos, state, level.getRandom());
            if (shaped == old) continue;
            positions.add(neighbour); statesBefore.add(old); statesAfter.add(shaped);
        }
    }

    private static void setBlocks(List<BlockPos> positions, List<BlockState> states) {
        for (int index = 0; index < positions.size(); index++) setBlock(positions.get(index), states.get(index));
    }

    /** One ghost edit outside Axiom's buffers. */
    private static void setBlock(BlockPos pos, BlockState state) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (!GhostMode.active() || level == null) return;
        if (!ensureLoadedForSameWorld(mc)) return;
        String written = edit(level, pos.asLong(), pos, state);
        BlueprintBatch batch = new BlueprintBatch();
        batch.add(pos.asLong(), written);
        batch.send(mc);
    }

    // --- Queries ---

    private static void requireValidRadius(int radius) {
        if (radius < 1 || radius > MAX_RADIUS) throw new IllegalArgumentException("radius must be between 1 and " + MAX_RADIUS);
    }

    public static Long2ObjectOpenHashMap<BlockState> nearbyChanges(Vec3 center, int radius) {
        requireValidRadius(radius);
        Long2ObjectOpenHashMap<BlockState> result = new Long2ObjectOpenHashMap<>();
        scanNearby(center, radius, result);
        return result;
    }

    public static int nearbyCount(Vec3 center, int radius) {
        requireValidRadius(radius);
        return scanNearby(center, radius, null) + GhostEntities.nearby(center, radius).size();
    }

    private static int scanNearby(Vec3 center, int radius,
                                  Long2ObjectOpenHashMap<BlockState> result) {
        int lowX = (int)Math.floor(center.x - radius - 1), highX = (int)Math.floor(center.x + radius);
        int lowY = (int)Math.floor(center.y - radius - 1), highY = (int)Math.floor(center.y + radius);
        int lowZ = (int)Math.floor(center.z - radius - 1), highZ = (int)Math.floor(center.z + radius);
        double limit = (double)radius * radius;
        int count = 0;
        for (int sectionX = SectionPos.blockToSectionCoord(lowX); sectionX <= SectionPos.blockToSectionCoord(highX); sectionX++)
            for (int sectionY = SectionPos.blockToSectionCoord(lowY); sectionY <= SectionPos.blockToSectionCoord(highY); sectionY++)
                for (int sectionZ = SectionPos.blockToSectionCoord(lowZ); sectionZ <= SectionPos.blockToSectionCoord(highZ); sectionZ++) {
                    Long2ObjectOpenHashMap<BlockState> cells = bySection.get(SectionPos.asLong(sectionX, sectionY, sectionZ));
                    if (cells == null) continue;
                    for (var iterator = cells.long2ObjectEntrySet().fastIterator(); iterator.hasNext();) {
                        var entry = iterator.next(); long packed = entry.getLongKey();
                        double deltaX = BlockPos.getX(packed) + .5 - center.x, deltaY = BlockPos.getY(packed) + .5 - center.y, deltaZ = BlockPos.getZ(packed) + .5 - center.z;
                        if (deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ <= limit) {
                            count++;
                            if (result != null) result.put(entry.getLongKey(), entry.getValue());
                        }
                    }
                }
        return count;
    }

    /** The planned state at a position in the active slot, or null when the slot has no cell there. */
    static BlockState ghostAt(long packed) {
        return bySection.cellAt(packed);
    }

    /** Ghost edits made at or after {@code since} (epoch millis) that are still in the active layer. */
    public static Long2ObjectOpenHashMap<BlockState> changedSince(long since) {
        Long2ObjectOpenHashMap<BlockState> result = new Long2ObjectOpenHashMap<>();
        bySection.forEachCell((packed, state) -> {
            if (stamps.get(packed) >= since) result.put(packed, state);
        });
        return result;
    }

    // --- Discarding ---

    public static int discardNearby(ClientLevel expectedLevel, Vec3 center, int radius) {
        requireValidRadius(radius);
        Minecraft mc = Minecraft.getInstance();
        if (!GhostMode.active() || expectedLevel == null || mc.level != expectedLevel) return 0;
        ensureLoaded(mc);
        return discard(nearbyChanges(center, radius), BlockPos.containing(center), "ghostwright.history.discard")
            + GhostEntities.discardNearby(center, radius);
    }

    /** Undoably discard every ghost change in the active slot. */
    public static int discardSlot(ClientLevel expectedLevel, BlockPos origin) {
        Minecraft mc = Minecraft.getInstance();
        if (!GhostMode.active() || expectedLevel == null || mc.level != expectedLevel) return 0;
        ensureLoaded(mc);
        return discard(bySection.flatten(), origin, "ghostwright.history.discard_slot") + GhostEntities.discardAll(origin);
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
        if (!ensureLoadedForSameWorld(mc)) return;
        BlueprintBatch batch = new BlueprintBatch();
        for (var iterator = snapshot.long2ObjectEntrySet().fastIterator(); iterator.hasNext();) {
            var entry = iterator.next(); long packed = entry.getLongKey();
            BlockState state = discard ? null : entry.getValue();
            applyAndBroadcast(level, packed, state);
            batch.add(packed, discard ? AIR : serialize(entry.getValue()));
        }
        batch.send(mc);
    }

    // --- Recording edits ---

    /** Record an edit and return its blueprint state. */
    public static String edit(ClientLevel level, long packed, BlockPos pos, BlockState state) {
        BlockState real = realState(level, pos, packed);
        if (state == real) {
            applyAndBroadcast(level, packed, null);
            return AIR;
        }
        applyAndBroadcast(level, packed, state);
        return serialize(state);
    }

    /** A local edit: record it, show it, tell linked peers. A null state puts the real block back. */
    private static void applyAndBroadcast(ClientLevel level, long packed, BlockState state) {
        if (state == null) {
            recordRemoval(level, packed);
        } else {
            recordPlacement(packed, state);
            LocalOverlay.apply(level, packed, state);
        }
        Session.broadcast(packed, state);
    }

    private static void recordPlacement(long packed, BlockState state) {
        if (bySection.putCell(packed, state) != state) changed(SectionPos.blockToSection(packed));
        stamps.put(packed, System.currentTimeMillis());
    }

    private static void recordRemoval(ClientLevel level, long packed) {
        if (bySection.removeCell(packed)) changed(SectionPos.blockToSection(packed));
        LocalOverlay.unapply(level, packed);
    }

    private static String serialize(BlockState state) {
        return state.isAir() ? AIR : BlockStateParser.serialize(state);
    }

    /** Dimension only: linked peers share a server by construction, and each client names that server differently. */
    public static int keyHash() {
        ClientLevel level = Minecraft.getInstance().level;
        return level == null ? 0 : level.dimension().identifier().toString().hashCode();
    }

    /** A peer's edits (null state = back to the real block): same as a local edit, minus the rebroadcast. */
    public static void remote(long[] packed, BlockState[] states) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) return;
        ensureLoaded(mc);
        BlueprintBatch batch = new BlueprintBatch();
        for (int index = 0; index < packed.length; index++) {
            long position = packed[index];
            BlockState state = states[index];
            if (state == null) {
                recordRemoval(level, position);
            } else {
                recordPlacement(position, state);
                if (GhostMode.active()) LocalOverlay.apply(level, position, state);
            }
            batch.add(position, state == null ? AIR : serialize(state));
        }
        batch.send(mc);
    }

    public static void blueprint(Minecraft mc, int[] xyz, String[] states) {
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

    /** Entity edits are saved with the slot like cell edits. */
    static void entitiesChanged() {
        unsaved = true;
    }

    private static void changed(long section) {
        unsaved = true;
        DeletionRenderer.markDirty(section);
    }

    // --- Local application (see LocalOverlay) ---

    /** Whether a local layer write is in progress; prediction hooks must not record it as an edit. */
    public static boolean applyingLocalState() {
        return LocalOverlay.applyingLocalState();
    }

    public static void diagOverwrite(ClientLevel level, BlockPos pos, BlockState state, int flags) {
        LocalOverlay.diagOverwrite(level, pos, state, flags);
    }

    /** The server's state at pos, looking through our local blocks. */
    public static BlockState realState(ClientLevel level, BlockPos pos, long packed) {
        return LocalOverlay.realState(level, pos, packed);
    }

    /** Disconnect / level already gone: nothing to restore into. */
    static void dropStash() {
        LocalOverlay.dropStash();
    }

    public static boolean interceptServerUpdate(ClientLevel level, BlockPos pos, BlockState state) {
        return LocalOverlay.interceptServerUpdate(level, pos, state);
    }

    /** Make the level match the layer while editing; outside ghost mode restore every local overlay. */
    static void sync(ClientLevel level, boolean ghostMode) {
        if (level == null) return;
        LocalOverlay.bind(level);
        GhostEntities.sync(level, ghostMode);
        if (!ghostMode) {
            LocalOverlay.restoreAll(level);
            DeletionRenderer.configChanged(); // placements are drawn only outside ghost mode
            return;
        }
        bySection.forEachCell((packed, state) -> LocalOverlay.apply(level, packed, state));
        DeletionRenderer.configChanged();
    }

    /** Chunk (re)loaded: its fresh real states replace the stash and the active layer is applied again. */
    static void chunkLoaded(ClientLevel level, int chunkX, int chunkZ) {
        if (!GhostMode.active()) return;
        GhostEntities.sync(level, true); // only re-adds the ones the level no longer holds
        if (bySection.isEmpty()) return;
        LocalOverlay.bind(level);
        for (int sectionY = level.getMinSectionY(); sectionY <= level.getMaxSectionY(); sectionY++) {
            Long2ObjectOpenHashMap<BlockState> cells = bySection.get(SectionPos.asLong(chunkX, sectionY, chunkZ));
            if (cells == null) continue;
            for (var iterator = cells.long2ObjectEntrySet().fastIterator(); iterator.hasNext(); ) {
                var entry = iterator.next();
                long packed = entry.getLongKey();
                LocalOverlay.forget(packed);
                LocalOverlay.apply(level, packed, entry.getValue());
            }
        }
    }

    // --- Inactive-slot view ---

    /** Cells to draw in a section: the active slot's, plus the other slots' when "view all slots" is on. The active slot wins where they overlap. */
    public static Long2ObjectOpenHashMap<BlockState> viewCells(long section) {
        Long2ObjectOpenHashMap<BlockState> active = bySection.get(section);
        Long2ObjectOpenHashMap<BlockState> inactive = inactiveSlotCells.get(section);
        if (inactive == null) return active;
        if (active == null) return inactive;
        Long2ObjectOpenHashMap<BlockState> merged = new Long2ObjectOpenHashMap<>(inactive);
        merged.putAll(active);
        return merged;
    }

    /** Config toggle hook: reload the inactive slots only when the setting actually flipped. */
    public static void viewSettingChanged() {
        if (Config.INSTANCE.showAllSlots != inactiveSlotCellsLoaded) refreshInactiveSlotCells();
    }

    /** Re-read the other slots' files (or drop them when the view is off) and redraw every section either side touches. */
    static void refreshInactiveSlotCells() {
        LongOpenHashSet affected = new LongOpenHashSet(inactiveSlotCells.keySet());
        inactiveSlotCells.clear();
        inactiveSlotCellsLoaded = Config.INSTANCE.showAllSlots && loadedKey != null;
        if (inactiveSlotCellsLoaded) {
            for (int slotNumber = 1; slotNumber <= MAX_SLOT; slotNumber++) {
                Path file = LayerStorage.slotFile(loadedKey, slotNumber);
                if (slotNumber == slot || !Files.exists(file)) continue;
                SectionedCells cells = new SectionedCells();
                try {
                    LayerStorage.read(file, cells);
                } catch (IOException exception) {
                    Ghostwright.LOG.warn("Could not read {}", file, exception);
                    continue;
                }
                inactiveSlotCells.mergeAll(cells);
            }
            affected.addAll(inactiveSlotCells.keySet());
        }
        GhostEntities.loadInactive(inactiveSlotCellsLoaded ? loadedKey : null, slot);
        for (long section : affected) DeletionRenderer.markDirty(section);
    }

    // --- Loading, saving and unloading: config/ghostwright/<world>_<dimension>.ghost ---

    public static void ensureLoaded(Minecraft mc) {
        String key = worldKey(mc);
        if (key == null || key.equals(loadedKey)) return;
        AxiomBridge.clearGhostHistory();
        LocalHistory.clear();
        unload();
        loadedKey = key;
        slot = LayerStorage.readActiveSlot(key);
        Path file = LayerStorage.slotFile(key, slot);
        Path legacy = LayerStorage.legacyFile(key);
        Path entityFile = LayerStorage.entityFile(key, slot);
        PendingSave pending = pendingSaves.remove(file);
        if (pending != null) { // newer than the file on disk
            bySection.putAll(pending.cells());
            GhostEntities.load(pending.entities());
            unsaved = true;
        } else {
            Path reading = file;
            try {
                if (Files.exists(file)) LayerStorage.read(file, bySection);
                else if (slot == 1 && Files.exists(legacy)) {
                    reading = legacy;
                    LayerStorage.readLegacy(legacy, bySection);
                    unsaved = !bySection.isEmpty(); // rewritten as .ghost on the next save
                }
                reading = entityFile;
                GhostEntities.load(entityFile);
            } catch (IOException exception) {
                keepUnreadable(reading, exception);
            }
        }
        for (long section : bySection.keySet()) DeletionRenderer.markDirty(section);
        refreshInactiveSlotCells();
        sync(mc.level, GhostMode.active());
    }

    /** Copies a file that failed to load aside, so the next save cannot overwrite the only copy. */
    private static void keepUnreadable(Path file, IOException failure) {
        Ghostwright.LOG.warn("Could not read {}; keeping a copy as .unreadable", file, failure);
        try {
            if (Files.exists(file)) Files.copy(file, file.resolveSibling(file.getFileName() + ".unreadable"), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException copyFailure) {
            Ghostwright.LOG.warn("Could not back up {}", file, copyFailure);
        }
    }

    /** Loads the world if needed. Returns false when that replaced a different world's layer, so the caller's edit no longer belongs. */
    private static boolean ensureLoadedForSameWorld(Minecraft mc) {
        String previousKey = loadedKey;
        ensureLoaded(mc);
        return previousKey == null || previousKey.equals(loadedKey);
    }

    static void unload() {
        LayerView.reset();
        dropStash();
        if (!save()) {
            // bySection.clear() below only drops the outer map, so the snapshot keeps the section maps it shares.
            SectionedCells cells = new SectionedCells();
            cells.putAll(bySection);
            pendingSaves.put(LayerStorage.slotFile(loadedKey, slot),
                new PendingSave(cells, LayerStorage.entityFile(loadedKey, slot), GhostEntities.snapshot()));
            Ghostwright.LOG.error("Keeping unsaved ghost layer {} slot {} in memory; will retry", loadedKey, slot);
        }
        unsaved = false; // the next world starts clean; this one's edits are saved or pending
        bySection.clear();
        GhostEntities.clear();
        inactiveSlotCells.clear();
        inactiveSlotCellsLoaded = false;
        stamps.clear();
        loadedKey = null;
        DeletionRenderer.clear();
    }

    static void tick(Minecraft mc) {
        if (mc.level == null) return;
        ensureLoaded(mc); // follows dimension changes
        if ((unsaved || !pendingSaves.isEmpty()) && ++saveTimer >= SAVE_INTERVAL_TICKS) {
            save();
            retryPendingSaves();
        }
    }

    private static void retryPendingSaves() {
        for (var iterator = pendingSaves.entrySet().iterator(); iterator.hasNext(); ) {
            var entry = iterator.next();
            try {
                Files.createDirectories(DIR);
                LayerStorage.write(entry.getKey(), entry.getValue().cells());
                LayerStorage.writeEntities(entry.getValue().entityFile(), entry.getValue().entities());
                iterator.remove();
            } catch (IOException exception) {
                Ghostwright.LOG.warn("Still could not write {}", entry.getKey(), exception);
            }
        }
    }

    /** Returns false when the layer could not be written; it stays unsaved so autosave retries. */
    private static boolean save() {
        saveTimer = 0;
        if (!unsaved || loadedKey == null) return true;
        Path file = LayerStorage.slotFile(loadedKey, slot);
        try {
            Files.createDirectories(DIR);
            LayerStorage.write(file, bySection);
            LayerStorage.writeEntities(LayerStorage.entityFile(loadedKey, slot), GhostEntities.snapshot());
            if (slot == 1) Files.deleteIfExists(LayerStorage.legacyFile(loadedKey));
            unsaved = false;
            return true;
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not write {}", file, exception);
            return false;
        }
    }

    // --- Whole-layer operations ---

    /** Invitee side of a new link: back this dimension's layer up beside its file, then clear it for the inviter's. */
    // ponytail: Buildprint keeps the old cells outside ghost mode; it has no clear call
    public static void adoptPeer(Minecraft mc, String peer) {
        if (mc.level == null) return;
        ensureLoaded(mc);
        if (bySection.isEmpty() && GhostEntities.isEmpty()) return;
        if (!save()) {
            Link.say(Component.literal("Could not save your ghost blocks; keeping them and merging instead"));
            return;
        }
        Path file = LayerStorage.slotFile(loadedKey, slot);
        Path entityFile = LayerStorage.entityFile(loadedKey, slot);
        try {
            if (Files.exists(file)) Files.copy(file, DIR.resolve(file.getFileName() + ".before-link"), StandardCopyOption.REPLACE_EXISTING);
            if (Files.exists(entityFile)) Files.copy(entityFile, DIR.resolve(entityFile.getFileName() + ".before-link"), StandardCopyOption.REPLACE_EXISTING);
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
    public static void clearCurrentWorld(Minecraft mc) {
        ClientLevel level = mc.level;
        if (level == null) return;
        ensureLoaded(mc);
        LocalOverlay.restoreAll(level);
        bySection.clear();
        GhostEntities.clear();
        unsaved = true;
        save();
        DeletionRenderer.clear();
    }

    // --- Slots ---

    public static int slot() { return slot; }

    static boolean isValidSlot(int slotNumber) {
        return slotNumber >= 1 && slotNumber <= MAX_SLOT;
    }

    /** The slot {@code direction} steps (+1 or -1) from the active one, wrapping around. */
    static int nextSlot(int direction) {
        return (slot - 1 + direction + MAX_SLOT) % MAX_SLOT + 1;
    }

    /** A slot's cells: the live layer for the active slot, else read from its file. */
    static SectionedCells slotCells(Minecraft mc, int slotNumber) throws IOException {
        ensureLoaded(mc);
        if (slotNumber == slot) return bySection;
        SectionedCells cells = new SectionedCells();
        Path file = LayerStorage.slotFile(loadedKey, slotNumber);
        if (Files.exists(file)) LayerStorage.read(file, cells);
        return cells;
    }

    public static boolean buildprintAvailable() { return !buildprintBroken; }

    /** Writes every cell of a slot to the Buildprint blueprint, e.g. after the blueprint was removed there. Returns the count, or -1 if the slot could not be read. */
    public static int sendSlotToBlueprint(Minecraft mc, int slotNumber) {
        SectionedCells cells;
        try {
            cells = slotCells(mc, slotNumber);
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not read slot {}", slotNumber, exception);
            return -1;
        }
        BlueprintBatch batch = new BlueprintBatch();
        int[] count = {0};
        cells.forEachCell((packed, state) -> { batch.add(packed, serialize(state)); count[0]++; });
        batch.send(mc);
        return count[0];
    }

    /** Merge book cells into slot {@code slotNumber}; the active slot is edited live (outside ghost mode nothing is applied until it is entered). */
    static boolean importCells(Minecraft mc, int slotNumber, SectionedCells incoming) {
        try {
            if (slotNumber != slot) {
                SectionedCells other = slotCells(mc, slotNumber);
                other.mergeAll(incoming);
                Files.createDirectories(DIR);
                LayerStorage.write(LayerStorage.slotFile(loadedKey, slotNumber), other);
                refreshInactiveSlotCells();
                return true;
            }
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not import into slot {}", slotNumber, exception);
            return false;
        }
        AxiomBridge.clearGhostHistory();
        LocalHistory.clear();
        BlueprintBatch batch = new BlueprintBatch();
        incoming.forEachCell((position, state) -> {
            recordPlacement(position, state);
            if (GhostMode.active()) LocalOverlay.apply(mc.level, position, state);
            batch.add(position, serialize(state));
        });
        batch.send(mc);
        return true;
    }

    /** Move cells out of the active layer into another slot's file (their real blocks come back here). Returns the count. */
    // ponytail: not undoable (history is cleared) and Buildprint keeps the moved cells; move them back to undo
    public static int moveToSlot(Minecraft mc, int target, Long2ObjectOpenHashMap<BlockState> cells, List<GhostEntities.Ghost> entities) {
        ensureLoaded(mc);
        if (target == slot || !isValidSlot(target) || cells.isEmpty() && entities.isEmpty() || !Session.ALL.isEmpty()) return 0;
        Path file = LayerStorage.slotFile(loadedKey, target);
        SectionedCells other = new SectionedCells();
        try {
            if (Files.exists(file)) LayerStorage.read(file, other);
            other.mergeCells(cells);
            Files.createDirectories(DIR);
            LayerStorage.write(file, other);
            GhostEntities.appendToFile(LayerStorage.entityFile(loadedKey, target), entities);
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not move into {}", file, exception);
            return 0;
        }
        refreshInactiveSlotCells();
        AxiomBridge.clearGhostHistory();
        LocalHistory.clear();
        for (long packed : cells.keySet().toLongArray()) {
            if (bySection.removeCell(packed)) changed(SectionPos.blockToSection(packed));
            LocalOverlay.unapply(mc.level, packed);
        }
        GhostEntities.removeAll(entities);
        return cells.size() + entities.size();
    }

    /** Make {@code target} the active slot: save this one, put the real blocks back, load and apply the other. */
    // ponytail: blocked while linked (the link syncs the active slot only); undo history is cleared on every switch
    public static boolean switchSlot(Minecraft mc, int target) {
        ensureLoaded(mc);
        if (target == slot || !isValidSlot(target) || mc.level == null || loadedKey == null || !Session.ALL.isEmpty()) return false;
        if (!save()) return false; // unload() below would drop the unsaved slot
        GhostSelection.clear();
        try {
            LayerStorage.writeActiveSlot(loadedKey, target);
        } catch (IOException exception) {
            Ghostwright.LOG.warn("Could not remember the active slot", exception);
            return false; // ensureLoaded would read the old slot back
        }
        LocalOverlay.restoreAll(mc.level);
        unload(); // saves the old slot
        ensureLoaded(mc); // reads the new one, clears history, re-applies in ghost mode
        return true;
    }

    // --- World key ---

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
