package dev.genesis.core.production;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SmeltingCatalogTest {
    @Test
    void everyBatchPaysWholeCoalAndRetainsUnusedSourceAndFuel() {
        assertEquals(32, SmeltingCatalog.recipes().size());
        assertEquals(50, ProductionCatalog.recipes().size());
        for (var batch : SmeltingCatalog.recipes().values()) {
            var recipe = batch.recipe();
            assertSame(recipe, ProductionCatalog.require(recipe.id()));
            assertEquals(1600, batch.durationTicks(), "Even an underfilled batch burns the entire coal charge");
            assertFalse(recipe.requiresWorkbench());
            assertEquals(Map.of(batch.sourceItem(), batch.size(), "minecraft:coal", 1), recipe.inputs());
            assertEquals(Map.of(batch.outputItem(), batch.size()), recipe.outputs());
            Map<String, Integer> stock = new HashMap<>(Map.of(batch.sourceItem(), batch.size() + 2,
                    "minecraft:coal", 2, "minecraft:bread", 3));
            var result = recipe.craft(stock, false).orElseThrow();
            assertEquals(Map.of(batch.sourceItem(), 2, "minecraft:coal", 1,
                    batch.outputItem(), batch.size(), "minecraft:bread", 3), result);
            assertEquals(batch.size() + 2, stock.get(batch.sourceItem()));
            assertEquals(2, stock.get("minecraft:coal"));
            assertThrows(UnsupportedOperationException.class, result::clear);
        }
    }

    @Test
    void missingFuelOrOneMissingRawItemNeverProducesAnIngot() {
        for (String family : java.util.List.of("iron", "copper", "gold", "stone")) {
            for (int size = 1; size <= 8; size++) {
                var batch = SmeltingCatalog.require("genesis:smelt_" + family + "_" + size);
                assertTrue(batch.recipe().craft(Map.of(batch.sourceItem(), size), true).isEmpty());
                assertTrue(batch.recipe().craft(Map.of(batch.sourceItem(), size, "minecraft:charcoal", 1), true).isEmpty());
                assertTrue(batch.recipe().craft(Map.of(batch.sourceItem(), size - 1, "minecraft:coal", 1), true).isEmpty());
                var once = batch.recipe().craft(Map.of(batch.sourceItem(), size, "minecraft:coal", 1), false).orElseThrow();
                assertEquals(Map.of(batch.outputItem(), size), once);
                assertTrue(batch.recipe().craft(once, false).isEmpty(), "Finished output cannot be replayed as fresh source/fuel");
            }
        }
    }

    @Test
    void batchFamiliesUseDistinctRecipeIdsAndTheActualRawMaterials() {
        for (String metal : java.util.List.of("iron", "copper", "gold")) {
            var batch = SmeltingCatalog.require("genesis:smelt_" + metal + "_8");
            assertEquals("minecraft:raw_" + metal, batch.sourceItem());
            assertEquals("minecraft:" + metal + "_ingot", batch.outputItem());
            assertTrue(SmeltingCatalog.find(batch.outputItem()).isEmpty(), "An item ID is not a smelting recipe ID");
            assertTrue(ProductionCatalog.find(batch.outputItem()).isEmpty(), "Smelting cannot bypass the station through an item recipe");
        }
        assertEquals("minecraft:cobblestone", SmeltingCatalog.require("genesis:smelt_stone_1").sourceItem());
        assertEquals("minecraft:stone", SmeltingCatalog.require("genesis:smelt_stone_1").outputItem());
        assertTrue(SmeltingCatalog.find("genesis:smelt_iron_0").isEmpty());
        assertTrue(SmeltingCatalog.find("genesis:smelt_iron_9").isEmpty());
        assertTrue(SmeltingCatalog.find(null).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> SmeltingCatalog.recipes().clear());
    }

    @Test
    void malformedBatchCannotPromiseFreeFuelOrExcessThroughput() {
        Recipe valid = new Recipe("test", Map.of("minecraft:raw_iron", 8, "minecraft:coal", 1), Map.of("minecraft:iron_ingot", 8), false);
        assertThrows(IllegalArgumentException.class, () -> new SmeltingCatalog.Batch(valid, 200, 8));
        assertThrows(IllegalArgumentException.class, () -> new SmeltingCatalog.Batch(valid, 1600, 9));
        assertThrows(IllegalArgumentException.class, () -> new SmeltingCatalog.Batch(valid, 1600, 0));
        assertThrows(IllegalArgumentException.class, () -> new SmeltingCatalog.Batch(new Recipe("free",
                Map.of("minecraft:raw_iron", 8), Map.of("minecraft:iron_ingot", 8), false), 1600, 8));
        assertThrows(IllegalArgumentException.class, () -> new SmeltingCatalog.Batch(new Recipe("extra",
                Map.of("minecraft:raw_iron", 8, "minecraft:coal", 1), Map.of("minecraft:iron_ingot", 9), false), 1600, 8));
    }
}
