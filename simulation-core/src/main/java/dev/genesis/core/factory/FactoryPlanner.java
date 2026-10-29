package dev.genesis.core.factory;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** Pure, all-or-none inventory arithmetic. The adapter still checks real slots and commits through its journal. */
public final class FactoryPlanner {
    private FactoryPlanner() { }

    public record Plan(Map<String, Integer> inputAfter, Map<String, Integer> outputAfter, int energyAfter) {
        public Plan {
            inputAfter = FactoryValidation.counts(inputAfter, false, false);
            outputAfter = FactoryValidation.counts(outputAfter, false, false);
            FactoryValidation.nonnegative(energyAfter, "energyAfter");
        }
    }

    public record SharedPlan(Map<String, Integer> stockAfter, int energyAfter) {
        public SharedPlan {
            stockAfter = FactoryValidation.counts(stockAfter, false, false);
            FactoryValidation.nonnegative(energyAfter, "energyAfter");
        }
    }

    public record FluidPlan(Map<String, Integer> inputAfter, Map<String, Integer> outputAfter,
                            Map<String, Integer> fluidInputAfter, Map<String, Integer> fluidOutputAfter,
                            int energyAfter) {
        public FluidPlan {
            inputAfter = FactoryValidation.counts(inputAfter, false, false);
            outputAfter = FactoryValidation.counts(outputAfter, false, false);
            fluidInputAfter = FactoryValidation.counts(fluidInputAfter, false, false);
            fluidOutputAfter = FactoryValidation.counts(fluidOutputAfter, false, false);
            FactoryValidation.nonnegative(energyAfter, "energyAfter");
        }
    }

    /** Capacity is total item count, not slots. Input and output describe physically distinct inventories. */
    public static Optional<Plan> plan(FactoryRecipe recipe, Map<String, Integer> inputStock,
                                     Map<String, Integer> outputStock, int outputCapacity, int availableEnergy,
                                     Set<String> unlocked) {
        Objects.requireNonNull(recipe, "recipe");
        Map<String, Integer> inputs = FactoryValidation.counts(inputStock, false, false);
        Map<String, Integer> outputs = FactoryValidation.counts(outputStock, false, false);
        validateLimits(outputCapacity, availableEnergy);
        Set<String> technologies = ResearchCatalog.validateUnlocked(unlocked);
        if (!recipe.fluidInputs().isEmpty() || !recipe.fluidOutputs().isEmpty()) return Optional.empty();
        if (!canStart(recipe, inputs, availableEnergy, technologies)) return Optional.empty();
        TreeMap<String, Integer> afterInputs = consume(inputs, recipe.inputs());
        Optional<Map<String, Integer>> afterOutputs = add(outputs, recipe.outputs(), outputCapacity);
        return afterOutputs.map(after -> new Plan(afterInputs, after, availableEnergy - recipe.energy()));
    }

    /** Use this variant when a machine reads and writes the same physical inventory. */
    public static Optional<SharedPlan> planShared(FactoryRecipe recipe, Map<String, Integer> stock,
                                                 int capacity, int availableEnergy, Set<String> unlocked) {
        Objects.requireNonNull(recipe, "recipe");
        Map<String, Integer> before = FactoryValidation.counts(stock, false, false);
        validateLimits(capacity, availableEnergy);
        Set<String> technologies = ResearchCatalog.validateUnlocked(unlocked);
        if (!recipe.fluidInputs().isEmpty() || !recipe.fluidOutputs().isEmpty()) return Optional.empty();
        if (!canStart(recipe, before, availableEnergy, technologies)) return Optional.empty();
        return add(consume(before, recipe.inputs()), recipe.outputs(), capacity)
                .map(after -> new SharedPlan(after, availableEnergy - recipe.energy()));
    }

    /** Four distinct inventories; fluid quantities are integer game units. No fluid or item can be partially paid. */
    public static Optional<FluidPlan> planWithFluids(FactoryRecipe recipe, Map<String, Integer> inputStock,
                                                    Map<String, Integer> outputStock, int outputCapacity,
                                                    Map<String, Integer> fluidInputStock, Map<String, Integer> fluidOutputStock,
                                                    int fluidOutputCapacity, int availableEnergy, Set<String> unlocked) {
        Objects.requireNonNull(recipe, "recipe");
        Map<String, Integer> inputs = FactoryValidation.counts(inputStock, false, false);
        Map<String, Integer> outputs = FactoryValidation.counts(outputStock, false, false);
        Map<String, Integer> fluidInputs = FactoryValidation.counts(fluidInputStock, false, false);
        Map<String, Integer> fluidOutputs = FactoryValidation.counts(fluidOutputStock, false, false);
        validateLimits(outputCapacity, availableEnergy);
        FactoryValidation.nonnegative(fluidOutputCapacity, "fluidOutputCapacity");
        Set<String> technologies = ResearchCatalog.validateUnlocked(unlocked);
        if (!canStart(recipe, inputs, availableEnergy, technologies)
                || recipe.fluidInputs().entrySet().stream().anyMatch(entry -> fluidInputs.getOrDefault(entry.getKey(), 0) < entry.getValue())) {
            return Optional.empty();
        }
        var afterOutputs = add(outputs, recipe.outputs(), outputCapacity);
        var afterFluids = add(fluidOutputs, recipe.fluidOutputs(), fluidOutputCapacity);
        if (afterOutputs.isEmpty() || afterFluids.isEmpty()) return Optional.empty();
        return Optional.of(new FluidPlan(consume(inputs, recipe.inputs()), afterOutputs.get(),
                consume(fluidInputs, recipe.fluidInputs()), afterFluids.get(), availableEnergy - recipe.energy()));
    }

    static Optional<Map<String, Integer>> add(Map<String, Integer> stock, Map<String, Integer> additions, int capacity) {
        TreeMap<String, Integer> after = new TreeMap<>(stock);
        for (var entry : additions.entrySet()) {
            long updated = (long) after.getOrDefault(entry.getKey(), 0) + entry.getValue();
            if (updated > Integer.MAX_VALUE) return Optional.empty();
            after.put(entry.getKey(), (int) updated);
        }
        return FactoryValidation.total(after) <= capacity ? Optional.of(after) : Optional.empty();
    }

    static TreeMap<String, Integer> consume(Map<String, Integer> stock, Map<String, Integer> ingredients) {
        TreeMap<String, Integer> after = new TreeMap<>(stock);
        ingredients.forEach((item, count) -> {
            int remaining = after.getOrDefault(item, 0) - count;
            if (remaining < 0) throw new IllegalArgumentException("Insufficient " + item);
            if (remaining == 0) after.remove(item); else after.put(item, remaining);
        });
        return after;
    }

    private static boolean canStart(FactoryRecipe recipe, Map<String, Integer> stock, int energy, Set<String> unlocked) {
        if (energy < recipe.energy() || recipe.requiredTechnology() != null && !unlocked.contains(recipe.requiredTechnology())) return false;
        return recipe.inputs().entrySet().stream().allMatch(entry -> stock.getOrDefault(entry.getKey(), 0) >= entry.getValue());
    }

    private static void validateLimits(int capacity, int energy) {
        FactoryValidation.nonnegative(capacity, "capacity");
        FactoryValidation.nonnegative(energy, "availableEnergy");
    }
}
