package dev.genesis.ai;

import dev.genesis.core.agent.AgentSensorV3;
import dev.genesis.core.agent.CandidatePolicyV3;
import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Scripted executor unit cases and bounded synthetic checks, never evidence of autonomous native supply. */
class PhysicalAgentTrainingV3Test {
    @Test void observationsContainOnlyRequestedVisibleCellsAndOccludedResourcesAreNotInjected() {
        for (int family = 0; family < 3; family++) {
            var world = new SyntheticExplorationWorld(3_100_001, family); var view = world.observe(false);
            assertTrue(view.blocks().size() <= 64);
            assertTrue(view.blocks().stream().allMatch(b -> AgentSensorV3.targets(view.position()).contains(b.position()) && world.visible(view.position(), b.position())));
            assertEquals(1, view.cargo().get(SyntheticExplorationWorld.PICK));
        }
        var deadEnd = new SyntheticExplorationWorld(3_100_002, 1);
        assertFalse(deadEnd.visible(deadEnd.origin, deadEnd.bush));
        assertFalse(deadEnd.observe(false).blocks().stream().anyMatch(b -> b.position().equals(deadEnd.bush)));
    }

    @Test void randomLegalOutcomesKeepRealSyntheticLedgersAndOnlyOwnTerminalSpatialMemory() {
        for (int family = 0; family < 3; family++) {
            var world = new SyntheticExplorationWorld(3_100_001, family); var random = new Random(41 + family);
            for (int step = 0; step < 40 && world.alive(); step++) {
                var view = world.observe(false); var legal = CandidatePolicyV3.candidates(view); var action = legal.get(random.nextInt(legal.size()));
                assertTrue(Double.isFinite(world.execute(view, action, "scripted-unit-random"))); world.assertBalance();
                var next = world.observe(false);
                assertEquals(step + 1, next.spatialMemory().lastProcessedSequence()); assertTrue(next.spatialMemory().cells().size() <= 64);
                assertEquals(SyntheticExplorationWorld.OWNER, next.spatialMemory().ownerId());
                assertEquals(step + 1, next.memory().episodes().getLast().sequence());
            }
        }
    }

    @Test void movingToANewCellHasNoPositivePositionReward() {
        var world = new SyntheticExplorationWorld(3_100_001, 2); var before = world.observe(false);
        var move = CandidatePolicyV3.candidates(before).stream().filter(a -> a.kind() == Kind.MOVE).findFirst().orElseThrow();
        double reward = world.execute(before, move, "scripted-unit-move");
        assertTrue(reward < 0); assertEquals(0, ((Number) world.metrics().get("harvested")).intValue());
        assertEquals(0, ((Number) world.metrics().get("firstDelivered")).intValue());
    }

    @Test void harvestedCargoIsPaidOnceAndWithdrawalRedepositCannotCreateDeliveryCredit() {
        var world = new SyntheticExplorationWorld(3_100_001, 2);
        actAt(world, world.bush, Kind.HARVEST, ""); actAt(world, world.barrel, Kind.DEPOSIT, "");
        assertEquals(2, ((Number) world.metrics().get("harvested")).intValue());
        assertEquals(2, ((Number) world.metrics().get("firstDelivered")).intValue());
        actAt(world, world.barrel, Kind.WITHDRAW, SyntheticExplorationWorld.BERRY);
        actAt(world, world.barrel, Kind.WITHDRAW, SyntheticExplorationWorld.BERRY);
        double reward = actAt(world, world.barrel, Kind.DEPOSIT, "");
        assertTrue(reward < 0); assertEquals(2, ((Number) world.metrics().get("firstDelivered")).intValue()); world.assertBalance();
    }

    @Test void stoppingOrImprovingReturnWithoutSupplyCannotPassPromotionGate() {
        var baseline = totals(4, 2, 1, 1, 100);
        assertFalse(PhysicalAgentTrainingV3.eligible(baseline, totals(0, 0, 0, 1, 100)));
        assertFalse(PhysicalAgentTrainingV3.eligible(baseline, totals(6, 2, 2, 1, 100)));
        assertFalse(PhysicalAgentTrainingV3.eligible(baseline, totals(6, 4, 2, 1, 99)));
        assertTrue(PhysicalAgentTrainingV3.eligible(baseline, totals(6, 4, 2, 1, 100)));
    }

    @Test void collectionAndEvaluationLimitsAreEnforcedBeforeUnboundedWork() {
        assertDoesNotThrow(PhysicalAgentTrainingV3.Config::defaults);
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentTrainingV3.Config(8, 4, 8, 4, 96, 180));
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentTrainingV3.Config(8, 3, 8, 4, 97, 180));
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentTrainingV3.Config(8, 3, 8, 4, 96, 181));
        var budget = new PhysicalAgentTrainingV3.Budget(180);
        for (int i = 0; i < PhysicalAgentTrainingV3.MAX_TOTAL_STEPS; i++) budget.step();
        assertThrows(IllegalStateException.class, budget::step);
    }

    @Test void evidenceWriterRejectsNonfiniteNumbersAndEscapesControlCharacters() {
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentTrainingV3.json(Double.NaN));
        assertEquals("\"a\\u0001\\u000ab\"", PhysicalAgentTrainingV3.json("a\u0001\nb"));
    }

    @Test void aggregateEvidenceRetainsUnequalDurationAndWorstFinalNeeds() {
        var first = new SyntheticExplorationWorld(3_100_001, 2); var second = new SyntheticExplorationWorld(3_100_002, 2);
        var firstView = first.observe(false); first.execute(firstView, new Intent(firstView.token(), firstView.nextSequence(), Kind.WAIT, null), "scripted-unit-wait");
        var secondView = second.observe(false); second.execute(secondView, new Intent(secondView.token(), secondView.nextSequence(), Kind.REST, null), "scripted-unit-rest");
        var a = first.metrics(); var b = second.metrics(); var aggregate = PhysicalAgentTrainingV3.totals(List.of(a, b));
        assertEquals(60.0, aggregate.get("ticks"));
        assertEquals(Math.min(((Number) a.get("health")).doubleValue(), ((Number) b.get("health")).doubleValue()), aggregate.get("minimumFinalHealth"));
        assertEquals(Math.max(((Number) a.get("hunger")).doubleValue(), ((Number) b.get("hunger")).doubleValue()), aggregate.get("maximumFinalHunger"));
    }

    private static Map<String, Object> totals(int harvested, int delivered, int eaten, int alive, int health) {
        return Map.of("harvested", harvested, "firstDelivered", delivered, "eaten", eaten, "alive", alive, "health", health);
    }
    private static double actAt(SyntheticExplorationWorld world, Position target, Kind kind, String item) {
        for (int attempt = 0; attempt < 20; attempt++) {
            var view = world.observe(false); var legal = CandidatePolicyV3.candidates(view);
            var action = legal.stream().filter(a -> a.kind() == kind && target.equals(a.target()) && item.equals(a.resourceId())).findFirst();
            if (action.isPresent()) return world.execute(view, action.get(), "scripted-unit-resource");
            var move = legal.stream().filter(a -> a.kind() == Kind.MOVE)
                    .min(Comparator.comparingDouble(a -> distance(a.target(), target))).orElseThrow();
            world.execute(view, move, "scripted-unit-approach");
        }
        throw new AssertionError("Scripted unit approach exceeded20 actions");
    }
    private static double distance(Position a, Position b) { return Math.hypot(a.x() - b.x(), a.z() - b.z()); }
}
