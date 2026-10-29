package dev.genesis.core.factory;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/** Original finite game rules, independent of Minecraft registries and third-party mods. */
public final class FactoryCatalog {
    public static final String ASSEMBLER = "genesis:assembler";
    public static final String FACTORY_FURNACE = "genesis:factory_furnace";
    public static final String CHEMICAL_PLANT = "genesis:chemical_plant";
    public static final String CENTRIFUGE = "genesis:centrifuge";
    public static final String OIL_REFINERY = "genesis:oil_refinery";
    private static final Map<String, FactoryRecipe> RECIPES = create();

    private FactoryCatalog() { }

    public static Optional<FactoryRecipe> recipe(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(RECIPES.get(id));
    }

    public static Map<String, FactoryRecipe> all() { return RECIPES; }

    public static List<FactoryRecipe> recipesFor(String machineId) {
        return RECIPES.values().stream().filter(recipe -> recipe.machineId().equals(machineId)).toList();
    }

    private static Map<String, FactoryRecipe> create() {
        TreeMap<String, FactoryRecipe> recipes = new TreeMap<>();
        for (String metal : List.of("iron", "copper", "gold")) {
            add(recipes, metal + "_smelting", FACTORY_FURNACE, items("minecraft:raw_" + metal, 1),
                    items("minecraft:" + metal + "_ingot", 1), 400, 60, null);
        }
        add(recipes, "uranium_smelting", FACTORY_FURNACE, items("genesis:raw_uranium", 1),
                items("genesis:uranium_ingot", 1), 800, 80, "nuclear_processing");
        add(recipes, "glass", FACTORY_FURNACE, items("minecraft:sand", 1), items("minecraft:glass", 1), 400, 60, null);
        add(recipes, "iron_plate", ASSEMBLER, items("minecraft:iron_ingot", 1), items("genesis:iron_plate", 1), 100, 20, null);
        add(recipes, "copper_plate", ASSEMBLER, items("minecraft:copper_ingot", 1), items("genesis:copper_plate", 1), 100, 20, null);
        add(recipes, "steel_plate", FACTORY_FURNACE, items("genesis:iron_plate", 5, "minecraft:coal", 1),
                items("genesis:steel_plate", 1), 1_600, 100, "steel_processing");
        add(recipes, "gear", ASSEMBLER, items("genesis:iron_plate", 2), items("genesis:gear", 1), 100, 20, null);
        add(recipes, "copper_wire", ASSEMBLER, items("genesis:copper_plate", 1), items("genesis:copper_wire", 2), 100, 20, null);
        add(recipes, "copper_coil", ASSEMBLER, items("genesis:copper_wire", 4, "genesis:iron_plate", 1),
                items("genesis:copper_coil", 1), 200, 40, "automation");
        add(recipes, "machine_frame", ASSEMBLER, items("genesis:iron_plate", 4, "genesis:gear", 2),
                items("genesis:machine_frame", 1), 300, 60, null);
        add(recipes, "circuit", ASSEMBLER, items("genesis:iron_plate", 1, "genesis:copper_wire", 3),
                items("genesis:circuit", 1), 200, 40, "automation");
        add(recipes, "advanced_circuit", ASSEMBLER,
                items("genesis:circuit", 2, "genesis:plastic", 2, "genesis:copper_wire", 4),
                items("genesis:advanced_circuit", 1), 600, 80, "advanced_electronics");
        add(recipes, "electric_motor", ASSEMBLER,
                items("genesis:steel_plate", 1, "genesis:gear", 2, "genesis:copper_coil", 2, "genesis:circuit", 1),
                items("genesis:electric_motor", 1), 800, 100, "advanced_electronics");
        // Whole-number fictional fluid units, shared with the fluid adapter (1,000 units per bucket).
        addFluid(recipes, "oil_refining", OIL_REFINERY, Map.of(), Map.of(), items("genesis:crude_oil", 100),
                items("genesis:heavy_oil", 30, "genesis:light_oil", 30, "genesis:petroleum", 40), 800, 100, "oil_processing");
        addFluid(recipes, "heavy_oil_cracking", CHEMICAL_PLANT, Map.of(), Map.of(),
                items("genesis:heavy_oil", 40, "genesis:water", 30), items("genesis:light_oil", 30), 400, 60, "oil_processing");
        addFluid(recipes, "light_oil_cracking", CHEMICAL_PLANT, Map.of(), Map.of(),
                items("genesis:light_oil", 30, "genesis:water", 30), items("genesis:petroleum", 20), 400, 60, "oil_processing");
        addFluid(recipes, "lubricant", CHEMICAL_PLANT, Map.of(), Map.of(),
                items("genesis:heavy_oil", 10), items("genesis:lubricant", 10), 200, 40, "oil_processing");
        addFluid(recipes, "plastic", CHEMICAL_PLANT, items("minecraft:coal", 1), items("genesis:plastic", 2),
                items("genesis:petroleum", 20), Map.of(), 600, 60, "oil_processing");
        addFluid(recipes, "sulfur", CHEMICAL_PLANT, Map.of(), items("genesis:sulfur", 2),
                items("genesis:petroleum", 30, "genesis:water", 30), Map.of(), 600, 60, "oil_processing");
        addFluid(recipes, "sulfuric_acid", CHEMICAL_PLANT, items("genesis:sulfur", 5, "genesis:iron_plate", 1), Map.of(),
                items("genesis:water", 100), items("genesis:sulfuric_acid", 50), 600, 60, "oil_processing");
        addFluid(recipes, "battery", CHEMICAL_PLANT, items("genesis:iron_plate", 1, "genesis:copper_plate", 1),
                items("genesis:battery", 1), items("genesis:sulfuric_acid", 20), Map.of(), 500, 60, "oil_processing");
        add(recipes, "science_red", ASSEMBLER, items("genesis:copper_plate", 1, "genesis:gear", 1),
                items("genesis:science_red", 1), 200, 40, null);
        add(recipes, "science_green", ASSEMBLER,
                items("genesis:circuit", 1, "genesis:gear", 1, "genesis:iron_plate", 1),
                items("genesis:science_green", 1), 300, 60, "automation");
        add(recipes, "science_blue", ASSEMBLER,
                items("genesis:advanced_circuit", 1, "genesis:electric_motor", 1, "genesis:sulfur", 1),
                items("genesis:science_blue", 1), 600, 80, "advanced_electronics");
        // Fictional game abstraction: one batch returns only part of the paid uranium after use.
        add(recipes, "uranium_fuel_cell", CENTRIFUGE,
                items("genesis:uranium_ingot", 4, "genesis:steel_plate", 1, "genesis:empty_canister", 1),
                items("genesis:uranium_fuel_cell", 1), 2_400, 160, "nuclear_processing");
        add(recipes, "spent_fuel_recycling", CENTRIFUGE, items("genesis:spent_fuel_cell", 1),
                items("genesis:uranium_ingot", 1, "genesis:empty_canister", 1), 1_200, 100, "nuclear_processing");
        // Native crafting remains the paid bootstrap. Automatic assembly uses exactly the same
        // ingredients/output quantities; only machine time, energy and research are additional.
        assembly(recipes, "burner_drill", items("minecraft:cobblestone", 4, "minecraft:furnace", 1, "minecraft:stone_pickaxe", 1, "minecraft:stick", 2),
                1, null);
        assembly(recipes, "electric_drill", items("genesis:burner_drill", 1, "minecraft:iron_ingot", 3, "minecraft:copper_ingot", 2, "minecraft:redstone", 2),
                1, "automation");
        assembly(recipes, "quarry", items("genesis:electric_drill", 1, "minecraft:iron_ingot", 4, "minecraft:copper_ingot", 2, "minecraft:diamond", 1, "minecraft:redstone", 1),
                1, "steel_processing");
        assembly(recipes, "transport_belt", items("minecraft:iron_ingot", 1, "minecraft:copper_ingot", 1, "minecraft:leather", 1, "minecraft:redstone", 1),
                4, null);
        assembly(recipes, "fast_belt", items("genesis:transport_belt", 2, "minecraft:iron_ingot", 2, "minecraft:redstone", 2),
                2, "logistics");
        assembly(recipes, "express_belt", items("genesis:fast_belt", 2, "minecraft:copper_ingot", 2, "minecraft:redstone", 2, "minecraft:diamond", 1),
                2, "advanced_electronics");
        assembly(recipes, "splitter", items("genesis:transport_belt", 2, "minecraft:iron_ingot", 2, "minecraft:redstone", 2, "minecraft:quartz", 1),
                1, "logistics");
        assembly(recipes, "underground_belt", items("genesis:transport_belt", 2, "minecraft:iron_ingot", 4, "minecraft:copper_ingot", 2),
                2, "logistics");
        assembly(recipes, "inserter", items("minecraft:iron_ingot", 2, "minecraft:copper_ingot", 1, "minecraft:redstone", 1, "minecraft:piston", 1),
                1, "automation");
        assembly(recipes, "fast_inserter", items("genesis:inserter", 1, "minecraft:iron_ingot", 2, "minecraft:copper_ingot", 2, "minecraft:redstone", 2),
                1, "logistics");
        assembly(recipes, "filter_inserter", items("genesis:fast_inserter", 1, "minecraft:quartz", 2, "minecraft:redstone", 2, "minecraft:lapis_lazuli", 1),
                1, "logistics");
        assembly(recipes, "factory_furnace", items("minecraft:furnace", 1, "minecraft:iron_ingot", 4, "minecraft:copper_ingot", 2, "minecraft:redstone", 1),
                1, null);
        assembly(recipes, "assembler", items("minecraft:iron_ingot", 4, "minecraft:copper_ingot", 2, "minecraft:redstone", 1, "minecraft:crafting_table", 1),
                1, null);
        assembly(recipes, "chemical_plant", items("minecraft:iron_ingot", 3, "minecraft:copper_ingot", 2, "minecraft:redstone", 1, "minecraft:glass", 2, "minecraft:bucket", 1),
                1, "oil_processing");
        assembly(recipes, "centrifuge", items("minecraft:iron_ingot", 4, "minecraft:copper_ingot", 1, "minecraft:redstone", 2, "minecraft:diamond", 1, "minecraft:piston", 1),
                1, "nuclear_processing");
        assembly(recipes, "lab", items("minecraft:iron_ingot", 2, "minecraft:copper_ingot", 2, "minecraft:redstone", 1, "minecraft:glass", 3),
                1, null);
        assembly(recipes, "pipe", items("minecraft:copper_ingot", 3),
                8, null);
        assembly(recipes, "fluid_tank", items("minecraft:iron_ingot", 4, "minecraft:glass", 4),
                1, null);
        assembly(recipes, "fluid_pump", items("minecraft:iron_ingot", 2, "minecraft:copper_ingot", 2, "minecraft:piston", 1, "minecraft:redstone", 1),
                1, "automation");
        assembly(recipes, "offshore_pump", items("minecraft:iron_ingot", 2, "minecraft:copper_ingot", 1, "minecraft:bucket", 1, "minecraft:piston", 1),
                1, null);
        assembly(recipes, "boiler", items("minecraft:furnace", 1, "minecraft:copper_ingot", 4, "minecraft:iron_ingot", 2),
                1, null);
        assembly(recipes, "steam_engine", items("minecraft:iron_ingot", 3, "minecraft:copper_ingot", 3, "minecraft:piston", 1),
                1, null);
        assembly(recipes, "solar_panel", items("minecraft:iron_ingot", 2, "minecraft:copper_ingot", 2, "minecraft:glass", 2, "minecraft:redstone", 1, "minecraft:quartz", 1),
                1, "automation");
        assembly(recipes, "accumulator", items("minecraft:iron_ingot", 2, "minecraft:copper_ingot", 2, "minecraft:redstone", 2, "minecraft:glowstone_dust", 2),
                1, "oil_processing");
        assembly(recipes, "nuclear_reactor", items("minecraft:iron_block", 3, "minecraft:copper_ingot", 2, "minecraft:redstone", 2, "minecraft:diamond", 1, "minecraft:furnace", 1),
                1, "nuclear_processing");
        assembly(recipes, "oil_refinery", items("minecraft:iron_ingot", 3, "minecraft:copper_ingot", 3, "minecraft:glass", 1, "minecraft:redstone", 1, "minecraft:bucket", 1),
                1, "oil_processing");
        assembly(recipes, "factory_generator", items("minecraft:furnace", 1, "minecraft:iron_ingot", 3, "minecraft:copper_ingot", 2, "minecraft:redstone", 2),
                1, null);
        assembly(recipes, "power_pole", items("minecraft:iron_ingot", 1, "minecraft:copper_ingot", 3, "minecraft:stick", 3),
                4, null);
        assembly(recipes, "provider_chest", items("minecraft:chest", 1, "minecraft:copper_ingot", 1, "minecraft:redstone", 1),
                1, "logistics");
        assembly(recipes, "requester_chest", items("minecraft:chest", 1, "minecraft:copper_ingot", 1, "minecraft:redstone", 1, "minecraft:quartz", 1),
                1, "logistics");
        assembly(recipes, "roboport", items("minecraft:iron_ingot", 3, "minecraft:copper_ingot", 2, "minecraft:redstone", 2, "minecraft:ender_pearl", 1),
                1, "advanced_electronics");
        assembly(recipes, "train_station", items("minecraft:rail", 2, "minecraft:iron_ingot", 3, "minecraft:redstone", 2, "minecraft:copper_ingot", 1),
                1, "logistics");
        assembly(recipes, "circuit_controller", items("minecraft:iron_ingot", 2, "minecraft:redstone", 2, "minecraft:quartz", 2, "minecraft:copper_ingot", 1),
                1, "automation");
        assembly(recipes, "blueprint_builder", items("genesis:assembler", 1, "minecraft:paper", 1, "minecraft:redstone", 2, "minecraft:copper_ingot", 2, "minecraft:iron_ingot", 2),
                1, "advanced_electronics");
        assembly(recipes, "speed_module", items("genesis:advanced_circuit", 2, "minecraft:redstone", 2, "genesis:copper_coil", 1),
                1, "advanced_electronics");
        assembly(recipes, "efficiency_module", items("genesis:advanced_circuit", 2, "genesis:battery", 1),
                1, "advanced_electronics");
        assembly(recipes, "productivity_module", items("genesis:advanced_circuit", 2, "genesis:gear", 2, "minecraft:diamond", 1),
                1, "advanced_electronics");
        assembly(recipes, "logistic_robot", items("genesis:electric_motor", 1, "genesis:circuit", 2, "genesis:battery", 1),
                1, "advanced_electronics");
        assembly(recipes, "construction_robot", items("genesis:electric_motor", 1, "genesis:circuit", 1, "genesis:battery", 1, "genesis:iron_plate", 1),
                1, "advanced_electronics");
        assembly(recipes, "blueprint", items("minecraft:paper", 3, "minecraft:redstone", 1),
                1, "automation");
        FactoryExpansion.register(recipes);
        FactoryMaterials.register(recipes);
        return Collections.unmodifiableMap(recipes);
    }

