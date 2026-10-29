package dev.genesis.core.factory;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/** Pure recipe arithmetic; physical inventories, components and WAL recovery need Fabric tests. */
class FactoryMaterialsTest {
    private static final Set<String> ALL_TECH = ResearchCatalog.all().keySet();

    @Test
    void rawOreBonusCannotBeRepeatedByGrindingAndSmeltingIngots() {
        for (String metal : FactoryMaterials.METALS) {
            var crush = recipe("crush_raw_" + metal);
            assertEquals(1, crush.inputs().values().stream().mapToInt(Integer::intValue).sum());
            var crushed = FactoryPlanner.plan(crush, crush.inputs(), Map.of(), 64, crush.energy(), ALL_TECH).orElseThrow();
            assertTrue(crushed.inputAfter().isEmpty());
            assertEquals(Map.of("genesis:crushed_" + metal, 2), crushed.outputAfter());
            assertEquals(0, crushed.energyAfter());

            var grind = recipe("grind_" + metal + "_ingot");
            var smelt = recipe("smelt_" + metal + "_dust");
            Map<String, Integer> stock = grind.inputs(); int energy = 12_000;
            for (int round = 0; round < 12; round++) {
                var dust = FactoryPlanner.planShared(grind, stock, 64, energy, ALL_TECH).orElseThrow();
                var ingot = FactoryPlanner.planShared(smelt, dust.stockAfter(), 64, dust.energyAfter(), ALL_TECH).orElseThrow();
                stock = ingot.stockAfter(); energy = ingot.energyAfter();
            }
            assertEquals(grind.inputs(), stock, "An ingot re-entered the raw-ore multiplier: " + metal);
            assertEquals(4_800, energy);
        }
        assertTrue(FactoryCatalog.all().values().stream().noneMatch(r ->
                r.outputs().keySet().stream().anyMatch(id -> id.startsWith("minecraft:raw_") || id.startsWith("genesis:raw_"))));
    }

    @Test
    void washingPaysWaterEnergyAndBothOutputsAtomicallyWithoutMutatingInputs() {
        for (String metal : FactoryMaterials.METALS) {
            var wash = recipe("wash_" + metal);
            var input = new HashMap<>(wash.inputs());
            var water = new HashMap<>(Map.of("genesis:water", 103));
            var result = FactoryPlanner.planWithFluids(wash, input, Map.of(), 2, water, Map.of(), 0,
                    wash.energy(), ALL_TECH).orElseThrow();
            assertTrue(result.inputAfter().isEmpty());
            assertEquals(Map.of("genesis:water", 3), result.fluidInputAfter());
            assertEquals(Map.of("genesis:washed_" + metal, 1, "genesis:tiny_" + metal + "_dust", 1), result.outputAfter());
            assertTrue(result.fluidOutputAfter().isEmpty());
            assertEquals(0, result.energyAfter());
            assertEquals(wash.inputs(), input); assertEquals(Map.of("genesis:water", 103), water);

            assertTrue(FactoryPlanner.planWithFluids(wash, input, Map.of(), 2, Map.of("genesis:water", 99),
                    Map.of(), 0, wash.energy(), ALL_TECH).isEmpty());
            assertTrue(FactoryPlanner.planWithFluids(wash, input, Map.of(), 1, water,
                    Map.of(), 0, wash.energy(), ALL_TECH).isEmpty(), "A full by-product output must block the entire batch");
            assertTrue(FactoryPlanner.planWithFluids(wash, input, Map.of(), 2, water,
                    Map.of(), 0, wash.energy() - 1, ALL_TECH).isEmpty());
            assertTrue(FactoryPlanner.planWithFluids(wash, input, Map.of(), 2, water,
                    Map.of(), 0, wash.energy(), Set.of(ResearchCatalog.AUTOMATION)).isEmpty());
        }
    }

