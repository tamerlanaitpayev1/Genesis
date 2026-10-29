package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static dev.genesis.fabric.live.LiveResourceMemory.*;
import static org.junit.jupiter.api.Assertions.*;

class LiveResourceMemoryTest {
    private static final Cell ACTOR = new Cell(0, 64, 0);
    private static final Cell BUSH = new Cell(2, 64, 0);

    @Test void distantSharedIndexEntryCannotBecomeFirsthandKnowledgeOrAffectAnotherResident() {
        State first = empty("resident-1"), second = empty("resident-2");
        assertSame(first, observeNearby(first, Kind.BERRIES, new Cell(9, 64, 0), ACTOR, 10, true));
        State observed = observeNearby(first, Kind.BERRIES, BUSH, ACTOR, 10, true);
        assertEquals(1, observed.sightings().size());
        assertEquals(ACTOR, observed.sightings().getFirst().observedFrom());
        assertTrue(first.sightings().isEmpty()); assertTrue(second.sightings().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> validate(observed, second.ownerId(), 10));
    }

    @Test void successfulSourceChangesOrderingButUnknownSourcesRemainEligible() {
        Cell unknown = new Cell(1, 64, 0);
        State memory = harvested(empty("resident-1"), Kind.BERRIES, BUSH, ACTOR, 10, true);
        List<Cell> candidates = new ArrayList<>(List.of(unknown, BUSH));
        candidates.sort(Comparator.comparingInt(cell -> priority(memory, Kind.BERRIES, cell, 20)));
        assertEquals(List.of(BUSH, unknown), candidates);
        assertEquals(-1, priority(memory, Kind.BERRIES, BUSH, 20));
        assertEquals(0, priority(memory, Kind.BERRIES, unknown, 20));
        assertFalse(blocked(memory, Kind.BERRIES, unknown, 20));
        assertEquals(0, priority(empty("resident-2"), Kind.BERRIES, BUSH, 20));
    }

    @Test void depletedSourceLosesPreferenceAndMayRegrowWithoutPermanentBlacklist() {
        State success = harvested(empty("resident-1"), Kind.WHEAT, BUSH, ACTOR, 10, false);
        assertEquals(1, priority(success, Kind.WHEAT, BUSH, 11));
        assertFalse(blocked(success, Kind.WHEAT, BUSH, 11));
        assertEquals(0, priority(success, Kind.WHEAT, BUSH, 11 + MAX_AGE));
        State regrown = observeNearby(success, Kind.WHEAT, BUSH, ACTOR, 20, true);
        assertEquals(-1, priority(regrown, Kind.WHEAT, BUSH, 20));
        assertEquals(0, priority(regrown, Kind.WHEAT, BUSH, 21 + MAX_AGE));
    }

    @Test void ownFailedRouteIsRememberedWithoutInventingAResourceSighting() {
        Cell distant = new Cell(24, 64, 0);
        State failure = routeFailure(empty("resident-1"), Kind.WATER, distant, 10);
        Sighting record = failure.sightings().getFirst();
        assertEquals(-1, record.observedAt()); assertNull(record.observedFrom()); assertFalse(record.present());
        assertEquals(2, priority(failure, Kind.WATER, distant, 11));
        assertTrue(blocked(failure, Kind.WATER, distant, 209));
        assertFalse(blocked(failure, Kind.WATER, distant, 210));
        assertEquals(0, priority(failure, Kind.WATER, distant, 210));
        assertFalse(blocked(empty("resident-2"), Kind.WATER, distant, 11));
    }

    @Test void repeatFailuresBackOffWithinBoundAndSuccessfulWorkResetsBackoff() {
        State state = empty("resident-1");
        long tick = 10;
        for (int attempt = 1; attempt <= 8; attempt++) {
            state = routeFailure(state, Kind.BERRIES, BUSH, tick);
            assertEquals(tick + Math.min(attempt * ROUTE_COOLDOWN, MAX_ROUTE_COOLDOWN),
                    state.sightings().getFirst().blockedUntil());
            tick = state.sightings().getFirst().blockedUntil();
        }
        State completed = harvested(state, Kind.BERRIES, BUSH, ACTOR, tick, true);
        assertFalse(blocked(completed, Kind.BERRIES, BUSH, tick));
        assertEquals(0, completed.sightings().getFirst().consecutiveFailures());
        State later = routeFailure(completed, Kind.BERRIES, BUSH, tick + 1);
        assertEquals(tick + 1 + ROUTE_COOLDOWN, later.sightings().getFirst().blockedUntil());
    }

    @Test void duplicatedCallbackAtSameActorTickDoesNotDoubleCountResult() {
        State first = harvested(empty("resident-1"), Kind.BERRIES, BUSH, ACTOR, 10, true);
        assertSame(first, harvested(first, Kind.BERRIES, BUSH, ACTOR, 10, true));
        State failed = routeFailure(first, Kind.BERRIES, BUSH, 11);
        assertSame(failed, routeFailure(failed, Kind.BERRIES, BUSH, 11));
        assertEquals(1, failed.sightings().getFirst().successes());
        assertEquals(1, failed.sightings().getFirst().failures());
    }

