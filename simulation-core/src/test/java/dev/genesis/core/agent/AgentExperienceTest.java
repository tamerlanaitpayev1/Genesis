package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.agent.AgentExperience.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentExperienceTest {
    private static final Position HOME = new Position(0, 64, 0);
    private static final Needs NEEDS = new Needs(20, 30, 40, 100);

    private static Body body(long tick) { return new Body(tick, HOME, NEEDS, Map.of()); }
    private static Body dead(long tick) { return new Body(tick, HOME, new Needs(20, 30, 40, 0), Map.of()); }

    private static Observation view(String owner, long tick, long sequence, List<SeenBlock> blocks) {
        return new Observation("issued-token-" + sequence, owner, tick, sequence, HOME, NEEDS, Map.of(), blocks, "IDLE");
    }

    private static State pending(String owner, long tick, long sequence) {
        Observation view = view(owner, tick, sequence, List.of());
        return begin(empty(owner), view, new Intent(view.token(), sequence, Kind.WAIT, null), "test-controller", body(tick));
    }

    private static Episode completed(long sequence, long acceptedTick, long endedTick) {
        return finish(pending("r", acceptedTick, sequence), sequence, body(endedTick), "COMPLETED").episodes().getFirst();
    }

    @Test
    void acceptanceRetainsTheSelectedObservedTargetBeforeOtherBoundedContext() {
        List<SeenBlock> cells = new ArrayList<>();
        for (int i = 0; i < MAX_BLOCKS; i++)
            cells.add(new SeenBlock(new Position(i, 64, 0), i == 63 ? "minecraft:oak_log" : "minecraft:air"));
        Observation view = view("r", 10, 1, cells);
        Intent intent = new Intent(view.token(), 1, Kind.HARVEST, cells.getLast().position());
        State memory = begin(empty("r"), view, intent, "model:v1", body(12));
        Episode episode = memory.episodes().getFirst();
        assertEquals(64, episode.before().observedBlockCount());
        assertEquals(8, episode.before().blocks().size());
        assertEquals(cells.getLast(), episode.before().blocks().getFirst());
        assertEquals(cells.subList(0, 7), episode.before().blocks().subList(1, 8));
        assertEquals(10, episode.before().body().tick());
        assertEquals(12, episode.accepted().tick());
        assertEquals(new Action(Kind.HARVEST, cells.getLast().position(), "", 0), episode.action());
        assertEquals("ACCEPTED", episode.result()); assertNull(episode.after());
    }

    @Test
    void completionStoresActualOwnOutcomeWithoutRewritingObservedOrAcceptedState() {
        State pending = pending("r", 10, 1);
        Body outcome = new Body(14, new Position(1, 64, 0), new Needs(21, 32, 43, 77), Map.of("minecraft:oak_log", 1));
        State complete = finish(pending, 1, outcome, "COMPLETED");
        assertEquals(outcome, complete.episodes().getFirst().after());
        assertEquals(body(10), complete.episodes().getFirst().before().body());
        assertEquals(body(10), complete.episodes().getFirst().accepted());
        assertNull(pending.episodes().getFirst().after());
        assertEquals("ACCEPTED", pending.episodes().getFirst().result());
        assertEquals("COMPLETED", complete.episodes().getFirst().result());
    }

    @Test
    void newCommandRequiresExplicitCancellationOfPriorWorkAndKeepsEarlierObservationTime() {
        State prior = pending("r", 1, 1);
        Observation seenWhileWorking = view("r", 2, 2, List.of());
        Intent replacement = new Intent(seenWhileWorking.token(), 2, Kind.REST, null);
        assertThrows(IllegalArgumentException.class, () -> begin(prior, seenWhileWorking, replacement, "next", body(3)));
        State cancelled = finish(prior, 1, body(3), "CANCELLED");
        State replaced = begin(cancelled, seenWhileWorking, replacement, "next", body(3));
        assertEquals("CANCELLED", replaced.episodes().getFirst().result());
        assertEquals(2, replaced.episodes().getLast().before().body().tick());
        assertEquals(3, replaced.episodes().getLast().accepted().tick());
        assertEquals("ACCEPTED", replaced.episodes().getLast().result());
    }

    @Test
    void peopleHaveIndependentHistoriesAndCannotAdoptAnotherPersonsObservation() {
        State first = pending("first", 1, 1);
        State second = empty("second");
        State deadFirst = finish(first, 1, dead(2), "DIED");
        assertTrue(second.episodes().isEmpty());
        assertEquals("first", deadFirst.ownerId());
        Observation foreign = view("first", 3, 2, List.of());
        assertThrows(IllegalArgumentException.class, () -> begin(second, foreign,
                new Intent(foreign.token(), 2, Kind.WAIT, null), "model", body(3)));
        assertThrows(IllegalArgumentException.class, () -> validate(deadFirst, "second", 2, 1));
    }

    @Test
    void originalCollectionsAndReturnedViewsCannotRewriteExperience() {
        Map<String, Integer> cargo = new HashMap<>(Map.of("minecraft:oak_log", 2));
        Map<String, String> properties = new HashMap<>(Map.of("axis", "y"));
        SeenBlock log = new SeenBlock(HOME, "minecraft:oak_log", properties);
        List<SeenBlock> blocks = new ArrayList<>(List.of(log));
        Body body = new Body(0, HOME, NEEDS, cargo);
        Scene scene = new Scene(body, blocks, 1);
        Episode episode = new Episode(1, "model", scene, new Action(Kind.WAIT, null, "", 0), body, null, "ACCEPTED");
        List<Episode> episodes = new ArrayList<>(List.of(episode));
        State memory = new State("r", episodes);
        cargo.clear(); properties.clear(); blocks.clear(); episodes.clear();
        assertEquals(Map.of("minecraft:oak_log", 2), memory.episodes().getFirst().before().body().cargo());
        assertEquals(Map.of("axis", "y"), memory.episodes().getFirst().before().blocks().getFirst().properties());
        assertThrows(UnsupportedOperationException.class, () -> memory.episodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> scene.blocks().clear());
        assertThrows(UnsupportedOperationException.class, () -> body.cargo().clear());
    }

    @Test
    void retainedPastContainsNoDispatchLeaseOrRecursiveObservation() {
        for (Class<?> record : List.of(State.class, Episode.class, Body.class, Scene.class, Action.class)) {
            assertTrue(record.isRecord());
            for (var component : record.getRecordComponents()) {
                assertNotEquals("token", component.getName());
                assertNotEquals(Intent.class, component.getType());
                assertNotEquals(Observation.class, component.getType());
            }
        }
        Observation view = view("r", 0, 1, List.of());
        State memory = begin(empty("r"), view, new Intent(view.token(), 1, Kind.WAIT, null), "model", body(0));
        assertFalse(memory.toString().contains(view.token()));
    }

    @Test
    void issuedTokenSequenceAndObservedTargetMustMatchEvenWhenStorageHasNoAuthority() {
        Observation view = view("r", 0, 1, List.of());
        State empty = empty("r");
        assertThrows(IllegalArgumentException.class, () -> begin(empty, view, new Intent("another", 1, Kind.WAIT, null), "m", body(0)));
        assertThrows(IllegalArgumentException.class, () -> begin(empty, view, new Intent(view.token(), 2, Kind.WAIT, null), "m", body(0)));
        assertThrows(IllegalArgumentException.class, () -> begin(empty, view, new Intent(view.token(), 1, Kind.MOVE, HOME), "m", body(0)));
        var duplicate = view("r", 0, 1, List.of(new SeenBlock(HOME, "minecraft:air"), new SeenBlock(HOME, "minecraft:stone")));
        assertThrows(IllegalArgumentException.class, () -> begin(empty, duplicate,
                new Intent(duplicate.token(), 1, Kind.WAIT, null), "m", body(0)));
    }

    @Test
    void boundedRetentionKeepsTheNewestEpisodesWithoutMutatingPreviousStates() {
        State state = empty("r"), earlier = null;
        for (int sequence = 1; sequence <= 12; sequence++) {
            Observation view = view("r", sequence, sequence, List.of());
            state = begin(state, view, new Intent(view.token(), sequence, Kind.WAIT, null), "m", body(sequence));
            state = finish(state, sequence, body(sequence), "COMPLETED");
            if (sequence == 4) earlier = state;
        }
        assertEquals(8, state.episodes().size());
        assertEquals(List.of(5L, 6L, 7L, 8L, 9L, 10L, 11L, 12L), state.episodes().stream().map(Episode::sequence).toList());
        assertEquals(4, earlier.episodes().size()); assertEquals(1, earlier.episodes().getFirst().sequence());
    }

    @Test
    void terminalResultsAreImmutableAndDeathPreventsStartingAnotherLife() {
        State state = pending("r", 1, 1);
        assertSame(state, finish(state, 2, body(2), "COMPLETED"));
        State died = finish(state, 1, dead(2), "DIED");
        assertSame(died, finish(died, 1, body(99), "COMPLETED"));
        assertSame(died, finish(died, 1, dead(99), "DIED"));
        Observation view = view("r", 3, 2, List.of());
        assertThrows(IllegalArgumentException.class, () -> begin(died, view,
                new Intent(view.token(), 2, Kind.WAIT, null), "m", body(3)));
        State empty = empty("r");
        assertSame(empty, finish(empty, 1, body(0), "CANCELLED"));
    }

    @Test
    void storedTimelineCannotContainDuplicatePendingOverlappingOrPosthumousActions() {
        Episode first = completed(1, 0, 5), next = completed(2, 5, 6);
        assertDoesNotThrow(() -> new State("r", List.of(first, next)));
        assertThrows(IllegalArgumentException.class, () -> new State("r", List.of(first, first)));
        assertThrows(IllegalArgumentException.class, () -> new State("r", List.of(next, first)));
        assertThrows(IllegalArgumentException.class, () -> new State("r", List.of(first, completed(2, 4, 6))));
        Episode pending = pending("r", 0, 1).episodes().getFirst();
        assertThrows(IllegalArgumentException.class, () -> new State("r", List.of(pending, next)));
        Episode died = finish(pending("r", 0, 1), 1, dead(1), "DIED").episodes().getFirst();
        assertThrows(IllegalArgumentException.class, () -> new State("r", List.of(died, next)));
        List<Episode> oversized = new ArrayList<>();
        for (int sequence = 1; sequence <= 9; sequence++) oversized.add(completed(sequence, sequence, sequence));
        assertThrows(IllegalArgumentException.class, () -> new State("r", oversized));
    }

    @Test
    void enclosingResidentClockAndSequenceCannotLagBehindStoredExperience() {
        State state = finish(pending("r", 3, 7), 7, body(5), "COMPLETED");
        assertDoesNotThrow(() -> validate(state, "r", 5, 7));
        assertThrows(IllegalArgumentException.class, () -> validate(state, "r", 4, 7));
        assertThrows(IllegalArgumentException.class, () -> validate(state, "r", 5, 6));
        assertThrows(IllegalArgumentException.class, () -> validate(state, "someone-else", 5, 7));
        assertDoesNotThrow(() -> validate(empty("r"), "r", 1000, 700));
        assertThrows(IllegalArgumentException.class, () -> validate(null, "r", 0, 0));
        assertThrows(IllegalArgumentException.class, () -> validate(empty("r"), "r", -1, 0));
        assertThrows(IllegalArgumentException.class, () -> validate(empty("r"), "r", 0, -1));
    }

    @Test
    void stalePendingOrCompletedHistoryCannotBeAttachedToANewerAcceptedAction() {
        State pending = pending("r", 3, 7);
        State completed = finish(pending, 7, body(5), "COMPLETED");
        // Otherwise an executor could finish episode 7 using action 8's result and cargo.
        assertThrows(IllegalArgumentException.class, () -> validate(pending, "r", 5, 8));
        assertThrows(IllegalArgumentException.class, () -> validate(completed, "r", 5, 8));
        assertDoesNotThrow(() -> validate(pending, "r", 5, 7));
        assertDoesNotThrow(() -> validate(completed, "r", 5, 7));
        // A migrated save has no recorded episodes; its actual earlier actions are not invented.
        assertDoesNotThrow(() -> validate(empty("r"), "r", 5, 8));
    }

    @Test
    void resultShapeCannotClaimPrematureCompletionOrDeathOfALivingBody() {
        Episode episode = pending("r", 5, 1).episodes().getFirst();
        for (String result : new String[]{null, "", "NONE", "REJECTED", "accepted"})
            assertThrows(IllegalArgumentException.class, () -> new Episode(1, "m", episode.before(), episode.action(), body(5), null, result));
        assertThrows(IllegalArgumentException.class, () -> new Episode(1, "m", episode.before(), episode.action(), body(5), body(5), "ACCEPTED"));
        assertThrows(IllegalArgumentException.class, () -> new Episode(1, "m", episode.before(), episode.action(), body(5), null, "COMPLETED"));
        assertThrows(IllegalArgumentException.class, () -> finish(pending("r", 5, 1), 1, body(4), "COMPLETED"));
        assertThrows(IllegalArgumentException.class, () -> finish(pending("r", 5, 1), 1, body(6), "DIED"));
        assertThrows(IllegalArgumentException.class, () -> new Episode(1, "m", episode.before(), episode.action(), dead(5), null, "ACCEPTED"));
        assertThrows(IllegalArgumentException.class, () -> new Episode(1, "m", episode.before(), episode.action(), body(4), null, "ACCEPTED"));
        assertThrows(IllegalArgumentException.class, () -> finish(pending("r", 5, 1), 1, body(6), "ACCEPTED"));
    }

    @Test
    void bodyAndContextRejectMissingOversizedDuplicatedOrMiscountedData() {
        assertThrows(IllegalArgumentException.class, () -> new Body(-1, HOME, NEEDS, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Body(0, null, NEEDS, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Body(0, HOME, null, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new Body(0, HOME, NEEDS, null));
        assertThrows(IllegalArgumentException.class, () -> new Body(0, HOME, NEEDS, Map.of("stone", 1)));
        assertThrows(IllegalArgumentException.class, () -> new Body(0, HOME, NEEDS, Map.of("minecraft:stone", 0)));
        Map<String, Integer> cargo = new HashMap<>(); cargo.put("minecraft:stone", null);
        assertThrows(IllegalArgumentException.class, () -> new Body(0, HOME, NEEDS, cargo));
        cargo.clear(); for (int i = 0; i < 65; i++) cargo.put("g:item_" + i, 1);
        assertThrows(IllegalArgumentException.class, () -> new Body(0, HOME, NEEDS, cargo));
        SeenBlock cell = new SeenBlock(HOME, "minecraft:air");
        assertThrows(IllegalArgumentException.class, () -> new Scene(body(0), List.of(cell, cell), 2));
        assertThrows(IllegalArgumentException.class, () -> new Scene(body(0), List.of(cell), 0));
        assertThrows(IllegalArgumentException.class, () -> new Scene(body(0), List.of(), 1));
        assertThrows(IllegalArgumentException.class, () -> new Scene(body(0), List.of(), 65));
        assertThrows(IllegalArgumentException.class, () -> new Scene(body(0), Arrays.asList((SeenBlock) null), 1));
        assertThrows(IllegalArgumentException.class, () -> new State("r", Arrays.asList((Episode) null)));
    }

    @Test
    void controllerAndOwnerNamesUseTheirOwnBoundedDomains() {
        Episode episode = pending("r", 0, 1).episodes().getFirst();
        assertDoesNotThrow(() -> new Episode(1, "a".repeat(MAX_CONTROLLER_ID_LENGTH), episode.before(), episode.action(), body(0), null, "ACCEPTED"));
        for (String invalid : new String[]{null, "", " padded", "space inside", "line\nbreak", "русский", "a".repeat(97)})
            assertThrows(IllegalArgumentException.class, () -> new Episode(1, invalid, episode.before(), episode.action(), body(0), null, "ACCEPTED"));
        assertDoesNotThrow(() -> empty("житель-1"));
        for (String invalid : new String[]{null, "", " padded", "bad\nvalue", "bad\u202evalue", "r".repeat(65)})
            assertThrows(IllegalArgumentException.class, () -> empty(invalid));
    }

    @Test
    void actionHistoryUsesProtocolParameterRulesAndSequenceBoundary() {
        var handCraft = new Action(Kind.CRAFT, null, "minecraft:oak_planks", 1);
        assertNull(handCraft.target()); assertEquals("minecraft:oak_planks", handCraft.resourceId());
        assertThrows(IllegalArgumentException.class, () -> new Action(Kind.MOVE, null, "", 0));
        assertThrows(IllegalArgumentException.class, () -> new Action(Kind.WAIT, HOME, "", 0));
        assertThrows(IllegalArgumentException.class, () -> new Action(Kind.CRAFT, null, "minecraft:oak_planks", 2));
        assertThrows(IllegalArgumentException.class, () -> new Action(Kind.WITHDRAW, HOME, "minecraft:stone", 65));
        Episode episode = pending("r", 0, Long.MAX_VALUE - 1).episodes().getFirst();
        assertEquals(Long.MAX_VALUE - 1, episode.sequence());
        for (long invalid : new long[]{Long.MIN_VALUE, -1, 0, Long.MAX_VALUE})
            assertThrows(IllegalArgumentException.class, () -> new Episode(invalid, "m", episode.before(), episode.action(), body(0), null, "ACCEPTED"));
    }
}
