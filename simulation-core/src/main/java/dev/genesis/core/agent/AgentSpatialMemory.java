package dev.genesis.core.agent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import static dev.genesis.core.agent.WorldAgentProtocol.Position;

/** Bounded own physical endpoints, not a map, route planner, reward, or action authority. */
public final class AgentSpatialMemory {
    public static final int MAX_CELLS = 64, MAX_VISITS = 255;
    private static final Comparator<Position> POSITION_ORDER = Comparator.comparingInt(Position::x)
            .thenComparingInt(Position::y).thenComparingInt(Position::z);
    private static final Comparator<Cell> CELL_ORDER = Comparator.comparing(Cell::position, POSITION_ORDER);
    private static final Comparator<Cell> EVICTION_ORDER = Comparator.comparingLong(Cell::lastSeenTick)
            .thenComparing(CELL_ORDER);

    private AgentSpatialMemory() { }

    /** Count is the number of fresh terminal-body observations here, saturated at MAX_VISITS. */
    public record Cell(Position position, long lastSeenTick, int visitCount) {
        public Cell {
            require(position != null && lastSeenTick >= 0, "Invalid visited position or tick");
            require(visitCount >= 1 && visitCount <= MAX_VISITS, "Invalid bounded visit count");
        }
    }

    /** Canonical immutable cells plus an accepted-action watermark, independently sealed at death. */
    public record State(String ownerId, long lastProcessedSequence, boolean dead, List<Cell> cells) {
        public State {
            WorldAgentProtocol.boundedText(ownerId, WorldAgentProtocol.MAX_RESIDENT_ID_LENGTH, false, "spatial owner");
            sequence(lastProcessedSequence);
            require(cells != null && cells.size() <= MAX_CELLS, "Missing or excessive visited cells");
            try { cells = List.copyOf(cells); }
            catch (NullPointerException bad) { throw new IllegalArgumentException("Visited cells cannot contain null", bad); }
            require(cells.size() <= MAX_CELLS, "Visited cells grew beyond their bound");
            var positions = new HashSet<Position>();
            int observations = 0; // At most 64 * 255, even for adversarial saved counters.
            for (Cell cell : cells) {
                require(positions.add(cell.position()), "Duplicate visited position");
                observations += cell.visitCount();
            }
            require(observations <= lastProcessedSequence, "Visits exceed processed accepted outcomes");
            var canonical = new ArrayList<>(cells);
            canonical.sort(CELL_ORDER);
            cells = List.copyOf(canonical);
        }
    }

    public static State empty(String ownerId) { return empty(ownerId, 0); }

    /** Migration can start at an existing completed sequence without replaying retained old history. */
    public static State empty(String ownerId, long currentSequence) {
        return new State(ownerId, currentSequence, false, List.of());
    }

    /** Validate against the authoritative enclosing resident; no world or observation is queried. */
    public static void validate(State state, String ownerId, long tick, long lastSequence) {
        require(state != null && state.ownerId().equals(ownerId), "Spatial memory belongs to another resident");
        sequence(lastSequence);
        require(tick >= 0 && state.lastProcessedSequence() <= lastSequence, "Invalid enclosing spatial clock or sequence");
        for (Cell cell : state.cells()) require(cell.lastSeenTick() <= tick, "Spatial memory contains a future body");
    }

    /** Permanent seal; existing observations are retained, and late results cannot restart this life. */
    public static State terminate(State state) {
        require(state != null, "Missing spatial memory");
        return state.dead() ? state : new State(state.ownerId(), state.lastProcessedSequence(), true, state.cells());
    }

    /**
     * Consume only this owner's confirmed living after-bodies beyond the watermark. A pending
     * action consumes no sequence. Rejected intentions never enter AgentExperience.State.
     * Neither requested targets, visible cells, nor presumed intermediate route cells are added.
     * The caller must supply the enclosing current clock/sequence and seal on independent death.
     */
    public static State resolve(State state, AgentExperience.State experience, long tick, long lastSequence) {
        require(state != null && experience != null, "Missing spatial resolution input");
        validate(state, state.ownerId(), tick, lastSequence);
        if (state.dead() || !state.ownerId().equals(experience.ownerId())) return state;
        AgentExperience.validate(experience, state.ownerId(), tick, lastSequence);
        // No postmortem backfill, including older unprocessed bodies in the same retained ring.
        for (var episode : experience.episodes())
            if (episode.after() != null && episode.after().needs().health() == 0)
                return new State(state.ownerId(), Math.max(state.lastProcessedSequence(), episode.sequence()), true, state.cells());
        State resolved = state;
        long latestTick = latestSeenTick(state);
        for (var episode : experience.episodes()) {
            if (episode.sequence() <= resolved.lastProcessedSequence() || episode.after() == null) continue;
            var after = episode.after();
            // A later sequence with backdated physical evidence is not a new visited location.
            if (after.tick() < latestTick || after.needs().health() == 0) continue;
            resolved = record(resolved, episode.sequence(), after);
            latestTick = after.tick();
        }
        return resolved;
    }

    private static State record(State state, long sequence, AgentExperience.Body after) {
        var cells = new ArrayList<>(state.cells());
        int found = -1;
        for (int i = 0; i < cells.size(); i++) if (cells.get(i).position().equals(after.position())) { found = i; break; }
        if (found < 0) cells.add(new Cell(after.position(), after.tick(), 1));
        else cells.set(found, new Cell(after.position(), after.tick(), Math.min(MAX_VISITS, cells.get(found).visitCount() + 1)));
        if (cells.size() > MAX_CELLS) {
            int oldest = 0;
            for (int i = 1; i < cells.size(); i++)
                if (EVICTION_ORDER.compare(cells.get(i), cells.get(oldest)) < 0) oldest = i;
            cells.remove(oldest);
        }
        return new State(state.ownerId(), sequence, false, cells);
    }

    private static long latestSeenTick(State state) {
        long result = -1;
        for (Cell cell : state.cells()) result = Math.max(result, cell.lastSeenTick());
        return result;
    }

    private static void sequence(long value) {
        require(value >= 0 && value < Long.MAX_VALUE, "Invalid spatial accepted-action sequence");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