    @Test
    void nineRawOreHaveExactlyTwentyIngotsAfterPaidWashingAndRecovery() {
        for (String metal : FactoryMaterials.METALS) {
            var crush = recipe("crush_raw_" + metal);
            String raw = crush.inputs().keySet().iterator().next();
            var stock = new TreeMap<>(Map.of(raw, 9));
            int energy = 100_000, water = 1_800;
            for (int i = 0; i < 9; i++) energy = apply(stock, crush, energy);
            var wash = recipe("wash_" + metal);
            for (int i = 0; i < 18; i++) {
                var result = FactoryPlanner.planWithFluids(wash, stock, Map.of(), 64,
                        Map.of("genesis:water", water), Map.of(), 0, energy, ALL_TECH).orElseThrow();
                stock.clear(); stock.putAll(result.inputAfter());
                result.outputAfter().forEach((item, count) -> stock.merge(item, count, Math::addExact));
                water = result.fluidInputAfter().getOrDefault("genesis:water", 0); energy = result.energyAfter();
            }
            for (int i = 0; i < 18; i++) energy = apply(stock, recipe("separate_" + metal), energy);
            for (int i = 0; i < 2; i++) energy = apply(stock, recipe("compact_tiny_" + metal + "_dust"), energy);
            for (int i = 0; i < 20; i++) energy = apply(stock, recipe("smelt_" + metal + "_dust"), energy);
            String ingot = recipe("smelt_" + metal + "_dust").outputs().keySet().iterator().next();
            assertEquals(Map.of(ingot, 20), stock);
            assertEquals(0, water); assertEquals(71_600, energy);
        }
    }

    @Test
    void alloyAndStructuralMaterialsPayEveryIngredientAndPreserveExistingPlateYields() {
        var alloy = recipe("bronze_alloy");
        assertEquals(Map.of("minecraft:copper_ingot", 3, "genesis:tin_ingot", 1), alloy.inputs());
        var result = FactoryPlanner.planShared(alloy, alloy.inputs(), 4, alloy.energy(), ALL_TECH).orElseThrow();
        assertEquals(Map.of("genesis:bronze_ingot", 4), result.stockAfter());
        assertTrue(FactoryPlanner.planShared(alloy, Map.of("minecraft:copper_ingot", 4), 64, alloy.energy(), ALL_TECH).isEmpty());
        assertTrue(FactoryPlanner.planShared(alloy, alloy.inputs(), 4, alloy.energy(), Set.of(ResearchCatalog.AUTOMATION)).isEmpty());
        for (String metal : Set.of("iron", "copper")) {
            assertEquals(recipe(metal + "_plate").inputs(), recipe("formed_" + metal + "_plate").inputs());
            assertEquals(recipe(metal + "_plate").outputs(), recipe("formed_" + metal + "_plate").outputs());
        }
        assertEquals(recipe("copper_wire").inputs(), recipe("formed_copper_wire").inputs());
        assertEquals(recipe("copper_wire").outputs(), recipe("formed_copper_wire").outputs());
        var casing = recipe("formed_metal_casing");
        assertTrue(FactoryPlanner.planShared(casing, Map.of("genesis:iron_plate", 2), 64, casing.energy(), ALL_TECH).isEmpty());
        assertEquals(Map.of("genesis:metal_casing", 1), FactoryPlanner.planShared(casing, casing.inputs(), 64,
                casing.energy(), ALL_TECH).orElseThrow().stockAfter());
    }

    @Test
    void rubberAndCarbonArePaidUsefulIntermediatesRatherThanRenewableInventoryTokens() {
        var rubber = recipe("extract_rubber");
        assertEquals(Map.of("minecraft:honeycomb", 1), rubber.inputs());
        var rubberResult = FactoryPlanner.planShared(rubber, rubber.inputs(), 2, rubber.energy(), ALL_TECH).orElseThrow();
        assertEquals(Map.of("genesis:rubber", 2), rubberResult.stockAfter());
        assertTrue(FactoryPlanner.planShared(rubber, rubberResult.stockAfter(), 64, rubber.energy(), ALL_TECH).isEmpty());
        var wire = recipe("insulated_wire");
        assertTrue(FactoryPlanner.planShared(wire, Map.of("genesis:copper_wire", 1), 64, wire.energy(), ALL_TECH).isEmpty());
        assertEquals(Map.of("genesis:insulated_wire", 1), FactoryPlanner.planShared(wire, wire.inputs(), 64,
                wire.energy(), ALL_TECH).orElseThrow().stockAfter());

        var carbon = new TreeMap<>(Map.of("minecraft:coal", 4)); int energy = 3_000;
        for (int i = 0; i < 4; i++) energy = apply(carbon, recipe("extract_carbon_fibre"), energy);
        for (int i = 0; i < 2; i++) energy = apply(carbon, recipe("formed_carbon_mesh"), energy);
        energy = apply(carbon, recipe("compressed_carbon_plate"), energy);
        assertEquals(Map.of("genesis:carbon_plate", 1), carbon); assertEquals(400, energy);
        for (String ingredient : Set.of("rubber", "carbon_plate", "metal_casing", "insulated_wire", "bronze_plate", "lead_plate")) {
            assertTrue(FactoryMaterials.MACHINES.stream().map(FactoryMaterialsTest::recipe)
                    .anyMatch(r -> r.inputs().containsKey("genesis:" + ingredient)), "Unused new machine material: " + ingredient);
        }
    }

