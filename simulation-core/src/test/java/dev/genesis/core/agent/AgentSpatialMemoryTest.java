package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.agent.AgentSpatialMemory.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentSpatialMemoryTest {
    private static final String OWNER = "resident-1";
    private static final Position START = new Position(0, 64, 0), TARGET = new Position(10, 64, 0);
    private static final Needs ALIVE = new Needs(10, 20, 30, 100);

    @Test
    void actualAfterPositionIsTheOnlySpatialFactNotTargetSceneOrInferredRoute() {
        Position actual = new Position(3, 64, 0);
        var initial = empty(OWNER);
        var result = resolve(initial, history(completed(1, 4, actual)), 4, 1);
        assertEquals(List.of(new Cell(actual, 4, 1)), result.cells());
        assertEquals(1, result.lastProcessedSequence());
        assertEquals(List.of(), initial.cells());
        assertFalse(result.dead());
        assertFalse(result.cells().stream().anyMatch(cell -> cell.position().equals(TARGET) || cell.position().equals(START)));
    }

    @Test
    void cancellationRecordsTheRealEndpointAndWaitingObservationsHaveExplicitBoundedCounts() {
        var cancelled = outcome(1, 2, START, "CANCELLED", ALIVE);
        var first = resolve(empty(OWNER), history(cancelled), 2, 1);
        var waited = new AgentExperience.Episode(2, "fixture-v3", scene(3),
                new AgentExperience.Action(Kind.WAIT, null, "", 0), body(3, START, ALIVE), body(3, START, ALIVE), "COMPLETED");
        var second = resolve(first, history(cancelled, waited), 3, 2);
        assertEquals(List.of(new Cell(START, 3, 2)), second.cells());
        assertEquals(2, second.lastProcessedSequence());
    }

    @Test
    void pendingDoesNotConsumeWatermarkAndItsLaterCompletionStillResolves() {
        var terminal = completed(8, 10, START);
        var pending = pending(9, 11);
        var migrated = empty(OWNER, 8);
        var accepted = history(terminal, pending);
        assertSame(migrated, resolve(migrated, accepted, 11, 9));
        var finished = AgentExperience.finish(accepted, 9, body(12, TARGET, ALIVE), "COMPLETED");
        var result = resolve(migrated, finished, 12, 9);
        assertEquals(List.of(new Cell(TARGET, 12, 1)), result.cells());
        assertEquals(9, result.lastProcessedSequence());
    }

    @Test
    void migrationWatermarkSkipsRetainedOldTerminalHistoryWithoutInventingVisits() {
        var migrated = empty(OWNER, 12);
        assertSame(migrated, resolve(migrated, history(completed(11, 11, START), completed(12, 12, TARGET)), 20, 12));
        var fresh = resolve(migrated, history(completed(12, 12, TARGET), completed(13, 21, START)), 21, 13);
        assertEquals(List.of(new Cell(START, 21, 1)), fresh.cells());
    }

    @Test
    void multipleOwnCompletionsAreConsumedInSequenceAndAnAcceptedTailRemainsPending() {
        var experience = history(completed(1, 1, START), completed(2, 2, TARGET), pending(3, 3));
        var resolved = resolve(empty(OWNER), experience, 3, 3);
        assertEquals(2, resolved.lastProcessedSequence());
        assertEquals(List.of(new Cell(START, 1, 1), new Cell(TARGET, 2, 1)), resolved.cells());
        assertSame(resolved, resolve(resolved, experience, 3, 3));
    }

    @Test
    void duplicateSnapshotsAndReconstructedStateDoNotDoubleCount() {
        var experience = history(completed(4, 9, START));
        var once = resolve(empty(OWNER, 3), experience, 9, 4);
        assertSame(once, resolve(once, experience, 20, 4));
        var reconstructed = new State(once.ownerId(), once.lastProcessedSequence(), once.dead(), new ArrayList<>(once.cells()));
        assertSame(reconstructed, resolve(reconstructed, experience, 20, 4));
        assertEquals(once, reconstructed);
    }

    @Test
    void ownerMismatchCannotImportAnotherResidentsPhysicalHistory() {
        var memory = new State(OWNER, 1, false, List.of(new Cell(START, 1, 1)));
        var foreign = new AgentExperience.State("resident-2", List.of(completed(2, 2, TARGET)));
        assertSame(memory, resolve(memory, foreign, 2, 2));
        assertThrows(IllegalArgumentException.class, () -> validate(memory, "resident-2", 2, 2));
    }

    @Test
    void backdatedNewSequenceIsIgnoredWithoutBlockingALaterValidCompletion() {
        var memory = new State(OWNER, 8, false, List.of(new Cell(START, 20, 1)));
        var late = completed(9, 15, TARGET);
        assertSame(memory, resolve(memory, history(late), 30, 9));
        Position next = new Position(4, 65, 2);
        var result = resolve(memory, history(late, completed(10, 25, next)), 30, 10);
        assertEquals(10, result.lastProcessedSequence());
        assertEquals(List.of(new Cell(START, 20, 1), new Cell(next, 25, 1)), result.cells());
    }

    @Test
    void futureBodiesAndStaleEnclosingClocksOrSequencesAreRejected() {
        var memory = new State(OWNER, 8, false, List.of(new Cell(START, 20, 1)));
        assertThrows(IllegalArgumentException.class, () -> validate(memory, OWNER, 19, 8));
        assertThrows(IllegalArgumentException.class, () -> validate(memory, OWNER, 20, 7));
        assertThrows(IllegalArgumentException.class, () -> resolve(memory, history(completed(9, 31, TARGET)), 30, 9));
        assertThrows(IllegalArgumentException.class, () -> resolve(memory, history(completed(9, 21, TARGET)), 30, 10));
        assertThrows(IllegalArgumentException.class, () -> resolve(memory, history(completed(7, 21, TARGET)), 30, 7));
    }

    @Test
    void visitCountsSaturateAndMaximumLongClockAndSequenceDoNotOverflow() {
        var memory = new State(OWNER, 254, false, List.of(new Cell(START, 1, 254)));
        memory = resolve(memory, history(completed(255, 2, START)), 2, 255);
        assertEquals(new Cell(START, 2, 255), memory.cells().getFirst());
        memory = resolve(memory, history(completed(256, 3, START)), 3, 256);
        assertEquals(new Cell(START, 3, 255), memory.cells().getFirst());
        var nearLimit = new State(OWNER, Long.MAX_VALUE - 2, false, memory.cells());
        var result = resolve(nearLimit, history(completed(Long.MAX_VALUE - 1, Long.MAX_VALUE, START)), Long.MAX_VALUE, Long.MAX_VALUE - 1);
        assertEquals(Long.MAX_VALUE - 1, result.lastProcessedSequence());
        assertEquals(new Cell(START, Long.MAX_VALUE, 255), result.cells().getFirst());
        assertThrows(IllegalArgumentException.class, () -> empty(OWNER, Long.MAX_VALUE));
    }

    @Test
    void sixtyFifthCellEvictsOldestTickRatherThanAChosenDirectionOrInputOrder() {
        var cells = new ArrayList<Cell>();
        for (int x = 0; x < MAX_CELLS; x++) cells.add(new Cell(new Position(x, 64, 0), x == 40 ? 2 : 5, 1));
        Collections.reverse(cells);
        var memory = new State(OWNER, 64, false, cells);
        var result = resolve(memory, history(completed(65, 6, new Position(64, 64, 0))), 6, 65);
        assertEquals(MAX_CELLS, result.cells().size());
        assertFalse(result.cells().stream().anyMatch(cell -> cell.position().x() == 40));
        assertTrue(result.cells().stream().anyMatch(cell -> cell.position().x() == 0));
        assertTrue(result.cells().stream().anyMatch(cell -> cell.position().x() == 64));
        assertEquals(MAX_CELLS, memory.cells().size());
    }

    @Test
    void equalTickEvictionUsesDeterministicXThenYThenZIncludingTheNewCandidate() {
        var cells = new ArrayList<Cell>();
        cells.add(new Cell(new Position(-30_000_000, -2048, -30_000_000), 5, 1));
        cells.add(new Cell(new Position(-30_000_000, -2048, 29_999_999), 5, 1));
        cells.add(new Cell(new Position(-30_000_000, 2047, -30_000_000), 5, 1));
        for (int x = 0; x < 61; x++) cells.add(new Cell(new Position(x, 64, 0), 5, 1));
        var memory = new State(OWNER, 64, false, cells);
        var result = resolve(memory, history(completed(65, 5, TARGET)), 5, 65);
        // TARGET was already present: refreshing it is not a 65th unique cell.
        assertEquals(new Cell(TARGET, 5, 2), result.cells().stream().filter(cell -> cell.position().equals(TARGET)).findFirst().orElseThrow());
        var addition = resolve(memory, history(completed(65, 5, new Position(61, 64, 0))), 5, 65);
        assertFalse(addition.cells().contains(cells.getFirst()));
        assertTrue(addition.cells().contains(cells.get(1)) && addition.cells().contains(cells.get(2)));
        var immediateEviction = resolve(addition, history(completed(66, 5, cells.getFirst().position())), 5, 66);
        assertEquals(addition.cells(), immediateEviction.cells());
        assertEquals(66, immediateEviction.lastProcessedSequence());
    }

    @Test
    void deathSealsWithoutCorpseLocationOrPostmortemHistoryBackfill() {
        var memory = empty(OWNER);
        var history = history(completed(1, 1, START), outcome(2, 2, TARGET, "DIED", new Needs(10, 20, 30, 0)));
        var sealed = resolve(memory, history, 2, 2);
        assertTrue(sealed.dead());
        assertEquals(2, sealed.lastProcessedSequence());
        assertTrue(sealed.cells().isEmpty());
        assertSame(sealed, resolve(sealed, history(completed(3, 3, TARGET)), 3, 3));
        assertSame(sealed, terminate(sealed));
    }

    @Test
    void independentDeathAndZeroHealthPaidOutcomeBothPreventLateUpdates() {
        var memory = new State(OWNER, 1, false, List.of(new Cell(START, 1, 1)));
        var independentlyDead = terminate(memory);
        assertEquals(memory.cells(), independentlyDead.cells());
        assertEquals(1, independentlyDead.lastProcessedSequence());
        assertSame(independentlyDead, resolve(independentlyDead, history(completed(2, 2, TARGET)), 2, 2));
        var paidDeath = resolve(memory, history(outcome(2, 2, TARGET, "COMPLETED", new Needs(10, 20, 30, 0))), 2, 2);
        assertTrue(paidDeath.dead());
        assertEquals(memory.cells(), paidDeath.cells());
        assertEquals(2, paidDeath.lastProcessedSequence());
    }

    @Test
    void paidDeathCannotBeBypassedByALaterPurportedLivingCompletion() {
        var memory = new State(OWNER, 1, false, List.of(new Cell(START, 1, 1)));
        var paidDeath = outcome(2, 2, TARGET, "COMPLETED", new Needs(10, 20, 30, 0));
        // The general experience record permits COMPLETED with a zero-health paid after-state.
        // Spatial memory must still seal even if a later supplied episode purports to be alive.
        var result = resolve(memory, history(paidDeath, completed(3, 3, TARGET)), 3, 3);
        assertTrue(result.dead());
        assertEquals(2, result.lastProcessedSequence());
        assertEquals(memory.cells(), result.cells());
    }

    @Test
    void cellStorageIsDefensiveUniqueCanonicalAndBounded() {
        var input = new ArrayList<>(List.of(new Cell(TARGET, 2, 1), new Cell(START, 1, 1)));
        var memory = new State(OWNER, 2, false, input);
        input.clear();
        assertEquals(List.of(new Cell(START, 1, 1), new Cell(TARGET, 2, 1)), memory.cells());
        assertThrows(UnsupportedOperationException.class, () -> memory.cells().clear());
        assertThrows(IllegalArgumentException.class, () -> new State(OWNER, 2, false, List.of(new Cell(START, 1, 1), new Cell(START, 2, 1))));
        assertThrows(IllegalArgumentException.class, () -> new State(OWNER, 0, false, List.of(new Cell(START, 0, 1))));
        assertThrows(IllegalArgumentException.class, () -> new State(OWNER, 1, false, List.of(new Cell(START, 0, 2))));
        var excess = new ArrayList<Cell>();
        for (int x = 0; x <= MAX_CELLS; x++) excess.add(new Cell(new Position(x, 64, 0), 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new State(OWNER, 65, false, excess));
    }

    @Test
    void invalidOwnersNullsCountersAndEnclosingBoundsCannotCreateMemory() {
        assertThrows(IllegalArgumentException.class, () -> empty(null));
        assertThrows(IllegalArgumentException.class, () -> empty(""));
        assertThrows(IllegalArgumentException.class, () -> empty("x".repeat(MAX_RESIDENT_ID_LENGTH + 1)));
        assertThrows(IllegalArgumentException.class, () -> empty(OWNER, -1));
        assertThrows(IllegalArgumentException.class, () -> new State(OWNER, 0, false, null));
        var nullCell = new ArrayList<Cell>(); nullCell.add(null);
        assertThrows(IllegalArgumentException.class, () -> new State(OWNER, 1, false, nullCell));
        assertThrows(IllegalArgumentException.class, () -> new Cell(null, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new Cell(START, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> new Cell(START, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new Cell(START, 0, MAX_VISITS + 1));
        assertThrows(IllegalArgumentException.class, () -> validate(empty(OWNER), OWNER, -1, 0));
        assertThrows(IllegalArgumentException.class, () -> validate(empty(OWNER), OWNER, 0, Long.MAX_VALUE));
    }

    private static AgentExperience.Body body(long tick, Position position, Needs needs) {
        return new AgentExperience.Body(tick, position, needs, Map.of());
    }

    private static AgentExperience.Scene scene(long tick) {
        return new AgentExperience.Scene(body(tick, START, ALIVE),
                List.of(new SeenBlock(TARGET, "minecraft:air"), new SeenBlock(new Position(12, 64, 3), "minecraft:oak_log")), 2);
    }

    private static AgentExperience.Episode completed(long sequence, long tick, Position position) {
        return outcome(sequence, tick, position, "COMPLETED", ALIVE);
    }

    private static AgentExperience.Episode outcome(long sequence, long tick, Position position, String result, Needs needs) {
        return new AgentExperience.Episode(sequence, "fixture-v3", scene(tick),
                new AgentExperience.Action(Kind.MOVE, TARGET, "", 0), body(tick, START, ALIVE), body(tick, position, needs), result);
    }

    private static AgentExperience.Episode pending(long sequence, long tick) {
        return new AgentExperience.Episode(sequence, "fixture-v3", scene(tick),
                new AgentExperience.Action(Kind.MOVE, TARGET, "", 0), body(tick, START, ALIVE), null, "ACCEPTED");
    }

    private static AgentExperience.State history(AgentExperience.Episode... episodes) {
        return new AgentExperience.State(OWNER, List.of(episodes));
    }
}
