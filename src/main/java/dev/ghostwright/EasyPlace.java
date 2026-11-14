package dev.ghostwright;

import dev.ghostwright.config.Config;
import dev.ghostwright.render.LayerView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.DaylightDetectorBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Placing a block where the ghost shows one picks the click face, hit height and look direction that make the
 * game orient the block like the ghost, so it works against a vanilla server. Properties that only change
 * through a later click (repeater delay, note, ...) are fixed up afterwards.
 */
public final class EasyPlace {
    private EasyPlace() {}

    /** A property that only changes by right-clicking the placed block, so it is corrected after placing. */
    private record FixupRule(Class<? extends Block> blockType, Property<?> property) {}

    private static final List<FixupRule> FIXUP_RULES = List.of(
        new FixupRule(RepeaterBlock.class, RepeaterBlock.DELAY),
        new FixupRule(ComparatorBlock.class, ComparatorBlock.MODE),
        new FixupRule(NoteBlock.class, NoteBlock.NOTE),
        new FixupRule(DaylightDetectorBlock.class, DaylightDetectorBlock.INVERTED));

    /** Properties derived from neighbors or fixed by later clicks, so they say nothing about how the block was placed. */
    private static final Set<String> NOT_PLACEMENT_DRIVEN = new HashSet<>(Set.of(
        "waterlogged", "powered", "north", "east", "south", "west", "up", "down", "shape",
        "distance", "persistent", "open"));

    static {
        for (FixupRule rule : FIXUP_RULES) NOT_PLACEMENT_DRIVEN.add(rule.property.getName());
    }

    private static final float[] PITCHES = {0f, -90f, 90f};
    private static final float[] YAWS = {0f, 90f, 180f, 270f};
    private static final double[] SIDE_FACE_HEIGHT_OFFSETS = {0.0, 0.25, -0.25};
    /** Distance from a block's center to the middle of any of its faces. */
    private static final double FACE_CENTER_OFFSET = 0.5;
    private static final int MAX_FIXUP_CLICKS = 25; // a note block can need 24
    private static final int FIXUP_WAIT_FOR_ECHO_TICKS = 10;
    private static final int FIXUP_WAIT_FOR_BLOCK_TICKS = 20;
    private static final int MAX_RAY_STEPS = 128;

    private record Placement(BlockHitResult hit, float yaw, float pitch, int matched) {}

    private static final class Fixup {
        final BlockState ghost;
        int clicks;
        int ticksWaiting;
        int ticksSinceClick = Integer.MAX_VALUE;
        BlockState stateAtLastClick;

        Fixup(BlockState ghost) {
            this.ghost = ghost;
        }
    }

    private static final Map<BlockPos, Fixup> fixups = new LinkedHashMap<>();

    /**
     * True when this right-click was handled here and vanilla's use must not also run. With easy place on, a held
     * block only goes where a ghost of it shows: the needed block is brought to hand from the inventory, and a click
     * that would put a block anywhere else is swallowed.
     */
    public static boolean tryPlace(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (!canTryPlace(mc, player)) return false;
        BlockPos target = firstGhostTarget(mc, player);
        if (target == null) return holdsBlockItem(player) && !opensMenu(mc, player);
        BlockState ghost = GhostLayer.ghostAt(target.asLong());
        InteractionHand hand = handHolding(player, ghost);
        if (hand == null && bringToHand(mc, player, ghost.getBlock().asItem())) hand = InteractionHand.MAIN_HAND;
        if (hand == null) return holdsBlockItem(player);
        ItemStack stack = player.getItemInHand(hand);
        Placement placement = solve(player, hand, stack, target, ghost);
        if (placement == null) return true;
        InteractionResult result = useWithRotation(mc, player, hand, placement);
        if (result.consumesAction()) {
            swing(player, hand, stack, result);
            if (fixupRuleFor(ghost) != null) fixups.put(target, new Fixup(ghost));
        }
        return true;
    }

    private static boolean holdsBlockItem(LocalPlayer player) {
        for (InteractionHand hand : InteractionHand.values())
            if (player.getItemInHand(hand).getItem() instanceof BlockItem) return true;
        return false;
    }

    /** Chests, furnaces and the like still open with a block in hand, as vanilla does unless sneaking. */
    private static boolean opensMenu(Minecraft mc, LocalPlayer player) {
        if (player.isSecondaryUseActive() || !(mc.hitResult instanceof BlockHitResult blockHit) || blockHit.getType() != HitResult.Type.BLOCK) return false;
        return mc.level.getBlockState(blockHit.getBlockPos()).getMenuProvider(mc.level, blockHit.getBlockPos()) != null;
    }

    private static InteractionHand handHolding(LocalPlayer player, BlockState ghost) {
        Item needed = ghost.getBlock().asItem();
        for (InteractionHand hand : InteractionHand.values()) {
            Item held = player.getItemInHand(hand).getItem();
            if (held instanceof BlockItem && held == needed) return hand;
        }
        return null;
    }

