package dev.genesis.ai;

import java.util.*;

/** Predeclared evaluation only. Never changes rewards, actions or learned parameters. */
final class SupplyLearningGateV3 {
    static final Set<String> EDIBLE_ITEMS = Set.of("minecraft:sweet_berries");
    private static final List<String> FAMILIES = List.of("nine_cell_branch", "dead_ends", "sparse_resources");
    private SupplyLearningGateV3() { }

    /** Counts actual positive production/first-credit deltas. Seeds and coal cannot become food. */
    static final class FoodCounter {
        private long harvested, delivered;
        void observe(Map<String, Map<String, Integer>> delta) {
            harvested += edible(delta.getOrDefault("produced", Map.of()));
            delivered += edible(delta.getOrDefault("creditedFirstDelivery", Map.of()));
        }
        long harvested() { return harvested; }
        long delivered() { return delivered; }
        void annotate(Map<String, Object> row) { row.put("edibleHarvested", harvested); row.put("foodFirstDelivered", delivered); }
    }
    private static long edible(Map<String, Integer> delta) {
        long total = 0; for (String item : EDIBLE_ITEMS) total += Math.max(0, delta.getOrDefault(item, 0)); return total;
    }

    static Map<String, Object> totals(List<Map<String, Object>> episodes) {
        var result = new LinkedHashMap<>(PhysicalAgentTrainingV3.totals(episodes));
        for (String key : List.of("edibleHarvested", "foodFirstDelivered")) result.put(key, episodes.stream().mapToLong(row -> count(row, key)).sum());
        return Map.copyOf(result);
    }

    /** All three arms must cover exactly the same unique seed/family pairs. */
    static Map<String, Object> evaluate(List<Map<String, Object>> baseline, List<Map<String, Object>> zeroShot, List<Map<String, Object>> candidate) {
        var old = indexed(baseline); var zero = indexed(zeroShot); var fresh = indexed(candidate);
        if (!old.keySet().equals(zero.keySet()) || !old.keySet().equals(fresh.keySet())) throw new IllegalArgumentException("Unpaired evaluation arms");
        var oldTotals = totals(baseline); var zeroTotals = totals(zeroShot); var newTotals = totals(candidate);
        boolean original = PhysicalAgentTrainingV3.eligible(oldTotals, newTotals);
        boolean pairedLife = true;
        for (String key : old.keySet()) for (Map<String, Object> control : List.of(old.get(key), zero.get(key))) {
            var actual = fresh.get(key);
            if (Boolean.TRUE.equals(control.get("alive")) && !Boolean.TRUE.equals(actual.get("alive"))
                    || value(actual, "health") + 1e-9 < value(control, "health")) pairedLife = false;
        }
        var familyChecks = new LinkedHashMap<String, Object>(); boolean familiesPass = true;
        for (String family : FAMILIES) {
            var b = totals(select(baseline, family)); var z = totals(select(zeroShot, family)); var c = totals(select(candidate, family));
            boolean passed = true;
            for (Map<String, Object> control : List.of(b, z)) for (String key : List.of("edibleHarvested", "foodFirstDelivered", "eaten", "alive", "minimumFinalHealth"))
                if (value(c, key) + 1e-9 < value(control, key)) passed = false;
            familyChecks.put(family, Map.of("passed", passed, "baseline", b, "zeroShot", z, "candidate", c)); familiesPass &= passed;
        }
        boolean ediblePositive = value(newTotals, "edibleHarvested") > 0 && value(newTotals, "foodFirstDelivered") > 0;
        boolean learningGain = value(newTotals, "eaten") > value(zeroTotals, "eaten") || value(newTotals, "foodFirstDelivered") > value(zeroTotals, "foodFirstDelivered");
        boolean eligible = original && pairedLife && familiesPass && ediblePositive && learningGain;
        return Map.of("eligible", eligible, "originalV2GateUnchanged", original, "pairedLifeNonDegradation", pairedLife,
                "familyFoodNonDegradation", familiesPass, "positiveEdibleHarvestAndDelivery", ediblePositive,
                "strictFoodGainOverZeroShot", learningGain, "familyChecks", familyChecks,
                "baseline", oldTotals, "zeroShot", zeroTotals, "candidate", newTotals);
    }
    private static List<Map<String, Object>> select(List<Map<String, Object>> rows, String family) {
        return rows.stream().filter(row -> family.equals(row.get("family"))).toList();
    }
    private static Map<String, Map<String, Object>> indexed(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) throw new IllegalArgumentException("Missing evaluation episodes");
        var result = new TreeMap<String, Map<String, Object>>(); var families = new HashSet<String>();
        for (var row : rows) {
            if (!(row.get("seed") instanceof Number seed) || !(row.get("family") instanceof String family) || !FAMILIES.contains(family)
                    || !(row.get("alive") instanceof Boolean)) throw new IllegalArgumentException("Malformed evaluation identity/life");
            double seedValue = seed.doubleValue();
            if (!Double.isFinite(seedValue) || seedValue < 0 || seedValue > 9_007_199_254_740_991L || seedValue != Math.rint(seedValue)
                    || (double) seed.longValue() != seedValue) throw new IllegalArgumentException("Nonintegral or unsupported episode seed");
            for (String metric : List.of("edibleHarvested", "foodFirstDelivered", "eaten", "harvested", "firstDelivered")) count(row, metric);
            double health = value(row, "health"); if (health < 0 || health > 100) throw new IllegalArgumentException("Invalid health");
            if ((health > 0) != Boolean.TRUE.equals(row.get("alive")) || count(row, "edibleHarvested") > count(row, "harvested")
                    || count(row, "foodFirstDelivered") > count(row, "firstDelivered") || count(row, "foodFirstDelivered") > count(row, "edibleHarvested"))
                throw new IllegalArgumentException("Inconsistent body/paid edible counts");
            if (result.put(seed.longValue() + ":" + family, row) != null) throw new IllegalArgumentException("Duplicate evaluation episode");
            families.add(family);
        }
        if (!families.equals(Set.copyOf(FAMILIES))) throw new IllegalArgumentException("Missing declared family");
        return result;
    }
    private static long count(Map<String, Object> row, String key) {
        double value = value(row, key); if (value < 0 || value != Math.rint(value) || value > 1_000_000) throw new IllegalArgumentException("Invalid count: " + key); return (long) value;
    }
    private static double value(Map<String, Object> row, String key) {
        if (!(row.get(key) instanceof Number number) || !Double.isFinite(number.doubleValue())) throw new IllegalArgumentException("Missing/nonfinite metric: " + key);
        return number.doubleValue();
    }
}
