package dev.genesis.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Numerical gate fixtures only: no worlds, policy inference or evaluation seeds are executed. */
class SupplyLearningGateV3Test {
    private static final String BERRY = "minecraft:sweet_berries", SEED = "minecraft:wheat_seeds", COAL = "minecraft:coal";
    private static final List<String> FAMILIES = List.of("nine_cell_branch", "dead_ends", "sparse_resources");

    private static Map<String, Object> episode(long seed, String family, boolean improved) {
        var row = new LinkedHashMap<String, Object>();
        row.put("seed", seed); row.put("family", family); row.put("alive", true);
        row.put("harvested", improved ? 5 : 3); row.put("firstDelivered", improved ? 3 : 1);
        row.put("edibleHarvested", improved ? 4 : 2); row.put("foodFirstDelivered", improved ? 2 : 1);
        row.put("eaten", improved ? 2 : 1); row.put("drinks", 1); row.put("health", 100.0);
        row.put("ticks", 100); row.put("completedMoves", 4); row.put("repeatMoveEndpoints", 1);
        row.put("uniqueMoveEndpointsIncludingStart", 4); row.put("return", 0.0); row.put("cancelled", 0);
        row.put("hunger", 20.0); row.put("thirst", 10.0); row.put("fatigue", 5.0);
        return row;
    }

    private static List<Map<String, Object>> arm(boolean improved) {
        return FAMILIES.stream().map(family -> episode(17, family, improved)).toList();
    }

    private static List<Map<String, Object>> twoSeeds(boolean improved) {
        var rows = new ArrayList<Map<String, Object>>();
        for (long seed : new long[]{17, 18}) for (String family : FAMILIES) {
            var row = episode(seed, family, improved); row.put("health", seed == 17 ? 100.0 : 90.0); rows.add(row);
        }
        return rows;
    }

    @Test void onlyActualPositiveEdibleProductionAndFirstCreditCountAsFood() {
        var counter = new SupplyLearningGateV3.FoodCounter();
        counter.observe(Map.of("produced", Map.of(SEED, 40, COAL, 4), "creditedFirstDelivery", Map.of(SEED, 20, COAL, 2),
                "cargo", Map.of(BERRY, 99), "store", Map.of(BERRY, 99)));
        assertEquals(0, counter.harvested()); assertEquals(0, counter.delivered());
        counter.observe(Map.of("produced", Map.of(BERRY, 2, SEED, 1), "creditedFirstDelivery", Map.of(BERRY, 1, COAL, 1)));
        counter.observe(Map.of("produced", Map.of(BERRY, -2), "creditedFirstDelivery", Map.of(BERRY, -1)));
        assertEquals(2, counter.harvested()); assertEquals(1, counter.delivered());
        var row = new LinkedHashMap<String, Object>(); row.put("untouched", "fixture"); counter.annotate(row);
        assertEquals(Map.of("untouched", "fixture", "edibleHarvested", 2L, "foodFirstDelivered", 1L), row);
    }

    @Test void excessiveSeedsAndCoalCannotReplaceEdibleSupply() {
        var baseline = arm(false); var candidate = arm(false);
        for (var row : candidate) {
            row.put("harvested", 10_000); row.put("firstDelivered", 9_000);
            row.put("edibleHarvested", 0); row.put("foodFirstDelivered", 0); row.put("eaten", 0);
        }
        var result = SupplyLearningGateV3.evaluate(baseline, baseline, candidate);
        assertEquals(false, result.get("eligible"));
        assertEquals(false, result.get("positiveEdibleHarvestAndDelivery"));
        assertEquals(false, result.get("strictFoodGainOverZeroShot"));
        assertEquals(false, result.get("familyFoodNonDegradation"));
    }

    @Test void aggregateFoodGainCannotHideARegressedFamily() {
        var baseline = arm(false); var candidate = arm(true);
        candidate.get(1).put("edibleHarvested", 1); candidate.get(1).put("foodFirstDelivered", 1);
        candidate.get(1).put("eaten", 1);
        var result = SupplyLearningGateV3.evaluate(baseline, baseline, candidate);
        assertEquals(true, result.get("originalV2GateUnchanged"));
        assertEquals(true, result.get("strictFoodGainOverZeroShot"));
        assertEquals(false, result.get("familyFoodNonDegradation"));
        assertEquals(false, result.get("eligible"));
        var checks = (Map<?, ?>) result.get("familyChecks");
        assertEquals(false, ((Map<?, ?>) checks.get("dead_ends")).get("passed"));
    }

    @Test void pairedHealthLossCannotHideBehindBetterFamilyMinimumAndEqualAggregateHealth() {
        var baseline = twoSeeds(false); var candidate = twoSeeds(true);
        candidate.get(1).put("health", 99.0); // Seed17 dead_ends lost one health point.
        candidate.get(4).put("health", 91.0); // Seed18 gains it; total is unchanged, minimum improves.
        var result = SupplyLearningGateV3.evaluate(baseline, baseline, candidate);
        assertEquals(true, result.get("originalV2GateUnchanged"));
        assertEquals(true, result.get("familyFoodNonDegradation"));
        assertEquals(true, result.get("strictFoodGainOverZeroShot"));
        assertEquals(false, result.get("pairedLifeNonDegradation"));
        assertEquals(false, result.get("eligible"));
    }

