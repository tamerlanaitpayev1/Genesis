package dev.genesis.core.social;

import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import static dev.genesis.core.social.SocialState.*;
import static org.junit.jupiter.api.Assertions.*;

class DecisionTraceTest {
    @Test
    void consumedWaterRetainsTheRealNeedAndInventoryBeforeTheAction() {
        SocialSimulation simulation = fixture(List.of(new Inventory(0, 1)), .399);
        simulation.tick();
        Resident resident = simulation.state().residents().getFirst();
        var recorded = resident.decisionTrace().entries().getLast();
        assertEquals(DecisionTrace.Action.CONSUME_WATER, recorded.action());
        assertEquals(MotivationSystem.Goal.SATISFY_THIRST, recorded.goal());
        assertEquals(DecisionTrace.Reason.OWN_THIRST, recorded.reason());
        assertEquals(.403, recorded.context().needs().thirst(), 1e-12);
        assertEquals(new Inventory(0, 1), recorded.context().inventory());
        assertEquals(0, resident.thirst());
        assertEquals(Inventory.EMPTY, resident.inventory());
        assertNotEquals(recorded.goal(), MotivationSystem.decide(new MotivationSystem.Needs(
                resident.hunger(), resident.thirst(), resident.fatigue(), resident.health()),
                resident.inventory().food(), resident.inventory().water(), resident.beliefs()));
    }

    @Test
    void incomingProposalRecordsAppraisalBeforeTransferWithoutInventingExternalIntent() {
        SocialSimulation simulation = fixture(List.of(new Inventory(5, 0), new Inventory(0, 5)), .2);
        var proposal = new SocialInteraction.Proposal(1, 0, 1, new Inventory(1, 0), new Inventory(0, 1));
        assertEquals(SocialInteraction.Outcome.ACCEPTED, simulation.interact(proposal));
        var state = simulation.state();
        assertTrue(state.residents().getFirst().decisionTrace().entries().isEmpty());
        var recorded = state.residents().get(1).decisionTrace().entries().getFirst();
        assertEquals(DecisionTrace.Action.ACCEPT_PROPOSAL, recorded.action());
        assertEquals(DecisionTrace.Reason.BENEFICIAL_EXCHANGE, recorded.reason());
        assertEquals(new Inventory(0, 5), recorded.context().inventory());
        assertEquals(5, recorded.context().otherFood());
        assertEquals(0, recorded.targetResidentId());
        assertEquals(1, recorded.proposalId());
        assertEquals(SocialInteraction.Outcome.DUPLICATE, simulation.interact(proposal));
        assertEquals(state, simulation.state());
    }

    @Test
    void explorationTraceDoesNotAcquireUnseenPatchKnowledge() {
        SocialSimulation simulation = fixture(List.of(Inventory.EMPTY), .2);
        simulation.tick();
        var decision = simulation.state().residents().getFirst().decisionTrace().entries().getFirst();
        assertEquals(DecisionTrace.Action.EXPLORE, decision.action());
        assertEquals(DecisionTrace.Reason.NO_KNOWN_RESOURCE, decision.reason());
        assertEquals(0, decision.context().knownPatchCount());
        assertEquals(-1, decision.targetPatchId());
        assertEquals(-1, decision.context().patchAmount());
        assertEquals(-1, decision.context().otherFood());
    }

    @Test
    void acquisitionTraceDescribesTheRequestedResourceWithoutChangingLegacyFoodFirstPolicy() {
        SocialSimulation simulation = fixture(List.of(Inventory.EMPTY, new Inventory(5, 5)), .8, 0);
        simulation.tick();
        var state = simulation.state();
        var resident = state.residents().getFirst();
        var decision = resident.decisionTrace().entries().getFirst();
        assertEquals(MotivationSystem.Goal.SATISFY_THIRST, MotivationSystem.decide(decision.context().needs(),
                decision.context().inventory().food(), decision.context().inventory().water(), resident.beliefs()));
        assertEquals(DecisionTrace.Action.REQUEST_RESOURCE, decision.action());
        assertEquals(DecisionTrace.Reason.LOW_PERSONAL_STOCK, decision.reason());
        assertEquals(MotivationSystem.Goal.BUILD_RESERVE, decision.goal(), "A food reserve request must not be labelled thirst satisfaction");
        var request = state.events().stream().filter(event -> event.kind() == PersonalMemory.Kind.REQUEST).findFirst().orElseThrow();
        assertEquals(0, request.actor());
        assertEquals(1, request.food());
        assertEquals(0, request.water());
        assertEquals(new Inventory(1, 0), resident.inventory(), "Existing food-first behavior is intentionally preserved");
        assertEquals(new Inventory(4, 4), state.residents().get(1).inventory());
        assertEquals(0, state.ledger().foodConsumed());
        assertEquals(1, state.ledger().waterConsumed());

        SocialSimulation waterRequest = fixture(List.of(new Inventory(2, 0), new Inventory(5, 5)), .8, 0);
        waterRequest.tick();
        var waterDecision = waterRequest.state().residents().getFirst().decisionTrace().entries().getFirst();
        assertEquals(DecisionTrace.Action.REQUEST_RESOURCE, waterDecision.action());
        assertEquals(MotivationSystem.Goal.SATISFY_THIRST, waterDecision.goal());
        assertEquals(new Inventory(2, 1), waterRequest.state().residents().getFirst().inventory());
    }

