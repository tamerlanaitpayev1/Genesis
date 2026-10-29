package dev.genesis.core.factory;

import java.util.List;
import java.util.Map;

/**
 * Original, deterministic game balances for the existing paid factory executor.
 * Raw ore doubles once at crushing; washing recovers one ninth of a dust per crushed item.
 * Ingots only grind one-for-one, so smelting and reprocessing never repeat the ore bonus.
 * Recipes have no chance rolls, hidden stock, heat state or free returned catalysts.
 */
public final class FactoryMaterials {
    public static final List<String> METALS = List.of("iron", "copper", "gold", "tin", "lead");
    public static final List<String> MACHINES = List.of("ore_crusher", "ore_washer", "thermal_separator",
            "compressor", "extractor", "metal_former", "recycler", "alloy_furnace");

    private FactoryMaterials() { }

    static void register(Map<String, FactoryRecipe> recipes) {
        for (String metal : METALS) {
            String raw = (metal.equals("tin") || metal.equals("lead") ? "genesis:" : "minecraft:") + "raw_" + metal;
            String ingot = ingot(metal), crushed = id("crushed_" + metal), washed = id("washed_" + metal);
            String dust = id(metal + "_dust"), tiny = id("tiny_" + metal + "_dust");
            add(recipes, "crush_raw_" + metal, "ore_crusher", Map.of(raw, 1), Map.of(crushed, 2), 400, 80, "automation");
            add(recipes, "grind_" + metal + "_ingot", "ore_crusher", Map.of(ingot, 1), Map.of(dust, 1), 200, 40, "automation");
            add(recipes, "wash_" + metal, "ore_washer", Map.of(crushed, 1), Map.of(washed, 1, tiny, 1),
                    Map.of("genesis:water", 100), 300, 60, "steel_processing");
            add(recipes, "separate_" + metal, "thermal_separator", Map.of(washed, 1), Map.of(dust, 1),
                    600, 80, "advanced_electronics");
            add(recipes, "smelt_crushed_" + metal, "factory_furnace", Map.of(crushed, 1), Map.of(ingot, 1), 400, 60, null);
            add(recipes, "smelt_" + metal + "_dust", "factory_furnace", Map.of(dust, 1), Map.of(ingot, 1), 400, 60, null);
            add(recipes, "compact_tiny_" + metal + "_dust", "compressor", Map.of(tiny, 9), Map.of(dust, 1),
                    300, 60, "steel_processing");
        }
        // New ores have a paid direct bootstrap too; existing iron/copper/gold recipes stay untouched.
        for (String metal : List.of("tin", "lead")) {
            add(recipes, metal + "_smelting", "factory_furnace", Map.of(id("raw_" + metal), 1), Map.of(ingot(metal), 1), 400, 60, null);
        }
        add(recipes, "bronze_alloy", "alloy_furnace", Map.of("minecraft:copper_ingot", 3, "genesis:tin_ingot", 1),
                Map.of("genesis:bronze_ingot", 4), 1_200, 120, "steel_processing");

        // Formed alternatives retain the old assembler's material yields; their recipe IDs are distinct.
        for (String metal : List.of("iron", "copper", "tin", "lead", "bronze")) {
            add(recipes, "formed_" + metal + "_plate", "metal_former", Map.of(ingot(metal), 1),
                    Map.of(id(metal + "_plate"), 1), 80, 20, "automation");
        }
        add(recipes, "formed_copper_wire", "metal_former", Map.of("genesis:copper_plate", 1),
                Map.of("genesis:copper_wire", 2), 80, 20, "automation");
        add(recipes, "formed_metal_casing", "metal_former", Map.of("genesis:iron_plate", 2, "genesis:tin_plate", 1),
                Map.of("genesis:metal_casing", 1), 300, 60, "automation");

        // Honeycomb is a real, consumed vanilla resource. Rubber is a fictional game abstraction.
        add(recipes, "extract_rubber", "extractor", Map.of("minecraft:honeycomb", 1), Map.of("genesis:rubber", 2), 200, 40, "automation");
        add(recipes, "insulated_wire", "assembler", Map.of("genesis:copper_wire", 1, "genesis:rubber", 1),
                Map.of("genesis:insulated_wire", 1), 100, 20, "automation");
        // Four coal -> eight fibres -> two meshes -> one plate. No charcoal/metal conversion.
        add(recipes, "extract_carbon_fibre", "extractor", Map.of("minecraft:coal", 1), Map.of("genesis:carbon_fibre", 2),
                300, 60, "automation");
        add(recipes, "formed_carbon_mesh", "metal_former", Map.of("genesis:carbon_fibre", 4), Map.of("genesis:carbon_mesh", 1),
                300, 60, "steel_processing");
        add(recipes, "compressed_carbon_plate", "compressor", Map.of("genesis:carbon_mesh", 2), Map.of("genesis:carbon_plate", 1),
                800, 100, "steel_processing");

        // Explicit whitelist: nine plates or twenty-seven bars recover one iron dust, plus paid power.
        // The physical executor only consumes ordinary component-free stacks for these recipes.
        add(recipes, "recycle_iron_plate", "recycler", Map.of("genesis:iron_plate", 1), Map.of("genesis:metal_scrap", 1),
                100, 40, "steel_processing");
        add(recipes, "recycle_iron_bars", "recycler", Map.of("minecraft:iron_bars", 3), Map.of("genesis:metal_scrap", 1),
                100, 40, "steel_processing");
        add(recipes, "recover_iron_scrap", "compressor", Map.of("genesis:metal_scrap", 9), Map.of("genesis:iron_dust", 1),
                400, 60, "steel_processing");
    }

    private static String ingot(String metal) {
        return (List.of("iron", "copper", "gold").contains(metal) ? "minecraft:" : "genesis:") + metal + "_ingot";
    }

    private static String id(String path) { return "genesis:" + path; }

    private static void add(Map<String, FactoryRecipe> recipes, String name, String machine, Map<String, Integer> inputs,
                            Map<String, Integer> outputs, int energy, int ticks, String technology) {
        add(recipes, name, machine, inputs, outputs, Map.of(), energy, ticks, technology);
    }

    private static void add(Map<String, FactoryRecipe> recipes, String name, String machine, Map<String, Integer> inputs,
                            Map<String, Integer> outputs, Map<String, Integer> fluids, int energy, int ticks, String technology) {
        FactoryExpansion.add(recipes, new FactoryRecipe(id(name), id(machine), inputs, outputs, fluids, Map.of(), energy, ticks,
                technology == null ? null : id(technology)));
    }
}
