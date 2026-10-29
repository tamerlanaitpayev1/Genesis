package dev.genesis.core.factory;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class FactoryCatalogTest {
    @Test
    void completeScienceAndMaterialGraphHasNoSelfLockingResearchCycle() {
        Set<String> items = new HashSet<>();
        MiningCatalog.all().values().forEach(ore -> items.addAll(ore.drops().keySet()));
        items.add("genesis:empty_canister");
        // Vanilla crafting/farming/loot provide these explicit external inputs. Do not silently
        // treat arbitrary missing Genesis intermediates as free bootstrap resources.
        items.addAll(Set.of("minecraft:furnace", "minecraft:stone_pickaxe", "minecraft:stick", "minecraft:leather",
                "minecraft:piston", "minecraft:crafting_table", "minecraft:bucket", "minecraft:iron_block",
                "minecraft:chest", "minecraft:rail", "minecraft:paper", "minecraft:glowstone_dust", "minecraft:ender_pearl", "minecraft:obsidian", "minecraft:charcoal", "minecraft:iron_chestplate",
                "minecraft:honeycomb", "minecraft:iron_bars"));
        // First machines can be built with paid native crafting; all subsequent factories must
        // themselves be reachable in the assembly graph, not assumed to exist for every recipe.
        items.addAll(Set.of(FactoryCatalog.ASSEMBLER, FactoryCatalog.FACTORY_FURNACE, "genesis:lab", "genesis:factory_generator"));
        Set<String> fluids = new HashSet<>(Set.of("genesis:water", "genesis:crude_oil"));
        Set<String> unlocked = new HashSet<>();
        Set<String> produced = new HashSet<>();
        // Reactor burn is an external consumer, after the nuclear technology and a fuel cell exist.
        for (int pass = 0; pass < 100; pass++) {
            for (FactoryRecipe recipe : FactoryCatalog.all().values()) {
                if (items.contains(recipe.machineId()) && (recipe.requiredTechnology() == null || unlocked.contains(recipe.requiredTechnology()))
                        && items.containsAll(recipe.inputs().keySet()) && fluids.containsAll(recipe.fluidInputs().keySet())) {
                    items.addAll(recipe.outputs().keySet()); fluids.addAll(recipe.fluidOutputs().keySet()); produced.add(recipe.id());
                }
            }
            for (var tech : ResearchCatalog.all().values()) {
                if (items.contains("genesis:lab") && unlocked.containsAll(tech.prerequisites())
                        && items.containsAll(tech.scienceCost().keySet())) unlocked.add(tech.id());
            }
            if (unlocked.contains(ResearchCatalog.NUCLEAR_PROCESSING) && items.contains("genesis:uranium_fuel_cell")) items.add("genesis:spent_fuel_cell");
            if (items.containsAll(Set.of("genesis:boiler", "minecraft:coal")) && fluids.contains("genesis:water")) fluids.add("genesis:steam");
            if (unlocked.contains("genesis:rocket_engineering") && items.containsAll(Set.of("genesis:rocket_silo", "genesis:rocket_part", "genesis:rocket_fuel", "genesis:satellite"))) items.add("genesis:science_space");
        }
        assertEquals(ResearchCatalog.all().keySet(), unlocked);
        assertEquals(FactoryCatalog.all().keySet(), produced);
        assertTrue(items.containsAll(Set.of("genesis:science_red", "genesis:science_green", "genesis:science_blue", "genesis:uranium_fuel_cell")));
        assertTrue(items.containsAll(Set.of("genesis:electric_drill", "genesis:quarry", "genesis:express_belt",
                "genesis:filter_inserter", "genesis:oil_refinery", "genesis:chemical_plant", "genesis:centrifuge",
                "genesis:nuclear_reactor", "genesis:logistic_robot", "genesis:construction_robot", "genesis:blueprint_builder")));
    }

    @Test
    void finiteCatalogAndLookupHaveStableMachineAssignmentsAndPositiveCosts() {
        assertTrue(FactoryCatalog.recipe(null).isEmpty());
        assertTrue(FactoryCatalog.recipe("genesis:missing").isEmpty());
        assertTrue(FactoryCatalog.recipesFor(null).isEmpty());
        for (FactoryRecipe recipe : FactoryCatalog.all().values()) {
            assertSame(recipe, FactoryCatalog.recipe(recipe.id()).orElseThrow());
            assertTrue(FactoryCatalog.recipesFor(recipe.machineId()).contains(recipe));
            assertTrue(recipe.energy() > 0 && recipe.energy() <= 32_000);
            assertTrue(recipe.ticks() > 0);
            if (recipe.requiredTechnology() != null) assertTrue(ResearchCatalog.technology(recipe.requiredTechnology()).isPresent());
        }
        assertEquals(FactoryCatalog.FACTORY_FURNACE, FactoryCatalog.recipe("genesis:steel_plate").orElseThrow().machineId());
        assertTrue(FactoryCatalog.recipesFor("genesis:electric_furnace").isEmpty(), "Legacy recipe domain remains separate");
        assertThrows(UnsupportedOperationException.class, () -> FactoryCatalog.all().clear());
    }

    @Test
    void spentFuelRecyclingCannotSupplyANewCellWithoutNewMinedUraniumAndMaterial() {
        var fuel = FactoryCatalog.recipe("genesis:uranium_fuel_cell").orElseThrow();
        var recycle = FactoryCatalog.recipe("genesis:spent_fuel_recycling").orElseThrow();
        assertEquals(Map.of("genesis:spent_fuel_cell", 1), recycle.inputs());
        assertTrue(recycle.outputs().get("genesis:uranium_ingot") < fuel.inputs().get("genesis:uranium_ingot"));
        assertEquals(fuel.inputs().get("genesis:empty_canister"), recycle.outputs().get("genesis:empty_canister"));
        var recycled = FactoryPlanner.planShared(recycle, recycle.inputs(), 64, recycle.energy(), ResearchCatalog.all().keySet()).orElseThrow();
        assertTrue(FactoryPlanner.planShared(fuel, recycled.stockAfter(), 64, fuel.energy(), ResearchCatalog.all().keySet()).isEmpty());
        assertTrue(fuel.inputs().containsKey("genesis:steel_plate"));
    }
}
