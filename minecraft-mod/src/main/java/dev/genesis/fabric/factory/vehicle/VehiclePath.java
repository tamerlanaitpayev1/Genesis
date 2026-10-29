package dev.genesis.fabric.factory.vehicle;

import dev.genesis.core.runtime.TickBudget;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import java.util.*;

/** Resumable local A* on loaded, flat driving surfaces. No entity movement or chunk acquisition. */
final class VehiclePath {
    static final int MAX_CELLS = 128;
    private static final Direction[] DIRECTIONS = { Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST };
    private record Entry(BlockPos pos, int steps, int distance) { }
    private final BlockPos start, goal;
    private final PriorityQueue<Entry> open = new PriorityQueue<>(Comparator
            .comparingInt((Entry e) -> e.steps + e.distance).thenComparingInt(Entry::distance)
            .thenComparingInt(e -> e.pos.getX()).thenComparingInt(e -> e.pos.getZ()));
    private final Map<BlockPos, Integer> costs = new HashMap<>();
    private final Map<BlockPos, BlockPos> previous = new HashMap<>();
    private final Set<BlockPos> closed = new HashSet<>(), observed = new HashSet<>();
    private Entry current;
    private int direction;
    private boolean finished;
    private List<BlockPos> result = List.of();
    VehiclePath(BlockPos start, BlockPos goal) {
        this.start = start.toImmutable(); this.goal = goal.toImmutable(); costs.put(this.start, 0);
        open.add(new Entry(this.start, 0, distance(this.start, goal)));
    }
    boolean finished() { return finished; }
    List<BlockPos> result() { return result; }
    int observed() { return observed.size(); }
    void advance(ServerWorld world, GroundVehicleEntity vehicle, TickBudget budget) {
        while (!finished) {
            if (current == null) {
                if (open.isEmpty()) { finished = true; return; }
                current = open.remove(); direction = 0;
                if (!closed.add(current.pos)) { current = null; continue; }
                if (current.pos.equals(goal)) {
                    var path = new ArrayList<BlockPos>(); BlockPos cursor = goal;
                    while (!cursor.equals(start)) { path.add(cursor); cursor = previous.get(cursor); }
                    Collections.reverse(path); result = List.copyOf(path); finished = true; return;
                }
            }
            while (direction < DIRECTIONS.length) {
                if (!budget.tryAcquire(TickBudget.Kind.PATH_PROBE)) return;
                BlockPos candidate = current.pos.offset(DIRECTIONS[direction++]);
                if (closed.contains(candidate) || distance(start, candidate) > 64 || !observed.add(candidate)) continue;
                if (!VehicleRuntime.driveable(world, vehicle, candidate)) continue;
                if (costs.size() >= MAX_CELLS) { finished = true; return; }
                int steps = current.steps + 1;
                costs.put(candidate, steps); previous.put(candidate, current.pos);
                open.add(new Entry(candidate, steps, distance(candidate, goal)));
            }
            current = null;
        }
    }
    private static int distance(BlockPos a, BlockPos b) { return Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ()); }
}
