package dev.genesis.core.agent;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Explicit carried-food v1 contract. Existing container EAT semantics remain frozen separately. */
public final class AgentFood {
    public static final int VERSION = 1, WORK_TICKS = 12;
    private static final Map<String, Integer> REDUCTION = Map.of(
            "minecraft:bread", 50, "minecraft:apple", 35, "minecraft:sweet_berries", 35);
    private static final Set<String> ITEMS = Collections.unmodifiableSet(new TreeSet<>(REDUCTION.keySet()));

    private AgentFood() { }
    public static Set<String> items() { return ITEMS; }
    public static boolean supported(String item) { return item != null && REDUCTION.containsKey(item); }
    public static int hungerReduction(String item) {
        if (!supported(item)) throw new IllegalArgumentException("Unsupported carried food");
        return REDUCTION.get(item);
    }
    public static String definition() {
        return "carried-food-v1:own-cargo-exact-item-count1-work12-bread50-apple35-sweet_berries35-clamp0";
    }
}
