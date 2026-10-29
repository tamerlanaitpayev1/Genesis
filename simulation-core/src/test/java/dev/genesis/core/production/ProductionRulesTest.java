package dev.genesis.core.production;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.production.ProductionCatalog.*;
import static org.junit.jupiter.api.Assertions.*;

class ProductionRulesTest {
    @Test
    void stoneAndIronToolsRequireTheCorrectMaterialAndPlacedWorkbench() {
        for (String material : List.of("stone", "iron")) {
            String input = material.equals("stone") ? COBBLESTONE : IRON_INGOT;
            for (String kind : List.of("hoe", "axe", "pickaxe")) {
                String output = "minecraft:" + material + "_" + kind;
                int cost = kind.equals("hoe") ? 2 : 3;
                var recipe = require(output);
                assertEquals(Map.of(input, cost, STICK, 2), recipe.inputs());
                assertTrue(recipe.craft(Map.of(input, cost, STICK, 2), false).isEmpty());
                assertTrue(recipe.craft(Map.of(input, cost - 1, STICK, 2), true).isEmpty());
                assertTrue(recipe.craft(Map.of(input, cost, STICK, 1), true).isEmpty());
                assertEquals(Map.of(output, 1, input, 1), recipe.craft(Map.of(input, cost + 1, STICK, 2), true).orElseThrow());
            }
        }
    }

    @Test
    void furnaceCostsEightRealCobblestoneAndCannotBootstrapFromAnInventoryWorkbench() {
        var furnace = require(FURNACE);
        var stock = Map.of(COBBLESTONE, 8, CRAFTING_TABLE, 1);
        assertTrue(furnace.craft(stock, false).isEmpty());
        assertTrue(furnace.craft(Map.of(COBBLESTONE, 7), true).isEmpty());
        assertEquals(Map.of(FURNACE, 1, CRAFTING_TABLE, 1), furnace.craft(stock, true).orElseThrow());
        assertEquals(Map.of(COBBLESTONE, 8, CRAFTING_TABLE, 1), stock);
    }

    @Test
    void stonecutterConsumesThreeSmeltedStoneAndOneIronAtAWorkbench() {
        var cutter = require(STONECUTTER);
        var supplied = Map.of(STONE, 3, IRON_INGOT, 1, OAK_LOG, 1);
        assertEquals(Map.of(STONE, 3, IRON_INGOT, 1), cutter.inputs());
        assertTrue(cutter.craft(supplied, false).isEmpty());
        assertTrue(cutter.craft(Map.of(COBBLESTONE, 3, IRON_INGOT, 1), true).isEmpty());
        assertTrue(cutter.craft(Map.of(STONE, 2, IRON_INGOT, 1), true).isEmpty());
        assertTrue(cutter.craft(Map.of(STONE, 3), true).isEmpty());
        assertEquals(Map.of(STONECUTTER, 1, OAK_LOG, 1), cutter.craft(supplied, true).orElseThrow());
        assertEquals(Map.of(STONE, 3, IRON_INGOT, 1, OAK_LOG, 1), supplied);
    }

