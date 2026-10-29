package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.CandidatePolicyV3;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Random;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Small fixture seeds only; no training/heldout evaluation and no native-Minecraft claims. */
class SyntheticResidualWorldTest {
    @Test void diagnosticsPreserveOriginalWorldInputsDynamicsRewardsAndCountersForBothSensors() {
        for (int family = 0; family < 3; family++) {
            var original = new SyntheticExplorationWorld(17, family);
            var diagnostic = new SyntheticResidualWorld(17, family);
            var choices = new Random(23 + family);
            assertNull(diagnostic.lastOutcome()); assertEquals("NONE", diagnostic.lastReason());
            assertTrue(diagnostic.lastBeforeMetrics().isEmpty()); assertTrue(diagnostic.lastResourceDeltas().isEmpty());
            for (int step = 0; step < 32 && original.alive(); step++) {
                boolean oldSensor = step % 2 == 0;
                var view = original.observe(oldSensor); var copyView = diagnostic.observe(oldSensor);
                assertEquals(view, copyView, "A diagnostic field leaked into the issued policy observation");
                var legal = oldSensor ? CandidatePolicyV2.candidates(view) : CandidatePolicyV3.candidates(view);
                var action = legal.get(choices.nextInt(legal.size()));
                var metricsBefore = original.metrics();
                double expected = original.execute(view, action, "diagnostic-parity");
                double actual = diagnostic.execute(copyView, action, "diagnostic-parity");
                assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(actual), "Reward math changed");
                assertEquals(original.metrics(), diagnostic.metrics(), "Resource, need, clock or action counters changed");
                assertEquals(original.observe(oldSensor), diagnostic.observe(oldSensor), "Physics, memory or feedback changed");
                assertEquals(metricsBefore, diagnostic.lastBeforeMetrics());
                assertEquals(original.metrics(), diagnostic.lastAfterMetrics());
                assertEquals(original.observe(oldSensor).memory().episodes().getLast(), diagnostic.lastOutcome());
                assertEquals(action.sequence(), diagnostic.lastOutcome().sequence());
                original.assertBalance(); diagnostic.assertBalance();
            }
        }
    }

    @Test void successfulEquipReportsActualBodyAndSeparateItemVersusDurabilityDeltas() {
        var world = new SyntheticResidualWorld(23, 2); var view = world.observe(false);
        var action = CandidatePolicyV3.candidates(view).stream().filter(value -> value.kind() == Kind.EQUIP
                && value.resourceId().equals(SyntheticResidualWorld.PICK)).findFirst().orElseThrow();
        world.execute(view, action, "diagnostic-equip");
        var outcome = world.lastOutcome();
        assertEquals("COMPLETED", outcome.result()); assertEquals("EQUIP_COMPLETED", world.lastReason());
        assertEquals("NONE", world.lastDeathReason());
        assertEquals(view.position(), outcome.before().body().position()); assertEquals(view.position(), outcome.after().position());
        assertEquals(view.tick() + 1, outcome.after().tick());
        assertEquals(1, outcome.before().body().cargo().get(SyntheticResidualWorld.PICK));
        assertFalse(outcome.after().cargo().containsKey(SyntheticResidualWorld.PICK));
        assertEquals(Map.of(SyntheticResidualWorld.PICK, -1), world.lastResourceDeltas().get("cargo"));
        assertEquals(Map.of(SyntheticResidualWorld.PICK, 59), world.lastResourceDeltas().get("toolsRemainingUses"));
        assertTrue(world.lastResourceDeltas().get("produced").isEmpty());
        assertTrue(world.lastResourceDeltas().get("consumed").isEmpty());
        assertEquals(world.observe(false).memory().episodes().getLast(), outcome); world.assertBalance();
    }

    @Test void emptyFoodStockProducesActualCancellationAndNoInventedResourceChangeOrFeedback() {
        var world = new SyntheticResidualWorld(29, 0); var view = world.observe(false);
        var action = CandidatePolicyV3.candidates(view).stream().filter(value -> value.kind() == Kind.EAT).findFirst().orElseThrow();
        world.execute(view, action, "diagnostic-empty-food");
        var outcome = world.lastOutcome();
        assertEquals("CANCELLED", outcome.result()); assertEquals("EMPTY_STOCK", world.lastReason());
        assertEquals(view.tick(), outcome.before().body().tick()); assertTrue(outcome.after().tick() > view.tick());
        assertEquals(0, ((Number) world.lastBeforeMetrics().get("cancelled")).intValue());
        assertEquals(1, ((Number) world.lastAfterMetrics().get("cancelled")).intValue());
        assertEquals(0, ((Number) world.lastAfterMetrics().get("eaten")).intValue());
        assertTrue(world.lastResourceDeltas().values().stream().allMatch(Map::isEmpty));
        assertEquals("Synthetic executor could not perform selected work", world.observe(false).feedback().detail());
        assertNotEquals(world.lastReason(), world.observe(false).feedback().detail(), "Diagnostic reason leaked into original policy input");
        world.assertBalance();
    }

    @Test void noRouteUsesTheRealFailureBranchAndSnapshotsRemainImmutableAcrossLaterActions() {
        var world = new SyntheticResidualWorld(17, 0); var view = world.observe(false);
        var blocked = view.blocks().stream().filter(value -> value.blockId().equals("minecraft:bedrock")).findFirst().orElseThrow();
        // Deliberate executor rejection fixture, not a model-chosen candidate or a training demonstration.
        world.execute(view, new Intent(view.token(), view.nextSequence(), Kind.MOVE, blocked.position()), "diagnostic-no-route");
        assertEquals("NO_ROUTE", world.lastReason()); assertEquals("CANCELLED", world.lastOutcome().result());
        assertEquals(view.position(), world.lastOutcome().after().position());
        var retained = world.lastAfterMetrics(); var retainedEpisode = world.lastOutcome(); var retainedDeltas = world.lastResourceDeltas();
        assertThrows(UnsupportedOperationException.class, retained::clear);
        assertThrows(UnsupportedOperationException.class, () -> ((Map<?, ?>) retained.get("cargo")).clear());
        assertThrows(UnsupportedOperationException.class, retainedDeltas::clear);
        assertThrows(UnsupportedOperationException.class, () -> retainedDeltas.get("cargo").clear());
        assertThrows(UnsupportedOperationException.class, () -> retainedEpisode.after().cargo().clear());
        var next = world.observe(false);
        world.execute(next, new Intent(next.token(), next.nextSequence(), Kind.WAIT, null), "diagnostic-wait");
        assertEquals("WAIT_COMPLETED", world.lastReason()); assertEquals("COMPLETED", world.lastOutcome().result());
        assertEquals(1L, ((Number) retained.get("steps")).longValue());
        assertEquals(2L, ((Number) world.lastAfterMetrics().get("steps")).longValue());
        assertEquals("CANCELLED", retainedEpisode.result());
        assertTrue(retainedDeltas.values().stream().allMatch(Map::isEmpty)); world.assertBalance();
    }
}
