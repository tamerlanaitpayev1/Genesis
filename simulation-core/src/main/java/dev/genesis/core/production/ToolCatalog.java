package dev.genesis.core.production;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/** Supported ordinary tools; names and maximum durability match pinned Minecraft 1.21.1. */
public final class ToolCatalog {
    public enum Kind { PICKAXE, AXE, HOE }

    public enum Tier {
        WOOD(0, 59, "wooden"), STONE(1, 131, "stone"), IRON(2, 250, "iron");

        private final int rank;
        private final int maxUses;
        private final String itemPrefix;

        Tier(int rank, int maxUses, String itemPrefix) {
            this.rank = rank;
            this.maxUses = maxUses;
            this.itemPrefix = itemPrefix;
        }

        public int rank() { return rank; }
        public int maxUses() { return maxUses; }
    }

    public record Tool(String itemId, Kind kind, Tier tier, int maxUses) {
        public Tool {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(tier, "tier");
            if (!id(kind, tier).equals(itemId) || maxUses != tier.maxUses()) {
                throw new IllegalArgumentException("Tool definition does not match its supported material and kind");
            }
        }

        public int rank() { return tier.rank(); }
    }

    private static final Map<String, Tool> TOOLS = create();

    private ToolCatalog() { }

    public static Map<String, Tool> tools() { return TOOLS; }
    public static Set<String> supportedItems() { return TOOLS.keySet(); }
    public static Optional<Tool> find(String itemId) { return Optional.ofNullable(TOOLS.get(itemId)); }
    public static Tool require(String itemId) {
        return find(itemId).orElseThrow(() -> new IllegalArgumentException("Unsupported tool: " + itemId));
    }
    public static int maxUses(String itemId) { return require(itemId).maxUses(); }

    /** Unknown items and axes/hoes must not accidentally become a rank-zero pickaxe. */
    public static OptionalInt pickaxeTier(String itemId) {
        var tool = find(itemId).filter(candidate -> candidate.kind() == Kind.PICKAXE);
        return tool.isEmpty() ? OptionalInt.empty() : OptionalInt.of(tool.get().rank());
    }

    /** Positive counts or remaining uses both mean available; an exhausted tool never wins. */
    public static Optional<Tool> bestAvailable(Kind kind, Map<String, Integer> available) {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(available, "available");
        for (var entry : available.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null || entry.getValue() < 0) {
                throw new IllegalArgumentException("Invalid available tool quantity");
            }
        }
        return TOOLS.values().stream().filter(tool -> tool.kind() == kind && available.getOrDefault(tool.itemId(), 0) > 0)
                .max(Comparator.comparingInt(Tool::rank));
    }

    private static Map<String, Tool> create() {
        Map<String, Tool> tools = new LinkedHashMap<>();
        for (Tier tier : Tier.values()) for (Kind kind : Kind.values()) {
            String id = id(kind, tier);
            tools.put(id, new Tool(id, kind, tier, tier.maxUses()));
        }
        return Collections.unmodifiableMap(tools);
    }

    private static String id(Kind kind, Tier tier) {
        return "minecraft:" + tier.itemPrefix + "_" + kind.name().toLowerCase(Locale.ROOT);
    }
}
