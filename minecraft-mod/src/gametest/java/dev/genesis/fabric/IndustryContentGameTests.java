package dev.genesis.fabric;

import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.industry.IndustryDirectionalBlock;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.recipe.CraftingRecipe;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.gen.feature.OreFeatureConfig;

import java.util.Map;

/** Native registry, recipe, loot and worldgen data are exercised after datapack loading. */
public final class IndustryContentGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void paidBuildingRecipesAndDirectionalBlocksLoad(TestContext context) {
        var world = context.getWorld();
        for (var entry : Map.of("conveyor", 4, "cable", 8, "coal_generator", 1,
                "electric_furnace", 1, "oil_pump", 1, "refinery", 1, "empty_canister", 4, "wrench", 1).entrySet()) {
            var recipe = world.getRecipeManager().get(IndustryContent.id(entry.getKey())).orElseThrow().value();
            context.assertTrue(recipe instanceof CraftingRecipe && !recipe.getIngredients().isEmpty(),
                    "Industrial building has no paid crafting recipe: " + entry.getKey());
            var output = recipe.getResult(world.getRegistryManager());
            context.assertTrue(Registries.ITEM.getId(output.getItem()).equals(IndustryContent.id(entry.getKey()))
                            && output.getCount() == entry.getValue(), "Crafting result mismatch: " + entry.getKey());
        }
        for (var machine : new Block[]{IndustryContent.CONVEYOR, IndustryContent.COAL_GENERATOR,
                IndustryContent.ELECTRIC_FURNACE, IndustryContent.OIL_PUMP, IndustryContent.REFINERY}) {
            var state = machine.getDefaultState().with(IndustryDirectionalBlock.FACING, Direction.NORTH);
            context.assertTrue(state.rotate(BlockRotation.CLOCKWISE_90).get(IndustryDirectionalBlock.FACING) == Direction.EAST,
                    "Rotated machine did not rotate its physical input/output direction");
        }
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void uraniumUsesIronToolAndOilCannotBeReplantedBySilkTouch(TestContext context) {
        var world = context.getWorld();
        BlockPos pos = context.getAbsolutePos(new BlockPos(1, 1, 1));
        var iron = new ItemStack(Items.IRON_PICKAXE);
        var stone = new ItemStack(Items.STONE_PICKAXE);
        var silk = new ItemStack(Items.IRON_PICKAXE);
        silk.addEnchantment(world.getRegistryManager().get(RegistryKeys.ENCHANTMENT).getEntry(Enchantments.SILK_TOUCH).orElseThrow(), 1);
        for (var ore : new Block[]{IndustryContent.URANIUM_ORE, IndustryContent.DEEPSLATE_URANIUM_ORE}) {
            var state = ore.getDefaultState();
            context.assertTrue(iron.isSuitableFor(state) && !stone.isSuitableFor(state), "Uranium ignored its iron-tool requirement");
            var drops = Block.getDroppedStacks(state, world, pos, null, null, iron);
            context.assertTrue(drops.size() == 1 && drops.getFirst().isOf(IndustryContent.RAW_URANIUM)
                            && drops.getFirst().getCount() == 1, "Unenchanted uranium mining did not yield one raw uranium");
            var preserved = Block.getDroppedStacks(state, world, pos, null, null, silk);
            context.assertTrue(preserved.size() == 1 && preserved.getFirst().isOf(ore.asItem()),
                    "Silk Touch lost uranium ore rather than preserving it");
        }
        var oil = IndustryContent.OIL_DEPOSIT.getDefaultState();
        context.assertTrue(stone.isSuitableFor(oil), "Stone pickaxe cannot clear depleted industry terrain");
        var drops = Block.getDroppedStacks(oil, world, pos, null, null, silk);
        context.assertTrue(drops.size() == 1 && drops.getFirst().isOf(Items.COBBLESTONE) && drops.getFirst().getCount() == 1,
                "Hand mining turned a finite reservoir into a renewable oil block or free fuel");
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void naturalResourcesResolveToSmallFiniteOreFeatures(TestContext context) {
        var registry = context.getWorld().getRegistryManager().get(RegistryKeys.PLACED_FEATURE);
        var uranium = registry.getOrThrow(IndustryContent.URANIUM_FEATURE).feature().value();
        var oil = registry.getOrThrow(IndustryContent.OIL_FEATURE).feature().value();
        context.assertTrue(uranium.config() instanceof OreFeatureConfig && oil.config() instanceof OreFeatureConfig,
                "Resource generation is not the bounded native ore feature");
        var uraniumConfig = (OreFeatureConfig) uranium.config();
        var oilConfig = (OreFeatureConfig) oil.config();
        context.assertTrue(uraniumConfig.size == 4 && uraniumConfig.targets.size() == 2
                        && uraniumConfig.targets.stream().allMatch(target -> target.state.isOf(IndustryContent.URANIUM_ORE)
                        || target.state.isOf(IndustryContent.DEEPSLATE_URANIUM_ORE)), "Uranium feature has unexpected targets or vein size");
        context.assertTrue(oilConfig.size == 8 && oilConfig.targets.size() == 2
                        && oilConfig.targets.stream().allMatch(target -> target.state.isOf(IndustryContent.OIL_DEPOSIT)),
                "Oil generation does not create finite reservoir blocks");
        context.complete();
    }
}