    @Test void cellKindsRemainDistinctAndWaterloggedResourceCanRetainBothObservations() {
        State state = observeNearby(empty("resident-1"), Kind.WATER, BUSH, ACTOR, 10, true);
        state = observeNearby(state, Kind.OAK_LEAVES, BUSH, ACTOR, 10, true);
        state = routeFailure(state, Kind.OAK_LEAVES, BUSH, 11);
        assertEquals(2, state.sightings().size());
        assertTrue(blocked(state, Kind.OAK_LEAVES, BUSH, 11));
        assertFalse(blocked(state, Kind.WATER, BUSH, 11));
    }

    @Test void memoryCapacityIsBoundedAndEvictionIsDeterministic() {
        State state = empty("resident-1");
        for (int i = 0; i < CAPACITY + 6; i++) {
            Cell cell = new Cell(i, 64, 0);
            state = observeNearby(state, Kind.MINERAL, cell, cell, i, true);
        }
        assertEquals(CAPACITY, state.sightings().size());
        assertEquals(new Cell(6, 64, 0), state.sightings().getFirst().cell());
        assertEquals(new Cell(CAPACITY + 5, 64, 0), state.sightings().getLast().cell());
        assertThrows(UnsupportedOperationException.class, () -> empty("resident-1").sightings().clear());
    }

    @Test void saveLoadContinuationHasSamePrioritiesCooldownsAndStateAsUninterruptedRun() {
        State original = harvested(empty("resident-1"), Kind.BERRIES, BUSH, ACTOR, 10, true);
        original = routeFailure(original, Kind.BERRIES, BUSH, 11);
        State restored = read(json(original), "resident-1", 11);
        assertEquals(original, restored);
        for (long tick : new long[]{12, 210, 211, 12_012}) {
            assertEquals(priority(original, Kind.BERRIES, BUSH, tick), priority(restored, Kind.BERRIES, BUSH, tick));
            assertEquals(blocked(original, Kind.BERRIES, BUSH, tick), blocked(restored, Kind.BERRIES, BUSH, tick));
        }
        assertEquals(harvested(original, Kind.BERRIES, BUSH, ACTOR, 300, true),
                harvested(restored, Kind.BERRIES, BUSH, ACTOR, 300, true));
    }

    @Test void jsonRejectsMissingUnknownCoercedDuplicateAndFutureEvidence() {
        State state = observeNearby(empty("resident-1"), Kind.BERRIES, BUSH, ACTOR, 10, true);
        JsonObject missing = json(state); missing.remove("lastTick");
        JsonObject extra = json(state); extra.addProperty("sharedKnowledge", true);
        JsonObject coerced = json(state); coerced.addProperty("lastTick", "10");
        JsonObject duplicate = json(state);
        duplicate.getAsJsonArray("sightings").add(duplicate.getAsJsonArray("sightings").get(0).deepCopy());
        JsonObject erasedCooldown = json(routeFailure(state, Kind.BERRIES, BUSH, 10));
        erasedCooldown.getAsJsonArray("sightings").get(0).getAsJsonObject().addProperty("blockedUntil", 0);
        for (JsonObject invalid : List.of(missing, extra, coerced, duplicate, erasedCooldown))
            assertThrows(RuntimeException.class, () -> validateJson(invalid, "resident-1", 10));
        assertThrows(IllegalArgumentException.class, () -> validateJson(json(state), "resident-1", 9));
        assertThrows(IllegalArgumentException.class, () -> validateJson(json(state), "resident-2", 10));
    }

    @Test void clocksAndFabricatedRemoteSuccessAreRejected() {
        State state = observeNearby(empty("resident-1"), Kind.BERRIES, BUSH, ACTOR, 10, true);
        assertThrows(IllegalArgumentException.class, () -> routeFailure(state, Kind.BERRIES, BUSH, 9));
        assertThrows(IllegalArgumentException.class,
                () -> harvested(state, Kind.BERRIES, new Cell(9, 64, 0), ACTOR, 11, true));
        assertThrows(IllegalArgumentException.class, () -> empty("resident-33"));
        assertThrows(IllegalArgumentException.class, () -> new Cell(30_000_000, 64, 0));
    }

    @Test void veryOldSaveTicksRemainCompatibleAndCooldownSaturatesWithoutOverflow() {
        validate(empty("resident-1"), "resident-1", Long.MAX_VALUE);
        State previous = harvested(empty("resident-1"), Kind.BERRIES, BUSH, ACTOR, Long.MAX_VALUE - 100, true);
        State failed = routeFailure(previous, Kind.BERRIES, BUSH, Long.MAX_VALUE - 10);
        assertEquals(Long.MAX_VALUE, failed.sightings().getFirst().blockedUntil());
        assertTrue(blocked(failed, Kind.BERRIES, BUSH, Long.MAX_VALUE - 1));
        assertFalse(blocked(failed, Kind.BERRIES, BUSH, Long.MAX_VALUE));
        assertEquals(-1, priority(failed, Kind.BERRIES, BUSH, Long.MAX_VALUE));
        assertEquals(failed, read(json(failed), "resident-1", Long.MAX_VALUE));
    }
}
