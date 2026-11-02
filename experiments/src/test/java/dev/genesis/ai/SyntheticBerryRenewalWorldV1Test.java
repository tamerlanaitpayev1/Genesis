package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV4;
import org.junit.jupiter.api.Test;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Scripted contract probes, not policy training, learned farming, Minecraft or natural-growth evidence. */
class SyntheticBerryRenewalWorldV1Test {
    private static final String BERRY = "minecraft:sweet_berries";
    private static final Position PLOT = new Position(2, 64, 0), BARREL = new Position(0, 64, -2);
    private static final long DEADLINE = 2400;
    private static void act(SyntheticBerryRenewalWorldV1 world, Kind kind, Position target, String item, int count, long deadline) {
        var view = world.observe(); world.executeUntil(view, new Intent(view.token(), view.nextSequence(), kind, target, item, count), "development-contract-probe", deadline);
    }
    private static void waitRipe(SyntheticBerryRenewalWorldV1 world) {
        while (world.tick() < 2000 && world.observe().blocks().stream().noneMatch(b -> b.position().equals(PLOT) && "3".equals(b.properties().get("age"))))
            act(world, Kind.WAIT, null, "", 0, DEADLINE);
        assertTrue(world.observe().blocks().stream().anyMatch(b -> b.position().equals(PLOT) && "3".equals(b.properties().get("age"))), "development seed must mature before bounded test cutoff");
    }
    @Test void realR2CandidatesOfferOwnedPlantingAndTheBerryIsPaidOnceAtCompletion() {
        var world = new SyntheticBerryRenewalWorldV1(23, 0); var view = world.observe();
        var plant = CandidatePolicyV4.candidates(view).stream().filter(i -> i.kind() == Kind.PLACE && i.resourceId().equals(BERRY)).findFirst().orElseThrow();
        assertEquals(PLOT, plant.target()); world.executeUntil(view, plant, "candidate-contract-probe", 12);
        assertEquals(12, world.tick()); assertEquals("COMPLETED", world.lastOutcome().result());
        assertEquals(0, world.metrics().get("age")); assertEquals(Map.of(), world.metrics().get("cargo"));
        assertEquals(1, world.ledgerSnapshot().planted()); assertEquals(0, world.ledgerSnapshot().eaten());
        var snapshot = world.snapshot(); assertThrows(IllegalArgumentException.class, () -> world.executeUntil(view, plant, "repeated", 30));
        assertEquals(snapshot, world.snapshot());
    }
    @Test void interruptedPlantingRetainsItsBerryAndReportsPendingWithNoFabricatedAfterBody() {
        var world = new SyntheticBerryRenewalWorldV1(23, 0);
        act(world, Kind.PLACE, PLOT, BERRY, 1, 11);
        assertEquals("ACCEPTED", world.lastOutcome().result()); assertNull(world.lastOutcome().after());
        assertEquals(11, world.lastTransition().elapsedTicks()); assertEquals(Map.of(BERRY, 1), world.metrics().get("cargo"));
        assertEquals(-1, world.metrics().get("age")); assertEquals(0, world.ledgerSnapshot().planted());
        var restored = SyntheticBerryRenewalWorldV1.restore(world.snapshot()); assertEquals(world.snapshot(), restored.snapshot());
        var view = restored.observe(); assertEquals("PLACE", view.activeTask());
        assertThrows(IllegalArgumentException.class, () -> restored.executeUntil(view, new Intent(view.token(), view.nextSequence(), Kind.WAIT, null), "no-resume-contract", 30));
    }
    @Test void nativeHarvestContractAndConservativeSecondHarvestFoodCanBeWitnessedWithoutATrainedPolicy() {
        var world = new SyntheticBerryRenewalWorldV1(23, 0);
        act(world, Kind.PLACE, PLOT, BERRY, 1, DEADLINE); waitRipe(world);
        act(world, Kind.HARVEST, PLOT, "", 0, world.tick() + 12);
        assertEquals(1, world.metrics().get("age")); assertEquals(2, world.ledgerSnapshot().produced());
        act(world, Kind.EAT_CARRIED, null, BERRY, 1, DEADLINE); act(world, Kind.EAT_CARRIED, null, BERRY, 1, DEADLINE);
        assertEquals(0, world.ledgerSnapshot().stock()); assertEquals(0, world.ledgerSnapshot().provenMeals());
        waitRipe(world); act(world, Kind.HARVEST, PLOT, "", 0, world.tick() + 12);
        assertEquals(1, world.metrics().get("age")); assertTrue(world.ledgerSnapshot().certifiedStock());
        act(world, Kind.EAT_CARRIED, null, BERRY, 1, DEADLINE);
        assertEquals(2, world.ledgerSnapshot().harvestCount()); assertEquals(1, world.ledgerSnapshot().provenMeals());
        assertTrue(world.ledgerSnapshot().provenRelief() >= 5); assertEquals(4, world.ledgerSnapshot().produced());
    }
    @Test void darkGrowthAndHiddenStockDoNotLeakIntoTheIssuedObservationOrPureActionMask() {
        var needs = new Needs(85, 35, 20, 100);
        var bright = new SyntheticBerryRenewalWorldV1(23, 0, new SyntheticBerryRenewalWorldV1.Config(needs, 0, 0, 0, 15, false));
        var darkStock = new SyntheticBerryRenewalWorldV1(23, 0, new SyntheticBerryRenewalWorldV1.Config(needs, 0, 2, 0, 8, false));
        assertEquals(bright.observe(), darkStock.observe()); assertArrayEquals(BerryObservedCriticV1.features(bright.observe()), BerryObservedCriticV1.features(darkStock.observe()));
        for (int i = 0; i < 100; i++) act(darkStock, Kind.WAIT, null, "", 0, DEADLINE);
        assertEquals(0, darkStock.metrics().get("age"));
        var view = bright.observe(); var withdrawal = new Intent(view.token(), view.nextSequence(), Kind.WITHDRAW, BARREL, BERRY, 1);
        assertTrue(SyntheticBerryRenewalWorldV1.supportedIntent(withdrawal));
        bright.executeUntil(view, withdrawal, "unknown-stock-attempt", DEADLINE);
        assertEquals("CANCELLED", bright.lastOutcome().result()); assertEquals("EMPTY_STOCK", bright.lastTransition().reason());
        assertEquals(0, bright.ledgerSnapshot().stock());
    }
    @Test void completedPlantAndSubsequentGrowthReplayExactlyFromAnImmutableInMemorySnapshot() {
        var a = new SyntheticBerryRenewalWorldV1(71, 0); act(a, Kind.PLACE, PLOT, BERRY, 1, DEADLINE);
        var b = SyntheticBerryRenewalWorldV1.restore(a.snapshot());
        for (int i = 0; i < 80; i++) {
            assertEquals(a.observe(), b.observe()); act(a, Kind.WAIT, null, "", 0, DEADLINE); act(b, Kind.WAIT, null, "", 0, DEADLINE);
            assertEquals(a.snapshot(), b.snapshot());
        }
        assertEquals(1, a.ledgerSnapshot().planted()); assertEquals(0, a.ledgerSnapshot().produced());
    }
    @Test void deathBeforePlantingStopsTheActorAndRetainsTheUnspentItemAfterRestore() {
        var world = new SyntheticBerryRenewalWorldV1(23, 0, new SyntheticBerryRenewalWorldV1.Config(new Needs(95, 0, 0, .01), 1, 0, -1, 15, false));
        act(world, Kind.PLACE, PLOT, BERRY, 1, DEADLINE);
        assertEquals("DIED", world.lastOutcome().result()); assertFalse(world.alive()); assertEquals(2, world.tick());
        assertEquals(1, world.ledgerSnapshot().stock()); assertEquals(0, world.ledgerSnapshot().planted());
        var restored = SyntheticBerryRenewalWorldV1.restore(world.snapshot()); assertFalse(restored.alive());
        assertThrows(IllegalStateException.class, restored::observe);
    }
    @Test void depositWithdrawalAndBarrelMealPreserveTheSameConservationLedger() {
        var world = new SyntheticBerryRenewalWorldV1(23, 0);
        act(world, Kind.DEPOSIT, BARREL, "", 0, DEADLINE);
        assertEquals(Map.of(BERRY, 1), world.metrics().get("store")); assertEquals(1, world.ledgerSnapshot().stock());
        act(world, Kind.WITHDRAW, BARREL, BERRY, 1, DEADLINE); assertEquals(Map.of(BERRY, 1), world.metrics().get("cargo"));
        act(world, Kind.DEPOSIT, BARREL, "", 0, DEADLINE); act(world, Kind.EAT, BARREL, "", 0, DEADLINE);
        assertEquals(1, world.ledgerSnapshot().eaten()); assertEquals(0, world.ledgerSnapshot().stock()); assertEquals(0, world.ledgerSnapshot().provenMeals());
    }
    @Test void unsupportedActionsAreVocabularyMasksAndNotSyntheticNegativeTrainingSamples() {
        var world = new SyntheticBerryRenewalWorldV1(23, 0); var view = world.observe();
        var craft = new Intent(view.token(), view.nextSequence(), Kind.CRAFT, null, "minecraft:bread", 1);
        assertFalse(SyntheticBerryRenewalWorldV1.supportedIntent(craft)); var initial = world.snapshot();
        assertThrows(IllegalArgumentException.class, () -> world.executeUntil(view, craft, "masked", DEADLINE)); assertEquals(initial, world.snapshot());
    }
}
