package dev.genesis.fabric.live;

import dev.genesis.core.runtime.TickBudget;
import net.minecraft.block.Blocks;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Bounded, loaded-world evacuation planning. Planning never creates or moves world resources. */
public final class LiveRelocationPlanner {
    private static final int MIN_DISTANCE = 12;
    private static final int MAX_DISTANCE = 24;
    private static final int MAX_CANDIDATES = 24;
    private static final int ROUTE_TTL = 200;

    /** Pending is not evidence of an inaccessible site and must retain automatic planning progress. */
    public static final class PlanningPending extends IllegalArgumentException {
        private PlanningPending(String message) { super(message); }
    }

    /** Transient, bounded observations only. World edits and navigation are rechecked before work. */
    public static final class PlanningCache {
        private record RouteKey(java.util.UUID resident, BlockPos target) { }
        private record RouteObservation(LiveResident.RouteResult result, long expiresAt) { }
        private final Map<RouteKey, RouteObservation> routes = new LinkedHashMap<>();
        private ServerWorld world;
        private BlockPos source, requested;
        private int population, cursor, checked;
        private boolean developing, counted;
        private Set<BlockPos> unavailable = Set.of(), connected = Set.of();
        private List<BlockPos> candidates = List.of();
        private long geometryTick;
        private String failure = "no sampled standing positions connected to the old stockpile";

        public void clear() { world = null; routes.clear(); candidates = List.of(); connected = Set.of(); unavailable = Set.of(); }
        public int rememberedRoutes() { return routes.size(); }

        private void prepare(ServerWorld world, BlockPos source, BlockPos requested, int population,
                             boolean developing, Set<BlockPos> unavailable, long tick) {
            boolean same = this.world == world && source.equals(this.source) && java.util.Objects.equals(requested, this.requested)
                    && population == this.population && developing == this.developing && unavailable.equals(this.unavailable);
            if (!same) {
                clear(); this.world = world; this.source = source.toImmutable();
                this.requested = requested == null ? null : requested.toImmutable();
                this.population = population; this.developing = developing; this.unavailable = Set.copyOf(unavailable);
                cursor = 0; checked = 0; counted = false;
                failure = "no sampled standing positions connected to the old stockpile";
            }
            if (!same || tick - geometryTick >= ROUTE_TTL || tick < geometryTick) {
                BlockPos previous = cursor < candidates.size() ? candidates.get(cursor) : null;
                connected = LiveSitePlanner.reachableStandingPositions(world, source, Set.of());
                candidates = requested == null ? connected.stream().filter(pos -> withinDistance(source, pos))
                        .filter(pos -> Math.floorMod(pos.getX() - source.getX(), 4) == 0 && Math.floorMod(pos.getZ() - source.getZ(), 4) == 0)
                        .sorted(orderFrom(source)).toList() : List.of(requested.toImmutable());
                if (same && previous != null) {
                    int preserved = candidates.indexOf(previous);
                    if (preserved >= 0) cursor = preserved;
                    else { cursor = Math.min(cursor, candidates.size()); counted = false; }
                }
                geometryTick = tick;
            }
            routes.entrySet().removeIf(entry -> entry.getValue().expiresAt <= tick);
        }

        private LiveResident.RouteResult route(LiveResident resident, BlockPos target, TickBudget budget, long tick) {
            if (resident.isRemoved()) return LiveResident.RouteResult.UNREACHABLE;
            var key = new RouteKey(resident.getUuid(), target.toImmutable());
            var saved = routes.get(key);
            if (saved != null && saved.expiresAt > tick) return saved.result;
            var result = resident.planningRoute(target, 2.4, budget);
            if (result != LiveResident.RouteResult.PENDING) {
                if (!routes.containsKey(key) && routes.size() >= MAX_CANDIDATES * 10) routes.remove(routes.keySet().iterator().next());
                routes.put(key, new RouteObservation(result, tick + ROUTE_TTL));
            }
            return result;
        }
        private void advance(String reason) { failure = reason; cursor++; counted = false; }
    }

    public record Plan(BlockPos target, BlockPos workbench, List<BlockPos> shelterBlocks,
                       List<LiveSitePlanner.PlannedBlock> developmentPlan, List<BlockPos> farmPlots) {
        public Plan {
            target = target.toImmutable();
            workbench = workbench.toImmutable();
            shelterBlocks = shelterBlocks.stream().map(BlockPos::toImmutable).toList();
            developmentPlan = List.copyOf(developmentPlan);
            farmPlots = farmPlots.stream().map(BlockPos::toImmutable).toList();
        }
    }

    private record Column(int x, int z) { }

    private LiveRelocationPlanner() { }

