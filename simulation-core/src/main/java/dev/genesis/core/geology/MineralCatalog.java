package dev.genesis.core.geology;

import dev.genesis.core.production.ToolCatalog;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/** Original, small material policy for observing existing terrain; this catalog generates no resources. */
public final class MineralCatalog {
    /** Work ticks are Genesis task costs; dropCount is a conservative minimum, not a loot roll. */
    public record Mineral(String id, Set<String> blockIds, String dropItem, int dropCount,
                          int minimumPickaxeTier, int workTicks) {
        public Mineral {
            if (id == null || !id.matches("[a-z][a-z0-9_]*") || blockIds == null || blockIds.isEmpty()
                    || blockIds.stream().anyMatch(block -> !itemId(block))) {
                throw new IllegalArgumentException("Mineral needs an ID and explicit block IDs");
            }
            blockIds = Collections.unmodifiableSet(new TreeSet<>(blockIds));
            if (!itemId(dropItem) || dropCount < 1 || dropCount > 64 || workTicks < 1
                    || minimumPickaxeTier < ToolCatalog.Tier.WOOD.rank() || minimumPickaxeTier > ToolCatalog.Tier.IRON.rank()) {
                throw new IllegalArgumentException("Mineral needs a supported pickaxe tier, bounded yield and positive work");
            }
        }

        public boolean woodenPickaxeMineable() { return minimumPickaxeTier == ToolCatalog.Tier.WOOD.rank(); }
        public boolean mineableWith(int tier) { return tier >= minimumPickaxeTier && tier <= ToolCatalog.Tier.IRON.rank(); }
        public boolean canMineWith(String itemId) {
            var tier = ToolCatalog.pickaxeTier(itemId);
            return tier.isPresent() && mineableWith(tier.getAsInt());
        }
    }

    private static final List<Mineral> MINERALS = List.of(
            mineral("stone", "stone", "cobblestone", 1, 0, 60),
            mineral("granite", "granite", "granite", 1, 0, 60),
            mineral("diorite", "diorite", "diorite", 1, 0, 60),
            mineral("andesite", "andesite", "andesite", 1, 0, 60),
            mineral("coal", "coal_ore", "coal", 1, 0, 100),
            mineral("coal", "deepslate_coal_ore", "coal", 1, 0, 200),
            mineral("iron", "iron_ore", "raw_iron", 1, 1, 120),
            mineral("iron", "deepslate_iron_ore", "raw_iron", 1, 1, 240),
            mineral("copper", "copper_ore", "raw_copper", 2, 1, 120),
            mineral("copper", "deepslate_copper_ore", "raw_copper", 2, 1, 240),
            mineral("gold", "gold_ore", "raw_gold", 1, 2, 160),
            mineral("gold", "deepslate_gold_ore", "raw_gold", 1, 2, 320),
            genesis("tin", "tin_ore", "raw_tin", 1, 120),
            genesis("tin", "deepslate_tin_ore", "raw_tin", 1, 240),
            genesis("lead", "lead_ore", "raw_lead", 2, 160),
            genesis("lead", "deepslate_lead_ore", "raw_lead", 2, 320),
            genesis("uranium", "uranium_ore", "raw_uranium", 2, 200),
            genesis("uranium", "deepslate_uranium_ore", "raw_uranium", 2, 400));
    private static final Map<String, Mineral> BY_BLOCK = index();

    private MineralCatalog() { }

    public static List<Mineral> minerals() { return MINERALS; }

    public static Optional<Mineral> findByBlock(String blockId) {
        return blockId == null ? Optional.empty() : Optional.ofNullable(BY_BLOCK.get(blockId));
    }

    private static Mineral mineral(String id, String block, String drop, int count, int tier, int workTicks) {
        return new Mineral(id, Set.of("minecraft:" + block), "minecraft:" + drop, count, tier, workTicks);
    }

    private static Mineral genesis(String id, String block, String drop, int tier, int workTicks) {
        return new Mineral(id, Set.of("genesis:" + block), "genesis:" + drop, 1, tier, workTicks);
    }

    private static Map<String, Mineral> index() {
        Map<String, Mineral> result = new LinkedHashMap<>();
        for (Mineral mineral : MINERALS) for (String block : mineral.blockIds()) {
            if (result.putIfAbsent(block, mineral) != null) throw new IllegalStateException("Duplicate mineral block: " + block);
        }
        return Collections.unmodifiableMap(result);
    }

    private static boolean itemId(String value) {
        return value != null && value.matches("[a-z0-9_.-]+:[a-z0-9/._-]+");
    }
}
