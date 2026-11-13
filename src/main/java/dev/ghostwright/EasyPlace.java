package dev.ghostwright;

import java.util.Iterator;
import java.util.LinkedHashMap;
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
import net.minecraft.world.item.BlockItem;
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

    /** Properties derived from neighbors or fixed by later clicks, so they say nothing about how the block was placed. */
    private static final Set<String> NOT_PLACEMENT_DRIVEN = Set.of(
        "waterlogged", "powered", "north", "east", "south", "west", "up", "down", "shape",
        "distance", "persistent", "delay", "mode", "note", "open", "inverted");

    private static final float[] PITCHES = {0f, -90f, 90f};
    private static final float[] YAWS = {0f, 90f, 180f, 270f};
    private static final double[] SIDE_FACE_HEIGHT_OFFSETS = {0.0, 0.25, -0.25};
    private static final double[] END_FACE_OFFSETS = {0.0};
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

    /** True when this right-click was handled here and vanilla's use must not also run. */
    public static boolean tryPlace(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (!Config.INSTANCE.easyPlace || player == null || mc.level == null || mc.gameMode == null
            || !EasyBreak.viewingGhost() || mc.gameMode.isDestroying() || player.isHandsBusy()) return false;
        for (InteractionHand hand : InteractionHand.values()) {
            ItemStack stack = player.getItemInHand(hand);
            if (!(stack.getItem() instanceof BlockItem blockItem)) continue;
            BlockPos target = firstGhostTarget(mc, player, blockItem.getBlock());
            if (target == null) continue;
            BlockState ghost = GhostLayer.ghostAt(target.asLong());
            Placement placement = solve(player, hand, stack, target, ghost);
            if (placement == null) continue;
            InteractionResult result = useWithRotation(mc, player, hand, placement);
            if (result.consumesAction()) {
                swing(player, hand, stack, result);
                if (needsFixup(ghost)) fixups.put(target, new Fixup(ghost));
            }
            return true;
        }
        return false;
    }

    /** Walks the look ray voxel by voxel up to reach, stopping at the block vanilla would have hit. */
    private static BlockPos firstGhostTarget(Minecraft mc, LocalPlayer player, Block heldBlock) {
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
            if (isPlaceableGhost(mc.level, pos, heldBlock)) return pos;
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

    private static boolean isPlaceableGhost(ClientLevel level, BlockPos pos, Block heldBlock) {
        long packed = pos.asLong();
        BlockState ghost = GhostLayer.ghostAt(packed);
        if (ghost == null || !LayerView.shows(packed) || ghost.isAir() || ghost.getBlock() != heldBlock || isSecondHalf(ghost)) return false;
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
        Placement best = null;
        try {
            for (float pitch : PITCHES) for (float yaw : YAWS) {
                player.setYRot(yaw);
                player.setXRot(pitch);
                for (Direction face : Direction.values()) {
                    double[] offsets = face.getAxis().isVertical() ? END_FACE_OFFSETS : SIDE_FACE_HEIGHT_OFFSETS;
                    for (double heightOffset : offsets) {
                        Vec3 hitVec = Vec3.atCenterOf(target).add(face.getUnitVec3().scale(0.5)).add(0, heightOffset, 0);
                        BlockHitResult hit = new BlockHitResult(hitVec, face, target, false);
                        BlockState placed = ghost.getBlock().getStateForPlacement(new BlockPlaceContext(player, hand, stack, hit));
                        if (placed == null) continue;
                        int matched = matchingPlacementProperties(placed, ghost);
                        if (best == null || matched > best.matched) best = new Placement(hit, yaw, pitch, matched);
                        if (matched == comparedProperties) return best;
                    }
                }
            }
        } finally {
            player.setYRot(originalYaw);
            player.setXRot(originalPitch);
        }
        return best;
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

    private static boolean needsFixup(BlockState ghost) {
        Block block = ghost.getBlock();
        return block instanceof RepeaterBlock || block instanceof ComparatorBlock
            || block instanceof NoteBlock || block instanceof DaylightDetectorBlock;
    }

    private static boolean fixupDiffers(BlockState real, BlockState ghost) {
        Block block = ghost.getBlock();
        if (block instanceof RepeaterBlock) return real.getValue(RepeaterBlock.DELAY) != ghost.getValue(RepeaterBlock.DELAY);
        if (block instanceof ComparatorBlock) return real.getValue(ComparatorBlock.MODE) != ghost.getValue(ComparatorBlock.MODE);
        if (block instanceof NoteBlock) return !real.getValue(NoteBlock.NOTE).equals(ghost.getValue(NoteBlock.NOTE));
        if (block instanceof DaylightDetectorBlock) return real.getValue(DaylightDetectorBlock.INVERTED) != ghost.getValue(DaylightDetectorBlock.INVERTED);
        return false;
    }

    /** Right-clicks each placed block whose cyclable setting is wrong; vanilla cycles it even with a block in hand unless sneaking. */
    static void tick(Minecraft mc) {
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null || mc.gameMode == null) {
            fixups.clear();
            return;
        }
        for (Iterator<Map.Entry<BlockPos, Fixup>> iterator = fixups.entrySet().iterator(); iterator.hasNext(); ) {
            Map.Entry<BlockPos, Fixup> entry = iterator.next();
            BlockPos pos = entry.getKey();
            Fixup fixup = entry.getValue();
            BlockState real = mc.level.getBlockState(pos);
            if (real.getBlock() != fixup.ghost.getBlock()) {
                if (++fixup.ticksWaiting > FIXUP_WAIT_FOR_BLOCK_TICKS) iterator.remove();
                continue;
            }
            if (!fixupDiffers(real, fixup.ghost) || fixup.clicks >= MAX_FIXUP_CLICKS
                || player.getEyePosition().distanceTo(Vec3.atCenterOf(pos)) > player.blockInteractionRange()) {
                iterator.remove();
                continue;
            }
            boolean awaitingEcho = real == fixup.stateAtLastClick && ++fixup.ticksSinceClick < FIXUP_WAIT_FOR_ECHO_TICKS;
            if (awaitingEcho || player.isSecondaryUseActive()) continue;
            BlockHitResult topFace = new BlockHitResult(Vec3.atCenterOf(pos).add(0, 0.5, 0), Direction.UP, pos, false);
            InteractionResult result = mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, topFace);
            swing(player, InteractionHand.MAIN_HAND, player.getItemInHand(InteractionHand.MAIN_HAND), result);
            fixup.clicks++;
            fixup.ticksSinceClick = 0;
            fixup.stateAtLastClick = real;
        }
    }
}
