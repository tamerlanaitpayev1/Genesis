package dev.genesis.core.production;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Supported vanilla crafting and explicitly named Genesis powered-sawing and smelting batches. */
public final class ProductionCatalog {
    public static final String OAK_LOG = "minecraft:oak_log";
    public static final String OAK_PLANKS = "minecraft:oak_planks";
    public static final String OAK_SLAB = "minecraft:oak_slab";
    public static final String BARREL = "minecraft:barrel";
    public static final String STICK = "minecraft:stick";
    public static final String CRAFTING_TABLE = "minecraft:crafting_table";
    public static final String WOODEN_HOE = "minecraft:wooden_hoe";
    public static final String WOODEN_AXE = "minecraft:wooden_axe";
    public static final String WOODEN_PICKAXE = "minecraft:wooden_pickaxe";
    public static final String STONE_HOE = "minecraft:stone_hoe";
    public static final String STONE_AXE = "minecraft:stone_axe";
    public static final String STONE_PICKAXE = "minecraft:stone_pickaxe";
    public static final String IRON_HOE = "minecraft:iron_hoe";
    public static final String IRON_AXE = "minecraft:iron_axe";
    public static final String IRON_PICKAXE = "minecraft:iron_pickaxe";
    public static final String COBBLESTONE = "minecraft:cobblestone";
    public static final String IRON_INGOT = "minecraft:iron_ingot";
    public static final String FURNACE = "minecraft:furnace";
    public static final String STONE = "minecraft:stone";
    public static final String STONECUTTER = "minecraft:stonecutter";
    public static final String SAWN_PLANKS = "genesis:sawn_planks";
    public static final String WHEAT = "minecraft:wheat";
    public static final String WHEAT_SEEDS = "minecraft:wheat_seeds";
    public static final String BREAD = "minecraft:bread";

    /** Verified against ToolMaterials.WOOD.getDurability() in the pinned 1.21.1 bytecode. */
    public static final int WOODEN_TOOL_MAX_USES = 59;

    private static final Map<String, Recipe> RECIPES = createRecipes();

    private ProductionCatalog() { }

    public static Optional<Recipe> find(String id) {
        if (id == null) return Optional.empty();
        return Optional.ofNullable(RECIPES.get(id.contains(":") ? id : "minecraft:" + id));
    }

    public static Recipe require(String id) {
        return find(id).orElseThrow(() -> new IllegalArgumentException("Unknown production recipe: " + id));
    }

    public static Map<String, Recipe> recipes() { return RECIPES; }

    private static Map<String, Recipe> createRecipes() {
        Map<String, Recipe> recipes = new LinkedHashMap<>();
        add(recipes, new Recipe(OAK_PLANKS, Map.of(OAK_LOG, 1), Map.of(OAK_PLANKS, 4), false));
        add(recipes, new Recipe(STICK, Map.of(OAK_PLANKS, 2), Map.of(STICK, 4), false));
        add(recipes, new Recipe(CRAFTING_TABLE, Map.of(OAK_PLANKS, 4), Map.of(CRAFTING_TABLE, 1), false));
        add(recipes, new Recipe(OAK_SLAB, Map.of(OAK_PLANKS, 3), Map.of(OAK_SLAB, 6), true));
        add(recipes, new Recipe(BARREL, Map.of(OAK_PLANKS, 6, OAK_SLAB, 2), Map.of(BARREL, 1), true));
        add(recipes, new Recipe(WOODEN_HOE, Map.of(OAK_PLANKS, 2, STICK, 2), Map.of(WOODEN_HOE, 1), true));
        add(recipes, new Recipe(WOODEN_AXE, Map.of(OAK_PLANKS, 3, STICK, 2), Map.of(WOODEN_AXE, 1), true));
        add(recipes, new Recipe(WOODEN_PICKAXE, Map.of(OAK_PLANKS, 3, STICK, 2), Map.of(WOODEN_PICKAXE, 1), true));
        add(recipes, new Recipe(STONE_HOE, Map.of(COBBLESTONE, 2, STICK, 2), Map.of(STONE_HOE, 1), true));
        add(recipes, new Recipe(STONE_AXE, Map.of(COBBLESTONE, 3, STICK, 2), Map.of(STONE_AXE, 1), true));
        add(recipes, new Recipe(STONE_PICKAXE, Map.of(COBBLESTONE, 3, STICK, 2), Map.of(STONE_PICKAXE, 1), true));
        add(recipes, new Recipe(IRON_HOE, Map.of(IRON_INGOT, 2, STICK, 2), Map.of(IRON_HOE, 1), true));
        add(recipes, new Recipe(IRON_AXE, Map.of(IRON_INGOT, 3, STICK, 2), Map.of(IRON_AXE, 1), true));
        add(recipes, new Recipe(IRON_PICKAXE, Map.of(IRON_INGOT, 3, STICK, 2), Map.of(IRON_PICKAXE, 1), true));
        add(recipes, new Recipe(FURNACE, Map.of(COBBLESTONE, 8), Map.of(FURNACE, 1), true));
        add(recipes, new Recipe(STONECUTTER, Map.of(STONE, 3, IRON_INGOT, 1), Map.of(STONECUTTER, 1), true));
        add(recipes, new Recipe(BREAD, Map.of(WHEAT, 3), Map.of(BREAD, 1), true));
        // Requires a powered physical sawmill, checked by the adapter before and during work.
        add(recipes, new Recipe(SAWN_PLANKS, Map.of(OAK_LOG, 1), Map.of(OAK_PLANKS, 6), false));
        SmeltingCatalog.recipes().values().forEach(batch -> add(recipes, batch.recipe()));
        return Collections.unmodifiableMap(recipes);
    }

    private static void add(Map<String, Recipe> recipes, Recipe recipe) {
        if (recipes.putIfAbsent(recipe.id(), recipe) != null) throw new IllegalStateException("Duplicate recipe");
    }
}
