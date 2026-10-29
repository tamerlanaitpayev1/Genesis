package dev.genesis.core.social.power;

import dev.genesis.core.social.*;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static dev.genesis.core.social.SocialState.*;
import static dev.genesis.core.social.power.AutonomySystem.*;
import static org.junit.jupiter.api.Assertions.*;

class AutonomyRuntimeTest {
    @Test
    void refusalPressureComplianceAndSeekingSupportHaveDifferentResourceOutcomes() {
        for (Choice expected : List.of(Choice.REFUSAL, Choice.PRESSURED_COMPLIANCE, Choice.SEEK_SUPPORT)) {
            SocialSimulation simulation = fixture(new Inventory(2, 0));
            if (expected != Choice.REFUSAL)
                simulation.configureAutonomy(1, pressure(expected == Choice.SEEK_SUPPORT ? 0.9 : 0));
            SocialInteraction.Outcome outcome = simulation.interact(request());
            SocialState state = simulation.state();
            Decision decision = state.residents().get(1).lastDecision();
            assertEquals(expected, decision.choice());
            assertFalse(decision.economicallyWilling());
            boolean transferred = expected == Choice.PRESSURED_COMPLIANCE;
            assertEquals(transferred ? SocialInteraction.Outcome.ACCEPTED : SocialInteraction.Outcome.REFUSED, outcome);
            assertEquals(new Inventory(transferred ? 1 : 0, 0), state.residents().get(0).inventory());
            assertEquals(new Inventory(transferred ? 1 : 2, 0), state.residents().get(1).inventory());
            assertEquals(transferred ? 1 : 0, state.metrics().pressuredTransfers());
            assertEquals(0, state.metrics().gifts());
            assertEquals(0, state.metrics().trades());
        }
    }

    @Test
    void pressuredTransferIsNotReplayedOrLearnedAsVoluntaryHelp() {
        SocialSimulation simulation = fixture(new Inventory(2, 0));
        simulation.configureAutonomy(1, pressure(0));
        simulation.interact(request());
        SocialState committed = simulation.state();
        assertEquals(PersonalMemory.Kind.PRESSURED_TRANSFER, committed.events().getLast().kind());
        SocialSimulation restored = SocialSimulation.restore(committed);
        assertEquals(SocialInteraction.Outcome.DUPLICATE, restored.interact(request()));
        assertEquals(committed, restored.state());
        simulation.tick();
        restored.tick();
        assertEquals(simulation.state(), restored.state());
        for (Resident resident : restored.state().residents()) {
            assertEquals(0.5, resident.beliefs().value(BeliefSystem.Topic.COOPERATION));
            assertEquals(0, resident.relationships().get(1 - resident.id()).gratitude());
            assertEquals(0, resident.relationships().get(1 - resident.id()).trust());
        }
    }

    @Test
    void voluntaryGiftStillImprovesOnlyRecipientExperience() {
        SocialSimulation simulation = fixture(new Inventory(5, 0));
        simulation.interact(request());
        SocialState committed = simulation.state();
        assertEquals(Choice.VOLUNTARY, committed.residents().get(1).lastDecision().choice());
        assertEquals(Reason.CAN_SPARE_RESOURCE, committed.residents().get(1).lastDecision().reason());
        assertTrue(committed.residents().get(1).lastDecision().economicallyWilling());
        assertEquals(1, committed.metrics().gifts());
        assertEquals(0, committed.metrics().pressuredTransfers());
        simulation.tick();
        assertTrue(simulation.state().residents().get(0).relationships().get(1).gratitude() > 0);
    }

    @Test
    void beneficialBarterUnderThreatDoesNotEarnVoluntaryTradeCredit() {
        SocialSimulation simulation = fixture(new Inventory(5, 0), new Inventory(0, 5));
        simulation.configureAutonomy(1, pressure(0));
        assertEquals(SocialInteraction.Outcome.ACCEPTED, simulation.interact(new SocialInteraction.Proposal(
                1, 0, 1, new Inventory(1, 0), new Inventory(0, 1))));
        SocialState state = simulation.state();
        assertTrue(state.residents().get(1).lastDecision().economicallyWilling());
        assertEquals(Reason.PRESSURE_PRESENT, state.residents().get(1).lastDecision().reason());
        assertEquals(1, state.metrics().pressuredTransfers());
        assertEquals(0, state.metrics().trades());
        assertEquals(new Inventory(4, 1), state.residents().get(0).inventory());
        assertEquals(new Inventory(1, 4), state.residents().get(1).inventory());
        simulation.tick();
        assertEquals(0, simulation.state().residents().get(0).relationships().get(1).trust());
        assertEquals(0, simulation.state().residents().get(1).relationships().get(0).trust());
    }

