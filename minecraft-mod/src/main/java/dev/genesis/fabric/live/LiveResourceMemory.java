package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * A resident's bounded firsthand resource sightings, never a live copy of the colony index.
 * The adapter supplies observations of actually inspected loaded cells; this class also
 * enforces their spatial locality. Remembered candidates must still pass the normal world,
 * navigation and transaction checks. No inventory, block or other resident is changed here.
 */
public final class LiveResourceMemory {
    public static final int CAPACITY = 64;
    public static final int OBSERVATION_RADIUS = 8;
    public static final long MAX_AGE = 12_000;
    public static final long ROUTE_COOLDOWN = 200;
    public static final long MAX_ROUTE_COOLDOWN = 1_200;
    private static final long MAX_TICK = Long.MAX_VALUE;
    private static final int MAX_COUNT = 1_000_000;
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final Comparator<Sighting> RETENTION_ORDER = Comparator
            .comparingLong(LiveResourceMemory::lastEvidence).thenComparing(sighting -> sighting.kind().ordinal())
            .thenComparingInt(sighting -> sighting.cell().x())
            .thenComparingInt(sighting -> sighting.cell().y())
            .thenComparingInt(sighting -> sighting.cell().z());

    private LiveResourceMemory() { }

    public enum Kind { WATER, OAK_LOG, OAK_LEAVES, BERRIES, WHEAT, SEED_GRASS, MINERAL }

