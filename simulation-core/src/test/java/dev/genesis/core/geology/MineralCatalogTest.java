package dev.genesis.core.geology;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MineralCatalogTest {
    @Test
    void woodenPickaxeOnlyProducesTheActualStoneAndCoalItems() {
        Map<String, String> expected = Map.of(
                "stone", "cobblestone", "granite", "granite", "diorite", "diorite",
                "andesite", "andesite", "coal_ore", "coal");
        expected.forEach((block, drop) -> {
            var mineral = MineralCatalog.findByBlock("minecraft:" + block).orElseThrow();
            assertTrue(mineral.woodenPickaxeMineable());
            assertEquals("minecraft:" + drop, mineral.dropItem());
            assertEquals(1, mineral.dropCount());
            assertEquals(block.equals("coal_ore") ? 100 : 60, mineral.workTicks());
        });
        var deepCoal = MineralCatalog.findByBlock("minecraft:deepslate_coal_ore").orElseThrow();
        assertTrue(deepCoal.woodenPickaxeMineable());
        assertEquals("minecraft:coal", deepCoal.dropItem());
        assertEquals(200, deepCoal.workTicks());
        assertEquals(expected.size() + 1, MineralCatalog.minerals().stream().filter(MineralCatalog.Mineral::woodenPickaxeMineable).count());
    }

    @Test
    void metalsRequireTheCorrectPickaxeAndDeepVariantsCostMoreWork() {
        for (String metal : Set.of("iron", "copper", "gold")) {
            var regular = MineralCatalog.findByBlock("minecraft:" + metal + "_ore").orElseThrow();
            var deep = MineralCatalog.findByBlock("minecraft:deepslate_" + metal + "_ore").orElseThrow();
            assertEquals(metal, regular.id());
            assertEquals(regular.id(), deep.id(), "Both variants describe the same surveyed mineral");
            assertFalse(regular.woodenPickaxeMineable());
            int required = metal.equals("gold") ? 2 : 1;
            assertEquals(required, regular.minimumPickaxeTier());
            assertEquals(required, deep.minimumPickaxeTier());
            assertEquals("minecraft:raw_" + metal, regular.dropItem());
            assertEquals(regular.dropItem(), deep.dropItem());
            assertEquals(metal.equals("copper") ? 2 : 1, regular.dropCount());
            assertEquals(regular.dropCount(), deep.dropCount());
            assertEquals(regular.workTicks() * 2, deep.workTicks());
            for (var variant : java.util.List.of(regular, deep)) {
                assertFalse(variant.canMineWith("minecraft:wooden_pickaxe"));
                assertEquals(required == 1, variant.canMineWith("minecraft:stone_pickaxe"));
                assertTrue(variant.canMineWith("minecraft:iron_pickaxe"));
                assertFalse(variant.canMineWith("minecraft:iron_axe"));
                assertFalse(variant.canMineWith("minecraft:iron_hoe"));
                assertFalse(variant.canMineWith("minecraft:diamond_pickaxe"), "An unsupported tool must not acquire a guessed tier");
                assertFalse(variant.mineableWith(-1));
                assertFalse(variant.mineableWith(3));
            }
        }
        assertTrue(MineralCatalog.findByBlock("minecraft:diamond_ore").isEmpty());
        assertTrue(MineralCatalog.findByBlock("minecraft:stone_bricks").isEmpty());
        assertTrue(MineralCatalog.findByBlock(null).isEmpty());
    }

    @Test
    void genesisMetalTiersAndTradeResourcesMatchTheirNativeMaterialDefinitions() {
        for (String metal : Set.of("tin", "lead", "uranium")) {
            var ordinary = MineralCatalog.findByBlock("genesis:" + metal + "_ore").orElseThrow();
            var deep = MineralCatalog.findByBlock("genesis:deepslate_" + metal + "_ore").orElseThrow();
            assertFalse(ordinary.canMineWith("minecraft:wooden_pickaxe"));
            assertEquals(metal.equals("tin"), ordinary.canMineWith("minecraft:stone_pickaxe"));
            assertTrue(ordinary.canMineWith("minecraft:iron_pickaxe"));
            assertEquals("genesis:raw_" + metal, ordinary.dropItem());
            assertEquals(1, ordinary.dropCount());
            assertEquals(ordinary.workTicks() * 2, deep.workTicks());
            assertTrue(dev.genesis.core.exchange.StockpileExchange.supportedItems().contains(ordinary.dropItem()));
            assertTrue(dev.genesis.core.exchange.StockpileExchange.supportedItems().contains("genesis:" + metal + "_ingot"));
        }
        assertTrue(MineralCatalog.findByBlock("genesis:oil_deposit").isEmpty(),
                "Oil is a finite fluid reserve, not an ore that may duplicate pump contents when broken");
    }

    @Test
    void definitionsCannotBeMutatedByTheirCallersOrShareBlockAssignments() {
        Set<String> input = new HashSet<>(Set.of("test:rock"));
        var mineral = new MineralCatalog.Mineral("test", input, "test:pebble", 1, 0, 60);
        input.clear();
        assertEquals(Set.of("test:rock"), mineral.blockIds());
        assertThrows(UnsupportedOperationException.class, () -> mineral.blockIds().clear());
        assertThrows(UnsupportedOperationException.class, () -> MineralCatalog.minerals().clear());
        Set<String> assigned = new HashSet<>();
        for (var entry : MineralCatalog.minerals()) for (String block : entry.blockIds()) {
            assertTrue(assigned.add(block), "Ambiguous catalog assignment for " + block);
        }
    }

    @Test
    void malformedDefinitionsAndUnsupportedToolTiersAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new MineralCatalog.Mineral("bad", Set.of(), null, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new MineralCatalog.Mineral("bad", Set.of("stone"), null, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new MineralCatalog.Mineral("bad", Set.of("test:stone"), "test:drop", 0, 0, 60));
        assertThrows(IllegalArgumentException.class, () -> new MineralCatalog.Mineral("bad", Set.of("test:stone"), "test:drop", 65, 0, 60));
        assertThrows(IllegalArgumentException.class, () -> new MineralCatalog.Mineral("bad", Set.of("test:stone"), "test:drop", 1, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new MineralCatalog.Mineral("bad", Set.of("test:stone"), "test:drop", 1, -1, 60));
        assertThrows(IllegalArgumentException.class, () -> new MineralCatalog.Mineral("bad", Set.of("test:stone"), "test:drop", 1, 3, 60));
    }
}
