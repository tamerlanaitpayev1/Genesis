package dev.genesis.core.production;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** One material transformation, independent of Minecraft inventories and world mutation. */
public record Recipe(String id, Map<String, Integer> inputs, Map<String, Integer> outputs,
                     boolean requiresWorkbench) {
    public Recipe {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Recipe ID is required");
        inputs = quantities(inputs, false);
        outputs = quantities(outputs, false);
        if (inputs.isEmpty() || outputs.isEmpty()) throw new IllegalArgumentException("Recipe needs inputs and outputs");
    }

    public boolean canCraft(Map<String, Integer> stock, boolean workbenchPresent) {
        Map<String, Integer> checked = quantities(stock, true);
        return (!requiresWorkbench || workbenchPresent)
                && inputs.entrySet().stream().allMatch(input -> checked.getOrDefault(input.getKey(), 0) >= input.getValue());
    }

    /** Amounts still needed for one craft; does not count or promise a workbench. */
    public Map<String, Integer> missingInputs(Map<String, Integer> stock) {
        Map<String, Integer> checked = quantities(stock, true);
        Map<String, Integer> missing = new LinkedHashMap<>();
        inputs.forEach((item, amount) -> {
            int deficit = amount - checked.getOrDefault(item, 0);
            if (deficit > 0) missing.put(item, deficit);
        });
        return Collections.unmodifiableMap(missing);
    }

    /** Plans a single craft. Its returned stock must be committed with the corresponding world action. */
    public Optional<Map<String, Integer>> craft(Map<String, Integer> stock, boolean workbenchPresent) {
        if (!canCraft(stock, workbenchPresent)) return Optional.empty();
        Map<String, Integer> result = new LinkedHashMap<>(quantities(stock, true));
        inputs.forEach((item, amount) -> {
            int remaining = result.get(item) - amount;
            if (remaining == 0) result.remove(item);
            else result.put(item, remaining);
        });
        outputs.forEach((item, amount) -> result.merge(item, amount, Math::addExact));
        return Optional.of(Collections.unmodifiableMap(result));
    }

    private static Map<String, Integer> quantities(Map<String, Integer> source, boolean allowZero) {
        Objects.requireNonNull(source, "quantities");
        Map<String, Integer> copy = new LinkedHashMap<>();
        source.forEach((item, quantity) -> {
            if (item == null || item.isBlank() || quantity == null || quantity < 0 || (!allowZero && quantity == 0)) {
                throw new IllegalArgumentException("Invalid material quantity");
            }
            if (quantity > 0) copy.put(item, quantity);
        });
        return Collections.unmodifiableMap(copy);
    }
}