    @Test
    void woodenPickaxeHasVanillaCostAndPoweredSawingRetainsAnExplicitInput() {
        var pick = require(WOODEN_PICKAXE);
        assertTrue(pick.craft(Map.of(OAK_PLANKS, 3, STICK, 2), false).isEmpty());
        assertEquals(Map.of(WOODEN_PICKAXE, 1), pick.craft(Map.of(OAK_PLANKS, 3, STICK, 2), true).orElseThrow());
        var saw = require(SAWN_PLANKS);
        assertTrue(saw.craft(Map.of(), false).isEmpty());
        assertEquals(Map.of(OAK_LOG, 1, OAK_PLANKS, 6), saw.craft(Map.of(OAK_LOG, 2), false).orElseThrow());
        assertEquals(Map.of(OAK_PLANKS, 4), require(OAK_PLANKS).craft(Map.of(OAK_LOG, 1), false).orElseThrow());
    }
    @Test
    void logsBecomeWorkbenchAndToolsThroughExactVanillaMaterialCosts() {
        Map<String, Integer> stock = Map.of(OAK_LOG, 4);
        for (int i = 0; i < 4; i++) stock = require(OAK_PLANKS).craft(stock, false).orElseThrow();
        assertEquals(Map.of(OAK_PLANKS, 16), stock);
        stock = require(CRAFTING_TABLE).craft(stock, false).orElseThrow();
        stock = require(STICK).craft(stock, false).orElseThrow();
        Map<String, Integer> beforeWorkbenchPlaced = stock;
        assertTrue(require(WOODEN_HOE).craft(stock, false).isEmpty(), "An inventory workbench is not a placed workbench");
        assertEquals(Map.of(OAK_PLANKS, 10, STICK, 4, CRAFTING_TABLE, 1), beforeWorkbenchPlaced);
        stock = require(WOODEN_HOE).craft(stock, true).orElseThrow();
        stock = require(WOODEN_AXE).craft(stock, true).orElseThrow();
        assertEquals(Map.of(OAK_PLANKS, 5, CRAFTING_TABLE, 1, WOODEN_HOE, 1, WOODEN_AXE, 1), stock);
        assertEquals(Map.of(OAK_PLANKS, 10, STICK, 4, CRAFTING_TABLE, 1), beforeWorkbenchPlaced,
                "Planning a later craft must not mutate a saved earlier inventory");
    }

    @Test
    void breadNeedsThreeWheatAndAWorkbenchAndNeverConsumesSeeds() {
        var bread = require("bread");
        assertTrue(bread.requiresWorkbench());
        assertTrue(bread.craft(Map.of(WHEAT, 3, WHEAT_SEEDS, 1), false).isEmpty());
        assertTrue(bread.craft(Map.of(WHEAT, 2, WHEAT_SEEDS, 5), true).isEmpty());
        assertEquals(Map.of(WHEAT, 1), bread.missingInputs(Map.of(WHEAT, 2, WHEAT_SEEDS, 5)));
        assertEquals(Map.of(BREAD, 1, WHEAT_SEEDS, 1),
                bread.craft(Map.of(WHEAT, 3, WHEAT_SEEDS, 1), true).orElseThrow());
    }

    @Test
    void relocationBarrelUsesVanillaSlabBatchAndPreservesUnusedMaterials() {
        Map<String, Integer> stock = Map.of(OAK_LOG, 4);
        for (int i = 0; i < 4; i++) stock = require(OAK_PLANKS).craft(stock, false).orElseThrow();
        stock = require(CRAFTING_TABLE).craft(stock, false).orElseThrow();
        assertEquals(Map.of(OAK_PLANKS, 12, CRAFTING_TABLE, 1), stock);
        assertTrue(require(OAK_SLAB).craft(stock, false).isEmpty(),
                "Three adjacent planks require a placed workbench, even with one in stock");
        stock = require(OAK_SLAB).craft(stock, true).orElseThrow();
        assertEquals(Map.of(OAK_PLANKS, 9, OAK_SLAB, 6, CRAFTING_TABLE, 1), stock);
        Map<String, Integer> beforeBarrel = stock;
        assertTrue(require(BARREL).craft(stock, false).isEmpty());
        stock = require(BARREL).craft(stock, true).orElseThrow();
        assertEquals(Map.of(OAK_PLANKS, 3, OAK_SLAB, 4, CRAFTING_TABLE, 1, BARREL, 1), stock);
        assertEquals(Map.of(OAK_PLANKS, 9, OAK_SLAB, 6, CRAFTING_TABLE, 1), beforeBarrel);
        assertTrue(require(BARREL).craft(stock, true).isEmpty(), "A second barrel needs six more planks");
    }

