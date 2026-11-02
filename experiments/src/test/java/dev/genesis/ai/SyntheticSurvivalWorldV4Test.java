package dev.genesis.ai;

import dev.genesis.core.agent.AgentFood;
import dev.genesis.core.agent.AgentMovementV3;
import dev.genesis.core.agent.AgentContainerAccess;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Contract fixtures derived from the native-long executor; these do not launch Minecraft. */
class SyntheticSurvivalWorldV4Test {
    private static final String BERRY = "minecraft:sweet_berries", BREAD = "minecraft:bread", APPLE = "minecraft:apple";
    private static final Needs HEALTHY = new Needs(60, 35, 15, 100);

    private static SyntheticSurvivalWorldV4 world(Needs needs, Map<String, Integer> cargo, Map<String, Integer> store,
                                                 boolean shelter, int interval) {
        return new SyntheticSurvivalWorldV4(23, 0,
                new SyntheticSurvivalWorldV4.Config(needs, cargo, store, shelter, 0, interval));
    }
    private static double number(SyntheticSurvivalWorldV4 world, String key) { return ((Number) world.metrics().get(key)).doubleValue(); }
    private static Map<String, Integer> inventory(SyntheticSurvivalWorldV4 world, String key) {
        @SuppressWarnings("unchecked") var value = (Map<String, Integer>) world.metrics().get(key); return value;
    }
    private static void act(SyntheticSurvivalWorldV4 world, Kind kind, Position target, String item, int count) {
        var view = world.observe(false);
        world.execute(view, new Intent(view.token(), view.nextSequence(), kind, target, item, count), "contract-fixture-v4");
        world.assertBalance();
    }

    @Test void carriedFoodsConsumeExactlyOneItemAfterTwelveBodyTicksWithNativeRelief() {
        for (String item : AgentFood.items()) {
            var world = world(HEALTHY, Map.of(item, 2), Map.of(), false, 1);
            act(world, Kind.EAT_CARRIED, null, item, 1);
            assertEquals(12, number(world, "ticks"));
            assertEquals(12, world.lastOutcome().after().tick());
            assertEquals(60 + 12 * .0006 - (item.equals(BREAD) ? 50 : 35), number(world, "hunger"), 1e-10);
            assertEquals(35 + 12 * .00075, number(world, "thirst"), 1e-10);
            assertEquals(Map.of(item, 1), inventory(world, "cargo"));
            assertEquals(Map.of(item, 1), inventory(world, "consumed"));
            assertEquals("COMPLETED", world.lastOutcome().result());
        }
    }

    @Test void emptyBarrelDoesNotConsumeOwnedBerryButExplicitOwnMealDoes() {
        var world = world(HEALTHY, Map.of(BERRY, 1), Map.of(), false, 1);
        act(world, Kind.EAT, world.barrel, "", 0);
        assertEquals("CANCELLED", world.lastOutcome().result());
        assertEquals("NO_AVAILABLE_FOOD", world.lastReason());
        assertEquals(Map.of(BERRY, 1), inventory(world, "cargo"));
        assertTrue(inventory(world, "consumed").isEmpty());
        act(world, Kind.EAT_CARRIED, null, BERRY, 1);
        assertEquals(24, number(world, "ticks"));
        assertEquals(1, number(world, "eaten"));
        assertTrue(inventory(world, "cargo").isEmpty());
    }

    @Test void barrelFoodPriorityMatchesBreadThenBerryThenAppleAndKeepsOwnedCargo() {
        var world = world(HEALTHY, Map.of(BERRY, 1), Map.of(BREAD, 1, BERRY, 1, APPLE, 1), false, 1);
        act(world, Kind.EAT, world.barrel, "", 0);
        assertEquals(Map.of(BREAD, 1), inventory(world, "consumed"));
        assertEquals(Map.of(BERRY, 1), inventory(world, "cargo"));
        assertEquals(10.0072, number(world, "hunger"), 1e-10);
        act(world, Kind.EAT, world.barrel, "", 0);
        assertEquals(Map.of(BREAD, 1, BERRY, 1), inventory(world, "consumed"));
        assertEquals(0, number(world, "hunger"));
    }

