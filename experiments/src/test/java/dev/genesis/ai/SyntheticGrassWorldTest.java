package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.CandidatePolicyV3;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Small fixed fixture seeds only; corrected synthetic behavior, not native loot/RNG equivalence or evaluation. */
class SyntheticGrassWorldTest {
    @Test void nonGrassActionsRetainOriginalObservationsRewardsTimingAndLedgers() {
        for (int family = 0; family < 3; family++) {
            var old = new SyntheticResidualWorld(17, family);
            var corrected = new SyntheticGrassWorld(17, family);
            var choices = new Random(23 + family);
            for (int step = 0; step < 24 && old.alive(); step++) {
                boolean oldSensor = step % 2 == 0;
                var view = old.observe(oldSensor); var actual = corrected.observe(oldSensor);
                assertEquals(view, actual);
                var legal = (oldSensor ? CandidatePolicyV2.candidates(view) : CandidatePolicyV3.candidates(view)).stream()
                        .filter(action -> action.kind() != Kind.HARVEST || view.blocks().stream().noneMatch(cell ->
                                cell.position().equals(action.target()) && cell.blockId().equals("minecraft:short_grass"))).toList();
                var action = legal.get(choices.nextInt(legal.size()));
                double expected = old.execute(view, action, "non-grass-parity");
                double reward = corrected.execute(actual, action, "non-grass-parity");
                assertEquals(Double.doubleToLongBits(expected), Double.doubleToLongBits(reward));
                var metrics = new HashMap<>(corrected.metrics());
                assertEquals(0, metrics.remove("grassBlocksRemoved")); assertEquals(0, metrics.remove("grassEmptyDrops"));
                assertEquals(old.metrics(), metrics); assertEquals(old.observe(oldSensor), corrected.observe(oldSensor));
                assertEquals(old.lastOutcome(), corrected.lastOutcome());
                assertEquals(old.lastResourceDeltas(), corrected.lastResourceDeltas());
                old.assertBalance(); corrected.assertBalance();
            }
        }
    }

    @Test void bothActualSeedAndEmptyDropRemoveGrassOnceAndOnlyProducedSeedsCanBeDelivered() {
        boolean sawEmpty = false, sawSeed = false; int exercised = 0;
        for (int seed = 17; seed < 81; seed++) {
            var world = new SyntheticGrassWorld(seed, 2);
            var view = world.observe(false);
            var nearby = view.blocks().stream().filter(cell -> cell.blockId().equals("minecraft:short_grass")
                    && Math.abs(cell.position().x() - view.position().x()) <= 1
                    && Math.abs(cell.position().z() - view.position().z()) <= 1).findFirst();
            // Some rotations place the barrel over the only near grass cell. Do not invent a new plant.
            if (nearby.isEmpty()) continue;
            exercised++;
            var target = nearby.orElseThrow().position();
            var action = CandidatePolicyV3.candidates(view).stream().filter(candidate -> candidate.kind() == Kind.HARVEST
                    && target.equals(candidate.target())).findFirst().orElseThrow();
            int expected = SyntheticGrassWorld.shortGrassDrop(seed, 2, target);
            world.execute(view, action, "grass-fixture");
            assertEquals("COMPLETED", world.lastOutcome().result());
            assertEquals(expected == 0 ? "HARVEST_COMPLETED_EMPTY_DROP" : "HARVEST_COMPLETED", world.lastReason());
            assertEquals(1, world.metrics().get("grassBlocksRemoved"));
            assertEquals(expected == 0 ? 1 : 0, world.metrics().get("grassEmptyDrops"));
            var resources = expected == 0 ? Map.<String, Integer>of() : Map.of(SyntheticGrassWorld.SEED, 1);
            assertEquals(resources, world.lastResourceDeltas().get("produced"));
            assertEquals(resources, world.lastResourceDeltas().get("cargo"));
            assertEquals(expected, world.metrics().get("harvested"));
            assertTrue(world.lastResourceDeltas().get("consumed").isEmpty());
            var next = world.observe(false);
            assertEquals("minecraft:air", next.blocks().stream().filter(cell -> cell.position().equals(target)).findFirst().orElseThrow().blockId());
            assertFalse(CandidatePolicyV3.candidates(next).stream().anyMatch(candidate -> candidate.kind() == Kind.HARVEST && target.equals(candidate.target())));
            // Adversarial repeated request from a fresh observation must not roll or produce again.
            world.execute(next, new Intent(next.token(), next.nextSequence(), Kind.HARVEST, target), "grass-fixture");
            assertEquals("CANCELLED", world.lastOutcome().result()); assertEquals("UNSUPPORTED_HARVEST", world.lastReason());
            assertEquals(1, world.metrics().get("grassBlocksRemoved"));
            assertTrue(world.lastResourceDeltas().values().stream().allMatch(Map::isEmpty));
            var depositView = world.observe(false);
            var deposit = CandidatePolicyV3.candidates(depositView).stream().filter(candidate -> candidate.kind() == Kind.DEPOSIT).findFirst().orElseThrow();
            world.execute(depositView, deposit, "grass-fixture");
            assertEquals("COMPLETED", world.lastOutcome().result());
            assertEquals(expected, world.metrics().get("firstDelivered"));
            assertEquals(resources, world.metrics().get("produced"));
            var expectedStore = new HashMap<>(resources); expectedStore.put(SyntheticGrassWorld.PICK, 1);
            assertEquals(expectedStore, world.metrics().get("store")); assertEquals(Map.of(), world.metrics().get("cargo"));
            assertEquals(0, world.metrics().get("eaten")); world.assertBalance();
            sawEmpty |= expected == 0; sawSeed |= expected == 1;
        }
        assertTrue(exercised >= 16, "Too few actual near-grass fixtures were exercised");
        assertTrue(sawEmpty, "Fixture did not exercise an actual successful empty drop");
        assertTrue(sawSeed, "Fixture did not exercise an actual produced and delivered seed");
    }

    @Test void identicalWorldsProduceIdenticalGrassDropsAndSnapshotsRemainImmutable() {
        var first = new SyntheticGrassWorld(29, 2); var second = new SyntheticGrassWorld(29, 2);
        var view = first.observe(false);
        var action = CandidatePolicyV3.candidates(view).stream().filter(candidate -> candidate.kind() == Kind.HARVEST
                && view.blocks().stream().anyMatch(cell -> cell.position().equals(candidate.target())
                && cell.blockId().equals("minecraft:short_grass"))).findFirst().orElseThrow();
        assertEquals(view, second.observe(false));
        assertEquals(Double.doubleToLongBits(first.execute(view, action, "repeatable-grass")),
                Double.doubleToLongBits(second.execute(second.observe(false), action, "repeatable-grass")));
        assertEquals(first.metrics(), second.metrics()); assertEquals(first.observe(false), second.observe(false));
        assertEquals(first.lastOutcome(), second.lastOutcome()); assertEquals(first.lastResourceDeltas(), second.lastResourceDeltas());
        var retained = first.lastResourceDeltas(); var outcome = first.lastOutcome();
        assertThrows(UnsupportedOperationException.class, retained::clear);
        assertThrows(UnsupportedOperationException.class, () -> retained.get("produced").clear());
        assertThrows(UnsupportedOperationException.class, () -> outcome.after().cargo().clear());
        first.assertBalance(); second.assertBalance();
    }
}