    /**
     * Finds a complete replacement site 12..24 horizontal blocks from the old store. A requested
     * anchor is checked with the same rules. Existing structures, farms and ports remain reserved.
     * The returned workbench is only a proposed position: its crafting and placement must be paid.
     */
    public static Plan plan(ServerWorld world, BlockPos source, BlockPos requestedOrNull,
                            int population, boolean developing, Set<BlockPos> unavailable,
                            List<LiveResident> residents) {
        // Explicit operator planning is outside the simulation tick. Its independent ceiling is
        // 24 candidate sites times 10 resident paths, never a reset of the running tick's budget.
        TickBudget operator = new TickBudget(Map.of(TickBudget.Kind.SCAN_CELL, 1, TickBudget.Kind.PATH_PROBE, MAX_CANDIDATES * 10,
                TickBudget.Kind.MACHINE_OPERATION, 1, TickBudget.Kind.STRUCTURE_NODE, 1));
        return plan(world, source, requestedOrNull, population, developing, unavailable, residents,
                new PlanningCache(), operator, world.getTime());
    }

    public static Plan plan(ServerWorld world, BlockPos source, BlockPos requestedOrNull,
                            int population, boolean developing, Set<BlockPos> unavailable,
                            List<LiveResident> residents, PlanningCache cache, TickBudget budget, long tick) {
        if (population < 1 || population > 32) throw new IllegalArgumentException("Relocation needs 1..32 residents");
        if (residents.size() > 32) throw new IllegalArgumentException("Too many relocation route checks");
        if (!world.isChunkLoaded(source)) throw new IllegalArgumentException("Load the old stockpile before planning relocation");
        cache.prepare(world, source, requestedOrNull, population, developing, unavailable, tick);
        while (cache.cursor < cache.candidates.size()) {
            BlockPos target = cache.candidates.get(cache.cursor);
            if (!withinDistance(source, target)) { cache.advance("target is outside 12..24 horizontal blocks or +/-12 height"); continue; }
            if (!cache.connected.contains(target)) { cache.advance("target standing position is not connected to the old stockpile"); continue; }
            if (!clearSupported(world, target)) { cache.advance("target needs loaded air, headroom and solid ground"); continue; }
            if (columnReserved(target, unavailable, 1)) { cache.advance("target overlaps a reserved building, farm or port column"); continue; }
            if (!cache.counted) { if (++cache.checked > MAX_CANDIDATES) break; cache.counted = true; }
            boolean blocked = false;
            for (LiveResident resident : residents) {
                var route = cache.route(resident, target, budget, tick);
                if (route == LiveResident.RouteResult.PENDING) {
                    throw new PlanningPending("Relocation route checks pending for " + resident.residentId()
                            + (resident.pathDeferred() ? " (tick path budget exhausted)" : " (waiting for ground navigation)"));
                }
                if (route == LiveResident.RouteResult.UNREACHABLE) {
                    cache.advance("no complete route for " + resident.residentId() + " at " + resident.getBlockPos().toShortString());
                    blocked = true; break;
                }
            }
            if (blocked) continue;
            try {
                Plan result = at(world, target, population, developing, unavailable);
                cache.clear();
                return result;
            } catch (IllegalArgumentException unsuitable) {
                cache.advance(unsuitable.getMessage());
            }
        }
        String failure = cache.failure;
        cache.clear();
        throw new IllegalArgumentException((requestedOrNull == null
                ? "No complete loaded relocation site within 12..24 blocks"
                : "Requested relocation site " + requestedOrNull.toShortString() + " is unusable") + ": " + failure);
    }