    /** Selects the hotbar slot holding the item, or swaps it from the inventory into the selected slot. */
    private static boolean bringToHand(Minecraft mc, LocalPlayer player, Item needed) {
        if (!(needed instanceof BlockItem)) return false;
        Inventory inventory = player.getInventory();
        for (int slot = 0; slot < Inventory.INVENTORY_SIZE; slot++) {
            if (!inventory.getItem(slot).is(needed)) continue;
            if (Inventory.isHotbarSlot(slot)) inventory.setSelectedSlot(slot); // useItemOn sends the new carried slot first
            else mc.gameMode.handleContainerInput(player.inventoryMenu.containerId, slot, inventory.getSelectedSlot(), ContainerInput.SWAP, player);
            return true;
        }
        return false;
    }

    private static boolean canTryPlace(Minecraft mc, LocalPlayer player) {
        return Config.INSTANCE.easyPlace && player != null && mc.level != null && mc.gameMode != null
            && EasyBreak.viewingGhost() && !mc.gameMode.isDestroying() && !player.isHandsBusy();
    }

    /** Walks the look ray voxel by voxel up to reach, stopping at the block vanilla would have hit. */
    private static BlockPos firstGhostTarget(Minecraft mc, LocalPlayer player) {
        Vec3 eye = player.getEyePosition();
        Vec3 look = player.getViewVector(1f);
        double reach = player.blockInteractionRange();
        BlockPos lastPos = null;
        if (mc.hitResult instanceof BlockHitResult blockHit && blockHit.getType() == HitResult.Type.BLOCK) {
            reach = Math.min(reach, eye.distanceTo(blockHit.getLocation()));
            lastPos = blockHit.getBlockPos();
        }
        int voxelX = (int)Math.floor(eye.x), voxelY = (int)Math.floor(eye.y), voxelZ = (int)Math.floor(eye.z);
        int stepX = (int)Math.signum(look.x), stepY = (int)Math.signum(look.y), stepZ = (int)Math.signum(look.z);
        double deltaX = rayDelta(look.x), deltaY = rayDelta(look.y), deltaZ = rayDelta(look.z);
        double nextX = rayFirstCrossing(eye.x, voxelX, stepX, deltaX);
        double nextY = rayFirstCrossing(eye.y, voxelY, stepY, deltaY);
        double nextZ = rayFirstCrossing(eye.z, voxelZ, stepZ, deltaZ);
        for (int step = 0; step < MAX_RAY_STEPS; step++) {
            BlockPos pos = new BlockPos(voxelX, voxelY, voxelZ);
            if (isPlaceableGhost(mc.level, pos)) return pos;
            if (pos.equals(lastPos)) return null;
            double nearest = Math.min(nextX, Math.min(nextY, nextZ));
            if (nearest > reach) return null;
            if (nearest == nextX) { voxelX += stepX; nextX += deltaX; }
            else if (nearest == nextY) { voxelY += stepY; nextY += deltaY; }
            else { voxelZ += stepZ; nextZ += deltaZ; }
        }
        return null;
    }