    @Test void familyHealthRegressionRejectsEvenWhenOtherFamiliesCompensateTotal() {
        var baseline = arm(false); baseline.forEach(row -> row.put("health", 90.0));
        var candidate = arm(true); candidate.get(1).put("health", 89.0);
        var result = SupplyLearningGateV3.evaluate(baseline, baseline, candidate);
        assertEquals(true, result.get("originalV2GateUnchanged"));
        assertEquals(false, result.get("familyFoodNonDegradation"));
        assertEquals(false, result.get("pairedLifeNonDegradation"));
        assertEquals(false, result.get("eligible"));
    }

    @Test void matchingAnImprovedZeroShotArmIsNotLearningGain() {
        var baseline = arm(false); var zeroShot = arm(true); var candidate = arm(true);
        var result = SupplyLearningGateV3.evaluate(baseline, zeroShot, candidate);
        assertEquals(true, result.get("originalV2GateUnchanged"));
        assertEquals(true, result.get("familyFoodNonDegradation"));
        assertEquals(false, result.get("strictFoodGainOverZeroShot"));
        assertEquals(false, result.get("eligible"));
    }

    @Test void originalResourceGateIsPreservedEvenWhenFoodGainsArePositive() {
        var baseline = arm(false); baseline.forEach(row -> { row.put("harvested", 100); row.put("firstDelivered", 90); });
        var candidate = arm(true);
        var result = SupplyLearningGateV3.evaluate(baseline, arm(false), candidate);
        assertEquals(true, result.get("strictFoodGainOverZeroShot"));
        assertEquals(true, result.get("familyFoodNonDegradation"));
        assertEquals(false, result.get("originalV2GateUnchanged"));
        assertEquals(false, result.get("eligible"));
    }

    @Test void strictActualFoodGainWithEveryOriginalAndPairedCheckPasses() {
        var baseline = arm(false); var candidate = arm(true);
        var result = SupplyLearningGateV3.evaluate(baseline, baseline, candidate);
        for (String key : List.of("eligible", "originalV2GateUnchanged", "pairedLifeNonDegradation", "familyFoodNonDegradation",
                "positiveEdibleHarvestAndDelivery", "strictFoodGainOverZeroShot")) assertEquals(true, result.get(key), key);
        var totals = (Map<?, ?>) result.get("candidate");
        assertEquals(12L, totals.get("edibleHarvested")); assertEquals(6L, totals.get("foodFirstDelivered"));
        assertThrows(UnsupportedOperationException.class, () -> result.put("eligible", false));
    }

    @Test void missingDuplicateAndUnpairedEpisodeMetadataRejects() {
        var valid = arm(false);
        assertThrows(IllegalArgumentException.class, () -> SupplyLearningGateV3.evaluate(List.of(), valid, valid));
        assertThrows(IllegalArgumentException.class, () -> SupplyLearningGateV3.evaluate(valid, valid, valid.subList(1, 3)));
        var duplicate = new ArrayList<>(arm(false)); duplicate.add(episode(17, "dead_ends", false));
        assertThrows(IllegalArgumentException.class, () -> SupplyLearningGateV3.evaluate(valid, valid, duplicate));
        var unpaired = arm(false); unpaired.get(0).put("seed", 18L);
        assertThrows(IllegalArgumentException.class, () -> SupplyLearningGateV3.evaluate(valid, valid, unpaired));
        for (String field : List.of("seed", "family", "alive", "edibleHarvested", "foodFirstDelivered", "health")) {
            var missing = arm(false); missing.get(0).remove(field);
            assertThrows(IllegalArgumentException.class, () -> SupplyLearningGateV3.evaluate(valid, valid, missing), field);
        }
    }

    @Test void malformedFamilyLifeCountsAndNonfiniteHealthReject() {
        var valid = arm(false);
        for (var mutation : List.of(Map.entry("family", (Object) "undeclared"), Map.entry("alive", (Object) "true"),
                Map.entry("edibleHarvested", (Object) (-1)), Map.entry("foodFirstDelivered", (Object) 1.5),
                Map.entry("eaten", (Object) 1_000_001), Map.entry("health", (Object) Double.NaN), Map.entry("health", (Object) 101.0))) {
            var invalid = arm(false); invalid.get(0).put(mutation.getKey(), mutation.getValue());
            assertThrows(IllegalArgumentException.class, () -> SupplyLearningGateV3.evaluate(valid, valid, invalid), mutation.toString());
        }
    }

    @Test void fractionalAndNonfiniteSeedsCannotAliasValidEpisodeIdentities() {
        var valid = arm(false);
        for (Number seed : List.of(17.25, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            // Change all three arms together so pairing alone cannot conceal lossy longValue conversion.
            var baseline = arm(false); var zeroShot = arm(false); var candidate = arm(true);
            for (var rows : List.of(baseline, zeroShot, candidate)) rows.get(0).put("seed", seed);
            assertThrows(IllegalArgumentException.class, () -> SupplyLearningGateV3.evaluate(baseline, zeroShot, candidate), seed.toString());
        }
        assertEquals(true, SupplyLearningGateV3.evaluate(valid, valid, arm(true)).get("eligible"));
    }
}