    private static Plan at(ServerWorld world, BlockPos target, int population, boolean developing,
                           Set<BlockPos> unavailable) {
        Set<BlockPos> occupied = new HashSet<>(unavailable);
        occupied.add(target);
        List<BlockPos> shelter = LiveSitePlanner.shelters(world, target, (population + 3) / 4, occupied);
        occupied.addAll(shelter);
        List<LiveSitePlanner.PlannedBlock> development = developing
                ? LiveSitePlanner.development(world, target, occupied) : List.of();
        development.forEach(block -> occupied.add(block.position()));
        Set<BlockPos> connected = LiveSitePlanner.reachableStandingPositions(world, target, occupied);
        if (connected.isEmpty()) throw new IllegalArgumentException("Replacement site has no connected approaches");
        BlockPos workbench = connected.stream().filter(pos -> pos.getSquaredDistance(target) <= 8 * 8)
                .filter(pos -> clearSupported(world, pos) && !columnReserved(pos, occupied, 1))
                .sorted(orderFrom(target)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Replacement site needs a clear temporary workbench position"));
        occupied.add(workbench);
        connected = LiveSitePlanner.reachableStandingPositions(world, target, occupied);
        if (!approachable(world, connected, target)) throw new IllegalArgumentException("Replacement stockpile has no approach after planning the temporary workbench");
        if (!approachable(world, connected, workbench)) throw new IllegalArgumentException("Replacement temporary workbench has no approach");
        if (!hasWater(world, target, connected)) throw new IllegalArgumentException("Replacement site has no accessible loaded water within 24 blocks");
        List<BlockPos> plots = List.of();
        if (developing) {
            Set<BlockPos> excluded = new HashSet<>();
            for (BlockPos pos : occupied) {
                for (int y = target.getY() - LiveEcology.VERTICAL_RANGE; y <= target.getY() + LiveEcology.VERTICAL_RANGE; y++) {
                    excluded.add(new BlockPos(pos.getX(), y, pos.getZ()));
                }
            }
            Set<BlockPos> approaches = connected;
            plots = LiveFarming.findPlots(world, target, 16, excluded).stream()
                    .filter(soil -> approachable(world, approaches, soil) && approachable(world, approaches, soil.up()))
                    .limit(Math.min(40, Math.max(8, population * 4))).toList();
            if (plots.size() < 2) throw new IllegalArgumentException("Replacement development needs two accessible hydrated farm plots");
        }
        return new Plan(target, workbench, shelter, development, plots);
    }

    private static boolean hasWater(ServerWorld world, BlockPos target, Set<BlockPos> reachable) {
        for (BlockPos water : BlockPos.iterate(target.add(-MAX_DISTANCE, -LiveEcology.VERTICAL_RANGE, -MAX_DISTANCE),
                target.add(MAX_DISTANCE, LiveEcology.VERTICAL_RANGE, MAX_DISTANCE))) {
            if (water.getSquaredDistance(target) <= MAX_DISTANCE * MAX_DISTANCE
                    && LiveEcology.hasWater(world, water) && approachable(world, reachable, water)) return true;
        }
        return false;
    }

    private static boolean approachable(ServerWorld world, Set<BlockPos> reachable, BlockPos target) {
        return LiveEcology.workingPositions(world, target, 2.4).stream().anyMatch(reachable::contains);
    }

    private static boolean clearSupported(ServerWorld world, BlockPos position) {
        return world.isInBuildLimit(position) && world.isInBuildLimit(position.up())
                && world.isChunkLoaded(position) && world.isChunkLoaded(position.up())
                && world.isChunkLoaded(position.down()) && world.getBlockState(position).isAir()
                && world.getBlockState(position.up()).isAir()
                && world.getBlockState(position.down()).isSolidBlock(world, position.down());
    }

    private static boolean columnReserved(BlockPos position, Set<BlockPos> reserved, int margin) {
        return reserved.stream().anyMatch(block -> Math.abs((long) position.getX() - block.getX()) <= margin
                && Math.abs((long) position.getZ() - block.getZ()) <= margin);
    }

    private static boolean withinDistance(BlockPos source, BlockPos target) {
        long dx = (long) target.getX() - source.getX();
        long dz = (long) target.getZ() - source.getZ();
        return dx * dx + dz * dz >= MIN_DISTANCE * MIN_DISTANCE
                && dx * dx + dz * dz <= MAX_DISTANCE * MAX_DISTANCE
                && Math.abs((long) target.getY() - source.getY()) <= LiveEcology.VERTICAL_RANGE;
    }

    private static Comparator<BlockPos> orderFrom(BlockPos origin) {
        return Comparator.<BlockPos>comparingDouble(origin::getSquaredDistance)
                .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ);
    }

    /**
     * Missing building blocks remain ordinary repairs. A loaded missing foundation or a foreign
     * block in the building plan makes the site unsuitable. Unloaded cells are never destruction.
     */
    public static boolean unusable(ServerWorld world, List<BlockPos> shelter,
                                    List<LiveSitePlanner.PlannedBlock> development) {
        Map<BlockPos, String> expected = new LinkedHashMap<>();
        shelter.forEach(pos -> expected.put(pos, "minecraft:oak_log"));
        development.forEach(block -> expected.put(block.position(), block.blockId()));
        for (var cell : expected.entrySet()) {
            if (!world.isChunkLoaded(cell.getKey())) continue;
            var actual = world.getBlockState(cell.getKey());
            if (!actual.isAir() && !Registries.BLOCK.getId(actual.getBlock()).toString().equals(cell.getValue())) return true;
        }
        // Roof-only columns intentionally have empty space below. Adjacent footprint columns
        // belong to one horizontal building; its minimum planned height defines its terrain base.
        Map<Column, Integer> lowest = new HashMap<>();
        expected.keySet().forEach(pos -> lowest.merge(new Column(pos.getX(), pos.getZ()), pos.getY(), Math::min));
        Set<Column> remaining = new HashSet<>(lowest.keySet());
        while (!remaining.isEmpty()) {
            Column start = remaining.iterator().next();
            remaining.remove(start);
            ArrayDeque<Column> queue = new ArrayDeque<>();
            List<Column> footprint = new ArrayList<>();
            queue.add(start);
            int base = lowest.get(start);
            while (!queue.isEmpty()) {
                Column column = queue.removeFirst();
                footprint.add(column);
                base = Math.min(base, lowest.get(column));
                for (Column neighbor : List.of(new Column(column.x - 1, column.z), new Column(column.x + 1, column.z),
                        new Column(column.x, column.z - 1), new Column(column.x, column.z + 1))) {
                    if (remaining.remove(neighbor)) queue.addLast(neighbor);
                }
            }
            for (Column column : footprint) {
                BlockPos floor = new BlockPos(column.x, base - 1, column.z);
                if (world.isChunkLoaded(floor) && !world.getBlockState(floor).isSolidBlock(world, floor)) return true;
            }
        }
        return false;
    }
}