    public record Cell(int x, int y, int z) {
        public Cell {
            if (x < -30_000_000 || x >= 30_000_000 || z < -30_000_000 || z >= 30_000_000
                    || y == Integer.MAX_VALUE)
                throw new IllegalArgumentException("Resource observation outside world coordinate bounds");
        }
        public double distanceSquared(Cell other) {
            double dx = (double) x - other.x, dy = (double) y - other.y, dz = (double) z - other.z;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    /** A negative sighting is retained too: failure to see a resource is not transferred to anyone else. */
    public record Sighting(Kind kind, Cell cell, Cell observedFrom, long observedAt, boolean present,
                           long blockedUntil, int successes, int failures, long lastSuccessAt, long lastFailureAt,
                           int consecutiveFailures) {
        public Sighting {
            Objects.requireNonNull(kind); Objects.requireNonNull(cell); time(blockedUntil);
            optionalTime(observedAt); optionalTime(lastSuccessAt); optionalTime(lastFailureAt);
            if ((observedFrom == null) != (observedAt == -1) || observedAt == -1 && present
                    || observedFrom != null && cell.distanceSquared(observedFrom) > OBSERVATION_RADIUS * OBSERVATION_RADIUS
                    || successes < 0 || successes > MAX_COUNT || failures < 0 || failures > MAX_COUNT
                    || consecutiveFailures < 0 || consecutiveFailures > MAX_ROUTE_COOLDOWN / ROUTE_COOLDOWN
                    || consecutiveFailures > failures
                    || (consecutiveFailures == 0) != (blockedUntil == 0)
                    || consecutiveFailures > 0 && lastSuccessAt > lastFailureAt
                    || (successes == 0) != (lastSuccessAt == -1) || (failures == 0) != (lastFailureAt == -1)
                    || lastSuccessAt > observedAt || observedAt == -1 && failures == 0
                    || blockedUntil > 0 && (lastFailureAt < 0 || consecutiveFailures == 0
                    || blockedUntil != addTime(lastFailureAt, consecutiveFailures * ROUTE_COOLDOWN)))
                throw new IllegalArgumentException("Invalid firsthand resource evidence");
        }
    }

    public record State(String ownerId, long lastTick, List<Sighting> sightings) {
        public State {
            owner(ownerId); time(lastTick); sightings = List.copyOf(sightings);
            if (sightings.size() > CAPACITY)
                throw new IllegalArgumentException("Resource memory capacity exceeded");
            var keys = new HashSet<String>();
            Sighting previous = null;
            for (Sighting sighting : sightings) {
                if (lastEvidence(sighting) > lastTick || sighting.blockedUntil() > addTime(lastTick, MAX_ROUTE_COOLDOWN)
                        || !keys.add(key(sighting.kind(), sighting.cell()))
                        || previous != null && RETENTION_ORDER.compare(previous, sighting) >= 0)
                    throw new IllegalArgumentException("Unordered, duplicate or future resource memory");
                previous = sighting;
            }
        }
    }

    public static State empty(String ownerId) { return new State(ownerId, 0, List.of()); }

    public static void validate(State state, String ownerId, long tick) {
        Objects.requireNonNull(state); owner(ownerId); time(tick);
        if (!state.ownerId().equals(ownerId) || state.lastTick() > tick)
            throw new IllegalArgumentException("Resource experience belongs to another resident or future tick");
    }

    /** Exact persisted shape is checked before Gson may silently supply missing primitive defaults. */
    public static void validateJson(JsonObject json, String ownerId, long tick) {
        read(json, ownerId, tick);
    }

    public static JsonObject json(State state) { return JSON.toJsonTree(Objects.requireNonNull(state)).getAsJsonObject(); }

    public static State read(JsonObject json, String ownerId, long tick) {
        Objects.requireNonNull(json);
        if (!json.has("sightings") || !json.get("sightings").isJsonArray()
                || json.getAsJsonArray("sightings").size() > CAPACITY)
            throw new IllegalArgumentException("Invalid bounded resource memory JSON");
        State state = JSON.fromJson(json, State.class);
        if (!JSON.toJsonTree(state).equals(json))
            throw new IllegalArgumentException("Unknown, missing or coerced resource memory field");
        validate(state, ownerId, tick);
        return state;
    }

    /** Called only for an actually inspected loaded cell; a distant index entry cannot become personal knowledge. */
    public static State observeNearby(State state, Kind kind, Cell cell, Cell observer, long tick, boolean present) {
        requireTime(state, tick); Objects.requireNonNull(kind); Objects.requireNonNull(cell); Objects.requireNonNull(observer);
        if (cell.distanceSquared(observer) > OBSERVATION_RADIUS * OBSERVATION_RADIUS) return state;
        Sighting previous = find(state, kind, cell);
        return put(state, new Sighting(kind, cell, observer, tick, present,
                previous == null ? 0 : previous.blockedUntil(), previous == null ? 0 : previous.successes(),
                previous == null ? 0 : previous.failures(), previous == null ? -1 : previous.lastSuccessAt(),
                previous == null ? -1 : previous.lastFailureAt(), previous == null ? 0 : previous.consecutiveFailures()), tick);
    }

    /** Include this result in the same WAL after-state as the real harvest; use the planned post-transaction block state. */
    public static State harvested(State state, Kind kind, Cell cell, Cell observer, long tick, boolean stillPresent) {
        requireTime(state, tick); Objects.requireNonNull(kind); Objects.requireNonNull(cell); Objects.requireNonNull(observer);
        if (cell.distanceSquared(observer) > OBSERVATION_RADIUS * OBSERVATION_RADIUS)
            throw new IllegalArgumentException("Resource result was not experienced locally");
        Sighting previous = find(state, kind, cell);
        if (previous != null && previous.lastSuccessAt() == tick) return state;
        return put(state, new Sighting(kind, cell, observer, tick, stillPresent, 0,
                Math.min(MAX_COUNT, previous == null ? 1 : previous.successes() + 1),
                previous == null ? 0 : previous.failures(), tick, previous == null ? -1 : previous.lastFailureAt(), 0), tick);
    }

    /** A denied CPU/path budget is not a failed route. The caller records only an actual completed failed probe. */
    public static State routeFailure(State state, Kind kind, Cell cell, long tick) {
        requireTime(state, tick); Objects.requireNonNull(kind); Objects.requireNonNull(cell);
        Sighting previous = find(state, kind, cell);
        if (previous != null && previous.lastFailureAt() == tick) return state;
        int consecutive = Math.min((int) (MAX_ROUTE_COOLDOWN / ROUTE_COOLDOWN),
                previous == null ? 1 : previous.consecutiveFailures() + 1);
        return put(state, new Sighting(kind, cell, previous == null ? null : previous.observedFrom(),
                previous == null ? -1 : previous.observedAt(), previous != null && previous.present(),
                addTime(tick, consecutive * ROUTE_COOLDOWN), previous == null ? 0 : previous.successes(),
                Math.min(MAX_COUNT, previous == null ? 1 : previous.failures() + 1),
                previous == null ? -1 : previous.lastSuccessAt(), tick, consecutive), tick);
    }

    public static boolean blocked(State state, Kind kind, Cell cell, long tick) {
        requireTime(state, tick); Objects.requireNonNull(kind); Objects.requireNonNull(cell);
        Sighting sighting = find(state, kind, cell);
        return sighting != null && tick < sighting.blockedUntil();
    }

    /** Lower scores are preferred; unfamiliar resources remain eligible for the current shared-survey planner. */
    public static int priority(State state, Kind kind, Cell cell, long tick) {
        requireTime(state, tick); Objects.requireNonNull(kind); Objects.requireNonNull(cell);
        Sighting sighting = find(state, kind, cell);
        if (sighting == null) return 0;
        if (tick < sighting.blockedUntil()) return 2;
        if (sighting.observedAt() < 0 || tick - sighting.observedAt() > MAX_AGE) return 0;
        if (!sighting.present()) return 1;
        return sighting.lastSuccessAt() >= 0 && tick - sighting.lastSuccessAt() <= MAX_AGE ? -1 : 0;
    }

    private static State put(State state, Sighting updated, long tick) {
        var sightings = new ArrayList<>(state.sightings());
        sightings.removeIf(sighting -> sighting.kind() == updated.kind() && sighting.cell().equals(updated.cell()));
        sightings.add(updated); sightings.sort(RETENTION_ORDER);
        while (sightings.size() > CAPACITY) sightings.removeFirst();
        return new State(state.ownerId(), tick, sightings);
    }

    private static Sighting find(State state, Kind kind, Cell cell) {
        for (Sighting sighting : state.sightings())
            if (sighting.kind() == kind && sighting.cell().equals(cell)) return sighting;
        return null;
    }

    private static String key(Kind kind, Cell cell) { return kind.name() + ":" + cell.x() + ":" + cell.y() + ":" + cell.z(); }
    private static long lastEvidence(Sighting sighting) {
        return Math.max(sighting.observedAt(), Math.max(sighting.lastSuccessAt(), sighting.lastFailureAt()));
    }
    private static void requireTime(State state, long tick) {
        Objects.requireNonNull(state); time(tick);
        if (tick < state.lastTick()) throw new IllegalArgumentException("Resource experience clock reversal");
    }
    private static void time(long tick) {
        if (tick < 0 || tick > MAX_TICK) throw new IllegalArgumentException("Invalid resource experience tick");
    }
    private static void optionalTime(long tick) {
        if (tick != -1) time(tick);
    }
    private static long addTime(long tick, long delta) { return tick > MAX_TICK - delta ? MAX_TICK : tick + delta; }
    private static int owner(String id) {
        if (id == null || !id.matches("resident-([1-9]|[12][0-9]|3[0-2])"))
            throw new IllegalArgumentException("Invalid resource experience owner");
        return Integer.parseInt(id.substring("resident-".length()));
    }
}
