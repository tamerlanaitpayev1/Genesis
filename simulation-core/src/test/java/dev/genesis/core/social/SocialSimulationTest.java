package dev.genesis.core.social;

import java.util.ArrayList;
import java.util.List;

import dev.genesis.core.social.PersonalMemory.Kind;
import dev.genesis.core.social.PersonalMemory.Provenance;
import dev.genesis.core.social.SocialInteraction.Outcome;
import dev.genesis.core.social.SocialInteraction.Proposal;
import dev.genesis.core.social.SocialState.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class SocialSimulationTest {
    @Test
    void tenStrangersStartWithEqualNeedsNeutralBeliefsAndNoAssignedRole() {
        SocialState state = SocialSimulation.create(42, 10).state();
        assertEquals(10, state.residents().size());
        for (Resident resident : state.residents()) {
            assertEquals(0.2, resident.hunger());
            assertEquals(0.2, resident.thirst());
            assertEquals(0.1, resident.fatigue());
            assertEquals(1, resident.health());
            assertEquals(Inventory.EMPTY, resident.inventory());
            assertEquals("UNASSIGNED", resident.lastAction());
            assertTrue(resident.memory().entries().isEmpty());
            assertTrue(resident.knownPatches().isEmpty());
            assertTrue(resident.relationships().relationships().isEmpty());
            assertEquals(0.5, resident.beliefs().value(BeliefSystem.Topic.COOPERATION));
        }
    }

    @ParameterizedTest
    @EnumSource(Condition.class)
    void deterministicContinuationIncludesRngPersonalExperienceAndExchangeCounters(Condition condition) {
        SocialSimulation first = SocialSimulation.create(73, 10, condition, true);
        first.advance(137);
        SocialSimulation restored = SocialSimulation.restore(first.state());
        first.advance(500);
        restored.advance(500);
        assertEquals(first.state(), restored.state());
        SocialSimulation fresh = SocialSimulation.create(73, 10, condition, true);
        fresh.advance(637);
        assertEquals(first.state(), fresh.state());
        assertNotEquals(SocialSimulation.create(74, 10, condition, true).state(),
                SocialSimulation.create(73, 10, condition, true).state());
    }

    @Test
    void resourceConservationAndAllBoundedSnapshotsSurviveScarcity() {
        SocialSimulation simulation = SocialSimulation.create(9, 10, Condition.SCARCE, true);
        for (int i = 0; i < 1_500; i++) {
            simulation.tick();
            SocialState state = simulation.state(); // Complete ledger and reference validation.
            assertTrue(state.events().size() <= SocialState.MAX_EVENTS);
            assertTrue(state.residents().stream().allMatch(resident ->
                    resident.memory().entries().size() <= PersonalMemory.CAPACITY
                            && resident.knowledge().claims().size() <= KnowledgeBase.CAPACITY));
            assertDoesNotThrow(() -> SocialSimulation.restore(state));
        }
        SocialState finalState = simulation.state();
        assertTrue(finalState.metrics().gathers() > 0);
        assertTrue(finalState.metrics().consumptions() > 0);
        assertTrue(finalState.metrics().requests() > 0);
        assertTrue(finalState.metrics().refusals() > 0);
    }

    @Test
    void onlyLocallySeenResourcesBecomeKnown() {
        SocialSimulation simulation = fixture(List.of(Inventory.EMPTY, Inventory.EMPTY),
                List.of(new Position(0, 0), new Position(15, 15)));
        simulation.tick();
        for (Resident resident : simulation.state().residents()) {
            assertTrue(resident.knownPatches().isEmpty(), "Remote patches must not leak into observations");
            assertTrue(resident.memory().entries().isEmpty(), "Remote events must not be invented");
        }
    }

    @Test
    void acceptedBarterCommitsBothLegsOnceAcrossRestore() {
        SocialSimulation simulation = fixture(List.of(new Inventory(5, 0), new Inventory(0, 5)),
                List.of(new Position(7, 7), new Position(7, 8)));
        long id = simulation.state().nextInteractionId();
        Proposal trade = new Proposal(id, 0, 1, new Inventory(1, 0), new Inventory(0, 1));
        assertEquals(Outcome.ACCEPTED, simulation.interact(trade));
        assertEquals(new Inventory(4, 1), simulation.state().residents().get(0).inventory());
        assertEquals(new Inventory(1, 4), simulation.state().residents().get(1).inventory());
        SocialState committed = simulation.state();
        SocialSimulation restored = SocialSimulation.restore(committed);
        assertEquals(Outcome.DUPLICATE, restored.interact(trade));
        assertEquals(committed, restored.state());
        assertEquals(1, committed.metrics().trades());
    }

    @Test
    void invalidOrUnfavourableProposalsDoNotChangeEitherInventory() {
        SocialSimulation simulation = fixture(List.of(new Inventory(1, 0), new Inventory(0, 2)),
                List.of(new Position(7, 7), new Position(7, 8)));
        assertEquals(Outcome.REFUSED, simulation.interact(new Proposal(1, 0, 1,
                new Inventory(1, 0), new Inventory(0, 1))));
        assertEquals(new Inventory(1, 0), simulation.state().residents().get(0).inventory());
        assertEquals(new Inventory(0, 2), simulation.state().residents().get(1).inventory());
        assertEquals(Outcome.INVALID, simulation.interact(new Proposal(2, 0, 1,
                new Inventory(2, 0), new Inventory(0, 1))));
        assertEquals(1, simulation.state().metrics().refusals());
        assertEquals(1, simulation.state().metrics().invalidActions());
        assertEquals(0.5, simulation.state().residents().get(0).beliefs().value(BeliefSystem.Topic.COOPERATION));
    }

    @Test
    void distantOrSelfDirectedTransferCannotMutateHoldings() {
        SocialSimulation simulation = fixture(List.of(new Inventory(5, 0), Inventory.EMPTY),
                List.of(new Position(1, 1), new Position(14, 14)));
        assertEquals(Outcome.INVALID, simulation.interact(new Proposal(1, 0, 1,
                new Inventory(1, 0), Inventory.EMPTY)));
        assertEquals(Outcome.INVALID, simulation.interact(new Proposal(2, 0, 0,
                new Inventory(1, 0), Inventory.EMPTY)));
        assertEquals(new Inventory(5, 0), simulation.state().residents().get(0).inventory());
        assertEquals(Inventory.EMPTY, simulation.state().residents().get(1).inventory());
    }

    @Test
    void oversizedOfferIsInvalidBeforeConsentAndDoesNotCorruptSnapshot() {
        SocialSimulation simulation = fixture(List.of(new Inventory(2, 2), new Inventory(5, 3)),
                List.of(new Position(7, 7), new Position(7, 8)));
        assertEquals(Outcome.INVALID, simulation.interact(new Proposal(1, 0, 1,
                new Inventory(0, 1_000_000), new Inventory(1, 0))));
        SocialState state = assertDoesNotThrow(simulation::state);
        assertEquals(new Inventory(2, 2), state.residents().get(0).inventory());
        assertEquals(new Inventory(5, 3), state.residents().get(1).inventory());
        assertEquals(1, state.metrics().invalidActions());
        assertEquals(Outcome.DUPLICATE, SocialSimulation.restore(state).interact(new Proposal(1, 0, 1,
                new Inventory(0, 1_000_000), new Inventory(1, 0))));
    }

    @Test
    void helpChangesOnlyParticipantBeliefsAndStoriesRemainHearsay() {
        SocialSimulation simulation = fixture(List.of(new Inventory(6, 0), Inventory.EMPTY, Inventory.EMPTY),
                List.of(new Position(7, 7), new Position(7, 8), new Position(15, 15)));
        assertEquals(Outcome.ACCEPTED, simulation.interact(new Proposal(1, 0, 1,
                new Inventory(1, 0), Inventory.EMPTY)));
        long eventId = simulation.state().events().getLast().id();
        assertTrue(simulation.state().residents().get(2).memory().entries().isEmpty());
        assertFalse(simulation.relay(0, 2, eventId));
        simulation.tick();
        assertTrue(simulation.state().residents().get(1).beliefs().value(BeliefSystem.Topic.COOPERATION) > 0.5);
        assertEquals(0.5, simulation.state().residents().get(0).beliefs().value(BeliefSystem.Topic.COOPERATION));
        assertEquals(0.5, simulation.state().residents().get(2).beliefs().value(BeliefSystem.Topic.COOPERATION));
        assertTrue(simulation.state().residents().get(1).relationships().get(0).trust() > 0);
    }

    @Test
    void conversationTransmitsProvenanceWithoutGrantingDirectExperience() {
        SocialSimulation simulation = fixture(List.of(new Inventory(6, 0), Inventory.EMPTY, Inventory.EMPTY),
                List.of(new Position(7, 7), new Position(7, 8), new Position(15, 15)));
        simulation.interact(new Proposal(1, 0, 1, new Inventory(1, 0), Inventory.EMPTY));
        SocialState snapshot = simulation.state();
        long giftId = snapshot.events().getLast().id();
        List<Resident> residents = new ArrayList<>(snapshot.residents());
        residents.set(2, withPosition(residents.get(2), new Position(6, 7)));
        simulation = SocialSimulation.restore(copy(snapshot, residents));
        assertTrue(simulation.relay(0, 2, giftId));
        assertFalse(simulation.relay(0, 2, giftId));
        assertEquals(Provenance.HEARSAY, simulation.state().residents().get(2).memory().entries().getFirst().provenance());
        simulation.tick();
        KnowledgeBase.Claim claim = simulation.state().residents().get(2).knowledge().find(giftId).orElseThrow();
        assertFalse(claim.verified());
        assertEquals(0.25, claim.confidence());
        assertEquals(0.5, simulation.state().residents().get(2).beliefs().value(BeliefSystem.Topic.COOPERATION));
    }

    @Test
    void memoryAblationKeepsResourcesAndLocalNavigationButNoSocialExperience() {
        SocialSimulation enabled = SocialSimulation.create(42, 10, Condition.ABUNDANT, true);
        SocialSimulation disabled = SocialSimulation.create(42, 10, Condition.ABUNDANT, false);
        assertEquals(enabled.state().patches(), disabled.state().patches());
        assertEquals(enabled.state().residents(), disabled.state().residents());
        enabled.advance(500);
        disabled.advance(500);
        assertTrue(enabled.state().residents().stream().anyMatch(resident -> !resident.memory().entries().isEmpty()));
        for (Resident resident : disabled.state().residents()) {
            assertEquals(PersonalMemory.empty(resident.id()), resident.memory());
            assertEquals(RelationshipGraph.empty(), resident.relationships());
            assertEquals(BeliefSystem.empty(), resident.beliefs());
            assertFalse(resident.knownPatches().isEmpty());
        }
        assertDoesNotThrow(() -> SocialSimulation.restore(disabled.state()));
    }

    @Test
    void experiencedBarterChangesInitiativeWithoutOverridingTheOtherResidentsConsent() {
        SocialState baseline = fixture(List.of(new Inventory(3, 3), new Inventory(3, 3)),
                List.of(new Position(9, 9), new Position(9, 9))).state();
        List<Resident> neutralResidents = new ArrayList<>(baseline.residents());
        Resident first = neutralResidents.getFirst();
        neutralResidents.set(0, new Resident(first.id(), first.position(), first.hunger(), first.thirst(),
                first.fatigue(), first.health(), first.inventory(), first.memory(), first.knowledge(),
                first.relationships(), first.beliefs(), first.reflection(), first.knownPatches(), 0, first.lastAction()));
        SocialState neutralState = copy(baseline, neutralResidents);
        List<Resident> experiencedResidents = new ArrayList<>(neutralResidents);
        BeliefSystem experienced = first.beliefs();
        for (int i = 0; i < 4; i++) experienced = experienced.observe(BeliefSystem.Topic.EXCHANGE_BENEFIT, 1, 0);
        experiencedResidents.set(0, new Resident(first.id(), first.position(), first.hunger(), first.thirst(),
                first.fatigue(), first.health(), first.inventory(), first.memory(), first.knowledge(),
                first.relationships(), experienced, first.reflection(), first.knownPatches(), 0, first.lastAction()));
        SocialSimulation neutralRun = SocialSimulation.restore(neutralState);
        SocialSimulation experiencedRun = SocialSimulation.restore(copy(baseline, experiencedResidents));
        neutralRun.tick();
        experiencedRun.tick();
        assertEquals(9, neutralRun.state().residents().getFirst().nextSocialTick());
        assertEquals(5, experiencedRun.state().residents().getFirst().nextSocialTick());
        assertEquals(neutralRun.state().residents().getFirst().inventory(),
                experiencedRun.state().residents().getFirst().inventory());
        for (SocialSimulation simulation : List.of(neutralRun, experiencedRun)) {
            List<Inventory> before = simulation.state().residents().stream().map(Resident::inventory).toList();
            assertEquals(Outcome.REFUSED, simulation.interact(new Proposal(simulation.state().nextInteractionId(),
                    0, 1, Inventory.EMPTY, new Inventory(0, 4))));
            assertEquals(before, simulation.state().residents().stream().map(Resident::inventory).toList());
        }
    }

    @Test
    void snapshotsAreDetachedFromFutureMutation() {
        SocialSimulation simulation = SocialSimulation.create(2, 10);
        SocialState snapshot = simulation.state();
        simulation.advance(25);
        assertEquals(0, snapshot.tick());
        assertTrue(snapshot.events().isEmpty());
        assertTrue(snapshot.residents().getFirst().knownPatches().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.residents().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.patches().clear());
    }

    @Test
    void restoredUnknownRelationshipsAndFutureMemoriesAreRejected() {
        SocialState snapshot = SocialSimulation.create(4, 10).state();
        Resident original = snapshot.residents().getFirst();
        Resident forged = new Resident(original.id(), original.position(), original.hunger(), original.thirst(),
                original.fatigue(), original.health(), original.inventory(), original.memory(), original.knowledge(),
                RelationshipGraph.empty().apply(31, 0.1, 0, 0), original.beliefs(), original.reflection(),
                original.knownPatches(), original.nextSocialTick(), original.lastAction());
        List<Resident> residents = new ArrayList<>(snapshot.residents());
        residents.set(0, forged);
        assertThrows(IllegalArgumentException.class, () -> copy(snapshot, residents));
    }

    private static Resident withPosition(Resident resident, Position position) {
        return new Resident(resident.id(), position, resident.hunger(), resident.thirst(), resident.fatigue(),
                resident.health(), resident.inventory(), resident.memory(), resident.knowledge(),
                resident.relationships(), resident.beliefs(), resident.reflection(), resident.knownPatches(),
                resident.nextSocialTick(), resident.lastAction());
    }

    private static SocialState copy(SocialState state, List<Resident> residents) {
        return new SocialState(state.schemaVersion(), state.seed(), state.tick(), state.randomState(),
                state.nextEventId(), state.nextInteractionId(), state.condition(), state.memoryEnabled(),
                residents, state.patches(), state.ledger(), state.metrics(), state.events(), state.lifecycle(),
                state.dynamics(), state.foragingPolicy());
    }

    /** A pre-gathered test world: finite sources fund all carried resources, with matching accounting. */
    private static SocialSimulation fixture(List<Inventory> inventories, List<Position> positions) {
        List<Resident> residents = new ArrayList<>();
        int food = 0, water = 0;
        for (int i = 0; i < inventories.size(); i++) {
            Inventory inventory = inventories.get(i);
            food += inventory.food();
            water += inventory.water();
            residents.add(new Resident(i, positions.get(i), 0.2, 0.2, 0.1, 1, inventory,
                    PersonalMemory.empty(i), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                    ReflectionSystem.empty(), List.of(), 100, "FIXTURE"));
        }
        long gathers = (food + water + 1) / 2;
        return SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, 42, 0, 42, gathers + 1, 1,
                Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, new Position(6, 6), 100 - food),
                        new Patch(1, Resource.WATER, new Position(9, 9), 100 - water)),
                new Ledger(100, 100, food, water, 0, 0),
                new Metrics(0, gathers, 0, 0, 0, 0, 0, 0, 0), List.of()));
    }
}
