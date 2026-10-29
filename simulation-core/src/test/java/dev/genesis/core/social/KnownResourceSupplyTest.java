package dev.genesis.core.social;

import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.Test;
import java.util.List;
import static dev.genesis.core.social.SocialState.*;
import static org.junit.jupiter.api.Assertions.*;

class KnownResourceSupplyTest {
    private static final Position HOME = new Position(5, 5);

    @Test
    void emptyResidentGathersVisibleFoodWhenWaterIsUnknownAndDebitsTheSource() {
        SocialSimulation simulation = fixture(Inventory.EMPTY, .2, .2,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100)));
        simulation.tick();
        SocialState state = simulation.state();
        Resident resident = state.residents().getFirst();
        assertEquals(new Inventory(2, 0), resident.inventory());
        assertEquals("GATHERED_FOOD", resident.lastAction());
        assertEquals(98, state.patches().getFirst().remaining());
        assertEquals(2, state.ledger().foodHarvested());
        assertEquals(0, state.ledger().waterHarvested());
        assertEquals(1, state.metrics().gathers());
        assertEquals(List.of(0), resident.knownPatches().stream().map(KnownPatch::patchId).toList());
        assertEquals(PersonalMemory.Kind.GATHER, state.events().getLast().kind());
        assertEquals(2, state.events().getLast().food());
        assertEquals(0, state.events().getLast().water());
        assertEquals(DecisionTrace.Action.HARVEST, decision(state).action());
        assertEquals(DecisionTrace.Reason.KNOWN_RESOURCE, decision(state).reason());
        assertEquals(0, decision(state).targetPatchId());
        assertEquals(Inventory.EMPTY, decision(state).context().inventory());
        assertDoesNotThrow(() -> SocialSimulation.restore(state));
    }

    @Test
    void knownPreferredWaterKeepsPriorityOverFoodAtTheCurrentPosition() {
        SocialSimulation simulation = fixture(Inventory.EMPTY, .2, .2,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, new Position(7, 5), 100)));
        simulation.tick();
        SocialState state = simulation.state();
        assertEquals(new Position(6, 5), state.residents().getFirst().position());
        assertEquals(Inventory.EMPTY, state.residents().getFirst().inventory());
        assertEquals(0, state.metrics().gathers());
        assertEquals(DecisionTrace.Action.MOVE_TO_PATCH, decision(state).action());
        assertEquals(1, decision(state).targetPatchId());
    }

    @Test
    void alternativeGatheringStopsExactlyAtSixEvenWithAnOddStartingStock() {
        SocialSimulation simulation = fixture(new Inventory(5, 0), .2, .2,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100)));
        simulation.tick();
        SocialState atLimit = simulation.state();
        assertEquals(new Inventory(6, 0), atLimit.residents().getFirst().inventory());
        assertEquals(99, atLimit.patches().getFirst().remaining());
        assertEquals(6, atLimit.ledger().foodHarvested());
        assertEquals(1, atLimit.events().getLast().food());
        simulation.tick();
        SocialState exploring = simulation.state();
        assertEquals(DecisionTrace.Action.EXPLORE, decision(exploring).action());
        assertEquals(DecisionTrace.Reason.NO_KNOWN_RESOURCE, decision(exploring).reason());
        assertEquals(atLimit.ledger(), exploring.ledger());
        assertEquals(atLimit.patches(), exploring.patches());
    }

    @Test
    void alternativeFoodIsRecordedAsReserveBuildingRatherThanSatisfyingThirst() {
        SocialSimulation simulation = fixture(Inventory.EMPTY, .2, .8,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100)));
        simulation.tick();
        SocialState state = simulation.state();
        assertEquals(new Inventory(2, 0), state.residents().getFirst().inventory());
        assertEquals(MotivationSystem.Goal.BUILD_RESERVE, decision(state).goal());
        assertEquals(MotivationSystem.Goal.SATISFY_THIRST, MotivationSystem.decide(
                decision(state).context().needs(), 0, 0, state.residents().getFirst().beliefs()));
        assertTrue(state.residents().getFirst().thirst() > .8);
        assertEquals(0, state.ledger().waterConsumed());
    }

    @Test
    void unknownFoodAlsoAllowsAKnownWaterReserveWithoutOverfillingIt() {
        SocialSimulation simulation = fixture(new Inventory(0, 5), .8, .2,
                List.of(new Patch(0, Resource.FOOD, new Position(15, 15), 100),
                        new Patch(1, Resource.WATER, HOME, 100)));
        simulation.tick();
        SocialState state = simulation.state();
        assertEquals(new Inventory(0, 6), state.residents().getFirst().inventory());
        assertEquals(99, state.patches().get(1).remaining());
        assertEquals(6, state.ledger().waterHarvested());
        assertEquals(MotivationSystem.Goal.BUILD_RESERVE, decision(state).goal());
        assertEquals(1, decision(state).targetPatchId());
        assertEquals(0, state.ledger().foodConsumed());
    }

    @Test
    void depletedKnownPreferredPatchDoesNotBlockAvailableOtherSupply() {
        SocialSimulation simulation = fixture(Inventory.EMPTY, .2, .2,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, HOME, 0)));
        simulation.tick();
        SocialState state = simulation.state();
        assertEquals(new Inventory(2, 0), state.residents().getFirst().inventory());
        assertEquals(0, decision(state).targetPatchId());
        assertEquals(2, decision(state).context().knownPatchCount());
        assertEquals(0, state.patches().get(1).remaining());
    }

    @Test
    void fullInventoryCannotGatherEitherKnownResource() {
        SocialSimulation simulation = fixture(new Inventory(CARRY_LIMIT, 0), .2, .2,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, HOME, 100)));
        SocialState before = simulation.state();
        simulation.tick();
        SocialState after = simulation.state();
        assertEquals(new Inventory(CARRY_LIMIT, 0), after.residents().getFirst().inventory());
        assertEquals(DecisionTrace.Reason.CARRY_CAPACITY_REACHED, decision(after).reason());
        assertEquals(before.ledger(), after.ledger());
        assertEquals(before.patches(), after.patches());
    }

    @Test
    void changingAnUnseenWaterSourceDoesNotChangeTheResidentsLocalChoices() {
        SocialSimulation first = fixture(Inventory.EMPTY, .2, .2,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100)));
        SocialSimulation movedUnseenSource = fixture(Inventory.EMPTY, .2, .2,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, new Position(14, 15), 100)));
        for (int i = 0; i < 5; i++) {
            first.tick();
            movedUnseenSource.tick();
            SocialState a = first.state(), b = movedUnseenSource.state();
            assertEquals(a.residents(), b.residents());
            assertEquals(a.randomState(), b.randomState());
            assertEquals(a.ledger(), b.ledger());
            assertEquals(a.events(), b.events());
            assertTrue(a.residents().getFirst().knownPatches().stream()
                    .noneMatch(patch -> patch.resource() == Resource.WATER));
        }
    }

    @Test
    void supplyFallbackAndSubsequentExplorationReplayFromAnInMemorySnapshot() {
        SocialSimulation continuous = fixture(Inventory.EMPTY, .2, .2,
                List.of(new Patch(0, Resource.FOOD, HOME, 100),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100)));
        continuous.advance(2);
        SocialState checkpoint = continuous.state();
        assertEquals(new Inventory(4, 0), checkpoint.residents().getFirst().inventory());
        SocialSimulation restored = SocialSimulation.restore(checkpoint);
        continuous.advance(30);
        restored.advance(30);
        assertEquals(continuous.state(), restored.state());
    }

    @Test
    void persistedPolicyControlsForagingIndependentlyOfWhetherAgeIsKnown() {
        List<Patch> patches = List.of(new Patch(0, Resource.FOOD, HOME, 100),
                new Patch(1, Resource.WATER, new Position(15, 15), 100));
        for (ForagingPolicy policy : ForagingPolicy.values()) {
            for (BiologicalProfile biology : List.of(BiologicalProfile.unspecified(), BiologicalProfile.seededAdult(42, 0))) {
                SocialSimulation simulation = fixture(Inventory.EMPTY, .2, .2, patches, policy, biology);
                simulation.tick();
                SocialState state = simulation.state();
                assertEquals(policy, state.foragingPolicy());
                assertEquals(biology, state.residents().getFirst().biology());
                assertEquals(policy == ForagingPolicy.KNOWN_RESERVE_V1 ? DecisionTrace.Action.HARVEST
                        : DecisionTrace.Action.EXPLORE, decision(state).action());
                assertEquals(policy == ForagingPolicy.KNOWN_RESERVE_V1 ? 2 : 0,
                        state.residents().getFirst().inventory().food());
            }
        }
    }

    @Test
    void newExperimentsOptInWhileExplicitControlsAndCompatibilityConstructorsKeepLegacyPolicy() {
        SocialState current = SocialSimulation.create(42, 2).state();
        SocialState control = SocialSimulation.create(42, 2, Condition.ABUNDANT, true,
                ForagingPolicy.LEGACY_WANTED_ONLY).state();
        assertEquals(ForagingPolicy.KNOWN_RESERVE_V1, current.foragingPolicy());
        assertEquals(ForagingPolicy.LEGACY_WANTED_ONLY, control.foragingPolicy());
        assertEquals(current.residents(), control.residents());
        assertEquals(current.patches(), control.patches());
        assertEquals(current.randomState(), control.randomState());
        SocialState compatibility = new SocialState(current.schemaVersion(), current.seed(), current.tick(),
                current.randomState(), current.nextEventId(), current.nextInteractionId(), current.condition(),
                current.memoryEnabled(), current.residents(), current.patches(), current.ledger(), current.metrics(),
                current.events(), current.lifecycle(), current.dynamics());
        assertEquals(control, compatibility);
    }

    private static DecisionTrace.Entry decision(SocialState state) {
        return state.residents().getFirst().decisionTrace().entries().getLast();
    }

    /** Carried test stock is explicitly pre-gathered and included in the finite resource ledger. */
    private static SocialSimulation fixture(Inventory inventory, double hunger, double thirst, List<Patch> patches) {
        return fixture(inventory, hunger, thirst, patches, ForagingPolicy.KNOWN_RESERVE_V1,
                BiologicalProfile.unspecified());
    }

    private static SocialSimulation fixture(Inventory inventory, double hunger, double thirst, List<Patch> patches,
                                            ForagingPolicy policy, BiologicalProfile biology) {
        Resident resident = new Resident(0, HOME, hunger, thirst, .1, 1, inventory,
                PersonalMemory.empty(0), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                ReflectionSystem.empty(), List.of(), 100, "FIXTURE", biology,
                AutonomySystem.Context.neutral(), AutonomySystem.Decision.none());
        long food = patches.stream().filter(patch -> patch.resource() == Resource.FOOD).mapToLong(Patch::remaining).sum();
        long water = patches.stream().filter(patch -> patch.resource() == Resource.WATER).mapToLong(Patch::remaining).sum();
        long gathers = (inventory.total() + 1) / 2;
        return SocialSimulation.restore(new SocialState(SCHEMA_VERSION, 42, 0, 42, gathers + 1, 1,
                Condition.ABUNDANT, true, List.of(resident), patches,
                new Ledger(food + inventory.food(), water + inventory.water(), inventory.food(), inventory.water(), 0, 0),
                new Metrics(0, gathers, 0, 0, 0, 0, 0, 0, 0), List.of(), LifecycleState.disabled(),
                SettlementDynamics.disabled(), policy));
    }
}
