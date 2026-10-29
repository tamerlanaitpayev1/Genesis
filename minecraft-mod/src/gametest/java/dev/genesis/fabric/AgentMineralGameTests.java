package dev.genesis.fabric;

import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.live.LiveGeology;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.util.Set;

/** Real native extraction-plan boundary; later executor tests must additionally prove payment/replay. */
public final class AgentMineralGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE)
    public void observedUndergroundFaceCanBePlannedWithoutInventingSurfaceQuarryOrDrops(TestContext context) {
        BlockPos observer = SettlementFixture.prepare(context);
        BlockPos ore = observer.east(3);
        var world = context.getWorld();
        world.setBlockState(ore, Blocks.IRON_ORE.getDefaultState());
        world.setBlockState(ore.up(), Blocks.STONE.getDefaultState());
        context.assertTrue(LiveGeology.planMine(world, ore, Set.of(), "minecraft:stone_pickaxe").isEmpty(),
                "The existing designated surface mining contract was unexpectedly changed");
        context.assertTrue(LiveGeology.agentMiningAvailable(world, observer, ore, Set.of(), 1),
                "An exposed underground ore face was hidden by a surface-quarry restriction");
        int dropped = world.getEntitiesByClass(ItemEntity.class, new Box(ore).expand(4), item -> true).size();
        var plan = LiveGeology.planAgentMine(world, ore, Set.of(), "minecraft:stone_pickaxe").orElseThrow();
        context.assertTrue(plan.changes().size() == 1 && plan.changes().getFirst().position().equals(ore)
                        && plan.changes().getFirst().after().isAir()
                        && plan.yields().size() == 1 && plan.yields().getFirst().isOf(Items.RAW_IRON)
                        && plan.yields().getFirst().getCount() == 1,
                "Underground plan changed more than the exact target or fabricated native loot");
        context.assertTrue(world.getBlockState(ore).isOf(Blocks.IRON_ORE) && world.getBlockState(ore.up()).isOf(Blocks.STONE)
                        && world.getEntitiesByClass(ItemEntity.class, new Box(ore).expand(4), item -> true).size() == dropped,
                "Planning mutated world blocks or emitted duplicate item entities");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE)
    public void hiddenUnsafeProtectedAndUnloadedFacesCannotAcquireMiningPermission(TestContext context) {
        BlockPos observer = SettlementFixture.prepare(context), ore = observer.east(3);
        var world = context.getWorld();
        world.setBlockState(ore, Blocks.IRON_ORE.getDefaultState());
        context.assertTrue(!LiveGeology.agentMiningAvailable(world, observer, ore, Set.of(), 0), "Weak tool acquired iron");
        context.assertTrue(!LiveGeology.agentMiningAvailable(world, observer, ore, Set.of(ore), 2), "Protected infrastructure was mined");
        world.setBlockState(ore.up(), Blocks.GRAVEL.getDefaultState());
        context.assertTrue(LiveGeology.planAgentMine(world, ore, Set.of(), "minecraft:iron_pickaxe").isEmpty(),
                "Mining could create an unpaid falling-block entity");
        world.setBlockState(ore.up(), Blocks.AIR.getDefaultState());
        String owner = "agent-mineral-fixture-" + ore.asLong();
        WorldMutationProtection.bind(world, ore, owner);
        try {
            context.assertTrue(!LiveGeology.agentMiningAvailable(world, observer, ore, Set.of(), 2)
                            && LiveGeology.planAgentMine(world, ore, Set.of(), "minecraft:iron_pickaxe").isEmpty(),
                    "Mining interfered with another world transaction");
        } finally { WorldMutationProtection.release(world, owner); }
        for (int y = 0; y <= 3; y++) for (int z = -1; z <= 1; z++)
            world.setBlockState(observer.add(2, y, z), Blocks.STONE.getDefaultState());
        context.assertTrue(!LiveGeology.agentMiningAvailable(world, observer, ore, Set.of(), 2), "A wall did not hide the ore");
        BlockPos remote = new BlockPos(29_000_000, observer.getY(), 29_000_000);
        context.assertTrue(!world.isChunkLoaded(remote), "Unloaded fixture already exists");
        context.assertTrue(!LiveGeology.agentMiningAvailable(world, observer, remote, Set.of(), 2)
                        && LiveGeology.planAgentMine(world, remote, Set.of(), "minecraft:iron_pickaxe").isEmpty()
                        && !world.isChunkLoaded(remote), "Mining observation generated a remote chunk");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE)
    public void tinLeadAndUraniumUseExistingNativeOreTagsAndLoot(TestContext context) {
        BlockPos target = SettlementFixture.prepare(context).east(3);
        var world = context.getWorld();
        var ores = new net.minecraft.block.Block[]{IndustryContent.TIN_ORE, IndustryContent.LEAD_ORE,
                IndustryContent.URANIUM_ORE, IndustryContent.DEEPSLATE_TIN_ORE,
                IndustryContent.DEEPSLATE_LEAD_ORE, IndustryContent.DEEPSLATE_URANIUM_ORE};
        var items = new net.minecraft.item.Item[]{IndustryContent.RAW_TIN, IndustryContent.RAW_LEAD,
                IndustryContent.RAW_URANIUM, IndustryContent.RAW_TIN, IndustryContent.RAW_LEAD, IndustryContent.RAW_URANIUM};
        for (int i = 0; i < ores.length; i++) {
            world.setBlockState(target, ores[i].getDefaultState());
            context.assertTrue(LiveGeology.planAgentMine(world, target, Set.of(), "minecraft:wooden_pickaxe").isEmpty(),
                    "Wooden pickaxe bypassed native mineral tier");
            context.assertTrue(LiveGeology.planAgentMine(world, target, Set.of(), "minecraft:stone_pickaxe").isPresent() == (i % 3 == 0),
                    "Native and catalog stone-pickaxe tiers disagree");
            var plan = LiveGeology.planAgentMine(world, target, Set.of(), "minecraft:iron_pickaxe").orElseThrow();
            context.assertTrue(plan.yields().size() == 1 && plan.yields().getFirst().isOf(items[i])
                            && plan.yields().getFirst().getCount() == 1 && world.getBlockState(target).isOf(ores[i]),
                    "Existing Genesis metal loot was bypassed or the block changed during planning");
        }
        world.setBlockState(target, IndustryContent.OIL_DEPOSIT.getDefaultState());
        context.assertTrue(LiveGeology.planAgentMine(world, target, Set.of(), "minecraft:iron_pickaxe").isEmpty(),
                "Mining silently converted a pump-owned oil reserve into ore loot");
        context.complete();
    }
}
