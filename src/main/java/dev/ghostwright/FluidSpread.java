package dev.ghostwright;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.LavaFluid;
import net.minecraft.world.level.material.WaterFluid;

/**
 * The client level never ticks fluids, so a ghost bucket would leave a lone source. This lays out the flow the
 * way vanilla would settle it, but only into air: flowers, grass and other blocks real water would wash away
 * stay put and block the flow. Placing a source adds its flow; removing one drains the ghost flow it fed.
 */
// ponytail: flow is laid out once per edit; later ghost edits nearby (opening a wall) don't re-flow it, and no infinite-source conversion
public final class FluidSpread {
    private static final int MAX_CELLS = 4096;
    private static final int FULL_AMOUNT = 8;
    private static final int NO_HOLE = 1000;

    private FluidSpread() {}

    static void addFlow(ClientLevel level, BlockPos pos, BlockState before, BlockState after,
                        List<BlockPos> positions, List<BlockState> statesBefore, List<BlockState> statesAfter) {
        FluidState placed = after.getFluidState();
        FluidState removed = before.getFluidState();
        if (placed.isSource() && placed.getType() instanceof FlowingFluid fluid)
            spread(level, pos, placed, fluid, positions, statesBefore, statesAfter);
        else if (removed.isSource() && placed.isEmpty() && removed.getType() instanceof FlowingFluid fluid)
            drain(level, pos, fluid, positions, statesBefore, statesAfter);
    }

    private static void spread(ClientLevel level, BlockPos source, FluidState sourceState, FlowingFluid fluid,
                               List<BlockPos> positions, List<BlockState> statesBefore, List<BlockState> statesAfter) {
        Flow flow = new Flow(level, fluid);
        flow.cells.put(source, sourceState);
        ArrayDeque<BlockPos> pending = new ArrayDeque<>(List.of(source));
        while (!pending.isEmpty() && flow.cells.size() < MAX_CELLS) {
            BlockPos pos = pending.poll();
            FluidState state = flow.cells.get(pos);
            BlockPos below = pos.below();
            if (flow.canFlowInto(below)) flow.offer(below, fluid.getFlowing(FULL_AMOUNT, true), pending);
            if (!state.isSource() && flow.isHole(below)) continue; // flowing water over a drop only falls
            int sideAmount = state.getAmount() - flow.dropOff;
            if (sideAmount <= 0) continue;
            for (Direction direction : flow.preferredDirections(pos))
                flow.offer(pos.relative(direction), fluid.getFlowing(sideAmount, false), pending);
        }
        flow.cells.remove(source); // the edit itself places the source
        flow.cells.forEach((pos, state) -> {
            positions.add(pos);
            statesBefore.add(level.getBlockState(pos));
            statesAfter.add(state.createLegacyBlock());
        });
    }

    /** Clears connected ghost flow of the same fluid, back to whatever real block is under it. */
    private static void drain(ClientLevel level, BlockPos source, FlowingFluid fluid,
                              List<BlockPos> positions, List<BlockState> statesBefore, List<BlockState> statesAfter) {
        HashMap<BlockPos, Boolean> seen = new HashMap<>();
        ArrayDeque<BlockPos> pending = new ArrayDeque<>(List.of(source));
        seen.put(source, true);
        while (!pending.isEmpty() && seen.size() < MAX_CELLS) {
            BlockPos pos = pending.poll();
            for (Direction direction : Direction.values()) {
                if (direction == Direction.UP) continue; // flow never runs uphill
                BlockPos next = pos.relative(direction);
                if (seen.putIfAbsent(next, true) != null || !level.hasChunkAt(next)) continue;
                long packed = next.asLong();
                BlockState ghost = GhostLayer.ghostAt(packed);
                if (ghost == null) continue;
                FluidState ghostFluid = ghost.getFluidState();
                if (ghostFluid.isSource() || !ghostFluid.getType().isSame(fluid)) continue;
                positions.add(next);
                statesBefore.add(ghost);
                statesAfter.add(GhostLayer.realState(level, next, packed));
                pending.add(next);
            }
        }
    }

    /** One spread in progress: the cells laid so far, read on top of the level. */
    private static final class Flow {
        final ClientLevel level;
        final FlowingFluid fluid;
        final int dropOff, slopeFindDistance;
        final HashMap<BlockPos, FluidState> cells = new HashMap<>();

        Flow(ClientLevel level, FlowingFluid fluid) {
            this.level = level;
            this.fluid = fluid;
            // ponytail: vanilla's own rates for water and lava; modded fluids get water's
            if (fluid instanceof LavaFluid lava) {
                dropOff = lava.getDropOff(level);
                slopeFindDistance = lava.getSlopeFindDistance(level);
            } else if (fluid instanceof WaterFluid water) {
                dropOff = water.getDropOff(level);
                slopeFindDistance = water.getSlopeFindDistance(level);
            } else {
                dropOff = 1;
                slopeFindDistance = 4;
            }
        }

        boolean canFlowInto(BlockPos pos) {
            if (cells.containsKey(pos)) return true;
            if (!level.hasChunkAt(pos) || level.isOutsideBuildHeight(pos)) return false;
            return level.getBlockState(pos).isAir();
        }

        boolean isHole(BlockPos pos) {
            return canFlowInto(pos) || level.getFluidState(pos).getType().isSame(fluid);
        }

        void offer(BlockPos pos, FluidState state, ArrayDeque<BlockPos> pending) {
            FluidState existing = cells.get(pos);
            if (existing != null && existing.getAmount() >= state.getAmount()) return;
            cells.put(pos, state);
            pending.add(pos);
        }

        /** Like vanilla: flow heads only toward the nearest drop within reach, or everywhere if none. */
        List<Direction> preferredDirections(BlockPos pos) {
            List<Direction> best = new ArrayList<>();
            int bestDistance = Integer.MAX_VALUE;
            for (Direction direction : Direction.Plane.HORIZONTAL) {
                BlockPos next = pos.relative(direction);
                if (!canFlowInto(next)) continue;
                int distance = isHole(next.below()) ? 0 : slopeDistance(next, 1, direction.getOpposite());
                if (distance < bestDistance) {
                    best.clear();
                    bestDistance = distance;
                }
                if (distance == bestDistance) best.add(direction);
            }
            return best;
        }

        private int slopeDistance(BlockPos pos, int depth, Direction cameFrom) {
            int best = NO_HOLE;
            for (Direction direction : Direction.Plane.HORIZONTAL) {
                if (direction == cameFrom) continue;
                BlockPos next = pos.relative(direction);
                if (!canFlowInto(next)) continue;
                if (isHole(next.below())) return depth;
                if (depth < slopeFindDistance) best = Math.min(best, slopeDistance(next, depth + 1, direction.getOpposite()));
            }
            return best;
        }
    }
}