    @Test
    void interventionsCannotRewritePastMotivesOrBypassMissingResources() {
        SocialSimulation simulation = fixture(new Inventory(2, 0));
        Context pressure = pressure(0);
        simulation.configureAutonomy(1, pressure);
        simulation.interact(request());
        simulation.configureAutonomy(1, Context.neutral());
        Resident resident = simulation.state().residents().get(1);
        assertEquals(Context.neutral(), resident.autonomy());
        assertEquals(pressure, resident.lastDecision().contextAtDecision());
        assertEquals(Choice.PRESSURED_COMPLIANCE, resident.lastDecision().choice());
        simulation.configureAutonomy(1, pressure);
        assertEquals(SocialInteraction.Outcome.INVALID, simulation.interact(new SocialInteraction.Proposal(
                2, 0, 1, Inventory.EMPTY, new Inventory(2, 0))));
        assertEquals(new Inventory(1, 0), simulation.state().residents().get(1).inventory());
        assertEquals(1, simulation.state().metrics().pressuredTransfers());
        assertThrows(IllegalArgumentException.class, () -> simulation.configureAutonomy(0, pressure));
        assertThrows(IllegalArgumentException.class, () -> simulation.configureAutonomy(1,
                new Context(2, 0.5, 0.5, 1, 1, 0, 0.5, 0.5)));
    }

    @Test
    void neutralSettlementsDoNotInventPressureOrChangeIdentityAfterRestore() {
        SocialSimulation simulation = SocialSimulation.create(93, 10);
        simulation.advance(250);
        SocialState state = simulation.state();
        assertEquals(0, state.metrics().pressuredTransfers());
        assertTrue(state.residents().stream().allMatch(resident ->
                resident.autonomy().equals(Context.neutral())
                        && resident.lastDecision().choice() != Choice.PRESSURED_COMPLIANCE));
        SocialSimulation restored = SocialSimulation.restore(state);
        simulation.advance(50);
        restored.advance(50);
        assertEquals(simulation.state(), restored.state());
        for (int i = 0; i < state.residents().size(); i++)
            assertEquals(state.residents().get(i).biology(), restored.state().residents().get(i).biology());
    }

    private static Context pressure(double support) {
        return new Context(0, 0.5, 0.5, 0.9, 0.9, support, 0.5, 0.5);
    }

    private static SocialInteraction.Proposal request() {
        return new SocialInteraction.Proposal(1, 0, 1, Inventory.EMPTY, new Inventory(1, 0));
    }

    private static SocialSimulation fixture(Inventory recipientInventory) {
        return fixture(Inventory.EMPTY, recipientInventory);
    }

    private static SocialSimulation fixture(Inventory initiatorInventory, Inventory recipientInventory) {
        List<Resident> residents = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            residents.add(new Resident(i, new Position(7, 7 + i), 0.2, 0.2, 0.1, 1,
                    i == 0 ? initiatorInventory : recipientInventory,
                    PersonalMemory.empty(i), KnowledgeBase.empty(), RelationshipGraph.empty(),
                    BeliefSystem.empty(), ReflectionSystem.empty(), List.of(), 100, "FIXTURE"));
        }
        int food = initiatorInventory.food() + recipientInventory.food();
        int water = initiatorInventory.water() + recipientInventory.water();
        long gathers = (food + water + 1) / 2;
        return SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, 42, 0, 42,
                gathers + 1, 1, Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, new Position(0, 0), 100 - food),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100 - water)),
                new Ledger(100, 100, food, water, 0, 0),
                new Metrics(0, gathers, 0, 0, 0, 0, 0, 0, 0), List.of()));
    }
}