    @Test void deathBeforeMealCompletionRetainsFoodAndCannotBeReplayedOrRevived() {
        var world = world(new Needs(95, 0, 0, .01), Map.of(BERRY, 1), Map.of(), false, 1);
        var before = world.observe(false);
        var action = new Intent(before.token(), before.nextSequence(), Kind.EAT_CARRIED, null, BERRY, 1);
        world.execute(before, action, "contract-fixture-v4");
        assertEquals(2, number(world, "ticks"));
        assertFalse(world.alive()); assertEquals("DIED", world.lastOutcome().result());
        assertEquals("DIED_BEFORE_WORK", world.lastReason());
        assertEquals(Map.of(BERRY, 1), inventory(world, "cargo"));
        assertTrue(inventory(world, "consumed").isEmpty());
        assertThrows(IllegalStateException.class, () -> world.observe(false));
        assertThrows(IllegalArgumentException.class, () -> world.execute(before, action, "late-result"));
        world.assertBalance();
    }

    @Test void thresholdCrossingUses95AndNativeDamageAndRecoveryOnEachTick() {
        var world = world(new Needs(94.998, 0, 0, 99), Map.of(), Map.of(), false, 1);
        for (int i = 0; i < 3; i++) act(world, Kind.WAIT, null, "", 0);
        assertEquals(99.003, number(world, "health"), 1e-10);
        act(world, Kind.WAIT, null, "", 0);
        assertEquals(95.0004, number(world, "hunger"), 1e-10);
        assertEquals(98.998, number(world, "health"), 1e-10);
    }

    @Test void observedNativeRestCaseNeeds211OpenTicksOr105ShelteredTicks() {
        var open = world(new Needs(45.252, .2985, 15.168, 100), Map.of(), Map.of(), false, 1);
        act(open, Kind.REST, null, "", 0);
        assertEquals(211, number(open, "ticks"));
        assertEquals(9.9774, number(open, "fatigue"), 1e-10);
        assertEquals(45.3786, number(open, "hunger"), 1e-10);
        assertEquals("COMPLETED", open.lastOutcome().result());
        var sheltered = world(new Needs(45.252, .2985, 15.168, 100), Map.of(), Map.of(), true, 1);
        act(sheltered, Kind.REST, null, "", 0);
        assertEquals(105, number(sheltered, "ticks"));
        assertEquals(9.96, number(sheltered, "fatigue"), 1e-10);
    }

    @Test void restedResidentStillHasOneNativeWorkTickAndRestCannotHealAfterDeath() {
        var rested = world(new Needs(0, 0, 5, 100), Map.of(), Map.of(), false, 1);
        act(rested, Kind.REST, null, "", 0);
        assertEquals(1, number(rested, "ticks")); assertEquals(4.9754, number(rested, "fatigue"), 1e-10);
        var dying = world(new Needs(95, 0, 15, .005), Map.of(), Map.of(), false, 1);
        act(dying, Kind.REST, null, "", 0);
        assertEquals("DIED", dying.lastOutcome().result());
        assertEquals(15.0004, number(dying, "fatigue"), 1e-10);
    }

    @Test void drinkUses55ReliefAfterTwelveWorkTicks() {
        var world = world(new Needs(0, 70, 0, 100), Map.of(), Map.of(), false, 1);
        var water = world.observe(false).blocks().stream().filter(b -> b.blockId().equals("minecraft:water")).findFirst().orElseThrow();
        act(world, Kind.DRINK, water.position(), "", 0);
        assertEquals(12, number(world, "ticks")); assertEquals(15.009, number(world, "thirst"), 1e-10);
        assertEquals(1, number(world, "drinks"));
    }

    @Test void decisionCadenceDoesNotRewriteTerminalEpisodeOrAllowZeroTimeWaitLoop() {
        var world = world(HEALTHY, Map.of(BERRY, 1), Map.of(), false, 10);
        act(world, Kind.EAT_CARRIED, null, BERRY, 1);
        assertEquals(12, world.lastOutcome().after().tick());
        assertEquals(20, number(world, "ticks"));
        assertEquals(25.012, number(world, "hunger"), 1e-10);
        act(world, Kind.WAIT, null, "", 0);
        assertEquals(20, world.lastOutcome().after().tick());
        assertEquals(30, number(world, "ticks"));
    }

