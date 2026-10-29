package dev.genesis.core.factory;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/** Finite physical extraction: every accepted operation replaces exactly one observed block with AIR. */
public final class MiningCatalog {
    /** Radius bounds discovery; maxNodes caps the adapter's observations per scan pass, not a promised yield. */
    public enum Drill {
        BURNER("genesis:burner_drill", 1, 2, 32, 200, 80),
        ELECTRIC("genesis:electric_drill", 2, 4, 64, 400, 40),
        QUARRY("genesis:quarry", 2, 8, 128, 800, 20);

        private final String id;
        private final int tier, radius, maxNodes, energyPerBlock, ticks;

        Drill(String id, int tier, int radius, int maxNodes, int energyPerBlock, int ticks) {
            this.id = id; this.tier = tier; this.radius = radius; this.maxNodes = maxNodes;
            this.energyPerBlock = energyPerBlock; this.ticks = ticks;
        }

        public String id() { return id; }
        public int tier() { return tier; }
        public int radius() { return radius; }
        public int maxNodes() { return maxNodes; }
        public int energyPerBlock() { return energyPerBlock; }
        public int ticks() { return ticks; }
    }

    public record Ore(String blockId, Map<String, Integer> drops, int minTier) {
        public Ore {
            FactoryValidation.id(blockId);
            drops = FactoryValidation.counts(drops, true, true);
            if (minTier < 0 || minTier > 2) throw new IllegalArgumentException("Unsupported mining tier");
        }
    }

    public record MiningPlan(Map<String, Integer> stockAfter, int energyAfter, String replacement) {
        public MiningPlan {
            stockAfter = FactoryValidation.counts(stockAfter, false, false);
            FactoryValidation.nonnegative(energyAfter, "energyAfter");
            if (!"minecraft:air".equals(replacement)) throw new IllegalArgumentException("Extraction must remove its finite source");
        }
    }

    private static final Map<String, Ore> ORES = create();

    private MiningCatalog() { }

    public static Map<String, Ore> all() { return ORES; }

    public static Optional<Ore> ore(String blockId) {
        return blockId == null ? Optional.empty() : Optional.ofNullable(ORES.get(blockId));
    }

    public static Optional<Drill> drill(String machineId) {
        for (Drill drill : Drill.values()) if (drill.id().equals(machineId)) return Optional.of(drill);
        return Optional.empty();
    }

    /** Deterministic conservative drops: no Fortune, Silk Touch, random loot or bonus experience. */
    public static Optional<MiningPlan> plan(Drill drill, String blockId, Map<String, Integer> stock,
                                           int capacity, int availableEnergy) {
        Objects.requireNonNull(drill, "drill");
        Map<String, Integer> before = FactoryValidation.counts(stock, false, false);
        FactoryValidation.nonnegative(capacity, "capacity");
        FactoryValidation.nonnegative(availableEnergy, "availableEnergy");
        Optional<Ore> found = ore(blockId);
        if (found.isEmpty() || drill.tier() < found.get().minTier() || availableEnergy < drill.energyPerBlock()) return Optional.empty();
        return FactoryPlanner.add(before, found.get().drops(), capacity)
                .map(after -> new MiningPlan(after, availableEnergy - drill.energyPerBlock(), "minecraft:air"));
    }

    private static Map<String, Ore> create() {
        TreeMap<String, Ore> result = new TreeMap<>();
        pair(result, "coal", "minecraft:coal", 1, 0);
        pair(result, "iron", "minecraft:raw_iron", 1, 1);
        pair(result, "copper", "minecraft:raw_copper", 2, 1);
        pair(result, "gold", "minecraft:raw_gold", 1, 2);
        pair(result, "redstone", "minecraft:redstone", 4, 2);
        pair(result, "lapis", "minecraft:lapis_lazuli", 4, 1);
        pair(result, "diamond", "minecraft:diamond", 1, 2);
        pair(result, "emerald", "minecraft:emerald", 1, 2);
        add(result, "minecraft:nether_quartz_ore", "minecraft:quartz", 1, 0);
        add(result, "minecraft:nether_gold_ore", "minecraft:gold_nugget", 2, 0);
        add(result, "genesis:uranium_ore", "genesis:raw_uranium", 1, 2);
        add(result, "genesis:deepslate_uranium_ore", "genesis:raw_uranium", 1, 2);
        add(result, "genesis:tin_ore", "genesis:raw_tin", 1, 1);
        add(result, "genesis:deepslate_tin_ore", "genesis:raw_tin", 1, 1);
        add(result, "genesis:lead_ore", "genesis:raw_lead", 1, 2);
        add(result, "genesis:deepslate_lead_ore", "genesis:raw_lead", 1, 2);
        add(result, "minecraft:stone", "minecraft:cobblestone", 1, 0);
        add(result, "minecraft:deepslate", "minecraft:cobbled_deepslate", 1, 0);
        for (String block : new String[]{"granite", "diorite", "andesite", "sand", "red_sand", "gravel"}) {
            add(result, "minecraft:" + block, "minecraft:" + block, 1, 0);
        }
        add(result, "minecraft:clay", "minecraft:clay_ball", 4, 0);
        return Collections.unmodifiableMap(result);
    }

    private static void pair(Map<String, Ore> result, String mineral, String drop, int count, int tier) {
        add(result, "minecraft:" + mineral + "_ore", drop, count, tier);
        add(result, "minecraft:deepslate_" + mineral + "_ore", drop, count, tier);
    }

    private static void add(Map<String, Ore> result, String block, String drop, int count, int tier) {
        if (result.putIfAbsent(block, new Ore(block, Map.of(drop, count), tier)) != null) throw new IllegalStateException("Duplicate mining block " + block);
    }
}
