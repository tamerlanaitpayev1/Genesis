package dev.genesis.ai;

import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentFood;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.Kind;

/** Predeclared own-food evaluation. No thresholds are passed to the actor or used to select actions. */
final class SupplyLearningGateV4 {
    static final double USEFUL_MEAL_RELIEF = 5, NEEDS_TOLERANCE = 2.0;
    static final long HORIZON = 2400;
    static final List<String> FAMILIES = List.of("nine_cell_branch", "dead_ends", "sparse_resources");
    private static final List<String> COUNTS = List.of("edibleHarvested", "foodFirstDelivered", "actualMeals", "usefulMeals", "wastedMeals");
    private static final List<String> RELIEF = List.of("foodRelief", "usefulFoodRelief", "wastedFoodRelief");
    private SupplyLearningGateV4() { }

    static final class FoodCounter {
        private long harvested, delivered, meals, useful, wasted;
        private double relief, usefulRelief, wastedRelief;
        void observe(AgentExperience.Episode episode, Map<String, Map<String, Integer>> delta, double actualRelief) {
            if (!Double.isFinite(actualRelief) || actualRelief < 0 || actualRelief > 50)
                throw new IllegalArgumentException("Invalid actual food-effect relief");
            harvested += edible(delta.getOrDefault("produced", Map.of()));
            delivered += edible(delta.getOrDefault("creditedFirstDelivery", Map.of()));
            boolean meal = episode.after() != null && episode.result().equals("COMPLETED")
                    && (episode.action().kind() == Kind.EAT || episode.action().kind() == Kind.EAT_CARRIED);
            if (!meal) {
                if (actualRelief != 0) throw new IllegalArgumentException("Relief without a completed meal");
                return; // A berry planted or an unfinished meal is never credited as eaten.
            }
            Map<String, Integer> consumed = delta.getOrDefault("consumed", Map.of());
            if (edible(consumed) != 1) throw new IllegalArgumentException("A completed meal must pay exactly one edible item");
            String item = AgentFood.items().stream().filter(food -> consumed.getOrDefault(food, 0) == 1).findFirst().orElseThrow();
            if (actualRelief > AgentFood.hungerReduction(item)) throw new IllegalArgumentException("Relief exceeds the paid food");
            meals++; relief += actualRelief;
            if (actualRelief >= USEFUL_MEAL_RELIEF) { useful++; usefulRelief += actualRelief; }
            else { wasted++; wastedRelief += actualRelief; }
        }
        void annotate(Map<String, Object> row) {
            row.put("edibleHarvested", harvested); row.put("foodFirstDelivered", delivered);
            row.put("actualMeals", meals); row.put("usefulMeals", useful); row.put("wastedMeals", wasted);
            row.put("foodRelief", relief); row.put("usefulFoodRelief", usefulRelief); row.put("wastedFoodRelief", wastedRelief);
        }
    }
    private static long edible(Map<String, Integer> delta) {
        long result = 0; for (String item : AgentFood.items()) result += Math.max(0, delta.getOrDefault(item, 0)); return result;
    }
    static Map<String, Object> totals(List<Map<String, Object>> episodes) {
        if (episodes.isEmpty()) throw new IllegalArgumentException("Empty evaluation group");
        var result = new LinkedHashMap<String, Object>(); result.put("episodes", episodes.size());
        for (String key : COUNTS) result.put(key, episodes.stream().mapToLong(row -> count(row, key)).sum());
        for (String key : RELIEF) result.put(key, episodes.stream().mapToDouble(row -> number(row, key)).sum());
        result.put("alive", episodes.stream().filter(row -> Boolean.TRUE.equals(row.get("alive"))).count());
        result.put("ticks", episodes.stream().mapToLong(row -> count(row, "ticks")).sum());
        result.put("minimumFinalHealth", episodes.stream().mapToDouble(row -> number(row, "health")).min().orElseThrow());
        for (String need : List.of("hunger", "thirst", "fatigue"))
            result.put("meanFinal" + capitalize(need), episodes.stream().mapToDouble(row -> number(row, need)).average().orElseThrow());
        return Map.copyOf(result);
    }
    static Map<String, Object> evaluate(List<Map<String, Object>> baseline, List<Map<String, Object>> zeroShot, List<Map<String, Object>> candidate) {
        var old = indexed(baseline); var zero = indexed(zeroShot); var fresh = indexed(candidate);
        if (!old.keySet().equals(zero.keySet()) || !old.keySet().equals(fresh.keySet())) throw new IllegalArgumentException("Unpaired evaluation arms");
        boolean pairedLife = true;
        for (String key : old.keySet()) for (var control : List.of(old.get(key), zero.get(key))) {
            var actual = fresh.get(key);
            if (!actual.get("initialStateHash").equals(control.get("initialStateHash"))) throw new IllegalArgumentException("Different initial world state across arms");
            if (Boolean.TRUE.equals(control.get("alive")) && !Boolean.TRUE.equals(actual.get("alive"))
                    || number(actual, "health") + 1e-9 < number(control, "health")) pairedLife = false;
        }
        var b = totals(baseline); var z = totals(zeroShot); var c = totals(candidate);
        boolean familyPass = true; var checks = new LinkedHashMap<String, Object>();
        for (String family : FAMILIES) {
            var bf = totals(select(baseline, family)); var zf = totals(select(zeroShot, family)); var cf = totals(select(candidate, family));
            boolean passed = true;
            for (var control : List.of(bf, zf)) {
                for (String key : List.of("usefulMeals", "usefulFoodRelief", "alive", "minimumFinalHealth"))
                    if (number(cf, key) + 1e-9 < number(control, key)) passed = false;
                for (String key : List.of("meanFinalHunger", "meanFinalThirst", "meanFinalFatigue"))
                    if (number(cf, key) > number(control, key) + NEEDS_TOLERANCE + 1e-9) passed = false;
            }
            familyPass &= passed; checks.put(family, Map.of("passed", passed, "baseline", bf, "zeroShot", zf, "candidate", cf));
        }
        boolean gainV2 = gain(b, c), gainZero = gain(z, c);
        boolean positive = number(c, "edibleHarvested") > 0 && number(c, "usefulMeals") > 0;
        var result = new LinkedHashMap<String, Object>();
        result.put("eligible", pairedLife && familyPass && positive && gainV2 && gainZero);
        result.put("pairedLifeNonDegradation", pairedLife); result.put("familyFoodAndNeedsNonDegradation", familyPass);
        result.put("positiveProducedUsefulFood", positive); result.put("strictUsefulFoodGainOverV2", gainV2); result.put("strictUsefulFoodGainOverZeroShot", gainZero);
        result.put("needsTolerance", NEEDS_TOLERANCE); result.put("usefulMealReliefThreshold", USEFUL_MEAL_RELIEF);
        result.put("familyChecks", checks); result.put("baseline", b); result.put("zeroShot", z); result.put("candidate", c);
        return Map.copyOf(result);
    }
    private static boolean gain(Map<String, Object> control, Map<String, Object> actual) {
        return number(actual, "usefulMeals") > number(control, "usefulMeals")
                && number(actual, "usefulFoodRelief") > number(control, "usefulFoodRelief") + 1e-9;
    }
    private static List<Map<String, Object>> select(List<Map<String, Object>> rows, String family) {
        return rows.stream().filter(row -> family.equals(row.get("family"))).toList();
    }
    private static Map<String, Map<String, Object>> indexed(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) throw new IllegalArgumentException("Missing evaluation episodes");
        var result = new TreeMap<String, Map<String, Object>>(); var pairs = new HashMap<Long, Set<String>>();
        for (var row : rows) {
            long seed = integer(row, "seed", 9_007_199_254_740_991L);
            if (!(row.get("family") instanceof String family) || !FAMILIES.contains(family) || !(row.get("alive") instanceof Boolean)
                    || !(row.get("initialStateHash") instanceof String hash) || !hash.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Malformed identity/life");
            for (String key : COUNTS) count(row, key);
            for (String key : RELIEF) if (number(row, key) < 0) throw new IllegalArgumentException("Negative food relief");
            for (String key : List.of("health", "hunger", "thirst", "fatigue"))
                if (number(row, key) < 0 || number(row, key) > 100) throw new IllegalArgumentException("Invalid final body");
            long ticks = count(row, "ticks"); boolean alive = Boolean.TRUE.equals(row.get("alive"));
            if (count(row, "horizonTicks") != HORIZON || ticks < 1 || ticks > HORIZON || alive && ticks != HORIZON)
                throw new IllegalArgumentException("Unmatched active-time horizon");
            if ((number(row, "health") > 0) != alive || count(row, "initialEdibleItems") != 0
                    || count(row, "usefulMeals") + count(row, "wastedMeals") != count(row, "actualMeals")
                    || count(row, "actualMeals") > count(row, "edibleHarvested")
                    || count(row, "foodFirstDelivered") > count(row, "edibleHarvested")) throw new IllegalArgumentException("Inconsistent paid food/life");
            double useful = number(row, "usefulFoodRelief"), waste = number(row, "wastedFoodRelief");
            if (useful + 1e-9 < USEFUL_MEAL_RELIEF * count(row, "usefulMeals") || useful > 50 * count(row, "usefulMeals") + 1e-9
                    || waste > USEFUL_MEAL_RELIEF * count(row, "wastedMeals") + 1e-9
                    || Math.abs(number(row, "foodRelief") - useful - waste) > 1e-7)
                throw new IllegalArgumentException("Inconsistent attributable meal relief");
            if (result.put(seed + ":" + family, row) != null) throw new IllegalArgumentException("Duplicate evaluation episode");
            pairs.computeIfAbsent(seed, ignored -> new HashSet<>()).add(family);
        }
        if (pairs.values().stream().anyMatch(families -> !families.equals(Set.copyOf(FAMILIES)))) throw new IllegalArgumentException("Missing declared seed/family pair");
        return result;
    }
    private static String capitalize(String value) { return Character.toUpperCase(value.charAt(0)) + value.substring(1); }
    private static long count(Map<String, Object> row, String key) { return integer(row, key, 1_000_000); }
    private static long integer(Map<String, Object> row, String key, long max) {
        double value = number(row, key); if (value < 0 || value != Math.rint(value) || value > max) throw new IllegalArgumentException("Invalid count: " + key); return (long) value;
    }
    private static double number(Map<String, Object> row, String key) {
        if (!(row.get(key) instanceof Number value) || !Double.isFinite(value.doubleValue())) throw new IllegalArgumentException("Missing/nonfinite metric: " + key); return value.doubleValue();
    }
}
