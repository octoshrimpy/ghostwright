package dev.ghostwright;

import dev.ghostwright.axiom.AxiomOperations;
import dev.ghostwright.config.Config;
import dev.ghostwright.render.LayerView;
import dev.ghostwright.render.TranslucentSubmits;

import it.unimi.dsi.fastutil.ints.IntSortedSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.Cushion;
import net.minecraft.world.entity.decoration.GlowItemFrame;
import net.minecraft.world.entity.decoration.HangingEntity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.item.ArmorStandItem;
import net.minecraft.world.item.CushionItem;
import net.minecraft.world.item.HangingEntityItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Ghost entities (cushions, paintings, item frames, armor stands) of the active slot. They exist only as saved entity
 * data plus a client-only copy used for drawing and picking; nothing is ever added to the level or sent to the server.
 * The count per block is unlimited, unlike vanilla's one hanging entity per spot.
 */
public final class GhostEntities {
    private static final double RENDER_DISTANCE_MARGIN = 14;
    private static final float FULL_PARTIAL_TICK = 1f;
    private static final double DIAG_RADIUS = 8;

    /** The saved data is the source of truth; the live entity is rebuilt from it whenever the level changes. */
    static final class Ghost {
        final CompoundTag data;
        final Vec3 position;
        final long cell;
        long stamp;
        private Entity entity;
        private ClientLevel entityLevel;

        Ghost(CompoundTag data) {
            this.data = data;
            ListTag saved = data.getListOrEmpty("Pos");
            position = new Vec3(saved.getDoubleOr(0, 0), saved.getDoubleOr(1, 0), saved.getDoubleOr(2, 0));
            cell = BlockPos.containing(position).asLong();
        }

        static Ghost capture(Entity entity, ClientLevel level) {
            TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
            entity.save(output);
            Ghost ghost = new Ghost(output.buildResult());
            ghost.entity = entity;
            ghost.entityLevel = level;
            return ghost;
        }

        /** The instance already added to the level, so a fresh entity (no id yet) is never queried. */
        private Entity spawnedEntity;

