package dev.genesis.core.factory;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class FactoryPlannerTest {
    private static final Set<String> ALL_TECH = ResearchCatalog.all().keySet();

    @Test
    void multiInputBatchPaysExactlyOnceAndRetainsUnrelatedStock() {
        FactoryRecipe recipe = recipe("advanced_circuit");
        Map<String, Integer> stock = new HashMap<>(recipe.inputs());
        stock.put("minecraft:diamond", 7);
        Map<String, Integer> original = Map.copyOf(stock);
        var plan = FactoryPlanner.plan(recipe, stock, Map.of("minecraft:stone", 3), 64, 1_000, ALL_TECH).orElseThrow();
        assertEquals(Map.of("minecraft:diamond", 7), plan.inputAfter());
        assertEquals(Map.of("minecraft:stone", 3, "genesis:advanced_circuit", 1), plan.outputAfter());
        assertEquals(400, plan.energyAfter());
        assertEquals(original, stock);
        assertTrue(FactoryPlanner.plan(recipe, plan.inputAfter(), plan.outputAfter(), 64, plan.energyAfter(), ALL_TECH).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> plan.outputAfter().put("minecraft:diamond", 1));
    }

    @Test
    void eachMissingInputPowerTechnologyOrOutputSpaceRefusesTheWholeBatch() {
        FactoryRecipe recipe = recipe("advanced_circuit");
        for (String missing : recipe.inputs().keySet()) {
            Map<String, Integer> inputs = new HashMap<>(recipe.inputs());
            inputs.compute(missing, (key, count) -> count - 1);
            Map<String, Integer> before = Map.copyOf(inputs);
            assertTrue(FactoryPlanner.plan(recipe, inputs, Map.of(), 64, 1_000, ALL_TECH).isEmpty());
            assertEquals(before, inputs);
        }
        assertTrue(FactoryPlanner.plan(recipe, recipe.inputs(), Map.of(), 64, recipe.energy() - 1, ALL_TECH).isEmpty());
        assertTrue(FactoryPlanner.plan(recipe, recipe.inputs(), Map.of(), 64, 1_000, Set.of()).isEmpty());
        assertTrue(FactoryPlanner.plan(recipe, recipe.inputs(), Map.of("minecraft:stone", 64), 64, 1_000, ALL_TECH).isEmpty());
    }

    @Test
    void itemAndFluidOutputsAreAtomicIncludingEveryRefineryFraction() {
        FactoryRecipe refinery = recipe("oil_refining");
        var plan = FactoryPlanner.planWithFluids(refinery, Map.of(), Map.of(), 0,
                Map.of("genesis:crude_oil", 200), Map.of(), 100, 800, ALL_TECH).orElseThrow();
        assertEquals(Map.of("genesis:crude_oil", 100), plan.fluidInputAfter());
        assertEquals(Map.of("genesis:heavy_oil", 30, "genesis:light_oil", 30, "genesis:petroleum", 40), plan.fluidOutputAfter());
        assertEquals(0, plan.energyAfter());
        assertTrue(FactoryPlanner.planWithFluids(refinery, Map.of(), Map.of(), 0,
                refinery.fluidInputs(), Map.of(), 99, 800, ALL_TECH).isEmpty());
        assertTrue(FactoryPlanner.plan(refinery, Map.of(), Map.of(), 0, 800, ALL_TECH).isEmpty());
        assertTrue(FactoryPlanner.planShared(refinery, Map.of(), 0, 800, ALL_TECH).isEmpty());

        FactoryRecipe battery = recipe("battery");
        assertTrue(FactoryPlanner.planWithFluids(battery, battery.inputs(), Map.of(), 64,
                Map.of("genesis:sulfuric_acid", 19), Map.of(), 0, 500, ALL_TECH).isEmpty());
        assertTrue(FactoryPlanner.planWithFluids(battery, battery.inputs(), Map.of("minecraft:stone", 64), 64,
                battery.fluidInputs(), Map.of(), 0, 500, ALL_TECH).isEmpty());
        var batteryPlan = FactoryPlanner.planWithFluids(battery, battery.inputs(), Map.of(), 64,
                battery.fluidInputs(), Map.of(), 0, 500, ALL_TECH).orElseThrow();
        assertEquals(Map.of(), batteryPlan.inputAfter());
        assertEquals(Map.of(), batteryPlan.fluidInputAfter());
        assertEquals(Map.of("genesis:battery", 1), batteryPlan.outputAfter());
    }

    @Test
    void sharedInventoryReusesConsumedCapacityButDistinctInventoriesDoNot() {
        FactoryRecipe wire = recipe("copper_wire");
        assertEquals(Map.of("genesis:copper_wire", 2), FactoryPlanner.planShared(wire, wire.inputs(), 2, 100, Set.of())
                .orElseThrow().stockAfter());
        assertTrue(FactoryPlanner.plan(wire, wire.inputs(), wire.inputs(), 2, 100, Set.of()).isEmpty());
        var canister = new FactoryRecipe("genesis:test_canister", FactoryCatalog.CHEMICAL_PLANT,
                Map.of("genesis:crude_oil_canister", 1), Map.of("genesis:empty_canister", 1, "genesis:plastic", 2), 100, 20, null);
        assertTrue(FactoryPlanner.planShared(canister, canister.inputs(), 2, 100, Set.of()).isEmpty());
        assertEquals(canister.outputs(), FactoryPlanner.planShared(canister, canister.inputs(), 3, 100, Set.of()).orElseThrow().stockAfter());
    }

    @Test
    void integerOverflowAndAggregateCapacityCannotWrapToMakeRoom() {
        FactoryRecipe wire = recipe("copper_wire");
        assertTrue(FactoryPlanner.plan(wire, wire.inputs(), Map.of("genesis:copper_wire", Integer.MAX_VALUE - 1),
                Integer.MAX_VALUE, 100, Set.of()).isEmpty());
        assertTrue(FactoryPlanner.plan(wire, wire.inputs(), Map.of("minecraft:stone", Integer.MAX_VALUE),
                Integer.MAX_VALUE, 100, Set.of()).isEmpty());
        assertTrue(FactoryPlanner.planWithFluids(recipe("oil_refining"), Map.of(), Map.of(), 0,
                Map.of("genesis:crude_oil", 100), Map.of("genesis:heavy_oil", Integer.MAX_VALUE),
                Integer.MAX_VALUE, 800, ALL_TECH).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> FactoryPlanner.plan(wire, wire.inputs(), Map.of(), -1, 100, Set.of()));
    }

    @Test
    void mapPermutationAndSaveReconstructionProduceTheSamePlans() {
        FactoryRecipe recipe = recipe("electric_motor");
        List<String> keys = new ArrayList<>(recipe.inputs().keySet());
        FactoryPlanner.Plan expected = FactoryPlanner.plan(recipe, recipe.inputs(), Map.of(), 64, 10_000, ALL_TECH).orElseThrow();
        for (int seed = 0; seed < 20; seed++) {
            Collections.shuffle(keys, new Random(seed));
            Map<String, Integer> input = new LinkedHashMap<>();
            keys.forEach(item -> input.put(item, recipe.inputs().get(item)));
            assertEquals(expected, FactoryPlanner.plan(recipe, input, Map.of(), 64, 10_000, ALL_TECH).orElseThrow());
        }
        FactoryRecipe gear = recipe("gear");
        var stock = Map.of("genesis:iron_plate", 20);
        var outputs = Map.<String, Integer>of();
        int energy = 1_000;
        for (int i = 0; i < 10; i++) {
            var plan = FactoryPlanner.plan(gear, new HashMap<>(stock), new HashMap<>(outputs), 64, energy, Set.of()).orElseThrow();
            stock = plan.inputAfter(); outputs = plan.outputAfter(); energy = plan.energyAfter();
        }
        assertEquals(Map.of(), stock);
        assertEquals(Map.of("genesis:gear", 10), outputs);
        assertEquals(0, energy);
    }

    @Test
    void publicRecordsRejectInvalidInputsAndDefensivelyCopyNestedRules() {
        Map<String, Integer> ingredients = new HashMap<>(Map.of("minecraft:iron_ingot", 1));
        var recipe = new FactoryRecipe("genesis:test", FactoryCatalog.ASSEMBLER, ingredients,
                Map.of("genesis:iron_plate", 1), 1, 1, null);
        ingredients.put("minecraft:iron_ingot", 100);
        assertEquals(1, recipe.inputs().get("minecraft:iron_ingot"));
        assertThrows(UnsupportedOperationException.class, () -> recipe.inputs().clear());
        assertThrows(IllegalArgumentException.class, () -> new FactoryRecipe("bad", FactoryCatalog.ASSEMBLER,
                Map.of("minecraft:iron_ingot", 1), Map.of("genesis:iron_plate", 1), 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new FactoryRecipe("genesis:test", FactoryCatalog.ASSEMBLER,
                Map.of("minecraft:iron_ingot", 0), Map.of("genesis:iron_plate", 1), 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new FactoryRecipe("genesis:test", FactoryCatalog.ASSEMBLER,
                Map.of(), Map.of("genesis:iron_plate", 1), 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> new FactoryRecipe("genesis:test", FactoryCatalog.ASSEMBLER,
                Map.of("minecraft:iron_ingot", 1), Map.of("minecraft:iron_ingot", 1), 1, 1, null));
        assertThrows(IllegalArgumentException.class, () -> FactoryPlanner.plan(recipe, Map.of("minecraft:iron_ingot", -1), Map.of(), 64, 1, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> FactoryPlanner.plan(recipe, recipe.inputs(), Map.of(), 64, 1,
                Set.of(ResearchCatalog.ADVANCED_ELECTRONICS)));
    }

    private static FactoryRecipe recipe(String path) { return FactoryCatalog.recipe("genesis:" + path).orElseThrow(); }
}
