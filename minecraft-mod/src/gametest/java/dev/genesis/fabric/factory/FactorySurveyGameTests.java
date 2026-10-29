package dev.genesis.fabric.factory;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.industry.OilReservoirBlock;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.math.BlockPos;

public final class FactorySurveyGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void surveyCountsActualRemainingResourcesWithoutMiningOrRestoringPressure(TestContext context) {
        var world=context.getWorld();var origin=context.getAbsolutePos(new BlockPos(4,30,4));
        for(int x=-4;x<=4;x++)for(int z=-4;z<=4;z++)for(int y=0;y<9;y++)
            world.setBlockState(origin.add(x,-y,z),Blocks.AIR.getDefaultState(),Block.NOTIFY_ALL);
        world.setBlockState(origin,IndustryContent.OIL_RESERVOIR.getDefaultState().with(OilReservoirBlock.PRESSURE,3),Block.NOTIFY_ALL);
        world.setBlockState(origin.down(),IndustryContent.OIL_DEPOSIT.getDefaultState(),Block.NOTIFY_ALL);
        world.setBlockState(origin.down(2),Blocks.COAL_ORE.getDefaultState(),Block.NOTIFY_ALL);
        world.setBlockState(origin.down(3),Blocks.COAL_ORE.getDefaultState(),Block.NOTIFY_ALL);
        var scan=new FactorySurvey.Scan(origin);
        for(int step=0;step<23;step++)context.assertTrue(scan.step(world,null,32)<=32,"Survey exceeded per-step limit");
        context.assertTrue(scan.done()&&scan.visited()==729&&scan.unavailable()==0,"Survey did not visit exactly its bounded volume");
        context.assertTrue(scan.blocks().getOrDefault("minecraft:coal_ore",0)==2&&scan.oilUnits()==1750,"Survey did not count real ore and remaining pressure");
        context.assertTrue(world.getBlockState(origin).get(OilReservoirBlock.PRESSURE)==3&&world.getBlockState(origin.down(2)).isOf(Blocks.COAL_ORE),"Read-only survey modified resources");
        context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void surveyHonorsSharedBudgetAndResumesExactCursor(TestContext context) {
        var runtime=new PerformanceRuntime(new PerformanceConfig("custom",64,1,1,16,32));runtime.beginTick(1);
        for(int i=0;i<64;i++)runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL);
        var scan=new FactorySurvey.Scan(context.getAbsolutePos(new BlockPos(0,2,0)));
        context.assertTrue(scan.step(context.getWorld(),runtime,32)==0&&scan.visited()==0,"Exhausted shared budget advanced scan");
        runtime.beginTick(2);
        context.assertTrue(scan.step(context.getWorld(),runtime,32)==32&&scan.step(context.getWorld(),runtime,32)==32&&scan.step(context.getWorld(),runtime,32)==0&&scan.visited()==64,"Budget reset resumed incorrectly or allowed excess work");
        try {scan.step(context.getWorld(),runtime,33);throw new AssertionError("Accepted unbounded step");}catch(IllegalArgumentException expected) { }
        context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void surveyReportsUnknownChunksWithoutGeneratingThem(TestContext context) {
        var world=context.getWorld();var origin=new BlockPos(25000000,60,25000000);
        context.assertTrue(!world.isChunkLoaded(origin),"Fixture unexpectedly loaded");
        var scan=new FactorySurvey.Scan(origin);for(int step=0;step<23;step++)scan.step(world,null,32);
        context.assertTrue(scan.done()&&scan.unavailable()==729&&scan.blocks().isEmpty()&&scan.oilUnits()==0&&!world.isChunkLoaded(origin),"Survey generated unknown chunks or invented reserves");
        context.complete();
    }
}
