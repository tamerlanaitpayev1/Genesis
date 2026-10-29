package dev.genesis.core.exchange;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Plans a material transfer across the settlement boundary without changing either inventory. */
public final class StockpileExchange {
    private static final Set<String> SUPPORTED_ITEMS = Set.of(
            "minecraft:oak_log", "minecraft:oak_planks", "minecraft:oak_slab", "minecraft:barrel",
            "minecraft:stick", "minecraft:crafting_table",
            "minecraft:wooden_hoe", "minecraft:wooden_axe", "minecraft:wheat", "minecraft:wheat_seeds",
            "minecraft:bread", "minecraft:sweet_berries", "minecraft:oak_sapling", "minecraft:apple",
            "minecraft:wooden_pickaxe", "minecraft:cobblestone", "minecraft:granite", "minecraft:diorite",
            "minecraft:andesite", "minecraft:coal", "minecraft:stonecutter",
            "minecraft:stone_pickaxe", "minecraft:stone_axe", "minecraft:stone_hoe",
            "minecraft:iron_pickaxe", "minecraft:iron_axe", "minecraft:iron_hoe",
            "minecraft:raw_iron", "minecraft:raw_copper", "minecraft:raw_gold",
            "minecraft:iron_ingot", "minecraft:copper_ingot", "minecraft:gold_ingot",
            "minecraft:stone", "minecraft:furnace",
            "genesis:raw_tin", "genesis:raw_lead", "genesis:raw_uranium",
            "genesis:tin_ingot", "genesis:lead_ingot", "genesis:uranium_ingot");

    private StockpileExchange() { }

    public enum Direction { IMPORT, EXPORT }

    /** Capacity counts transferable items, calculated by the adapter from actual inventory slots. */
    public static Plan plan(Direction direction, Map<String, Integer> stock, Map<String, Integer> external,
                            String item, int requested, int capacity, int reserve) {
        Objects.requireNonNull(direction, "direction");
        if (!SUPPORTED_ITEMS.contains(Objects.requireNonNull(item, "item"))) {
            throw new IllegalArgumentException("Unsupported exchange item: " + item);
        }
        nonnegative(requested, "requested amount");
        nonnegative(capacity, "target capacity");
        nonnegative(reserve, "stock reserve");
        Map<String, Integer> stockAfter = new TreeMap<>(quantities(stock));
        Map<String, Integer> externalAfter = new TreeMap<>(quantities(external));
        Map<String, Integer> source = direction == Direction.IMPORT ? externalAfter : stockAfter;
        Map<String, Integer> target = direction == Direction.IMPORT ? stockAfter : externalAfter;
        int available = source.getOrDefault(item, 0);
        if (direction == Direction.EXPORT) available = Math.max(0, available - reserve);
        int amount = Math.min(Math.min(requested, capacity), available);
        if (amount > 0) {
            int remainder = source.get(item) - amount;
            if (remainder == 0) source.remove(item);
            else source.put(item, remainder);
            target.put(item, Math.addExact(target.getOrDefault(item, 0), amount));
        }
        return new Plan(amount, stockAfter, externalAfter);
    }

    public static Set<String> supportedItems() { return SUPPORTED_ITEMS; }

    /** These material counts must be committed together with both physical inventories and the transfer ledger. */
    public record Plan(int amount, Map<String, Integer> stockAfter, Map<String, Integer> externalAfter) {
        public Plan {
            nonnegative(amount, "transfer amount");
            stockAfter = quantities(stockAfter);
            externalAfter = quantities(externalAfter);
        }
    }

    private static Map<String, Integer> quantities(Map<String, Integer> source) {
        Objects.requireNonNull(source, "inventory");
        Map<String, Integer> copy = new TreeMap<>();
        source.forEach((item, quantity) -> {
            if (item == null || !item.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")
                    || quantity == null || quantity < 0) {
                throw new IllegalArgumentException("Invalid exchange inventory quantity");
            }
            if (quantity > 0) copy.put(item, quantity);
        });
        return Collections.unmodifiableMap(copy);
    }

    private static void nonnegative(int value, String name) {
        if (value < 0) throw new IllegalArgumentException(name + " must not be negative");
    }
}
