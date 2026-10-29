package dev.genesis.fabric;

import dev.genesis.fabric.live.LiveGeology;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.WallTorchBlock;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;

import java.util.HashSet;
import java.util.Set;

/** Surface knowledge and extraction plans must remain observations until the settlement journals them. */
public final class GeologyGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void surveyGroupsOnlyVisibleSurfaceBlocksAndNeverRevealsHiddenOre(TestContext context) {
        BlockPos origin = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos firstStone = origin.add(3, 0, 0);
        BlockPos secondStone = firstStone.south();
        BlockPos firstCoal = origin.add(-3, 0, 0);
        BlockPos secondCoal = origin.add(0, 0, -4);
        world.setBlockState(firstStone, Blocks.STONE.getDefaultState());
        world.setBlockState(secondStone, Blocks.STONE.getDefaultState());
        world.setBlockState(firstCoal, Blocks.COAL_ORE.getDefaultState());
        world.setBlockState(secondCoal, Blocks.COAL_ORE.getDefaultState());

        BlockPos buried = origin.add(6, 0, 6);
        world.setBlockState(buried, Blocks.IRON_ORE.getDefaultState());
        for (Direction direction : Direction.values()) world.setBlockState(buried.offset(direction), Blocks.DIRT.getDefaultState());
        BlockPos occluded = origin.add(7, 0, 0);
        world.setBlockState(occluded, Blocks.COPPER_ORE.getDefaultState());
        for (int y = 0; y <= 3; y++) for (int z = -2; z <= 2; z++) {
            world.setBlockState(origin.add(5, y, z), Blocks.DIRT.getDefaultState());
        }

        var report = LiveGeology.survey(world, origin, 12);
        context.assertTrue(report.exposedBlocks().equals(java.util.Map.of("stone", 2, "coal", 2)),
                "Survey included hidden ore or missed visible material: " + report.exposedBlocks());
        context.assertTrue(report.deposits().size() == 3, "Separate visible coal faces were merged into a fictional reserve");
        var stone = report.deposits().stream().filter(deposit -> deposit.mineralId().equals("stone")).findFirst().orElseThrow();
        context.assertTrue(Set.copyOf(stone.positions()).equals(Set.of(firstStone, secondStone)),
                "Adjacent observed stone was not grouped as one deposit");
        Set<BlockPos> observed = new HashSet<>();
        report.deposits().forEach(deposit -> observed.addAll(deposit.positions()));
        context.assertTrue(!observed.contains(buried) && !observed.contains(occluded),
                "Survey exposed a buried block or looked through an opaque wall");
        context.assertTrue(world.getBlockState(buried).isOf(Blocks.IRON_ORE)
                        && world.getBlockState(occluded).isOf(Blocks.COPPER_ORE),
                "Read-only survey mutated unseen resources");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void miningPlansExactDropsWithoutEditingWorldAndPreservesSupports(TestContext context) {
        BlockPos target = SettlementFixture.prepare(context);
        var world = context.getWorld();
        var sources = new net.minecraft.block.Block[] {Blocks.STONE, Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.COAL_ORE};
        var drops = new net.minecraft.item.Item[] {Items.COBBLESTONE, Items.GRANITE, Items.DIORITE, Items.ANDESITE, Items.COAL};
        int groundItems = world.getEntitiesByClass(ItemEntity.class, new Box(target).expand(4), entity -> true).size();
        for (int i = 0; i < sources.length; i++) {
            world.setBlockState(target, sources[i].getDefaultState());
            var plan = LiveGeology.planMine(world, target, Set.of()).orElseThrow();
            context.assertTrue(plan.target().equals(target) && plan.changes().size() == 1
                            && plan.changes().getFirst().position().equals(target)
                            && plan.changes().getFirst().before().equals(sources[i].getDefaultState())
                            && plan.changes().getFirst().after().isAir(), "Mine plan did not describe precisely one block removal");
            context.assertTrue(plan.yields().size() == 1 && plan.yields().getFirst().isOf(drops[i])
                            && plan.yields().getFirst().getCount() == 1, "Mine plan invented a non-vanilla drop or amount");
            context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isPresent()
                            && world.getBlockState(target).isOf(sources[i]), "Planning mined the block before WAL commit");
        }
        context.assertTrue(world.getEntitiesByClass(ItemEntity.class, new Box(target).expand(4), entity -> true).size() == groundItems,
                "Planning spawned unjournaled ground items");

