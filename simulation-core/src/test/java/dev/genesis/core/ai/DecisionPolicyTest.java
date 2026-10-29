package dev.genesis.core.ai;

import dev.genesis.core.Simulation;
import dev.genesis.core.WorldState;
import dev.genesis.core.WorldState.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class DecisionPolicyTest {
    @ParameterizedTest
    @ValueSource(longs = {1, 42, 73})
    void recordingRuleTeacherPreservesEveryTaskTargetLedgerAndHistoryEntry(long seed) {
        var decisions = new ArrayList<DecisionPolicy.Decision>();
        Simulation baseline = Simulation.create(seed, 10);
        Simulation recorded = Simulation.create(seed, 10, null, decisions::add);
        baseline.advance(1500); recorded.advance(1500);
        assertEquals(baseline.state(), recorded.state(), "Observation must not change even rule reasons or target ties");
        assertFalse(decisions.isEmpty());
        for (var decision : decisions) {
            assertEquals(decision.teacher(), decision.selected());
            assertFalse(decision.fallback());
            assertTrue(decision.observation().validActions().contains(decision.teacher()));
            assertEquals(16, decision.observation().features().size());
            assertTrue(decision.observation().features().stream().allMatch(value -> Double.isFinite(value) && value >= 0 && value <= 1));
        }
    }

    @Test
    void nullInvalidAndThrowingSelectorsFallBackToExactlyTheOldWorld() {
        List<DecisionPolicy> failures = List.of(observation -> null, observation -> Task.EAT,
                observation -> { throw new IllegalStateException("Failed local inference"); });
        Simulation baseline = Simulation.create(42, 10); baseline.advance(1000);
        for (DecisionPolicy failure : failures) {
            var fallbacks = new AtomicInteger();
            Simulation actual = Simulation.create(42, 10, failure, decision -> {
                assertTrue(decision.fallback()); assertEquals(decision.teacher(), decision.selected()); fallbacks.incrementAndGet();
            });
            actual.advance(1000);
            assertTrue(fallbacks.get() > 0);
            assertEquals(baseline.state(), actual.state());
        }
    }

    @Test
    void acceptedAlternativeChangesWorkWithoutCreatingResourcesOrFalseRuleExplanations() {
        var accepted = new AtomicInteger();
        Simulation simulation = Simulation.create(42, 10, observation -> Task.REST, decision -> {
            assertFalse(decision.fallback()); assertEquals(Task.REST, decision.selected()); accepted.incrementAndGet();
        });
        for (int tick = 0; tick < 300; tick++) {
            simulation.tick();
            // Restore validates all conservation equations, references and funded-project amounts.
            assertDoesNotThrow(() -> Simulation.restore(simulation.state()));
        }
        var state = simulation.state();
        assertTrue(accepted.get() > 0);
        assertEquals(0, state.ledger().woodHarvested());
        assertEquals(0, state.ledger().woodUsedForConstruction());
        assertTrue(state.history().stream().anyMatch(event -> event.details().contains("Policy selected REST (rule recommendation: GATHER_WOOD)")));
        assertFalse(state.history().stream().anyMatch(event -> event.type().equals("DECISION") && event.details().contains("Supplies are sufficient")));
        assertTrue(state.history().size() < 1000, "A repeated policy rest must not flood the history on every tick");
    }

    @Test
    void urgentWaterAndMandatoryCargoDeliveryDoNotEnterTheFreeChoiceHook() {
        WorldState initial = Simulation.create(42, 1).state();
        AgentState resident = initial.agents().getFirst();
        var urgent = new AgentState(resident.id(), resident.name(), resident.position(), 10, 80, 0, 100,
                Task.IDLE, "", 0, 0, Inventory.EMPTY, resident.decisions(), resident.lastDecision());
        var calls = new AtomicInteger();
        DecisionPolicy policy = observation -> { calls.incrementAndGet(); return Task.REST; };
        var thirsty = Simulation.restore(copy(initial, List.of(urgent), initial.resourceNodes(), initial.blockedCells(), initial.ledger()),
                policy, decision -> fail("An urgent need leaked into the offline teacher dataset"));
        thirsty.tick();
        assertEquals(0, calls.get());
        assertEquals(Task.FETCH_WATER, thirsty.state().agents().getFirst().task());

        Simulation collecting = Simulation.create(42, 1);
        for (int tick = 0; tick < 100 && collecting.state().agents().getFirst().carrying().total() == 0; tick++) collecting.tick();
        WorldState carrying = collecting.state();
        assertTrue(carrying.agents().getFirst().carrying().total() > 0);
        assertEquals(Task.IDLE, carrying.agents().getFirst().task());
        Simulation delivery = Simulation.restore(carrying, policy, decision -> fail("Mandatory cargo delivery leaked into the free-choice dataset"));
        delivery.tick();
        assertEquals(0, calls.get());
        assertEquals(Task.DEPOSIT, delivery.state().agents().getFirst().task());
        assertEquals(carrying.agents().getFirst().carrying(), delivery.state().agents().getFirst().carrying());
        assertDoesNotThrow(() -> Simulation.restore(delivery.state()));
    }

    @Test
    void exhaustedAndUnreachableResourcesAreNotLegalPolicyHarvests() {
        WorldState initial = Simulation.create(73, 1).state();
        var decisions = new ArrayList<DecisionPolicy.Decision>();
        var emptyNodes = initial.resourceNodes().stream().map(node -> new ResourceNode(node.id(), node.type(), node.position(), 0)).toList();
        var exhausted = Simulation.restore(copy(initial, initial.agents(), emptyNodes, initial.blockedCells(),
                new ResourceLedger(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)), observation -> Task.GATHER_WOOD, decisions::add);
        exhausted.tick();
        assertEquals(Set.of(Task.REST), decisions.getFirst().observation().validActions());
        assertEquals(Task.REST, decisions.getFirst().teacher());
        assertTrue(decisions.getFirst().fallback());
        assertEquals(Inventory.EMPTY, exhausted.state().settlement().stock());

        var blocked = new LinkedHashSet<>(initial.blockedCells());
        for (var node : initial.resourceNodes()) if (node.type() == Resource.WOOD) {
            Position position = node.position();
            blocked.add(new Position(position.x() - 1, position.z())); blocked.add(new Position(position.x() + 1, position.z()));
            blocked.add(new Position(position.x(), position.z() - 1)); blocked.add(new Position(position.x(), position.z() + 1));
        }
        decisions.clear();
        var unreachable = Simulation.restore(copy(initial, initial.agents(), initial.resourceNodes(), List.copyOf(blocked), initial.ledger()),
                observation -> Task.GATHER_WOOD, decisions::add);
        unreachable.tick();
        assertFalse(decisions.getFirst().observation().validActions().contains(Task.GATHER_WOOD));
        assertTrue(decisions.getFirst().fallback());
        assertEquals(initial.resourceNodes(), unreachable.state().resourceNodes());
        assertDoesNotThrow(() -> Simulation.restore(unreachable.state()));
    }

    @Test
    void snapshotContinuationWithTheSameExternalPolicyKeepsDecisionsAndEconomyIdentical() {
        DecisionPolicy policy = observation -> observation.validActions().contains(Task.GATHER_FOOD) && observation.features().get(8) < 0.75
                ? Task.GATHER_FOOD : observation.validActions().contains(Task.BUILD) ? Task.BUILD
                : DecisionPolicy.ACTIONS.stream().filter(observation.validActions()::contains).findFirst().orElseThrow();
        Simulation uninterrupted = Simulation.create(19, 10, policy, null); uninterrupted.advance(333);
        WorldState checkpoint = uninterrupted.state();
        var originalTrace = new ArrayList<DecisionPolicy.Decision>(); var restoredTrace = new ArrayList<DecisionPolicy.Decision>();
        Simulation originalCopy = Simulation.restore(checkpoint, policy, originalTrace::add);
        Simulation restored = Simulation.restore(checkpoint, policy, restoredTrace::add);
        uninterrupted.advance(777); originalCopy.advance(777); restored.advance(777);
        assertEquals(uninterrupted.state(), restored.state());
        assertEquals(originalCopy.state(), restored.state());
        assertFalse(originalTrace.isEmpty()); assertEquals(originalTrace, restoredTrace);
    }

    @Test
    void compactObservationsAreImmutableAndRejectInvalidNumericOrActionSchemas() {
        var values = new ArrayList<>(java.util.Collections.nCopies(16, 0.5));
        var actions = EnumSet.of(Task.REST, Task.GATHER_WOOD);
        var observation = new DecisionPolicy.Observation(1, "agent-1", values, actions);
        values.set(0, 0.0); actions.clear();
        assertEquals(0.5, observation.features().getFirst()); assertEquals(2, observation.validActions().size());
        assertThrows(UnsupportedOperationException.class, () -> observation.features().set(0, 0.0));
        assertThrows(UnsupportedOperationException.class, () -> observation.validActions().clear());
        assertThrows(UnsupportedOperationException.class, () -> DecisionPolicy.FEATURES.clear());
        assertThrows(UnsupportedOperationException.class, () -> DecisionPolicy.ACTIONS.clear());
        for (double invalid : new double[]{Double.NaN, Double.POSITIVE_INFINITY, -0.1, 1.1}) {
            values.set(0, invalid);
            assertThrows(IllegalArgumentException.class, () -> new DecisionPolicy.Observation(1, "agent-1", values, Set.of(Task.REST)));
        }
        assertThrows(IllegalArgumentException.class, () -> new DecisionPolicy.Observation(1, "agent-1", List.of(0.0), Set.of(Task.REST)));
        assertThrows(IllegalArgumentException.class, () -> new DecisionPolicy.Observation(1, "agent-1", observation.features(), Set.of(Task.DRINK)));
        assertThrows(IllegalArgumentException.class, () -> new DecisionPolicy.Decision(observation, Task.BUILD, Task.REST, false));
    }

    @Test
    void recorderFailureStopsTheOptedInExperimentInsteadOfSilentlyLosingExamples() {
        var failure = new IllegalStateException("Dataset disk is full");
        var simulation = Simulation.create(42, 1, null, decision -> { throw failure; });
        assertSame(failure, assertThrows(IllegalStateException.class, simulation::tick));
    }

    private static WorldState copy(WorldState state, List<AgentState> agents, List<ResourceNode> nodes,
                                   List<Position> blocked, ResourceLedger ledger) {
        return new WorldState(state.schemaVersion(), state.seed(), state.tick(), state.nextEventId(), state.width(), state.height(), blocked,
                agents, state.settlement(), nodes, ledger, state.history());
    }
}
