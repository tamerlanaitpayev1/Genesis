package dev.genesis.core.factory.rail;

import dev.genesis.core.runtime.TickBudget;
import java.util.*;
import java.util.function.Function;
import static dev.genesis.core.factory.rail.RailTopology.*;

/** Resumable, bounded rail BFS. The resolver distinguishes unloaded terrain from known empty terrain. */
public final class RailRouteSearch {
    public static final int MAX_CELLS = 256;
    public enum Status { SEARCHING, FOUND, NO_ROUTE, UNLOADED, TOO_LARGE }
    public record Probe(boolean loaded, Shape shape) {
        public static Probe unloaded() { return new Probe(false, null); }
        public static Probe empty() { return new Probe(true, null); }
    }
    private final Cell start, target;
    private final int limit;
    private final ArrayDeque<Cell> queue = new ArrayDeque<>();
    private final Map<Cell, Cell> previous = new LinkedHashMap<>();
    private final Map<Cell, Probe> observed = new HashMap<>();
    private Cell current;
    private int candidate;
    private boolean sawUnloaded;
    private Status status = Status.SEARCHING;
    private List<Cell> path = List.of();
    public RailRouteSearch(Cell start, Cell target) { this(start, target, MAX_CELLS); }
    public RailRouteSearch(Cell start, Cell target, int limit) {
        this.start = Objects.requireNonNull(start); this.target = Objects.requireNonNull(target);
        if (limit < 1 || limit > MAX_CELLS) throw new IllegalArgumentException("Invalid rail search limit");
        this.limit = limit; queue.add(start); previous.put(start, null);
    }
    public Status status() { return status; }
    public List<Cell> path() { return path; }
    public int visited() { return previous.size(); }
    public Status advance(Function<Cell, Probe> resolver, TickBudget budget) {
        Objects.requireNonNull(resolver); Objects.requireNonNull(budget);
        while (status == Status.SEARCHING) {
            if (current == null) {
                if (queue.isEmpty()) { status = sawUnloaded ? Status.UNLOADED : Status.NO_ROUTE; break; }
                current = queue.removeFirst(); candidate = 0;
            }
            Probe here = observed.get(current);
            if (here == null) {
                if (!budget.tryAcquire(TickBudget.Kind.PATH_PROBE)) return status;
                here = Objects.requireNonNull(resolver.apply(current)); observed.put(current, here);
            }
            if (!here.loaded()) { sawUnloaded = true; current = null; continue; }
            if (here.shape() == null) { current = null; continue; }
            if (current.equals(target)) {
                var result = new ArrayList<Cell>();
                for (Cell cell = current; cell != null; cell = previous.get(cell)) result.add(cell);
                Collections.reverse(result); path = List.copyOf(result); status = Status.FOUND; break;
            }
            // Each of the two ports can meet a rail one block below, level, or one block above.
            if (candidate >= 6) { current = null; continue; }
            Port port = here.shape().ports().get(candidate / 3);
            Cell next = current.offset(port.heading(), candidate % 3 - 1);
            Probe there = observed.get(next);
            if (there == null) {
                if (!budget.tryAcquire(TickBudget.Kind.PATH_PROBE)) return status;
                there = Objects.requireNonNull(resolver.apply(next)); observed.put(next, there);
            }
            candidate++;
            if (!there.loaded()) { sawUnloaded = true; continue; }
            if (there.shape() == null || !connected(current, here.shape(), next, there.shape()) || previous.containsKey(next)) continue;
            if (previous.size() >= limit) { status = Status.TOO_LARGE; break; }
            previous.put(next, current); queue.addLast(next);
        }
        return status;
    }
}