    @Test void replayMissingFoodAndUnsupportedAgricultureCannotMutateState() {
        var world = world(HEALTHY, Map.of(BERRY, 1), Map.of(), false, 1);
        var view = world.observe(false); var action = new Intent(view.token(), view.nextSequence(), Kind.EAT_CARRIED, null, BERRY, 1);
        world.execute(view, action, "contract-fixture-v4");
        var state = world.metrics();
        assertThrows(IllegalArgumentException.class, () -> world.execute(view, action, "replay"));
        var next = world.observe(false);
        assertThrows(IllegalArgumentException.class, () -> world.execute(next,
                new Intent(next.token(), next.nextSequence(), Kind.EAT_CARRIED, null, BERRY, 1), "empty"));
        var soil = next.blocks().stream().filter(b -> b.blockId().equals("minecraft:dirt")).findFirst().orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> world.execute(next,
                new Intent(next.token(), next.nextSequence(), Kind.TILL, soil.position()), "unsupported"));
        assertEquals(state, world.metrics()); assertFalse(SyntheticSurvivalWorldV4.supportedAction(Kind.TILL));
        assertFalse(SyntheticSurvivalWorldV4.supportedAction(Kind.PLACE));
        assertFalse(SyntheticSurvivalWorldV4.supportedIntent(new Intent(next.token(), next.nextSequence(), Kind.WITHDRAW,
                world.barrel, "minecraft:oak_planks", 1)));
        assertTrue(SyntheticSurvivalWorldV4.supportedIntent(new Intent(next.token(), next.nextSequence(), Kind.WITHDRAW,
                world.barrel, BERRY, 1)));
    }

    @Test void fullBarrelCancelsWholeDepositWithoutLosingOrPartlyMovingCargo() {
        var world = world(HEALTHY, Map.of(BERRY, 1), Map.of("minecraft:coal", 1728), false, 1);
        act(world, Kind.DEPOSIT, world.barrel, "", 0);
        assertEquals("CANCELLED", world.lastOutcome().result()); assertEquals("BARREL_FULL", world.lastReason());
        assertEquals(Map.of(BERRY, 1), inventory(world, "cargo"));
        assertEquals(Map.of("minecraft:coal", 1728), inventory(world, "store"));
        assertEquals(0, number(world, "firstDelivered"));
    }

    @Test void knownOwnBarrelAccessDoesNotExposeContentsToPolicy() {
        var world = world(HEALTHY, Map.of(BERRY, 1), Map.of(BREAD, 7), false, 1);
        var barrel = world.observe(false).blocks().stream().filter(b -> b.position().equals(world.barrel)).findFirst().orElseThrow();
        assertEquals(Map.of(AgentContainerAccess.PROPERTY, AgentContainerAccess.AVAILABLE), barrel.properties());
        assertEquals(Map.of(BERRY, 1), world.observe(false).cargo());
    }

    @Test void deathDuringTravelKeepsLastCompletedEndpointAndDoesNotCreditMove() {
        var world = world(new Needs(95, 0, 0, .01), Map.of(), Map.of(), false, 1);
        var view = world.observe(false); var target = AgentMovementV3.destinations(view).getFirst();
        world.execute(view, new Intent(view.token(), view.nextSequence(), Kind.MOVE, target), "contract-fixture-v4");
        assertEquals("DIED", world.lastOutcome().result());
        assertEquals(view.position(), world.lastOutcome().after().position());
        assertEquals(0, number(world, "completedMoves"));
        assertEquals(2, number(world, "ticks")); world.assertBalance();
    }

    @Test void activeHorizonBeforeMealCommitLeavesPendingIntentAndOwnedFoodUnchanged() {
        var world = world(HEALTHY, Map.of(BERRY, 1), Map.of(), false, 10);
        var view = world.observe(false); var action = new Intent(view.token(), view.nextSequence(), Kind.EAT_CARRIED, null, BERRY, 1);
        world.executeUntil(view, action, "contract-fixture-v4", 5);
        assertEquals(5, world.tick()); assertTrue(world.cutoffReached());
        assertEquals("ACCEPTED", world.lastOutcome().result()); assertNull(world.lastOutcome().after());
        assertEquals("ACTIVE_HORIZON", world.lastReason());
        assertEquals(Map.of(BERRY, 1), inventory(world, "cargo")); assertTrue(inventory(world, "consumed").isEmpty());
        assertEquals(0, number(world, "cancelled")); assertEquals(0, number(world, "eaten"));
        assertEquals(0, world.lastFoodRelief()); assertEquals(0, world.lastFoodCompletedMeals());
        var pending = world.observe(false); assertEquals("EAT_CARRIED", pending.activeTask());
        assertThrows(IllegalArgumentException.class, () -> world.executeUntil(pending,
                new Intent(pending.token(), pending.nextSequence(), Kind.WAIT, null), "cannot-resume-pending", 20));
        world.assertBalance();
    }

    @Test void mealCompletingExactlyAtHorizonIsCommittedOnceWithoutPostHorizonTicks() {
        var world = world(HEALTHY, Map.of(BERRY, 1), Map.of(), false, 10);
        var view = world.observe(false); var action = new Intent(view.token(), view.nextSequence(), Kind.EAT_CARRIED, null, BERRY, 1);
        world.executeUntil(view, action, "contract-fixture-v4", 12);
        assertEquals(12, world.tick()); assertTrue(world.cutoffReached());
        assertEquals("COMPLETED", world.lastOutcome().result()); assertEquals(12, world.lastOutcome().after().tick());
        assertEquals(Map.of(BERRY, 1), inventory(world, "consumed")); assertTrue(inventory(world, "cargo").isEmpty());
        assertEquals("", world.metrics().get("pendingKind")); world.assertBalance();
    }

    @Test void restTruncatedAt180TicksReproducesRecordedNativePartialBodyWithoutClaimingCompletion() {
        var world = world(new Needs(45.252, .2985, 15.168, 100), Map.of(), Map.of(), false, 10);
        var view = world.observe(false);
        world.executeUntil(view, new Intent(view.token(), view.nextSequence(), Kind.REST, null), "native-partial-fixture", 180);
        assertEquals(180, world.tick()); assertTrue(world.cutoffReached());
        assertEquals(10.740, number(world, "fatigue"), 1e-10);
        assertEquals(45.360, number(world, "hunger"), 1e-10);
        assertEquals(.4335, number(world, "thirst"), 1e-10);
        assertEquals("ACCEPTED", world.lastOutcome().result()); assertNull(world.lastOutcome().after());
        assertEquals(0, number(world, "cancelled"));
    }

    @Test void travelCutoffDoesNotInventRequestedDestinationOrCompletedSpatialMemory() {
        var world = world(HEALTHY, Map.of(), Map.of(), false, 10);
        var view = world.observe(false); var target = AgentMovementV3.destinations(view).getFirst();
        world.executeUntil(view, new Intent(view.token(), view.nextSequence(), Kind.MOVE, target), "partial-route", 5);
        var after = world.observe(false);
        assertEquals(view.position(), after.position()); assertNotEquals(target, after.position());
        assertEquals("ACCEPTED", world.lastOutcome().result()); assertNull(world.lastOutcome().after());
        assertTrue(after.spatialMemory().cells().isEmpty()); assertEquals(0, number(world, "completedMoves"));
    }

    @Test void foodMetricCountsActualReliefAndSeparatesWasteWithoutChangingActionEligibility() {
        var wasted = world(new Needs(0, 0, 0, 100), Map.of(BERRY, 1), Map.of(), false, 1);
        act(wasted, Kind.EAT_CARRIED, null, BERRY, 1);
        assertEquals("COMPLETED", wasted.lastOutcome().result());
        assertEquals(BERRY, wasted.lastFoodItem()); assertEquals(1, wasted.lastFoodCompletedMeals());
        assertEquals(.0072, wasted.lastFoodRelief(), 1e-10);
        assertEquals(0, number(wasted, "usefulMeals")); assertEquals(1, number(wasted, "wastedMeals"));
        var useful = world(new Needs(20, 0, 0, 100), Map.of(BERRY, 1), Map.of(), false, 1);
        act(useful, Kind.EAT_CARRIED, null, BERRY, 1);
        assertEquals(20.0072, useful.lastFoodRelief(), 1e-10);
        assertEquals(20.0072, number(useful, "foodRelief"), 1e-10);
        assertEquals(1, number(useful, "usefulMeals")); assertEquals(0, number(useful, "wastedMeals"));
        act(useful, Kind.WAIT, null, "", 0);
        assertEquals(0, useful.lastFoodRelief()); assertEquals("", useful.lastFoodItem());
        assertEquals(20.0072, number(useful, "foodRelief"), 1e-10);
    }
}