    @Test
    void relocationRecipesDoNotConsumeIncompleteInputs() {
        var slab = require("oak_slab");
        var barrel = require("barrel");
        assertTrue(slab.requiresWorkbench());
        assertTrue(barrel.requiresWorkbench());
        assertTrue(slab.craft(Map.of(OAK_PLANKS, 2), true).isEmpty());
        assertEquals(Map.of(OAK_PLANKS, 1), slab.missingInputs(Map.of(OAK_PLANKS, 2)));
        assertTrue(barrel.craft(Map.of(OAK_PLANKS, 5, OAK_SLAB, 2), true).isEmpty());
        assertTrue(barrel.craft(Map.of(OAK_PLANKS, 6, OAK_SLAB, 1), true).isEmpty());
        assertEquals(Map.of(OAK_PLANKS, 1, OAK_SLAB, 1),
                barrel.missingInputs(Map.of(OAK_PLANKS, 5, OAK_SLAB, 1)));
    }

    @Test
    void recipesAndCraftResultsCannotBeMutatedOrProduceOverflow() {
        var inputs = new HashMap<>(Map.of(OAK_LOG, 1));
        var recipe = new Recipe("test", inputs, Map.of(OAK_PLANKS, 4), false);
        inputs.put(OAK_LOG, 100);
        assertEquals(1, recipe.inputs().get(OAK_LOG));
        assertThrows(UnsupportedOperationException.class, () -> recipe.inputs().put(OAK_LOG, 5));
        assertThrows(UnsupportedOperationException.class, () -> recipes().clear());
        var result = recipe.craft(Map.of(OAK_LOG, 1), false).orElseThrow();
        assertThrows(UnsupportedOperationException.class, () -> result.put(OAK_LOG, 1));
        assertThrows(ArithmeticException.class,
                () -> recipe.craft(Map.of(OAK_LOG, 1, OAK_PLANKS, Integer.MAX_VALUE), false));
        assertThrows(IllegalArgumentException.class, () -> recipe.canCraft(Map.of(OAK_LOG, -1), false));
        assertThrows(IllegalArgumentException.class, () -> new Recipe("bad", Map.of(OAK_LOG, 0), Map.of(OAK_PLANKS, 4), false));
        assertTrue(find("unregistered_recipe").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"0,0,1,0,0,1", "0,4,4,0,0,4", "1,4,4,1,0,3", "4,4,4,4,0,0", "5,4,4,4,1,0", "1,0,1,0,0,0", "7,0,1,0,6,0"})
    void seedReserveProtectsFutureSowingWithoutPreventingPlanting(int seeds, int plots, int reserve,
                                                                 int plantable, int surplus, int missing) {
        var plan = CropPolicy.plan(seeds, plots);
        assertEquals(new CropPolicy.SeedPlan(reserve, plantable, surplus, missing), plan);
        assertEquals(plantable > 0, CropPolicy.canPlant(seeds, plots));
        assertEquals(surplus, CropPolicy.availableBeyondReserve(seeds, plots));
    }

    @Test
    void seedReserveRejectsCorruptCountsAndCanPlantTheLastSeed() {
        assertTrue(CropPolicy.canPlant(1, 1), "The seed moves into a living crop instead of being discarded");
        assertEquals(0, CropPolicy.availableBeyondReserve(1, 1), "The last seed cannot fund another use");
        assertThrows(IllegalArgumentException.class, () -> CropPolicy.plan(-1, 1));
        assertThrows(IllegalArgumentException.class, () -> CropPolicy.plan(2, -1));
    }

    @Test
    void woodenToolBreaksOnExactlyItsFiftyNinthSuccessfulUse() {
        int remaining = WOODEN_TOOL_MAX_USES;
        assertEquals(59, remaining);
        for (int i = 0; i < 58; i++) {
            var result = ToolWear.use(remaining);
            remaining = result.remainingUses();
            assertFalse(result.broken());
            assertFalse(ToolWear.needsReplacement(remaining));
        }
        assertEquals(new ToolWear.Result(0, true), ToolWear.use(remaining));
        assertTrue(ToolWear.needsReplacement(0));
        assertThrows(IllegalArgumentException.class, () -> ToolWear.use(0));
    }

