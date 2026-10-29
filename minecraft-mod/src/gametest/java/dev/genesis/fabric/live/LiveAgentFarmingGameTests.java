package dev.genesis.fabric.live;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CropBlock;
import net.minecraft.block.FarmlandBlock;
import net.minecraft.block.SaplingBlock;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.entity.ItemEntity;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Native planning fixtures only. Test placement verifies native survival; root WAL integration is a separate gate. */
public final class LiveAgentFarmingGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";
    private static final String HOE = "minecraft:wooden_hoe";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void exactTillReturnsOnePaidHoeUseWithoutInventingHydrationOrChangingWater(TestContext context) {
        var world = context.getWorld(); BlockPos soil = soil(context, 12, 12, Blocks.GRASS_BLOCK.getDefaultState());
        BlockPos water = soil.west(); world.setBlockState(water, Blocks.WATER.getDefaultState());
        BlockState before = world.getBlockState(soil), beforeWater = world.getBlockState(water);
        int items = itemEntities(context, soil);
        var plan = LiveAgentFarming.planTill(world, soil, HOE, 59, observed(soil), Set.of()).orElseThrow();
        context.assertTrue(plan.change().position().equals(soil) && plan.change().before().equals(before)
                        && plan.change().after().isOf(Blocks.FARMLAND)
                        && plan.change().after().get(FarmlandBlock.MOISTURE) == 0
                        && plan.itemCost().isEmpty() && plan.toolWear().equals(Map.of(HOE, 1)),
                "Till plan fabricated hydrated soil, wrong position or wrong tool payment");
        context.assertTrue(world.getBlockState(soil).equals(before) && world.getBlockState(water).equals(beforeWater)
                        && world.getBlockState(soil.up()).isAir() && itemEntities(context, soil) == items,
                "Planning tilled soil, consumed water or spawned items before the WAL");
        world.setBlockState(water, Blocks.AIR.getDefaultState());
        context.assertTrue(LiveAgentFarming.planTill(world, soil, HOE, 1, observed(soil), Set.of()).isPresent(),
                "Dry native tilling was replaced by a hidden irrigation policy");
        world.setBlockState(soil, Blocks.COARSE_DIRT.getDefaultState());
        var coarse = LiveAgentFarming.planTill(world, soil, HOE, 1, observed(soil), Set.of()).orElseThrow();
        context.assertTrue(coarse.change().after().isOf(Blocks.DIRT) && coarse.toolWear().equals(Map.of(HOE, 1)),
                "Coarse dirt skipped its paid native intermediate step");
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void wheatPlanningUsesNativeFarmlandAndLightAndReturnsOnlyAnAgeZeroSeedCost(TestContext context) {
        var world = context.getWorld(); BlockPos soil = soil(context, 12, 12,
                Blocks.FARMLAND.getDefaultState().with(FarmlandBlock.MOISTURE, 7));
        world.setBlockState(soil.east(2).up(), Blocks.GLOWSTONE.getDefaultState());
        context.runAtTick(8, () -> {
            var inventory = new HashMap<>(Map.of(LiveAgentFarming.WHEAT_SEEDS, 2));
            int items = itemEntities(context, soil);
            var plan = LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.WHEAT_SEEDS,
                    inventory.get(LiveAgentFarming.WHEAT_SEEDS), observed(soil), Set.of()).orElseThrow();
            context.assertTrue(plan.change().position().equals(soil.up()) && plan.change().before().isAir()
                            && plan.change().after().isOf(Blocks.WHEAT) && plan.change().after().get(CropBlock.AGE) == 0
                            && plan.itemCost().equals(Map.of(LiveAgentFarming.WHEAT_SEEDS, 1)) && plan.toolWear().isEmpty()
                            && inventory.equals(Map.of(LiveAgentFarming.WHEAT_SEEDS, 2)),
                    "Wheat planning invented mature food, free seed or an inventory mutation");
            context.assertTrue(world.getBlockState(soil.up()).isAir() && itemEntities(context, soil) == items,
                    "Planning changed the world before resource payment");
            // Explicit fixture placement tests native survival only; it does not stand in for an executor transaction.
            world.setBlockState(soil.up(), plan.change().after());
            context.assertTrue(world.getBlockState(soil.up()).get(CropBlock.AGE) == 0
                    && world.getBlockState(soil.up()).canPlaceAt(world, soil.up()), "Declared age-zero wheat cannot survive its native support/light");
            context.complete();
        });
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void berryAndOakPlansSpendOneOwnItemAndKeepNativeAgeAndStageZero(TestContext context) {
        var world = context.getWorld();
        BlockPos berrySoil = soil(context, 12, 12, Blocks.DIRT.getDefaultState());
        BlockPos oakSoil = soil(context, 16, 12, Blocks.GRASS_BLOCK.getDefaultState());
        var berries = LiveAgentFarming.planPlant(world, berrySoil, LiveAgentFarming.BERRIES, 1, observed(berrySoil), Set.of()).orElseThrow();
        var oak = LiveAgentFarming.planPlant(world, oakSoil, LiveAgentFarming.OAK_SAPLING, 1, observed(oakSoil), Set.of()).orElseThrow();
        context.assertTrue(berries.itemCost().equals(Map.of(LiveAgentFarming.BERRIES, 1))
                        && berries.change().after().get(SweetBerryBushBlock.AGE) == 0
                        && oak.itemCost().equals(Map.of(LiveAgentFarming.OAK_SAPLING, 1))
                        && oak.change().after().get(SaplingBlock.STAGE) == 0
                        && world.getBlockState(berrySoil.up()).isAir() && world.getBlockState(oakSoil.up()).isAir(),
                "A renewable plant appeared or grew during planning");
        world.setBlockState(berrySoil.up(), berries.change().after());
        world.setBlockState(oakSoil.up(), oak.change().after());
        context.assertTrue(world.getBlockState(berrySoil.up()).canPlaceAt(world, berrySoil.up())
                        && world.getBlockState(oakSoil.up()).canPlaceAt(world, oakSoil.up()),
                "Planned native plants cannot survive on the actual chosen soils");
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void unknownProtectedOccupiedUnsupportedAndUnownedTargetsDoNotProducePlans(TestContext context) {
        var world = context.getWorld(); BlockPos soil = soil(context, 12, 12, Blocks.DIRT.getDefaultState());
        var seen = observed(soil);
        context.assertTrue(LiveAgentFarming.planTill(world, soil, "minecraft:wooden_axe", 59, seen, Set.of()).isEmpty()
                        && LiveAgentFarming.planTill(world, soil, HOE, 0, seen, Set.of()).isEmpty()
                        && LiveAgentFarming.planTill(world, soil, HOE, 60, seen, Set.of()).isEmpty(),
                "Wrong, exhausted or invalid-durability tool was accepted");
        context.assertTrue(LiveAgentFarming.planTill(world, soil, HOE, 59, Set.of(soil), Set.of()).isEmpty()
                        && LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.BERRIES, 1, Set.of(soil.up()), Set.of()).isEmpty()
                        && LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.BERRIES, 0, seen, Set.of()).isEmpty()
                        && LiveAgentFarming.planPlant(world, soil, "minecraft:iron_ore", 1, seen, Set.of()).isEmpty(),
                "Unobserved support, unowned berry or nonrenewable mineral created a farming plan");
        String owner = "farming-foreign-" + UUID.randomUUID();
        WorldMutationProtection.bind(world, soil, owner);
        try {
            context.assertTrue(LiveAgentFarming.planTill(world, soil, HOE, 59, seen, Set.of()).isEmpty()
                    && LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.BERRIES, 1, seen, Set.of()).isEmpty(),
                    "Protected soil was accepted by an agent primitive");
        } finally { WorldMutationProtection.release(world, owner); }
        context.assertTrue(LiveAgentFarming.planTill(world, soil, HOE, 59, seen, Set.of(soil.up())).isEmpty()
                        && LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.BERRIES, 1, seen, Set.of(soil)).isEmpty(),
                "Root reservation/exclusion was ignored");
        world.setBlockState(soil.up(), Blocks.WATER.getDefaultState());
        context.assertTrue(LiveAgentFarming.planTill(world, soil, HOE, 59, seen, Set.of()).isEmpty()
                        && LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.BERRIES, 1, seen, Set.of()).isEmpty(),
                "Agent farming replaced water or occupied space");
        world.setBlockState(soil.up(), Blocks.AIR.getDefaultState()); world.setBlockState(soil, Blocks.STONE.getDefaultState());
        context.assertTrue(LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.BERRIES, 1, seen, Set.of()).isEmpty()
                        && LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.OAK_SAPLING, 1, seen, Set.of()).isEmpty(),
                "Native plant support rules were bypassed");
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void darkWheatAndRemoteCellsFailWithoutHiddenChunkLoading(TestContext context) {
        var world = context.getWorld(); BlockPos soil = context.getAbsolutePos(new BlockPos(12, 3, 12));
        for (BlockPos cell : BlockPos.iterate(soil.add(-1, 0, -1), soil.add(1, 2, 1)))
            world.setBlockState(cell, Blocks.STONE.getDefaultState());
        world.setBlockState(soil.up(), Blocks.AIR.getDefaultState());
        world.setBlockState(soil, Blocks.FARMLAND.getDefaultState().with(FarmlandBlock.MOISTURE, 7));
        context.runAtTick(12, () -> {
            context.assertTrue(world.getBlockState(soil).isOf(Blocks.FARMLAND), "Dark fixture lost the required soil support");
            context.assertTrue(world.getBaseLightLevel(soil.up(), 0) < 8, "Dark fixture failed to exclude native light");
            context.assertTrue(LiveAgentFarming.planPlant(world, soil, LiveAgentFarming.WHEAT_SEEDS, 1,
                    observed(soil), Set.of()).isEmpty(), "Wheat ignored native insufficient-light survival");
            BlockPos remote = new BlockPos(29_000_000, 80, 29_000_000);
            context.assertTrue(!world.isChunkLoaded(remote), "Remote fixture was already loaded");
            int loaded = world.getChunkManager().getLoadedChunkCount();
            for (int attempt = 0; attempt < 100; attempt++) {
                context.assertTrue(LiveAgentFarming.planTill(world, remote, HOE, 59, observed(remote), Set.of()).isEmpty()
                                && LiveAgentFarming.planPlant(world, remote, LiveAgentFarming.OAK_SAPLING, 1, observed(remote), Set.of()).isEmpty(),
                        "Remote cell became an inferred farming plan");
            }
            context.assertTrue(!world.isChunkLoaded(remote) && world.getChunkManager().getLoadedChunkCount() == loaded,
                    "Exact-target validation generated remote chunks");
            context.complete();
        });
    }

    private static BlockPos soil(TestContext context, int x, int z, BlockState state) {
        BlockPos pos = context.getAbsolutePos(new BlockPos(x, 1, z));
        context.getWorld().setBlockState(pos.up(), Blocks.AIR.getDefaultState()); context.getWorld().setBlockState(pos, state);
        return pos;
    }
    private static Set<BlockPos> observed(BlockPos soil) { return Set.of(soil, soil.up()); }
    private static int itemEntities(TestContext context, BlockPos soil) {
        return context.getWorld().getEntitiesByClass(ItemEntity.class, new Box(soil).expand(4), item -> true).size();
    }
}
