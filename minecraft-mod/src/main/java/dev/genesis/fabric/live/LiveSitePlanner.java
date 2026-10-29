package dev.genesis.fabric.live;

import dev.genesis.core.production.Blueprint;
import net.minecraft.block.Blocks;
import net.minecraft.block.ShapeContext;
import net.minecraft.entity.EntityType;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Observes loaded terrain and returns complete plans; never clears, levels or changes the world. */
public final class LiveSitePlanner {
    public static final int RADIUS = 24;
    public static final int HEIGHT_RANGE = 12;
    private static final int MAX_REACHABLE = 8192;
    private static final int MAX_SITE_CHECKS = 64;
    private static final int[] STEP_HEIGHTS = {0, 1, -1};
    private static final double[] AIM_HEIGHTS = {0.5, 0.15, 0.85};
    private static final Direction[] DIRECTIONS = {
            Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST
    };

    public record PlannedBlock(BlockPos position, String blockId, String itemId, Blueprint.Type type) {
        public PlannedBlock { position = position.toImmutable(); }
    }

    private record Column(int x, int z) { }

    private LiveSitePlanner() { }

    /** Preserves the previous east-side layout when it is usable, then searches reachable terraces. */
    public static List<BlockPos> shelters(ServerWorld world, BlockPos stockpile, int count,
                                          Set<BlockPos> reserved) {
        if (count < 1 || count > 8) throw new IllegalArgumentException("Plan between one and eight shelters");
        Set<BlockPos> occupied = immutablePositions(reserved);
        occupied.add(stockpile.toImmutable());
        Set<Column> unavailable = columns(occupied);
        // Leave the existing barrel's future granary and its outside approaches available.
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            unavailable.add(new Column(stockpile.getX() + x, stockpile.getZ() + z));
        }
        List<BlockPos> result = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            BlockPos preferred = stockpile.add(6, 0, -4 + index * 4);
            List<BlockPos> selected = findSite(world, stockpile, preferred, occupied, unavailable,
                    origin -> LiveEcology.shelter(origin));
            if (selected.isEmpty()) {
                throw new IllegalArgumentException("Need " + count
                        + " clear, supported shelter sites connected to the barrel within 24 blocks and +/-12 height");
            }
            result.addAll(selected);
            occupied.addAll(selected);
            unavailable.addAll(columns(selected));
        }
        return List.copyOf(result);
    }

    /** The granary stays over the real barrel; only the workshop searches for a different terrace. */
    public static List<PlannedBlock> development(ServerWorld world, BlockPos stockpile,
                                                Set<BlockPos> reserved) {
        Set<BlockPos> occupied = immutablePositions(reserved);
        occupied.add(stockpile.toImmutable());
        List<PlannedBlock> granary = placements(Blueprint.Type.GRANARY, stockpile);
        List<BlockPos> granaryPositions = granary.stream().map(PlannedBlock::position).toList();
        Set<Column> granaryExclusions = columns(reserved);
        granaryExclusions.remove(new Column(stockpile.getX(), stockpile.getZ()));
        if (!clearSupportedVolume(world, stockpile, granaryPositions, granaryExclusions, stockpile)
                || !accessibleAfterBuilding(world, stockpile, occupied, granaryPositions,
                        reachableStandingPositions(world, stockpile, occupied))) {
            throw new IllegalArgumentException("The barrel needs a clear, supported 3-by-3 granary site with reachable outside approaches");
        }
        occupied.addAll(granaryPositions);
        Set<Column> unavailable = columns(occupied);
        List<BlockPos> workshop = findSite(world, stockpile, stockpile.add(-6, 0, -4), occupied, unavailable,
                origin -> placements(Blueprint.Type.WORKSHOP, origin).stream().map(PlannedBlock::position).toList());
        if (workshop.isEmpty()) {
            throw new IllegalArgumentException("Need a clear, supported workshop site connected to the barrel within 24 blocks and +/-12 height");
        }
        // The workbench is the final placement, at the workshop origin. Keep the existing build order.
        List<PlannedBlock> result = new ArrayList<>(placements(Blueprint.Type.WORKSHOP, workshop.getLast()));
        result.addAll(granary);
        return List.copyOf(result);
    }

    /**
     * Connected standing cells, with at most one block of ascent/descent and two blocks of headroom.
     * Planned placements are obstacles, including those not built yet. No chunks are loaded.
     * This conservative test does not promise vanilla navigation through doors, stairs or parkour.
     */
    public static Set<BlockPos> reachableStandingPositions(ServerWorld world, BlockPos stockpile,
                                                           Set<BlockPos> plannedBlocks) {
        var start = LiveEcology.standNear(world, stockpile);
        if (start.isEmpty() || !walkable(world, start.get(), plannedBlocks)) return Set.of();
        var pending = new ArrayDeque<BlockPos>();
        Set<BlockPos> visited = new LinkedHashSet<>();
        visited.add(start.get());
        pending.add(start.get());
        while (!pending.isEmpty() && visited.size() < MAX_REACHABLE) {
            BlockPos current = pending.removeFirst();
            for (Direction direction : DIRECTIONS) {
                for (int dy : STEP_HEIGHTS) {
                    BlockPos next = current.offset(direction).up(dy);
                    if (!withinBounds(stockpile, next) || visited.contains(next)
                            || !walkable(world, next, plannedBlocks)) continue;
                    // At a step, the body crosses the higher column before changing its feet height.
                    if (dy > 0 && !clear(world, current.up(2), plannedBlocks)
                            || dy < 0 && !clear(world, next.up(2), plannedBlocks)) continue;
                    visited.add(next);
                    pending.addLast(next);
                    if (visited.size() == MAX_REACHABLE) break;
                }
                if (visited.size() == MAX_REACHABLE) break;
            }
        }
        return Collections.unmodifiableSet(visited);
    }

    private static List<BlockPos> findSite(ServerWorld world, BlockPos stockpile, BlockPos preferred,
                                          Set<BlockPos> occupied, Set<Column> unavailable,
                                          java.util.function.Function<BlockPos, List<BlockPos>> shape) {
        Set<BlockPos> reachable = reachableStandingPositions(world, stockpile, occupied);
        var ordered = new ArrayList<>(reachable);
        ordered.sort(Comparator.<BlockPos>comparingInt(pos -> pos.equals(preferred) ? 0 : 1)
                .thenComparingDouble(stockpile::getSquaredDistance)
                .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ));
        int checked = 0;
        for (BlockPos origin : ordered) {
            List<BlockPos> proposed = shape.apply(origin);
            if (!clearSupportedVolume(world, origin, proposed, unavailable, null)) continue;
            if (++checked > MAX_SITE_CHECKS) break;
            if (accessibleAfterBuilding(world, stockpile, occupied, proposed, reachable)) return proposed;
        }
        return List.of();
    }

    private static boolean clearSupportedVolume(ServerWorld world, BlockPos origin, List<BlockPos> proposed,
                                                 Set<Column> unavailable, BlockPos permittedBarrel) {
        int minX = proposed.stream().mapToInt(BlockPos::getX).min().orElseThrow();
        int maxX = proposed.stream().mapToInt(BlockPos::getX).max().orElseThrow();
        int minZ = proposed.stream().mapToInt(BlockPos::getZ).min().orElseThrow();
        int maxZ = proposed.stream().mapToInt(BlockPos::getZ).max().orElseThrow();
        int maxY = proposed.stream().mapToInt(BlockPos::getY).max().orElseThrow();
        for (int x = minX; x <= maxX; x++) for (int z = minZ; z <= maxZ; z++) {
            // One clear column between projects preserves circulation and independent work approaches.
            for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                if (unavailable.contains(new Column(x + dx, z + dz))) return false;
            }
            BlockPos floor = new BlockPos(x, origin.getY() - 1, z);
            if (!world.isInBuildLimit(floor) || !world.isChunkLoaded(floor)
                    || !world.getBlockState(floor).isSolidBlock(world, floor)) return false;
            for (int y = origin.getY(); y <= maxY; y++) {
                BlockPos position = new BlockPos(x, y, z);
                if (!world.isInBuildLimit(position) || !world.isChunkLoaded(position)) return false;
                if (position.equals(permittedBarrel) && world.getBlockState(position).isOf(Blocks.BARREL)) continue;
                if (!world.getBlockState(position).isAir()) return false;
            }
        }
        return true;
    }

    private static boolean accessibleAfterBuilding(ServerWorld world, BlockPos stockpile,
                                                   Set<BlockPos> occupied, List<BlockPos> proposed,
                                                   Set<BlockPos> reachableBefore) {
        Set<BlockPos> obstacles = new HashSet<>(occupied);
        obstacles.addAll(proposed);
        Set<BlockPos> reachable = reachableStandingPositions(world, stockpile, obstacles);
        if (reachable.isEmpty()) return false;
        // Every new block must be serviceable, and previously usable projects/ports stay usable.
        // A player may intentionally have put an automation port on an inaccessible ledge.
        for (BlockPos block : proposed) {
            if (!hasVisibleApproach(world, block, reachable, obstacles, 3.3)) return false;
        }
        for (BlockPos block : occupied) {
            double reach = block.equals(stockpile) ? 2.4 : 3.3;
            if (hasVisibleApproach(world, block, reachableBefore, occupied, reach)
                    && !hasVisibleApproach(world, block, reachable, obstacles, reach)) return false;
        }
        return true;
    }

    private static boolean hasVisibleApproach(ServerWorld world, BlockPos target, Set<BlockPos> reachable,
                                              Set<BlockPos> obstacles, double reach) {
        for (BlockPos feet : LiveEcology.workingPositions(world, target, reach)) {
            if (!reachable.contains(feet) || !withinReach(feet, target, reach)) continue;
            Vec3d eyes = Vec3d.ofBottomCenter(feet).add(0, EntityType.VILLAGER.getDimensions().eyeHeight(), 0);
            if (visibleAfterBuilding(world, eyes, target, obstacles)) return true;
        }
        return false;
    }

    /** Match the resident's three aim points, including both terrain and the completed buildings. */
    private static boolean visibleAfterBuilding(ServerWorld world, Vec3d eyes, BlockPos target,
                                                Set<BlockPos> obstacles) {
        BlockPos start = BlockPos.ofFloored(eyes);
        for (int x = Math.min(start.getX(), target.getX()) >> 4; x <= (Math.max(start.getX(), target.getX()) >> 4); x++) {
            for (int z = Math.min(start.getZ(), target.getZ()) >> 4; z <= (Math.max(start.getZ(), target.getZ()) >> 4); z++) {
                if (!world.isChunkLoaded(x, z)) return false;
            }
        }
        for (double height : AIM_HEIGHTS) {
            Vec3d point = new Vec3d(target.getX() + 0.5, target.getY() + height, target.getZ() + 0.5);
            var hit = world.raycast(new RaycastContext(eyes, point,
                    RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, ShapeContext.absent()));
            if (hit.getType() != HitResult.Type.MISS && !hit.getBlockPos().equals(target)) continue;
            // Current blueprints contain full cubes. Checking the completed plan prevents a wall
            // or an earlier roof placement from hiding the last block behind it during construction.
            boolean hidden = false;
            for (BlockPos obstacle : obstacles) {
                if (obstacle.equals(target)) continue;
                Box box = new Box(obstacle);
                if (box.contains(eyes) || box.raycast(eyes, point).isPresent()) {
                    hidden = true;
                    break;
                }
            }
            if (!hidden) return true;
        }
        return false;
    }

    private static boolean withinReach(BlockPos feet, BlockPos target, double reach) {
        return Vec3d.ofBottomCenter(feet).squaredDistanceTo(Vec3d.ofCenter(target)) <= reach * reach;
    }

    private static boolean withinBounds(BlockPos stockpile, BlockPos position) {
        long x = (long) position.getX() - stockpile.getX();
        long z = (long) position.getZ() - stockpile.getZ();
        return x * x + z * z <= RADIUS * RADIUS
                && Math.abs((long) position.getY() - stockpile.getY()) <= HEIGHT_RANGE;
    }

    private static boolean walkable(ServerWorld world, BlockPos feet, Set<BlockPos> plannedBlocks) {
        return !plannedBlocks.contains(feet) && !plannedBlocks.contains(feet.up())
                && LiveEcology.walkable(world, feet);
    }

    private static boolean clear(ServerWorld world, BlockPos position, Set<BlockPos> plannedBlocks) {
        return world.isInBuildLimit(position) && world.isChunkLoaded(position)
                && !plannedBlocks.contains(position) && world.getBlockState(position).getFluidState().isEmpty()
                && world.getBlockState(position).getCollisionShape(world, position).isEmpty();
    }

    private static List<PlannedBlock> placements(Blueprint.Type type, BlockPos origin) {
        return Blueprint.of(type).placements().stream().map(cell -> new PlannedBlock(
                origin.add(cell.x(), cell.y(), cell.z()), cell.blockId(), cell.itemId(), type)).toList();
    }

    private static Set<BlockPos> immutablePositions(Collection<BlockPos> positions) {
        Set<BlockPos> result = new HashSet<>();
        positions.forEach(pos -> result.add(pos.toImmutable()));
        return result;
    }

    private static Set<Column> columns(Collection<BlockPos> positions) {
        Set<Column> result = new HashSet<>();
        positions.forEach(pos -> result.add(new Column(pos.getX(), pos.getZ())));
        return result;
    }
}