        Entity entity(ClientLevel level) {
            if (entityLevel != level) {
                ValueInput input = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), data);
                entity = EntityType.by(input).flatMap(type -> EntityType.create(type, input, level, EntitySpawnReason.LOAD)).orElse(null);
                entityLevel = level;
            }
            return entity;
        }

        /** Ghost mode: the entity joins the client level, solid and aimable like the local ghost blocks. */
        void spawnLocal(ClientLevel level) {
            if (entity != null && entity.isRemoved()) entityLevel = null; // the level dropped it (chunk unload): rebuild
            Entity live = entity(level);
            if (live == null || live == spawnedEntity) return;
            live.setId(nextLocalId--);
            level.addEntity(live);
            spawnedEntity = live;
        }

        void despawnLocal() {
            if (entity != null && entityLevel != null && entity == spawnedEntity && entityLevel.getEntity(entity.getId()) == entity)
                entityLevel.removeEntity(entity.getId(), Entity.RemovalReason.DISCARDED);
            spawnedEntity = null;
            entity = null; // a removed entity can't rejoin a level, so the next use rebuilds it
            entityLevel = null;
        }
    }

    /** Server entity ids are positive, so local ghosts count down from here and never collide. */
    private static int nextLocalId = -1_000_000;

    private static final Long2ObjectOpenHashMap<ArrayList<Ghost>> byCell = new Long2ObjectOpenHashMap<>();
    /** Other slots' entities, loaded only while the show-all-slots view is on. */
    private static final ArrayList<Ghost> inactive = new ArrayList<>();

    private GhostEntities() {}

    // --- Store ---

    static boolean isEmpty() {
        return byCell.isEmpty();
    }

    private static List<Ghost> all() {
        ArrayList<Ghost> result = new ArrayList<>();
        for (ArrayList<Ghost> cell : byCell.values()) result.addAll(cell);
        return result;
    }

    private static void insert(Ghost ghost) {
        byCell.computeIfAbsent(ghost.cell, cell -> new ArrayList<>()).add(ghost);
        ghost.stamp = System.currentTimeMillis();
        ClientLevel level = Minecraft.getInstance().level;
        if (GhostMode.active() && level != null) ghost.spawnLocal(level);
        GhostLayer.entitiesChanged();
    }

    private static void delete(Ghost ghost) {
        ArrayList<Ghost> inCell = byCell.get(ghost.cell);
        if (inCell == null || !inCell.remove(ghost)) return;
        ghost.despawnLocal();
        if (inCell.isEmpty()) byCell.remove(ghost.cell);
        GhostLayer.entitiesChanged();
    }

    static void removeAll(List<Ghost> ghosts) {
        ghosts.forEach(GhostEntities::delete);
    }

    static void clear() {
        all().forEach(Ghost::despawnLocal);
        byCell.clear();
        inactive.clear();
    }

    public static List<Ghost> nearby(Vec3 center, int radius) {
        double limit = (double) radius * radius;
        return all().stream().filter(ghost -> ghost.position.distanceToSqr(center) <= limit).toList();
    }

    public static List<Ghost> since(long since) {
        return all().stream().filter(ghost -> ghost.stamp >= since).toList();
    }

    public static void addLevels(IntSortedSet into) {
        for (long cell : byCell.keySet()) into.add(BlockPos.getY(cell));
        if (Config.INSTANCE.showAllSlots) for (Ghost ghost : inactive) into.add(BlockPos.getY(ghost.cell));
    }

    // --- Files: <slot file>.entities ---

    static void load(Path file) throws IOException {
        for (CompoundTag data : LayerStorage.readEntities(file)) {
            Ghost ghost = new Ghost(data);
            byCell.computeIfAbsent(ghost.cell, cell -> new ArrayList<>()).add(ghost);
        }
    }

    static void save(Path file) throws IOException {
        LayerStorage.writeEntities(file, all().stream().map(ghost -> ghost.data).toList());
    }

    /** Reload the other slots' entities for the show-all-slots view; a null key just empties it. */
    static void loadInactive(String key, int activeSlot) {
        inactive.clear();
        if (key == null) return;
        for (int slotNumber = 1; slotNumber <= GhostLayer.MAX_SLOT; slotNumber++) {
            if (slotNumber == activeSlot) continue;
            Path file = LayerStorage.entityFile(key, slotNumber);
            try {
                for (CompoundTag data : LayerStorage.readEntities(file)) inactive.add(new Ghost(data));
            } catch (IOException exception) {
                Ghostwright.LOG.warn("Could not read {}", file, exception);
            }
        }
    }

    /** Add entities to another slot's file; the caller removes them from the active layer. */
    static void appendToFile(Path file, List<Ghost> ghosts) throws IOException {
        ArrayList<CompoundTag> saved = new ArrayList<>(LayerStorage.readEntities(file));
        for (Ghost ghost : ghosts) saved.add(ghost.data);
        Files.createDirectories(file.getParent());
        LayerStorage.writeEntities(file, saved);
    }

    // --- Undoable edits ---

    private static void change(List<Ghost> ghosts, boolean adding, BlockPos center, Component description) {
        Runnable apply = () -> ghosts.forEach(GhostEntities::insert);
        Runnable revert = () -> removeAll(ghosts);
        Runnable redo = adding ? apply : revert;
        Runnable undo = adding ? revert : apply;
        if (GhostOperations.AXIOM) AxiomOperations.pushEntityChange(undo, redo, center, description.getString());
        else LocalHistory.push(description.getString(), undo, redo);
    }

    static int discardNearby(Vec3 center, int radius) {
        return discard(nearby(center, radius), BlockPos.containing(center), "ghostwright.history.discard_entities");
    }

    static int discardAll(BlockPos origin) {
        return discard(all(), origin, "ghostwright.history.discard_slot_entities");
    }

    private static int discard(List<Ghost> ghosts, BlockPos origin, String descriptionKey) {
        if (ghosts.isEmpty()) return 0;
        change(ghosts, false, origin, Component.translatable(descriptionKey, ghosts.size()));
        return ghosts.size();
    }

    // --- Placing: mirrors the vanilla items' placement rules on the client level ---

    /** Whether the held item is one of ours; true means the use was handled (placed or refused), never sent to the server. */
    public static boolean place(LocalPlayer player, InteractionHand hand, BlockHitResult hit) {
        ItemStack stack = player.getItemInHand(hand);
        Item item = stack.getItem();
        if (!(item instanceof HangingEntityItem || item instanceof CushionItem || item instanceof ArmorStandItem)) return false;
        ClientLevel level = Minecraft.getInstance().level;
        if (level == null) return false;
        Entity entity = create(level, player, stack, new UseOnContext(player, hand, hit));
        if (entity == null) return true;
        change(List.of(Ghost.capture(entity, level)), true, BlockPos.containing(entity.position()),
            Component.translatable("ghostwright.history.place_entity", entity.getType().getDescription()));
        return true;
    }

    private static Entity create(ClientLevel level, LocalPlayer player, ItemStack stack, UseOnContext context) {
        Item item = stack.getItem();
        Direction face = context.getClickedFace();
        Entity entity;
        if (item instanceof HangingEntityItem) {
            BlockPos pos = context.getClickedPos().relative(face);
            if (face.getAxis().isVertical() || !player.mayUseItemAt(pos, face, stack)) return null;
            entity = item == Items.PAINTING ? Painting.create(level, pos, face).orElse(null)
                : item == Items.GLOW_ITEM_FRAME ? new GlowItemFrame(level, pos, face)
                : new ItemFrame(level, pos, face);
            if (entity == null) return null;
            EntityType.createDefaultStackConfig(level, stack, player).apply(entity);
            return ((HangingEntity) entity).survives() ? entity : null;
        }
        BlockPlaceContext placement = new BlockPlaceContext(context);
        if (item instanceof CushionItem) {
            // ponytail: skips vanilla's collision-shape re-aim for special blocks and the one-cushion-per-spot rule
            Vec3 position = Vec3.atCenterOfWithY(placement.getClickedPos(), context.getClickLocation().y);
            if (face != Direction.UP || !Cushion.canBePlacedAt(level, EntityTypes.CUSHION.getSpawnAABB(position))) return null;
            Cushion cushion = EntityTypes.CUSHION.create(level, EntitySpawnReason.SPAWN_ITEM_USE);
            if (cushion == null) return null;
            EntityType.createDefaultStackConfig(level, stack, player).apply(cushion);
            cushion.snapTo(position, Direction.fromYRot(placement.getRotation()).toYRot(), 0);
            return cushion;
        }
        if (face == Direction.DOWN) return null;
        Vec3 base = Vec3.atBottomCenterOf(placement.getClickedPos());
        AABB box = EntityTypes.ARMOR_STAND.getDimensions().makeBoundingBox(base.x, base.y, base.z);
        if (!level.noCollision(null, box) || !level.getEntities(null, box).isEmpty()) return null;
        ArmorStand stand = EntityTypes.ARMOR_STAND.create(level, EntitySpawnReason.SPAWN_ITEM_USE);
        if (stand == null) return null;
        float yaw = Mth.floor((Mth.wrapDegrees(placement.getRotation() - 180.0F) + 22.5F) / 45.0F) * 45.0F;
        stand.snapTo(base.x, base.y, base.z, yaw, 0);
        EntityType.createDefaultStackConfig(level, stack, player).apply(stand);
        return stand;
    }

    // --- Removing: left-click on the nearest ghost entity, if it is in front of any block ---

    /** Whether a ghost entity was under the crosshair and removed. */
    public static boolean removeLooked() {
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        ClientLevel level = minecraft.level;
        if (player == null || level == null || byCell.isEmpty()) return false;
        Vec3 eye = player.getEyePosition();
        // Ghosts are building pieces, so they get block reach rather than the shorter entity reach.
        double reach = Math.max(player.blockInteractionRange(), player.entityInteractionRange());
        Vec3 end = eye.add(player.getViewVector(FULL_PARTIAL_TICK).scale(reach));
        double blockDistance = minecraft.hitResult instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK
            ? block.getLocation().distanceToSqr(eye) : Double.MAX_VALUE;
        Ghost nearest = null;
        double nearestDistance = blockDistance;
        for (Ghost ghost : all()) {
            Entity entity = ghost.entity(level);
            if (entity == null || !LayerView.shows(ghost.cell)) continue;
            AABB box = entity.getBoundingBox().inflate(entity.getPickRadius());
            Vec3 hit = box.contains(eye) ? eye : box.clip(eye, end).orElse(null);
            if (hit == null) continue;
            double distance = hit.distanceToSqr(eye);
            if (distance < nearestDistance) {
                nearest = ghost;
                nearestDistance = distance;
            }
        }
        if (nearest == null) {
            logMiss(level, eye, end, blockDistance);
            return false;
        }
        change(List.of(nearest), false, BlockPos.containing(nearest.position),
            Component.translatable("ghostwright.history.break_entity", nearest.entity(level).getType().getDescription()));
        return true;
    }

    /** Diagnostics: a left-click near ghost entities removed none; records what the ray was tested against. */
    private static void logMiss(ClientLevel level, Vec3 eye, Vec3 end, double blockDistanceSquared) {
        if (!Config.INSTANCE.diagnostics) return;
        StringBuilder report = new StringBuilder("ghost entity removal missed: eye=").append(eye).append(" end=").append(end)
            .append(" blockDistance=").append(Math.sqrt(blockDistanceSquared));
        for (Ghost ghost : all()) {
            if (ghost.position.distanceToSqr(eye) > DIAG_RADIUS * DIAG_RADIUS) continue;
            Entity entity = ghost.entity(level);
            report.append("\n    ghost at ").append(ghost.position).append(" shown=").append(LayerView.shows(ghost.cell))
                .append(" box=").append(entity == null ? "no entity" : entity.getBoundingBox());
        }
        Diag.log(report.toString(), new Throwable());
    }

    /** Entering ghost mode adds the slot's entities to the level (as LocalOverlay does for blocks); leaving takes them out. */
    static void sync(ClientLevel level, boolean ghostMode) {
        for (Ghost ghost : all()) {
            if (ghostMode) ghost.spawnLocal(level);
            else ghost.despawnLocal();
        }
    }

    // --- Drawing: the vanilla renderers, submitted translucent from the level's submit-collection stage ---

    static void render(LevelRenderContext context) {
        if (!(GhostMode.active() || Config.INSTANCE.showGhostBlocks)) return;
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel level = minecraft.level;
        if (level == null || byCell.isEmpty() && (inactive.isEmpty() || !Config.INSTANCE.showAllSlots)) return;
        CameraRenderState camera = context.levelState().cameraRenderState;
        EntityRenderDispatcher dispatcher = minecraft.getEntityRenderDispatcher();
        SubmitNodeCollector collector = TranslucentSubmits.wrap(context.submitNodeCollector(), Config.INSTANCE.ghostOpacity);
        double maxDistance = Config.INSTANCE.outlineDistance + RENDER_DISTANCE_MARGIN;
        List<Ghost> active = GhostMode.active() ? List.of() : all(); // in ghost mode they are in the level and draw solid
        for (List<Ghost> ghosts : List.of(active, Config.INSTANCE.showAllSlots ? inactive : List.<Ghost>of())) {
            for (Ghost ghost : ghosts) {
                if (!LayerView.shows(ghost.cell) || ghost.position.distanceToSqr(camera.pos) > maxDistance * maxDistance) continue;
                Entity entity = ghost.entity(level);
                if (entity == null) continue;
                EntityRenderState state = dispatcher.extractEntity(entity, FULL_PARTIAL_TICK);
                dispatcher.submit(state, camera, state.x - camera.pos.x, state.y - camera.pos.y, state.z - camera.pos.z,
                    context.poseStack(), collector);
            }
        }
    }
}