    private static double rayDelta(double component) {
        return component == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / component);
    }

    private static double rayFirstCrossing(double origin, int voxel, int step, double delta) {
        if (step == 0) return Double.POSITIVE_INFINITY;
        return (step > 0 ? voxel + 1 - origin : origin - voxel) * delta;
    }

    private static boolean isPlaceableGhost(ClientLevel level, BlockPos pos) {
        long packed = pos.asLong();
        BlockState ghost = GhostLayer.ghostAt(packed);
        if (ghost == null || !LayerView.shows(packed) || ghost.isAir() || isSecondHalf(ghost)) return false;
        BlockState real = GhostLayer.realState(level, pos, packed);
        return ghost != real && real.canBeReplaced();
    }

    /** Doors, tall plants and beds place both halves from the first; a ghost of the second half can't be placed alone. */
    private static boolean isSecondHalf(BlockState ghost) {
        return ghost.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) && ghost.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.UPPER
            || ghost.hasProperty(BlockStateProperties.BED_PART) && ghost.getValue(BlockStateProperties.BED_PART) == BedPart.HEAD;
    }

    /** First candidate matching the ghost on every placement-driven property, else the closest one; null if none places. */
    private static Placement solve(LocalPlayer player, InteractionHand hand, ItemStack stack, BlockPos target, BlockState ghost) {
        float originalYaw = player.getYRot(), originalPitch = player.getXRot();
        int comparedProperties = (int)ghost.getProperties().stream().filter(property -> !NOT_PLACEMENT_DRIVEN.contains(property.getName())).count();
        List<BlockHitResult> hits = candidateHits(target);
        Placement best = null;
        try {
            for (float pitch : PITCHES) for (float yaw : YAWS) {
                player.setYRot(yaw);
                player.setXRot(pitch);
                for (BlockHitResult hit : hits) {
                    BlockState placed = ghost.getBlock().getStateForPlacement(new BlockPlaceContext(player, hand, stack, hit));
                    if (placed == null) continue;
                    int matched = matchingPlacementProperties(placed, ghost);
                    if (best == null || matched > best.matched) best = new Placement(hit, yaw, pitch, matched);
                    if (matched == comparedProperties) return best;
                }
            }
        } finally {
            player.setYRot(originalYaw);
            player.setXRot(originalPitch);
        }
        return best;
    }

    /** Clicks on each face of {@code target}; side faces are also tried a little above and below center, which picks slab/stair halves. */
    private static List<BlockHitResult> candidateHits(BlockPos target) {
        List<BlockHitResult> hits = new ArrayList<>();
        for (Direction face : Direction.values()) {
            double[] heightOffsets = face.getAxis().isVertical() ? new double[] {0.0} : SIDE_FACE_HEIGHT_OFFSETS;
            for (double heightOffset : heightOffsets) {
                Vec3 hitVec = Vec3.atCenterOf(target).add(face.getUnitVec3().scale(FACE_CENTER_OFFSET)).add(0, heightOffset, 0);
                hits.add(new BlockHitResult(hitVec, face, target, false));
            }
        }
        return hits;
    }

    private static int matchingPlacementProperties(BlockState placed, BlockState ghost) {
        int matched = 0;
        for (Property<?> property : ghost.getProperties()) {
            if (NOT_PLACEMENT_DRIVEN.contains(property.getName())) continue;
            if (placed.getValue(property).equals(ghost.getValue(property))) matched++;
        }
        return matched;
    }

    /** The server reads orientation from the last rotation it saw, so send the solved one before the click and the real one after. */
    private static InteractionResult useWithRotation(Minecraft mc, LocalPlayer player, InteractionHand hand, Placement placement) {
        float originalYaw = player.getYRot(), originalPitch = player.getXRot();
        player.setYRot(placement.yaw);
        player.setXRot(placement.pitch);
        sendRotation(player);
        try {
            return mc.gameMode.useItemOn(player, hand, placement.hit);
        } finally {
            player.setYRot(originalYaw);
            player.setXRot(originalPitch);
            sendRotation(player);
        }
    }

    private static void sendRotation(LocalPlayer player) {
        player.connection.send(new ServerboundMovePlayerPacket.Rot(player.getYRot(), player.getXRot(), player.onGround(), player.horizontalCollision));
    }

    private static void swing(LocalPlayer player, InteractionHand hand, ItemStack stack, InteractionResult result) {
        if (result instanceof InteractionResult.Success success && success.swingSource() == InteractionResult.SwingSource.PREDICTED)
            player.swing(hand, stack.getInteractAnimation(), false);
    }

    private static FixupRule fixupRuleFor(BlockState ghost) {
        for (FixupRule rule : FIXUP_RULES) if (rule.blockType.isInstance(ghost.getBlock())) return rule;
        return null;
    }

    private static boolean fixupDiffers(BlockState real, BlockState ghost) {
        FixupRule rule = fixupRuleFor(ghost);
        return rule != null && !real.getValue(rule.property).equals(ghost.getValue(rule.property));
    }

    /** Right-clicks each placed block whose cyclable setting is wrong; vanilla cycles it even with a block in hand unless sneaking. */
    static void tick(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) {
            fixups.clear();
            return;
        }
        fixups.entrySet().removeIf(entry -> tickFixup(mc, player, entry.getKey(), entry.getValue()));
    }

    /** Advances one pending fixup by a tick; true once it is done or given up on. */
    private static boolean tickFixup(Minecraft mc, LocalPlayer player, BlockPos pos, Fixup fixup) {
        BlockState real = mc.level.getBlockState(pos);
        if (real.getBlock() != fixup.ghost.getBlock()) return ++fixup.ticksWaiting > FIXUP_WAIT_FOR_BLOCK_TICKS;
        if (!fixupDiffers(real, fixup.ghost) || fixup.clicks >= MAX_FIXUP_CLICKS
            || player.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) > player.blockInteractionRange()) return true;
        boolean awaitingEcho = real == fixup.stateAtLastClick && ++fixup.ticksSinceClick < FIXUP_WAIT_FOR_ECHO_TICKS;
        if (awaitingEcho || player.isSecondaryUseActive()) return false;
        BlockHitResult topFace = new BlockHitResult(Vec3.atCenterOf(pos).add(0, FACE_CENTER_OFFSET, 0), Direction.UP, pos, false);
        InteractionResult result = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, topFace);
        swing(player, InteractionHand.MAIN_HAND, player.getItemInHand(InteractionHand.MAIN_HAND), result);
        fixup.clicks++;
        fixup.ticksSinceClick = 0;
        fixup.stateAtLastClick = real;
        return false;
    }
}