        world.setBlockState(target, Blocks.STONE.getDefaultState());
        context.assertTrue(LiveGeology.planMine(world, target, Set.of(target)).isEmpty(), "Protected building foundation was mineable");
        world.setBlockState(target.up(), Blocks.OAK_LOG.getDefaultState());
        context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isEmpty(), "Mining would remove support under a building");
        world.setBlockState(target.up(), Blocks.AIR.getDefaultState());
        world.setBlockState(target.east(), Blocks.WATER.getDefaultState());
        context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isEmpty(), "Mining would open an adjacent water cell");
        world.setBlockState(target.east(), Blocks.AIR.getDefaultState());
        world.setBlockState(target.east(), Blocks.WALL_TORCH.getDefaultState().with(WallTorchBlock.FACING, Direction.EAST));
        context.assertTrue(world.getBlockState(target.east()).isOf(Blocks.WALL_TORCH), "Attachment fixture was not attached");
        context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isEmpty(), "Mining would detach an unjournaled wall attachment");
        world.setBlockState(target.east(), Blocks.AIR.getDefaultState());

        var standing = new VillagerEntity(EntityType.VILLAGER, world);
        standing.refreshPositionAndAngles(target.getX() + 0.5, target.getY() + 1, target.getZ() + 0.5, 0, 0);
        standing.setAiDisabled(true);
        context.assertTrue(world.spawnEntity(standing), "Standing resident fixture did not spawn");
        context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isEmpty(), "Mining removed the support under a resident");
        standing.discard();
        context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isPresent(), "Safe surface rock remained blocked after the resident left");

        for (var metal : new net.minecraft.block.Block[] {Blocks.IRON_ORE, Blocks.COPPER_ORE, Blocks.GOLD_ORE}) {
            world.setBlockState(target, metal.getDefaultState());
            context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isEmpty(), "Wooden pickaxe gained a higher-tier ore yield");
        }
        world.setBlockState(target, Blocks.BARREL.getDefaultState());
        context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isEmpty(), "Extraction accepted an inventory block");
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void surveyAndMiningNeverLoadUnobservedChunks(TestContext context) {
        var world = context.getWorld();
        BlockPos unknown = new BlockPos(750008, 80, 750008);
        assertAreaUnloaded(context, unknown);
        var report = LiveGeology.survey(world, unknown, LiveGeology.MAX_RADIUS);
        context.assertTrue(report.deposits().isEmpty() && report.exposedBlocks().isEmpty() && report.unloadedCells() > 0,
                "Survey invented observations for unavailable terrain");
        context.assertTrue(LiveGeology.findMineable(world, unknown, 4, Set.of(), pos -> {
            throw new AssertionError("Unavailable terrain must not reach a path probe");
        }).isEmpty(), "Mining discovered an unloaded resource");
        context.assertTrue(LiveGeology.planMine(world, unknown, Set.of()).isEmpty(), "Extraction accepted an unloaded block");
        assertAreaUnloaded(context, unknown);
        context.complete();
    }

    private static void assertAreaUnloaded(TestContext context, BlockPos center) {
        for (int x = (center.getX() - 25) >> 4; x <= (center.getX() + 25) >> 4; x++) {
            for (int z = (center.getZ() - 25) >> 4; z <= (center.getZ() + 25) >> 4; z++) {
                context.assertTrue(!context.getWorld().isChunkLoaded(x, z), "Observation loaded a chunk at " + x + ", " + z);
            }
        }
    }
}
