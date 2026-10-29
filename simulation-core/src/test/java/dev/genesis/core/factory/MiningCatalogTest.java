package dev.genesis.core.factory;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static dev.genesis.core.factory.MiningCatalog.Drill.*;
import static org.junit.jupiter.api.Assertions.*;

class MiningCatalogTest {
    @Test
    void everyOreVariantHasExplicitConservativeOrdinaryDrops() {
        Map<String, String> drops = Map.of("coal", "coal", "iron", "raw_iron", "copper", "raw_copper", "gold", "raw_gold",
                "redstone", "redstone", "lapis", "lapis_lazuli", "diamond", "diamond", "emerald", "emerald");
        drops.forEach((ore, item) -> {
            var normal = MiningCatalog.ore("minecraft:" + ore + "_ore").orElseThrow();
            var deep = MiningCatalog.ore("minecraft:deepslate_" + ore + "_ore").orElseThrow();
            assertEquals(normal.drops(), deep.drops());
            assertEquals(normal.minTier(), deep.minTier());
            assertEquals(1, normal.drops().size());
            assertTrue(normal.drops().containsKey("minecraft:" + item));
        });
        assertEquals(Map.of("minecraft:raw_copper", 2), MiningCatalog.ore("minecraft:copper_ore").orElseThrow().drops());
        assertEquals(Map.of("minecraft:redstone", 4), MiningCatalog.ore("minecraft:redstone_ore").orElseThrow().drops());
        assertEquals(Map.of("minecraft:lapis_lazuli", 4), MiningCatalog.ore("minecraft:lapis_ore").orElseThrow().drops());
        assertEquals(Map.of("minecraft:quartz", 1), MiningCatalog.ore("minecraft:nether_quartz_ore").orElseThrow().drops());
        assertEquals(Map.of("genesis:raw_uranium", 1), MiningCatalog.ore("genesis:uranium_ore").orElseThrow().drops());
        for (String block : new String[]{"minecraft:bedrock", "minecraft:diamond_block", "minecraft:air", "minecraft:water", "minecraft:chest", "genesis:oil_deposit"}) {
            assertTrue(MiningCatalog.ore(block).isEmpty());
        }
    }

    @Test
    void removedSourceCannotBeMinedAgainAndEveryOrdinaryBlockAlsoBecomesAir() {
        for (var ore : MiningCatalog.all().values()) {
            var plan = MiningCatalog.plan(QUARRY, ore.blockId(), Map.of(), 64, 800).orElseThrow();
            assertEquals(ore.drops(), plan.stockAfter());
            assertEquals("minecraft:air", plan.replacement());
            assertEquals(0, plan.energyAfter());
            assertTrue(MiningCatalog.plan(QUARRY, plan.replacement(), plan.stockAfter(), 64, 800).isEmpty());
        }
        assertEquals(Map.of("minecraft:cobblestone", 1), MiningCatalog.plan(QUARRY, "minecraft:stone", Map.of(), 64, 800).orElseThrow().stockAfter());
        assertEquals(Map.of("minecraft:clay_ball", 4), MiningCatalog.plan(QUARRY, "minecraft:clay", Map.of(), 64, 800).orElseThrow().stockAfter());
    }

    @Test
    void drillTierCapacityPowerAndOverflowRejectWithoutMutatingStock() {
        assertTrue(MiningCatalog.plan(BURNER, "minecraft:diamond_ore", Map.of(), 64, 1_000).isEmpty());
        assertTrue(MiningCatalog.plan(BURNER, "genesis:uranium_ore", Map.of(), 64, 1_000).isEmpty());
        assertTrue(MiningCatalog.plan(BURNER, "minecraft:iron_ore", Map.of(), 64, 200).isPresent());
        assertTrue(MiningCatalog.plan(ELECTRIC, "minecraft:diamond_ore", Map.of(), 64, 400).isPresent());
        assertTrue(MiningCatalog.plan(ELECTRIC, "minecraft:diamond_ore", Map.of(), 64, 399).isEmpty());
        var full = new HashMap<>(Map.of("minecraft:raw_copper", Integer.MAX_VALUE - 1));
        assertTrue(MiningCatalog.plan(ELECTRIC, "minecraft:copper_ore", full, Integer.MAX_VALUE, 400).isEmpty());
        assertEquals(Integer.MAX_VALUE - 1, full.get("minecraft:raw_copper"));
        assertTrue(MiningCatalog.plan(ELECTRIC, "minecraft:clay", Map.of(), 3, 400).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new MiningCatalog.MiningPlan(Map.of(), 0, "minecraft:stone"));
    }

    @Test
    void drillDiscoveryHasFiniteAndIncreasingObservationBounds() {
        assertEquals(2, BURNER.radius()); assertEquals(4, ELECTRIC.radius()); assertEquals(8, QUARRY.radius());
        assertEquals(32, BURNER.maxNodes()); assertEquals(64, ELECTRIC.maxNodes()); assertEquals(128, QUARRY.maxNodes());
        for (var drill : MiningCatalog.Drill.values()) {
            assertEquals(drill, MiningCatalog.drill(drill.id()).orElseThrow());
            assertTrue(drill.ticks() > 0);
            assertTrue(drill.energyPerBlock() > 0);
        }
        assertTrue(MiningCatalog.drill(null).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> MiningCatalog.all().clear());
    }
}
