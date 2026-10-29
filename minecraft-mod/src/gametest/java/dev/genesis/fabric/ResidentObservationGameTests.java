package dev.genesis.fabric;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveEnvironment;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveResidentAppearance;
import dev.genesis.fabric.live.LiveResourceIndex;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Bounded real-world observations and stable vanilla appearance; not a natural-world survival test. */
public final class ResidentObservationGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void indexedEnvironmentRechecksWaterAndDoesNotLoadRemoteChunks(TestContext context) {
        BlockPos anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos water = anchor.add(2, -1, 0);
        world.setBlockState(water, Blocks.WATER.getDefaultState());
        world.setBlockState(anchor.add(3, 0, 0), Blocks.SWEET_BERRY_BUSH.getDefaultState());
        world.setBlockState(anchor.add(4, 0, 0), Blocks.OAK_LOG.getDefaultState());
        var resources = new LiveResourceIndex();
        resources.configure(world, Set.of(anchor));
        var budget = new TickBudget(Map.of(TickBudget.Kind.SCAN_CELL, 60_025,
                TickBudget.Kind.PATH_PROBE, 1, TickBudget.Kind.MACHINE_OPERATION, 1, TickBudget.Kind.STRUCTURE_NODE, 1));
        resources.advance(budget);
        var observed = LiveEnvironment.snapshot(world, anchor, resources);
        context.assertTrue(observed.get("complete").getAsBoolean(), "Full finite scan remained incomplete");
        context.assertTrue(observed.get("waterBlocks").getAsInt() > 0 && observed.get("foodPlants").getAsInt() > 0
                && observed.get("logs").getAsInt() > 0, "Environment ignored actual observed blocks");
        context.assertTrue(resources.observedWater(world, anchor), "Observed real water was not confirmed");
        world.setBlockState(water, Blocks.DIRT.getDefaultState());
        context.assertTrue(!resources.observedWater(world, anchor), "Removed water remained available through stale cache");
        BlockPos remote = new BlockPos(29_000_000, 80, 29_000_000);
        context.assertTrue(!world.isChunkLoaded(remote), "Remote fixture unexpectedly loaded");
        context.assertTrue(!LiveEnvironment.snapshot(world, remote, resources).get("loaded").getAsBoolean(), "Unloaded geography was invented");
        context.assertTrue(LiveEnvironment.stress(world, remote) == 0 && !world.isChunkLoaded(remote), "Observation generated a remote chunk");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void appearanceKeepsIdentityProfessionAndLifecycleAge(TestContext context) {
        BlockPos anchor = SettlementFixture.prepare(context);
        var entity = new LiveResident(context.getWorld(), "resident-1", "Observer", Vec3d.ofBottomCenter(anchor));
        var uuid = entity.getUuid();
        var profession = entity.getVillagerData().getProfession();
        var clothes = new HashSet<>();
        var colors = new HashSet<Integer>();
        for (int i = 1; i <= 10; i++) {
            String id = "resident-" + i;
            LiveResidentAppearance.apply(entity, id, false);
            clothes.add(entity.getVillagerData().getType());
            colors.add(LiveResidentAppearance.color(id));
        }
        context.assertTrue(clothes.size() == 7 && colors.size() == 10, "Founders lost stable individual appearance");
        LiveResidentAppearance.apply(entity, "resident-3", true);
        var clothing = entity.getVillagerData().getType();
        context.assertTrue(entity.isBaby(), "Biological child was displayed as an adult");
        entity.setBreedingAge(-1);
        LiveResidentAppearance.apply(entity, "resident-3", true);
        context.assertTrue(entity.getBreedingAge() <= -1200, "Vanilla growth timer escaped colony age ownership");
        LiveResidentAppearance.apply(entity, "resident-3", false);
        context.assertTrue(!entity.isBaby() && entity.getVillagerData().getType() == clothing, "Maturity changed individual clothing");
        context.assertTrue(entity.getUuid().equals(uuid) && entity.getVillagerData().getProfession() == profession,
                "Visual update changed entity identity or assigned a profession");
        entity.discard();
        context.complete();
    }
}