    @Test
    void boundedObserverTraceSurvivesReplayEvenWhenPersonalMemoryIsDisabled() {
        SocialSimulation simulation = SocialSimulation.create(17, 10, Condition.ABUNDANT, false);
        simulation.advance(120);
        SocialState checkpoint = simulation.state();
        assertTrue(checkpoint.residents().stream().allMatch(r -> r.decisionTrace().entries().size() == DecisionTrace.CAPACITY));
        assertTrue(checkpoint.residents().stream().allMatch(r -> r.memory().entries().isEmpty()));
        SocialSimulation resumed = SocialSimulation.restore(checkpoint);
        simulation.advance(70); resumed.advance(70);
        assertEquals(simulation.state(), resumed.state());
        assertTrue(checkpoint.residents().getFirst().decisionTrace().entries().getLast().tick() <= 120);
        assertThrows(UnsupportedOperationException.class, () -> checkpoint.residents().getFirst().decisionTrace().entries().clear());
        assertThrows(UnsupportedOperationException.class, () -> simulation.recentEvents().clear());
    }

    @Test
    void invalidCursorReasonsAndUnavailableReferencesAreRejected() {
        SocialSimulation simulation = fixture(List.of(Inventory.EMPTY), .2);
        simulation.tick();
        var entry = simulation.state().residents().getFirst().decisionTrace().entries().getFirst();
        assertThrows(IllegalArgumentException.class, () -> new DecisionTrace(3, List.of(entry)));
        assertThrows(IllegalArgumentException.class, () -> new DecisionTrace.Entry(1, 0,
                MotivationSystem.Goal.SATISFY_THIRST, DecisionTrace.Action.CONSUME_WATER,
                DecisionTrace.Reason.OWN_THIRST, -1, -1, -1, entry.context()));
        assertThrows(IllegalArgumentException.class, () -> new DecisionTrace.Entry(1, 1,
                entry.goal(), entry.action(), entry.reason(), 1, -1, -1, entry.context()));
        assertThrows(IllegalArgumentException.class, () -> new DecisionTrace.Context(entry.context().position(),
                entry.context().needs(), entry.context().inventory(), Double.NaN, .5, 0, 0, -1, -1,
                -1, -1, AutonomySystem.Context.neutral()));
    }

    @Test
    void explorationReasonsRequireTheRecordedStockAndRespectCapacityPriority() {
        SocialSimulation empty = fixture(List.of(Inventory.EMPTY), .2);
        empty.tick();
        var entry = empty.state().residents().getFirst().decisionTrace().entries().getFirst();
        for (var reason : List.of(DecisionTrace.Reason.CARRY_CAPACITY_REACHED, DecisionTrace.Reason.RESERVE_SATISFIED))
            assertThrows(IllegalArgumentException.class, () -> exploration(entry.goal(), reason, entry.context()));

        SocialSimulation stocked = fixture(List.of(new Inventory(6, 6)), .2);
        stocked.tick();
        var reserve = stocked.state().residents().getFirst().decisionTrace().entries().getFirst();
        assertEquals(DecisionTrace.Reason.RESERVE_SATISFIED, reserve.reason());
        assertThrows(IllegalArgumentException.class, () -> exploration(reserve.goal(),
                DecisionTrace.Reason.NO_KNOWN_RESOURCE, reserve.context()));
        SocialSimulation full = fixture(List.of(new Inventory(8, 8)), .2);
        full.tick();
        var capacity = full.state().residents().getFirst().decisionTrace().entries().getFirst();
        assertEquals(DecisionTrace.Reason.CARRY_CAPACITY_REACHED, capacity.reason());
        assertThrows(IllegalArgumentException.class, () -> exploration(capacity.goal(),
                DecisionTrace.Reason.RESERVE_SATISFIED, capacity.context()));

        var knownButUnavailable = new DecisionTrace.Context(entry.context().position(), entry.context().needs(),
                Inventory.EMPTY, .5, .5, 1, 0, -1, -1, -1, -1, AutonomySystem.Context.neutral());
        assertDoesNotThrow(() -> exploration(entry.goal(), DecisionTrace.Reason.NO_KNOWN_RESOURCE, knownButUnavailable));
        assertDoesNotThrow(() -> exploration(MotivationSystem.Goal.CARE_FOR_DEPENDENT,
                DecisionTrace.Reason.NO_KNOWN_RESOURCE, knownButUnavailable));
        assertThrows(IllegalArgumentException.class, () -> exploration(MotivationSystem.Goal.CARE_FOR_DEPENDENT,
                DecisionTrace.Reason.RESERVE_SATISFIED, reserve.context()));
    }

