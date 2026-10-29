package dev.genesis.fabric;

import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.fabric.factory.FactoryContent;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.recipe.CraftingRecipe;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Validates native registries, datapack recipes and drops; does not assert unfinished runtime systems. */
public final class FactoryContentGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void everyFactoryBlockHasPaidRecipeEntityAndRecoverableBlockDrop(TestContext context) {
        var world = context.getWorld();
        var pos = context.getAbsolutePos(new BlockPos(1, 1, 1));
        var pickaxe = new ItemStack(Items.IRON_PICKAXE);
        var batches = new java.util.HashMap<>(Map.of("transport_belt", 4, "fast_belt", 2, "express_belt", 2,
                "underground_belt", 2, "pipe", 8, "power_pole", 4));
        dev.genesis.core.factory.FactoryExpansion.DEVICES.forEach(device -> batches.put(device.name(), device.count()));
        context.assertTrue(FactoryContent.NODES.size() == 34 + dev.genesis.core.factory.FactoryExpansion.DEVICES.size(), "Factory node registration is incomplete");
        context.assertTrue(FactoryContent.kind(Blocks.STONE.getDefaultState()).isEmpty(), "Non-factory block received a factory kind");
        for (var entry : FactoryContent.NODES.entrySet()) {
            var name = entry.getKey();
            var block = entry.getValue();
            var state = block.getDefaultState();
            context.assertTrue(FactoryContent.kind(state).equals(name), "Factory kind mismatch: " + name);
            context.assertTrue(block.createBlockEntity(pos, state).getType() == FactoryContent.NODE_ENTITY,
                    "Factory block has no matching persistent entity: " + name);
            context.assertTrue(pickaxe.isSuitableFor(state), "Factory block is missing its mining tag: " + name);
            var drops = Block.getDroppedStacks(state, world, pos, null, null, pickaxe);
            context.assertTrue(drops.size() == 1 && drops.getFirst().isOf(block.asItem()) && drops.getFirst().getCount() == 1,
                    "Mining factory block does not return exactly its block item: " + name);
            assertRecipe(context, name, batches.getOrDefault(name, 1));
        }
        for (String name : List.of("speed_module", "efficiency_module", "productivity_module",
                "logistic_robot", "construction_robot", "blueprint")) assertRecipe(context, name, 1);
        dev.genesis.core.factory.FactoryExpansion.ITEM_RECIPES.forEach(item -> assertRecipe(context, item.name(), item.count()));
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void allFactoryCatalogItemReferencesResolveToRealItems(TestContext context) {
        for (var recipe : FactoryCatalog.all().values()) {
            context.assertTrue(Registries.BLOCK.getId(Registries.BLOCK.get(Identifier.of(recipe.machineId())))
                            .toString().equals(recipe.machineId()), "Recipe machine is unregistered: " + recipe.machineId());
            Stream.concat(recipe.inputs().keySet().stream(), recipe.outputs().keySet().stream()).forEach(item -> {
                Identifier id = Identifier.of(item);
                context.assertTrue(Registries.ITEM.getId(Registries.ITEM.get(id)).equals(id),
                        "Recipe references an unregistered item: " + recipe.id() + " / " + item);
            });
        }
        context.complete();
    }

    private static void assertRecipe(TestContext context, String name, int count) {
        var world = context.getWorld();
        var recipe = world.getRecipeManager().get(FactoryContent.id(name)).orElseThrow().value();
        context.assertTrue(recipe instanceof CraftingRecipe && !recipe.getIngredients().isEmpty()
                        && recipe.getIngredients().size() <= 9, "Missing paid crafting recipe: " + name);
        var result = recipe.getResult(world.getRegistryManager());
        context.assertTrue(Registries.ITEM.getId(result.getItem()).equals(FactoryContent.id(name)) && result.getCount() == count,
                "Wrong native recipe result: " + name);
        var automatic = FactoryCatalog.recipe("genesis:" + name).orElseThrow();
        var inputs = new TreeMap<String, Integer>();
        for (var ingredient : recipe.getIngredients()) {
            var alternatives = ingredient.getMatchingStacks();
            context.assertTrue(alternatives.length == 1, "Native factory recipe needs an explicit single input: " + name);
            inputs.merge(Registries.ITEM.getId(alternatives[0].getItem()).toString(), 1, Math::addExact);
        }
        context.assertTrue(automatic.machineId().equals(FactoryCatalog.ASSEMBLER) && automatic.inputs().equals(inputs)
                        && automatic.outputs().equals(Map.of("genesis:" + name, count)),
                "Automatic factory assembly disagrees with the paid native ingredients or output batch: " + name);
    }
}
