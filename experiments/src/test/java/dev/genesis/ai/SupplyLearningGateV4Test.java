package dev.genesis.ai;

import dev.genesis.core.agent.AgentExperience;
import org.junit.jupiter.api.Test;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Artificial metric and protocol fixtures only; no training/validation/reserved worlds are constructed. */
class SupplyLearningGateV4Test {
    private static Map<String, Object> row(String family, int useful) {
        var row = new LinkedHashMap<String, Object>(); row.put("seed", 101L); row.put("family", family); row.put("alive", true);
        row.put("initialStateHash", "a".repeat(64)); row.put("initialEdibleItems", 0); row.put("horizonTicks", 2400); row.put("ticks", 2400);
        row.put("health", 100.0); row.put("hunger", 50.0); row.put("thirst", 25.0); row.put("fatigue", 20.0);
        row.put("edibleHarvested", 4); row.put("foodFirstDelivered", 0); row.put("actualMeals", useful); row.put("usefulMeals", useful); row.put("wastedMeals", 0);
        row.put("foodRelief", useful * 20.0); row.put("usefulFoodRelief", useful * 20.0); row.put("wastedFoodRelief", 0.0); return row;
    }
    private static List<Map<String, Object>> rows(int useful) { return SupplyLearningGateV4.FAMILIES.stream().map(family -> row(family, useful)).toList(); }
    private static boolean eligible(List<Map<String, Object>> old, List<Map<String, Object>> zero, List<Map<String, Object>> fresh) {
        return Boolean.TRUE.equals(SupplyLearningGateV4.evaluate(old, zero, fresh).get("eligible"));
    }
    @Test void realUsefulConsumptionCanPassWithoutMandatoryBarrelDelivery() {
        assertTrue(eligible(rows(0), rows(1), rows(2)));
        assertFalse(eligible(rows(0), rows(2), rows(2))); // Added vocabulary is not falsely called new learning.
    }
    @Test void WasteAndInventoryTurnoverCannotPassTheUsefulMealGate() {
        var fresh = rows(1);
        for (var row : fresh) { row.put("actualMeals", 4); row.put("wastedMeals", 3); row.put("foodRelief", 23.0); row.put("wastedFoodRelief", 3.0); }
        assertFalse(eligible(rows(1), rows(1), fresh));
    }
    @Test void MoreMealCountWithoutMoreUsefulReliefFails() {
        var fresh = rows(2); for (var row : fresh) { row.put("foodRelief", 20.0); row.put("usefulFoodRelief", 20.0); }
        assertFalse(eligible(rows(1), rows(1), fresh));
    }
    @Test void FamilyRegressionsCannotBeHiddenByHigherTotals() {
        var fresh = rows(3); fresh.getFirst().put("actualMeals", 0); fresh.getFirst().put("usefulMeals", 0);
        fresh.getFirst().put("foodRelief", 0.0); fresh.getFirst().put("usefulFoodRelief", 0.0);
        assertFalse(eligible(rows(1), rows(1), fresh));
    }
    @Test void HealthAndLifeStayStrictButPredeclaredTwoPointNeedDriftIsAllowed() {
        var fresh = rows(2); fresh.getFirst().put("thirst", 27.0); assertTrue(eligible(rows(0), rows(1), fresh));
        fresh.getFirst().put("thirst", 27.01); assertFalse(eligible(rows(0), rows(1), fresh));
        fresh.getFirst().put("thirst", 25.0); fresh.getFirst().put("health", 99.99); assertFalse(eligible(rows(0), rows(1), fresh));
        fresh.getFirst().put("alive", false); fresh.getFirst().put("health", 0.0); fresh.getFirst().put("ticks", 100);
        assertFalse(eligible(rows(0), rows(1), fresh));
    }
    @Test void UnequalTimeOrInitialStateAndMissingPairsAreRejected() {
        var fresh = rows(2); fresh.getFirst().put("ticks", 2399);
        assertThrows(IllegalArgumentException.class, () -> eligible(rows(0), rows(1), fresh));
        fresh.getFirst().put("ticks", 2400); fresh.getFirst().put("initialStateHash", "b".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> eligible(rows(0), rows(1), fresh));
        assertThrows(IllegalArgumentException.class, () -> eligible(rows(0), rows(1), rows(2).subList(0, 2)));
    }
    @Test void ImpossibleFoodOrNonfiniteBodyMetricsCannotBecomeEvidence() {
        var fresh = rows(2); fresh.getFirst().put("edibleHarvested", 1);
        assertThrows(IllegalArgumentException.class, () -> eligible(rows(0), rows(1), fresh));
        fresh.getFirst().put("edibleHarvested", 4); fresh.getFirst().put("health", Double.NaN);
        assertThrows(IllegalArgumentException.class, () -> eligible(rows(0), rows(1), fresh));
    }
    private static AgentExperience.Episode outcome(Kind kind, String result) {
        var pos = new Position(0, 1, 0); var target = kind == Kind.PLACE ? new Position(1, 1, 0) : null;
        var before = new AgentExperience.Body(0, pos, new Needs(50, 10, 10, 100), Map.of("minecraft:sweet_berries", 1));
        var after = new AgentExperience.Body(12, pos, new Needs(15, 10, 10, 100), Map.of());
        var blocks = target == null ? List.<SeenBlock>of() : List.of(new SeenBlock(target, "minecraft:air"));
        var scene = new AgentExperience.Scene(before, blocks, blocks.size());
        return new AgentExperience.Episode(1, "unit", scene, new AgentExperience.Action(kind, target, "minecraft:sweet_berries", 1), before,
                result.equals("ACCEPTED") ? null : after, result);
    }
    private static Map<String, Object> read(SupplyLearningGateV4.FoodCounter counter) { var row = new LinkedHashMap<String, Object>(); counter.annotate(row); return row; }
    @Test void PlantingAndPendingActionsAreNotMealsButEveryCompletedMealPaysFood() {
        var counter = new SupplyLearningGateV4.FoodCounter(); var delta = Map.of("consumed", Map.of("minecraft:sweet_berries", 1));
        counter.observe(outcome(Kind.PLACE, "COMPLETED"), delta, 0); assertEquals(0L, read(counter).get("actualMeals"));
        counter.observe(outcome(Kind.EAT_CARRIED, "ACCEPTED"), Map.of(), 0); assertEquals(0L, read(counter).get("actualMeals"));
        counter.observe(outcome(Kind.EAT_CARRIED, "COMPLETED"), delta, 4.999); assertEquals(1L, read(counter).get("wastedMeals"));
        counter.observe(outcome(Kind.EAT_CARRIED, "COMPLETED"), delta, 5.0); assertEquals(1L, read(counter).get("usefulMeals"));
        assertThrows(IllegalArgumentException.class, () -> counter.observe(outcome(Kind.EAT_CARRIED, "COMPLETED"), Map.of(), 35));
    }
}