    @Test
    void responseTraceUsesTheExistingCapturedAutonomyRulesIncludingHelpAndInfeasibility() {
        var neutral = AutonomySystem.Context.neutral();
        assertThrows(IllegalArgumentException.class, () -> response(DecisionTrace.Action.COMPLY_UNDER_PRESSURE,
                DecisionTrace.Reason.PRESSURE_PRESENT, neutral));
        assertThrows(IllegalArgumentException.class, () -> response(DecisionTrace.Action.SEEK_SUPPORT,
                DecisionTrace.Reason.ASKING_FOR_SUPPORT, neutral));
        assertThrows(IllegalArgumentException.class, () -> response(DecisionTrace.Action.ACCEPT_PROPOSAL,
                DecisionTrace.Reason.TRUSTED_REQUEST, neutral));
        var pressure = new AutonomySystem.Context(0, .5, .5, 1, 1, 0, .5, .5);
        assertDoesNotThrow(() -> response(DecisionTrace.Action.COMPLY_UNDER_PRESSURE,
                DecisionTrace.Reason.PRESSURE_PRESENT, pressure));
        assertDoesNotThrow(() -> response(DecisionTrace.Action.COMPLY_UNDER_PRESSURE,
                DecisionTrace.Reason.PRESSURE_WITHOUT_SUPPORT, pressure));
        assertDoesNotThrow(() -> response(DecisionTrace.Action.ACCEPT_PROPOSAL,
                DecisionTrace.Reason.ACCEPTING_HELP, pressure));
        assertThrows(IllegalArgumentException.class, () -> response(DecisionTrace.Action.ACCEPT_PROPOSAL,
                DecisionTrace.Reason.BENEFICIAL_EXCHANGE, pressure));
        var support = new AutonomySystem.Context(0, .5, .5, 1, 1, .8, .5, .5);
        assertDoesNotThrow(() -> response(DecisionTrace.Action.SEEK_SUPPORT,
                DecisionTrace.Reason.ASKING_FOR_SUPPORT, support));
        assertThrows(IllegalArgumentException.class, () -> response(DecisionTrace.Action.COMPLY_UNDER_PRESSURE,
                DecisionTrace.Reason.PRESSURE_WITHOUT_SUPPORT, support));
        var trusted = new AutonomySystem.Context(0, .5, .5, .1, .1, .5, .9, .5);
        assertDoesNotThrow(() -> response(DecisionTrace.Action.ACCEPT_PROPOSAL,
                DecisionTrace.Reason.TRUSTED_REQUEST, trusted));
        // Infeasibility does not retain enough evidence to reconstruct prior economic willingness.
        assertDoesNotThrow(() -> response(DecisionTrace.Action.REFUSE_PROPOSAL,
                DecisionTrace.Reason.INFEASIBLE, neutral));
    }

