package dev.genesis.fabric.factory;

import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.industry.IndustrialRecipes;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Coupled pipeline on the actual server clock. Isolated controller budget; no forced job deadlines. */
public final class FactoryIntegrationGameTests implements FabricGameTest {
    @GameTest(templateName=EMPTY_STRUCTURE,batchId="genesis_factory_integration",tickLimit=1200)
    public void finiteOreBecomesGearThroughPaidHandsSmeltingAndAssemblyAcrossPauseAndReopen(TestContext c)throws Exception {
        var world=c.getWorld();var p=c.getAbsolutePos(new BlockPos(20,10,20));var positions=new ArrayList<BlockPos>();
        var shared=FactoryRuntime.session(world);boolean wasRunning=shared.isRunning();shared.pause(true);
        var path=world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest/pipeline-"+UUID.randomUUID()+".json");
        FactorySession[] session={FactorySession.open(world,path)};var runtime=new PerformanceRuntime(PerformanceConfig.low());boolean[] finished={false};String[] paused={null};
        String[] kinds={"electric_drill","fast_inserter","factory_furnace","fast_inserter","assembler","fast_inserter","assembler","fast_inserter","storage_chest"};
        for(int x=0;x<kinds.length;x++){
            var pos=p.east(x);world.setBlockState(pos,FactoryContent.block(kinds[x]).getDefaultState().with(FactoryNodeBlock.FACING,Direction.EAST),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);positions.add(pos);session[0].track(pos);
            if(x<8){var pole=pos.north();world.setBlockState(pole,FactoryContent.block("power_pole").getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);positions.add(pole);}
        }
        var power=p.north(2);world.setBlockState(power,FactoryContent.block("factory_generator").getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);positions.add(power);session[0].track(power);
        for(var ore:List.of(p.down(),p.down().west()))world.setBlockState(ore,Blocks.IRON_ORE.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);
        session[0].configure(power,n->n.items.set(18,new ItemStack(Items.COAL,2)));session[0].configure(p,n->n.filter="minecraft:iron_ore");
        session[0].configure(p.east(2),n->n.recipe="genesis:iron_smelting");session[0].configure(p.east(4),n->n.recipe="genesis:iron_plate");session[0].configure(p.east(6),n->n.recipe="genesis:gear");
        c.runAtEveryTick(()->{
            if(finished[0])return;
            try{
                long tick=c.getTick();
                if(tick==120){session[0].pause(true);paused[0]=snapshots(world,positions);}
                if(tick==150){c.assertTrue(paused[0].equals(snapshots(world,positions)),"Paused pipeline changed resources/jobs");session[0].pause(false);}
                if(tick==200){session[0].close();session[0]=FactorySession.open(world,path);for(int x=0;x<kinds.length;x++)session[0].track(p.east(x));session[0].track(power);}
                runtime.beginTick(tick);session[0].cycle(runtime);
                c.assertTrue(runtime.budget().used().get(TickBudget.Kind.MACHINE_OPERATION)<=4&&runtime.budget().used().get(TickBudget.Kind.STRUCTURE_NODE)<=64,"Pipeline exceeded low profile budget");
                int equivalents=(world.getBlockState(p.down()).isOf(Blocks.IRON_ORE)?1:0)+(world.getBlockState(p.down().west()).isOf(Blocks.IRON_ORE)?1:0);
                for(var pos:positions)for(var stack:((FactoryNodeEntity)world.getBlockEntity(pos)).snapshot().items){String id=Registries.ITEM.getId(stack.getItem()).toString();equivalents+=stack.getCount()*(id.equals("genesis:gear")?2:List.of("minecraft:raw_iron","minecraft:iron_ingot","genesis:iron_plate").contains(id)?1:0);}
                c.assertTrue(equivalents==2,"Pipeline lost or duplicated iron while crossing a machine/held cargo boundary: "+equivalents);
                var output=((FactoryNodeEntity)world.getBlockEntity(p.east(8))).snapshot();
                if(tick>210&&FactorySession.count(output.items,FactorySession.range(0,27),"genesis:gear")==1){
                    var generator=((FactoryNodeEntity)world.getBlockEntity(power)).snapshot();int remaining=FactorySession.count(generator.items,FactorySession.range(18,27),"minecraft:coal");
                    int generated=(2-remaining)*IndustrialRecipes.fuel("minecraft:coal").orElseThrow().energy();
                    int spent=800+70+2*FactoryCatalog.recipe("genesis:iron_smelting").orElseThrow().energy()+2*FactoryCatalog.recipe("genesis:iron_plate").orElseThrow().energy()+FactoryCatalog.recipe("genesis:gear").orElseThrow().energy();
                    c.assertTrue(generated-generator.energy==spent,"Combined pipeline energy accounting differs: generated="+generated+" remaining="+generator.energy+" expectedspent="+spent);
                    finished[0]=true;session[0].close();for(var pos:positions)world.setBlockState(pos,Blocks.AIR.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);shared.pause(!wasRunning);c.complete();
                }else if(tick>=1150)throw new AssertionError("Pipeline failed to finish on the real clock: "+session[0].status()+" "+snapshots(world,positions));
            }catch(Exception|AssertionError error){finished[0]=true;session[0].close();for(var pos:positions)world.setBlockState(pos,Blocks.AIR.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);try{shared.pause(!wasRunning);}catch(Exception cleanup){error.addSuppressed(cleanup);}throw new RuntimeException(error);}
        });
    }
    private static String snapshots(net.minecraft.server.world.ServerWorld world,List<BlockPos> positions){var result=new StringBuilder();for(var p:positions)result.append(((FactoryNodeEntity)world.getBlockEntity(p)).snapshot().encode(world.getRegistryManager()));return result.toString();}
}