    private static void assembly(Map<String, FactoryRecipe> recipes, String id, Map<String, Integer> inputs,
                                 int outputCount, String technology) {
        int materialCount = inputs.values().stream().mapToInt(Integer::intValue).sum();
        add(recipes, id, ASSEMBLER, inputs, items("genesis:" + id, outputCount),
                Math.multiplyExact(materialCount, 100), Math.max(20, Math.multiplyExact(materialCount, 10)), technology);
    }

    private static void add(Map<String, FactoryRecipe> recipes, String id, String machine,
                            Map<String, Integer> inputs, Map<String, Integer> outputs, int energy, int ticks, String tech) {
        addFluid(recipes, id, machine, inputs, outputs, Map.of(), Map.of(), energy, ticks, tech);
    }

    private static void addFluid(Map<String, FactoryRecipe> recipes, String id, String machine,
                                 Map<String, Integer> inputs, Map<String, Integer> outputs, Map<String, Integer> fluidInputs,
                                 Map<String, Integer> fluidOutputs, int energy, int ticks, String tech) {
        FactoryRecipe recipe = new FactoryRecipe("genesis:" + id, machine, inputs, outputs, fluidInputs, fluidOutputs, energy, ticks,
                tech == null ? null : "genesis:" + tech);
        if (recipes.putIfAbsent(recipe.id(), recipe) != null) throw new IllegalStateException("Duplicate recipe " + id);
    }

    private static Map<String, Integer> items(Object... entries) {
        if (entries.length % 2 != 0) throw new IllegalArgumentException("Expected item/count pairs");
        Map<String, Integer> result = new TreeMap<>();
        for (int i = 0; i < entries.length; i += 2) {
            String item = (String) entries[i];
            if (result.putIfAbsent(item, (Integer) entries[i + 1]) != null) throw new IllegalArgumentException("Duplicate item " + item);
        }
        return result;
    }
}