    @Test
    void retainedResponseMustAgreeWithTheSameSavedAppraisalButNotCurrentIntervention() {
        SocialSimulation simulation = fixture(List.of(new Inventory(5, 0), new Inventory(0, 5)), .2);
        simulation.interact(new SocialInteraction.Proposal(1, 0, 1, new Inventory(1, 0), new Inventory(0, 1)));
        SocialState before = simulation.state();
        var entry = before.residents().get(1).decisionTrace().entries().getFirst();
        var changedReason = new DecisionTrace.Entry(entry.sequence(), entry.tick(), entry.goal(), entry.action(),
                DecisionTrace.Reason.ACCEPTING_HELP, entry.targetResidentId(), -1, entry.proposalId(), entry.context());
        var failure = assertThrows(IllegalArgumentException.class,
                () -> withTrace(before, 1, new DecisionTrace(2, List.of(changedReason))));
        assertTrue(failure.getMessage().contains("saved appraisal"));
        var changedContext = new AutonomySystem.Context(-1, .9, .5, 0, 0, .5, .5, .5);
        var context = entry.context();
        var conflicting = new DecisionTrace.Context(context.position(), context.needs(), context.inventory(),
                context.cooperationBelief(), context.exchangeBelief(), context.knownPatchCount(), context.partnerTrust(),
                context.otherFood(), context.otherWater(), context.patchAmount(), context.patchObservedAt(), changedContext);
        var changedEntry = new DecisionTrace.Entry(1, entry.tick(), entry.goal(), entry.action(), entry.reason(),
                entry.targetResidentId(), -1, entry.proposalId(), conflicting);
        assertThrows(IllegalArgumentException.class, () -> withTrace(before, 1, new DecisionTrace(2, List.of(changedEntry))));

        simulation.configureAutonomy(1, new AutonomySystem.Context(0, .5, .5, 1, 1, 0, .5, .5));
        assertEquals(before.residents().get(1).lastDecision(), simulation.state().residents().get(1).lastDecision());
        assertEquals(before.residents().get(1).decisionTrace(), simulation.state().residents().get(1).decisionTrace());
        assertDoesNotThrow(() -> withTrace(simulation.state(), 1, DecisionTrace.empty()));
        simulation.advance(40); // Social cooldown is 100, so the earlier appraisal remains the latest.
        var later = simulation.state();
        assertEquals(1, later.residents().get(1).lastDecision().proposalId());
        assertEquals(DecisionTrace.CAPACITY, later.residents().get(1).decisionTrace().entries().size());
        assertTrue(later.residents().get(1).decisionTrace().entries().stream().noneMatch(e -> e.proposalId() == 1));
        assertEquals(later, SocialSimulation.restore(later).state());
    }

    private static DecisionTrace.Entry exploration(MotivationSystem.Goal goal, DecisionTrace.Reason reason,
                                                    DecisionTrace.Context context) {
        return new DecisionTrace.Entry(1, 1, goal, DecisionTrace.Action.EXPLORE, reason, -1, -1, -1, context);
    }

    private static DecisionTrace.Entry response(DecisionTrace.Action action, DecisionTrace.Reason reason,
                                                 AutonomySystem.Context autonomy) {
        var context = new DecisionTrace.Context(new Position(0, 1), new MotivationSystem.Needs(.2, .2, .1, 1),
                new Inventory(0, 5), .5, .5, 0, 0, 5, 0, -1, -1, autonomy);
        return new DecisionTrace.Entry(1, 0, MotivationSystem.Goal.RESPOND_TO_PROPOSAL,
                action, reason, 0, -1, 1, context);
    }

    private static SocialState withTrace(SocialState state, int id, DecisionTrace trace) {
        List<Resident> residents = new ArrayList<>(state.residents());
        var r = residents.get(id);
        residents.set(id, new Resident(r.id(), r.position(), r.hunger(), r.thirst(), r.fatigue(), r.health(),
                r.inventory(), r.memory(), r.knowledge(), r.relationships(), r.beliefs(), r.reflection(),
                r.knownPatches(), r.nextSocialTick(), r.lastAction(), r.biology(), r.autonomy(), r.lastDecision(), trace));
        return new SocialState(state.schemaVersion(), state.seed(), state.tick(), state.randomState(),
                state.nextEventId(), state.nextInteractionId(), state.condition(), state.memoryEnabled(), residents,
                state.patches(), state.ledger(), state.metrics(), state.events(), state.lifecycle(), state.dynamics(),
                state.foragingPolicy());
    }

    private static SocialSimulation fixture(List<Inventory> inventories, double thirst) {
        return fixture(inventories, thirst, 100);
    }

    private static SocialSimulation fixture(List<Inventory> inventories, double thirst, long nextSocialTick) {
        List<Resident> residents = new ArrayList<>();
        int food = 0, water = 0;
        for (int i = 0; i < inventories.size(); i++) {
            Inventory inventory = inventories.get(i);
            food += inventory.food(); water += inventory.water();
            residents.add(new Resident(i, new Position(0, i), .2, thirst, .1, 1, inventory,
                    PersonalMemory.empty(i), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                    ReflectionSystem.empty(), List.of(), nextSocialTick, "FIXTURE"));
        }
        long gathers = (food + water + 1) / 2;
        return SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, 42, 0, 42, gathers + 1, 1,
                Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, new Position(15, 15), 100 - food),
                        new Patch(1, Resource.WATER, new Position(14, 15), 100 - water)),
                new Ledger(100, 100, food, water, 0, 0),
                new Metrics(0, gathers, 0, 0, 0, 0, 0, 0, 0), List.of()));
    }
}
