package dev.genesis.core.production;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Original paid batch policy: one complete coal charge for 1..8 items, without a native furnace inventory. */
public final class SmeltingCatalog {
    public static final String COAL = "minecraft:coal";
    public static final int MAX_BATCH_SIZE = 8;
    public static final int DURATION_TICKS = 1600;

    /** The physical adapter must validate the kiln and journal the exact recipe result only once. */
    public record Batch(Recipe recipe, int durationTicks, int size) {
        public Batch {
            Objects.requireNonNull(recipe, "recipe");
            if (size < 1 || size > MAX_BATCH_SIZE || durationTicks != DURATION_TICKS || recipe.requiresWorkbench()
                    || recipe.inputs().size() != 2 || recipe.inputs().getOrDefault(COAL, 0) != 1
                    || recipe.inputs().entrySet().stream().anyMatch(input -> !input.getKey().equals(COAL) && input.getValue() != size)
                    || recipe.outputs().size() != 1 || recipe.outputs().values().iterator().next() != size) {
                throw new IllegalArgumentException("Smelting batch must pay one full coal charge for 1..8 equal input/output items");
            }
        }

        public String sourceItem() { return recipe.inputs().keySet().stream().filter(item -> !item.equals(COAL)).findFirst().orElseThrow(); }
        public String outputItem() { return recipe.outputs().keySet().iterator().next(); }
    }

    private static final Map<String, Batch> RECIPES = create();

    private SmeltingCatalog() { }

    /** Stable family order: iron, copper, gold, then stone; each family has sizes 1 through 8. */
    public static Map<String, Batch> recipes() { return RECIPES; }
    public static Optional<Batch> find(String id) { return Optional.ofNullable(RECIPES.get(id)); }
    public static Batch require(String id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("Unknown smelting batch: " + id));
    }

    private static Map<String, Batch> create() {
        Map<String, Batch> result = new LinkedHashMap<>();
        add(result, "iron", "minecraft:raw_iron", "minecraft:iron_ingot");
        add(result, "copper", "minecraft:raw_copper", "minecraft:copper_ingot");
        add(result, "gold", "minecraft:raw_gold", "minecraft:gold_ingot");
        add(result, "stone", "minecraft:cobblestone", "minecraft:stone");
        return Collections.unmodifiableMap(result);
    }

    private static void add(Map<String, Batch> target, String family, String source, String output) {
        for (int size = 1; size <= MAX_BATCH_SIZE; size++) {
            String id = "genesis:smelt_" + family + "_" + size;
            Recipe recipe = new Recipe(id, Map.of(source, size, COAL, 1), Map.of(output, size), false);
            if (target.putIfAbsent(id, new Batch(recipe, DURATION_TICKS, size)) != null) {
                throw new IllegalStateException("Duplicate smelting batch: " + id);
            }
        }
    }
}