    @Test
    void cancelledWorkCannotSpendDurabilityAndOversizedBatchesMustBeSplit() {
        assertEquals(new ToolWear.Result(59, false), ToolWear.use(59, 0));
        assertEquals(new ToolWear.Result(54, false), ToolWear.use(59, 5));
        assertThrows(IllegalArgumentException.class, () -> ToolWear.use(4, 5));
        assertThrows(IllegalArgumentException.class, () -> ToolWear.use(60, 1));
        assertThrows(IllegalArgumentException.class, () -> ToolWear.use(4, -1));
    }

    @Test
    void workshopFinishesWithRealWorkbenchAndHasOpenAccessAtGroundLevel() {
        var workshop = Blueprint.workshop();
        assertEquals(Blueprint.Type.WORKSHOP, workshop.type());
        assertEquals(Map.of(OAK_LOG, 4, OAK_PLANKS, 6, CRAFTING_TABLE, 1), workshop.materials());
        assertEquals(new Blueprint.Placement(0, 0, 0, CRAFTING_TABLE, CRAFTING_TABLE), workshop.placements().getLast());
        assertEquals(11, workshop.placements().size());
        assertFalse(occupies(workshop, 0, 0, -1));
        assertFalse(occupies(workshop, 0, 1, -1));
        assertFalse(occupies(workshop, 0, 0, 1));
        assertFalse(occupies(workshop, 0, 1, 1));
        assertEquals(2, workshop.placements().stream().mapToInt(Blueprint.Placement::y).max().orElseThrow());
    }

    @Test
    void granaryPreservesExistingBarrelAndAllFourCardinalApproaches() {
        var granary = Blueprint.granary();
        assertEquals(Map.of(OAK_LOG, 8, OAK_PLANKS, 9), granary.materials());
        assertEquals(17, granary.placements().size());
        assertFalse(occupies(granary, 0, 0, 0), "Existing stockpile is not replaced or consumed");
        assertFalse(granary.placements().stream().anyMatch(block -> block.blockId().contains("barrel") || block.blockId().contains("chest")));
        for (int[] approach : List.of(new int[] {-1, 0}, new int[] {1, 0}, new int[] {0, -1}, new int[] {0, 1})) {
            assertFalse(occupies(granary, approach[0], 0, approach[1]));
            assertFalse(occupies(granary, approach[0], 1, approach[1]));
        }
        assertTrue(occupies(granary, 0, 2, 0), "Roof covers the original stockpile");
    }

    @Test
    void blueprintsOwnTheirListsAndRejectOverlappingPlacements() {
        var list = new ArrayList<>(Blueprint.workshop().placements());
        var blueprint = new Blueprint(Blueprint.Type.WORKSHOP, list);
        list.clear();
        assertEquals(11, blueprint.placements().size());
        assertThrows(UnsupportedOperationException.class, () -> blueprint.placements().clear());
        assertThrows(UnsupportedOperationException.class, () -> blueprint.materials().clear());
        var first = blueprint.placements().getFirst();
        var conflicting = new Blueprint.Placement(first.x(), first.y(), first.z(), OAK_PLANKS, OAK_PLANKS);
        assertThrows(IllegalArgumentException.class,
                () -> new Blueprint(Blueprint.Type.WORKSHOP, List.of(first, conflicting)));
        for (var type : Blueprint.Type.values()) {
            var plan = Blueprint.of(type);
            assertEquals(plan.placements().size(), new HashSet<>(plan.placements()).size());
            assertEquals(plan.placements().size(), plan.materials().values().stream().mapToInt(Integer::intValue).sum());
        }
    }

    private static boolean occupies(Blueprint plan, int x, int y, int z) {
        return plan.placements().stream().anyMatch(block -> block.x() == x && block.y() == y && block.z() == z);
    }
}
