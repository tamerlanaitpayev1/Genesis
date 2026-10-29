package dev.genesis.fabric.live;

import net.minecraft.entity.Entity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/** Small, read-only engineering proposals. Every actual action still pays through the live journal. */
public final class LiveAutonomousDevelopment {
    public static final int MAX_ROUTE_PROBES = 4;
    public static final int MAX_MINERAL_CHECKS = 32;
    private static final int[] HEIGHTS = {0, 1, -1, 2, -2};
    private static final List<Offset> FURNACE_COLUMNS = furnaceColumns();

    private LiveAutonomousDevelopment() { }

    /**
     * Only the existing radius-four sphere, at most 729 positions and no route probes. Missing chunks
     * retain the designation: an unavailable observation is never evidence that a quarry is depleted.
     */
    public static boolean quarryHasWork(ServerWorld world, BlockPos stockpile, BlockPos center,
                                         Set<BlockPos> excluded, int pickaxeTier, Predicate<BlockPos> permitted) {
        for (BlockPos position : BlockPos.iterate(center.add(-4, -4, -4), center.add(4, 4, 4))) {
            if (position.getSquaredDistance(center) > 16 || position.getY() < stockpile.getY()
                    || position.getSquaredDistance(stockpile) > 24 * 24 || !world.isInBuildLimit(position)) continue;
            if (!world.isChunkLoaded(position)) return true;
            for (Direction direction : Direction.values())
                if (world.isInBuildLimit(position.offset(direction)) && !world.isChunkLoaded(position.offset(direction))) return true;
            if (LiveGeology.isSafeMineableCandidate(world, stockpile, position, excluded, pickaxeTier)
                    && permitted.test(position)) return true;
        }
        return false;
    }

    /**
     * At most 32 indexed observations and four route requests. An empty result means no proposal in
     * this batch, not that the world lacks minerals. Requires the existing budgeted index scope.
     * Ordinary and player-placed stone cannot be distinguished; the caller must enable autonomy.
     */
    public static Optional<BlockPos> findQuarry(ServerWorld world, BlockPos stockpile, Set<BlockPos> excluded,
                                               int pickaxeTier, long activeTick,
                                               Predicate<BlockPos> permitted, Predicate<BlockPos> reachable) {
        return findQuarry(world, stockpile, stockpile, excluded, pickaxeTier, activeTick, permitted, reachable);
    }

    /** A finished granary may obstruct the barrel's view; a resident must use their own vantage point. */
    public static Optional<BlockPos> findQuarry(ServerWorld world, BlockPos stockpile, BlockPos observer,
                                               Set<BlockPos> excluded, int pickaxeTier, long activeTick,
                                               Predicate<BlockPos> permitted, Predicate<BlockPos> reachable) {
        var candidates = new ArrayList<>(LiveResourceIndex.observedCandidates(world, stockpile, LiveResourceIndex.Kind.MINERAL));
        candidates.sort(Comparator.<BlockPos>comparingDouble(stockpile::getSquaredDistance)
                .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ));
        if (candidates.isEmpty()) return Optional.empty();
        int start = (int) Math.floorMod(activeTick / 400 * MAX_ROUTE_PROBES, (long) candidates.size());
        int probes = 0;
        for (int offset = 0; offset < Math.min(MAX_MINERAL_CHECKS, candidates.size()); offset++) {
            BlockPos candidate = candidates.get((start + offset) % candidates.size());
            if (!LiveGeology.isMineableCandidate(world, stockpile, observer, candidate, excluded, pickaxeTier)
                    || !permitted.test(candidate)) continue;
            if (probes++ == MAX_ROUTE_PROBES) break;
            if (reachable.test(candidate)) return Optional.of(candidate);
        }
        return Optional.empty();
    }

    /** Inspect 24 spaced columns at five heights, never clear terrain or reuse someone else's furnace. */
    public static Optional<BlockPos> findSmelter(ServerWorld world, BlockPos stockpile, Set<BlockPos> excluded,
                                                long activeTick, Predicate<BlockPos> permitted,
                                                Predicate<BlockPos> reachable) {
        int start = (int) Math.floorMod(activeTick / 400, (long) FURNACE_COLUMNS.size());
        int probes = 0;
        for (int offset = 0; offset < FURNACE_COLUMNS.size(); offset++) {
            Offset column = FURNACE_COLUMNS.get((start + offset) % FURNACE_COLUMNS.size());
            for (int height : HEIGHTS) {
                BlockPos candidate = stockpile.add(column.x, height, column.z);
                if (!clearFurnaceSite(world, stockpile, candidate, excluded) || !permitted.test(candidate)) continue;
                if (probes++ == MAX_ROUTE_PROBES) return Optional.empty();
                if (reachable.test(candidate)) return Optional.of(candidate);
                // Other elevations in this column share the same failed approach.
                break;
            }
        }
        return Optional.empty();
    }

    private static boolean clearFurnaceSite(ServerWorld world, BlockPos stockpile, BlockPos candidate,
                                             Set<BlockPos> excluded) {
        if (candidate.getSquaredDistance(stockpile) > 24 * 24 || !loaded(world, candidate.down())
                || !loaded(world, candidate.up()) || !loaded(world, candidate)
                || !world.getBlockState(candidate).isAir() || !world.getBlockState(candidate.up()).isAir()
                || !world.getBlockState(candidate.down()).isSolidBlock(world, candidate.down())) return false;
        // Keep one full column between the furnace and planned structures, crops and protected sites.
        for (BlockPos reserved : excluded) if (Math.abs((long) candidate.getX() - reserved.getX()) <= 1
                && Math.abs((long) candidate.getZ() - reserved.getZ()) <= 1) return false;
        int approaches = 0;
        for (Direction direction : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = candidate.offset(direction);
            if (loaded(world, neighbor.down()) && loaded(world, neighbor) && loaded(world, neighbor.up())
                    && world.getBlockState(neighbor).isAir() && world.getBlockState(neighbor.up()).isAir()
                    && world.getBlockState(neighbor.down()).isSolidBlock(world, neighbor.down())) approaches++;
        }
        // A furnace must not be proposed in a narrow corridor where placing it cuts the only route.
        return approaches >= 3 && world.getOtherEntities(null, new Box(candidate), Entity::isAlive).isEmpty();
    }

    private static boolean loaded(ServerWorld world, BlockPos position) {
        return world.isInBuildLimit(position) && world.isChunkLoaded(position);
    }

    private static List<Offset> furnaceColumns() {
        var columns = new ArrayList<Offset>(24);
        for (int x = -12; x <= 12; x += 4) columns.add(new Offset(x, -12));
        for (int z = -8; z <= 12; z += 4) columns.add(new Offset(12, z));
        for (int x = 8; x >= -12; x -= 4) columns.add(new Offset(x, 12));
        for (int z = 8; z >= -8; z -= 4) columns.add(new Offset(-12, z));
        return List.copyOf(columns);
    }

    private record Offset(int x, int z) { }
}