    @Test
    void recyclingWhitelistAndClosedLoopsCannotCreateIronFromCheapOrRepeatedInputs() {
        var recycling = FactoryCatalog.recipesFor("genesis:recycler");
        assertEquals(Set.of("genesis:recycle_iron_plate", "genesis:recycle_iron_bars"),
                recycling.stream().map(FactoryRecipe::id).collect(java.util.stream.Collectors.toSet()));
        assertEquals(Map.of("genesis:iron_plate", 1), recipe("recycle_iron_plate").inputs());
        assertEquals(Map.of("minecraft:iron_bars", 3), recipe("recycle_iron_bars").inputs());
        for (String junk : Set.of("minecraft:cobblestone", "minecraft:oak_log", "minecraft:dirt", "minecraft:coal")) {
            for (var recycle : recycling) assertTrue(FactoryPlanner.planShared(recycle, Map.of(junk, 64), 128, 10_000, ALL_TECH).isEmpty());
        }
        var stock = new TreeMap<>(Map.of("minecraft:iron_ingot", 9)); int energy = 10_000;
        for (int i = 0; i < 9; i++) energy = apply(stock, recipe("formed_iron_plate"), energy);
        for (int i = 0; i < 9; i++) energy = apply(stock, recipe("recycle_iron_plate"), energy);
        energy = apply(stock, recipe("recover_iron_scrap"), energy);
        energy = apply(stock, recipe("smelt_iron_dust"), energy);
        assertEquals(Map.of("minecraft:iron_ingot", 1), stock); assertEquals(7_580, energy);
        energy = apply(stock, recipe("formed_iron_plate"), energy);
        energy = apply(stock, recipe("recycle_iron_plate"), energy);
        assertTrue(FactoryPlanner.planShared(recipe("recover_iron_scrap"), stock, 64, energy, ALL_TECH).isEmpty());
        // Native crafting spends six ingots for sixteen bars; compare its metal cost with recovery.
        int barsPerRecovery = recipe("recycle_iron_bars").inputs().get("minecraft:iron_bars")
                * recipe("recover_iron_scrap").inputs().get("genesis:metal_scrap");
        int recoveredDust = recipe("recover_iron_scrap").outputs().get("genesis:iron_dust");
        assertTrue((long) barsPerRecovery * 6 > (long) recoveredDust * 16);
        var bars = new TreeMap<>(Map.of("minecraft:iron_bars", 27)); energy = 10_000;
        for (int i = 0; i < 9; i++) energy = apply(bars, recipe("recycle_iron_bars"), energy);
        energy = apply(bars, recipe("recover_iron_scrap"), energy);
        apply(bars, recipe("smelt_iron_dust"), energy);
        assertEquals(Map.of("minecraft:iron_ingot", 1), bars);
    }

    @Test
    void everyNewMachineHasPaidReachableAssemblyAndRealProcessingChoices() {
        for (String machine : FactoryMaterials.MACHINES) {
            var assembly = recipe(machine);
            assertEquals(FactoryCatalog.ASSEMBLER, assembly.machineId());
            assertEquals(Map.of("genesis:" + machine, 1), assembly.outputs());
            assertTrue(assembly.inputs().values().stream().mapToInt(Integer::intValue).sum() <= 9);
            var choices = FactoryCatalog.recipesFor("genesis:" + machine);
            assertFalse(choices.isEmpty(), "Registered machine without work: " + machine);
            for (var work : choices) {
                assertTrue(work.energy() > 0 && work.energy() <= 32_000 && work.ticks() > 0);
                assertNotNull(work.requiredTechnology());
                assertTrue(FactoryPlanner.planWithFluids(work, work.inputs(), Map.of(), 576,
                        work.fluidInputs(), Map.of(), 16_000, work.energy(), Set.of()).isEmpty());
                assertTrue(FactoryPlanner.planWithFluids(work, work.inputs(), Map.of(), 576,
                        work.fluidInputs(), Map.of(), 16_000, work.energy(), ALL_TECH).isPresent());
            }
        }
    }

    private static FactoryRecipe recipe(String path) { return FactoryCatalog.recipe("genesis:" + path).orElseThrow(); }

    private static int apply(Map<String, Integer> stock, FactoryRecipe recipe, int energy) {
        var result = FactoryPlanner.planShared(recipe, stock, 576, energy, ALL_TECH).orElseThrow();
        stock.clear(); stock.putAll(result.stockAfter()); return result.energyAfter();
    }
}
