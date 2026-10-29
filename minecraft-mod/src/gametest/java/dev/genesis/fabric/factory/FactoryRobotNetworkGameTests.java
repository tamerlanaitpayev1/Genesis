package dev.genesis.fabric.factory;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class FactoryRobotNetworkGameTests implements FabricGameTest {
    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void fullOrUnsuppliedRequestersDoNotStarveBufferRequests(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos port=origin(context),generator=port.south(),provider=port.north(2),requester=port.east(2),buffer=port.west(2);
        try {
            machine(world,port,"roboport");machine(world,generator,"factory_generator");machine(world,provider,"provider_chest");machine(world,requester,"requester_chest");machine(world,buffer,"buffer_chest");
            var owner=snapshot(world,port);owner.items.set(18,new ItemStack(FactoryContent.ITEMS.get("logistic_robot")));restore(world,port,owner);
            var power=snapshot(world,generator);power.energy=1000;restore(world,generator,power);supply(world,provider,8);request(world,requester,8,0);request(world,buffer,4,0);
            var full=snapshot(world,requester);for(int slot=0;slot<27;slot++)full.items.set(slot,new ItemStack(Items.STONE,64));restore(world,requester,full);
            try(var session=FactorySession.open(world,path(context,"starvation"))) {
                track(session,port,requester,provider,buffer);flight(session,port);
                context.assertTrue(total(world,buffer)==4 && total(world,provider)==4 && snapshot(world,generator).energy==900,
                        "Full requester monopolized dispatch while a buffer had paid available supply");
                session.configure(requester,node->{node.items.clear();node.filter="minecraft:diamond";node.data.remove("ports");});
                session.configure(buffer,node->node.data.getAsJsonObject("ports").getAsJsonObject("request").addProperty("minecraft:iron_ingot",8));
                flight(session,port);
                context.assertTrue(total(world,buffer)==8 && total(world,provider)==0 && snapshot(world,generator).energy==800,
                        "Unsupplied requester prevented a lower priority request or charged an empty dispatch");
            }context.complete();
        }finally{clear(world,port,generator,provider,requester,buffer);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void robotPicksTheExactComponentStackThatFitsTheDestination(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos port=origin(context),generator=port.south(),provider=port.north(2),requester=port.east(2);
        try {
            machine(world,port,"roboport");machine(world,generator,"factory_generator");machine(world,provider,"provider_chest");machine(world,requester,"requester_chest");
            var owner=snapshot(world,port);owner.items.set(18,new ItemStack(FactoryContent.ITEMS.get("logistic_robot")));restore(world,port,owner);
            var power=snapshot(world,generator);power.energy=1000;restore(world,generator,power);
            var first=new ItemStack(Items.IRON_INGOT,4);first.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Cannot merge"));
            var fitting=new ItemStack(Items.IRON_INGOT,4);fitting.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Destination component"));
            var supply=snapshot(world,provider);supply.items.set(0,first.copy());supply.items.set(1,fitting.copy());restore(world,provider,supply);
            var target=snapshot(world,requester);target.filter="minecraft:iron_ingot";
            for(int slot=0;slot<27;slot++)target.items.set(slot,new ItemStack(Items.STONE,64));target.items.set(26,fitting.copyWithCount(60));restore(world,requester,target);
            try(var session=FactorySession.open(world,path(context,"exact-components"))) {
                track(session,port,provider,requester);for(int i=0;i<6 && snapshot(world,port).items.get(0).isEmpty();i++)process(session,port);
                context.assertTrue(ItemStack.areEqual(snapshot(world,port).items.get(0),fitting) && ItemStack.areEqual(snapshot(world,provider).items.get(0),first)
                        && snapshot(world,provider).items.get(1).isEmpty() && snapshot(world,generator).energy==900,"Robot reserved a different component stack from the capacity preflight");
                session.configure(port,node->node.readyAt=0);process(session,port);
                context.assertTrue(snapshot(world,port).items.get(0).isEmpty() && snapshot(world,requester).items.get(26).getCount()==64
                        && ItemStack.areItemsAndComponentsEqual(snapshot(world,requester).items.get(26),fitting)
                        && ItemStack.areEqual(snapshot(world,provider).items.get(0),first) && snapshot(world,generator).energy==900,"Component-aware delivery stalled, changed cargo or charged twice");
            }context.complete();
        }finally{clear(world,port,generator,provider,requester);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void chestRolesHonorProviderPriorityRequestCapsAndBufferReserves(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos port=origin(context),generator=port.south(),active=port.north(2),passive=port.west(2),storage=port.east(2),buffer=port.north(4),requester=port.south(3);
        try {
            machine(world,port,"roboport");machine(world,generator,"factory_generator");machine(world,active,"active_provider_chest");machine(world,passive,"provider_chest");machine(world,storage,"storage_chest");machine(world,buffer,"buffer_chest");machine(world,requester,"requester_chest");
            var owner=snapshot(world,port);owner.items.set(18,new ItemStack(FactoryContent.ITEMS.get("logistic_robot")));restore(world,port,owner);
            var power=snapshot(world,generator);power.energy=1000;restore(world,generator,power);
            supply(world,active,2);supply(world,passive,4);supply(world,storage,8);supply(world,buffer,8);request(world,requester,5,0);request(world,buffer,8,3);
            try(var session=FactorySession.open(world,path(context,"roles"))) {
                track(session,port,passive,buffer,storage,requester,active);
                flight(session,port);context.assertTrue(total(world,active)==0 && total(world,passive)==4 && total(world,requester)==2,"Passive/storage cargo bypassed active-provider priority");
                flight(session,port);context.assertTrue(total(world,passive)==1 && total(world,requester)==5 && total(world,storage)==8 && total(world,buffer)==8,"Requester quota or passive-provider priority was ignored");
                for(int i=0;i<3;i++)process(session,port);
                context.assertTrue(snapshot(world,generator).energy==800 && total(world,requester)==5,"Satisfied requester started another paid dispatch");
                session.configure(requester,node->{node.items.clear();node.data.getAsJsonObject("ports").getAsJsonObject("request").addProperty("minecraft:iron_ingot",20);});
                session.configure(passive,node->node.items.clear());flight(session,port);
                context.assertTrue(total(world,storage)==0 && total(world,buffer)==8 && total(world,requester)==8,"Buffer was drained before storage");
                flight(session,port);context.assertTrue(total(world,buffer)==3 && total(world,requester)==13 && snapshot(world,generator).energy==600,"Buffer reserve or exact dispatch payment was bypassed");
            }context.complete();
        }finally{clear(world,port,generator,active,passive,storage,buffer,requester);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void activeProvidersUseStorageOverflowAndBuffersCannotRefillEachOtherForFree(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos port=origin(context),generator=port.south(),active=port.north(2),storage=port.east(2),first=port.west(2),second=port.north(4);
        FactorySession session=null;
        try {
            machine(world,port,"roboport");machine(world,generator,"factory_generator");machine(world,active,"active_provider_chest");machine(world,storage,"storage_chest");machine(world,first,"buffer_chest");machine(world,second,"buffer_chest");
            var owner=snapshot(world,port);owner.items.set(18,new ItemStack(FactoryContent.ITEMS.get("logistic_robot")));restore(world,port,owner);
            var power=snapshot(world,generator);power.energy=1000;restore(world,generator,power);supply(world,active,8);request(world,first,3,0);
            Path path=path(context,"overflow");session=FactorySession.open(world,path);track(session,port,active,storage,first,second);
            flight(session,port);context.assertTrue(total(world,first)==3 && total(world,active)==5 && total(world,storage)==0,"Storage overflow took priority over a real buffer request");
            flight(session,port);context.assertTrue(total(world,active)==0 && total(world,storage)==5 && snapshot(world,generator).energy==800,"Unfiltered storage did not receive active-provider overflow exactly once");
            session.close();session=FactorySession.open(world,path);track(session,port,active,storage,first,second);request(world,second,8,0);flight(session,port);
            for(int i=0;i<4;i++)process(session,port);
            context.assertTrue(total(world,first)==3 && total(world,second)==5 && total(world,storage)==0 && snapshot(world,generator).energy==700,"Buffers recursively refilled one another or repeated an overflow payment after reload");context.complete();
        }finally{if(session!=null)session.close();clear(world,port,generator,active,storage,first,second);}
    }
    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void linkedRoboportsCarryExactCargoAcrossReloadAndWaitWhenRelayOrDestinationIsUnavailable(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos port=origin(context),relay=port.up(32),far=port.up(64),provider=port.north(2),requester=far.east(8),generator=port.south();
        FactorySession session=null;
        try {
            for(var position:List.of(port,relay,far))machine(world,position,"roboport");
            machine(world,provider,"provider_chest");machine(world,requester,"requester_chest");machine(world,generator,"factory_generator");
            var cargo=new ItemStack(Items.IRON_INGOT,8);cargo.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Network consignment"));
            var source=snapshot(world,provider);source.items.set(0,cargo.copy());restore(world,provider,source);
            var robot=snapshot(world,port);robot.items.set(18,new ItemStack(FactoryContent.ITEMS.get("logistic_robot")));restore(world,port,robot);
            var receiver=snapshot(world,requester);receiver.filter="minecraft:iron_ingot";restore(world,requester,receiver);
            var energy=snapshot(world,generator);energy.energy=1000;restore(world,generator,energy);
            Path path=path(context,"route");session=FactorySession.open(world,path);track(session,port,relay,far,provider,requester);
            for(int i=0;i<4 && snapshot(world,port).items.get(0).isEmpty();i++)process(session,port);
            context.assertTrue(snapshot(world,provider).items.get(0).isEmpty() && ItemStack.areEqual(snapshot(world,port).items.get(0),cargo)
                    && snapshot(world,port).readyAt>=world.getTime()+700 && snapshot(world,generator).energy==900,"Extended route failed to reserve real cargo, route time or its energy payment");
            session.close();session=FactorySession.open(world,path);track(session,port,relay,far,provider,requester);
            session.configure(port,node->node.readyAt=0);clear(world,relay);process(session,port);
            context.assertTrue(ItemStack.areEqual(snapshot(world,port).items.get(0),cargo) && snapshot(world,requester).items.get(0).isEmpty(),"Disconnected relay teleported or lost the reserved cargo");
            machine(world,relay,"roboport");session.configure(requester,node->{for(int slot=0;slot<27;slot++)node.items.set(slot,new ItemStack(Items.STONE,64));});process(session,port);
            context.assertTrue(ItemStack.areEqual(snapshot(world,port).items.get(0),cargo) && snapshot(world,generator).energy==900,"Full requester consumed cargo or charged a second dispatch");
            session.configure(requester,node->node.items.set(0,ItemStack.EMPTY));process(session,port);
            context.assertTrue(snapshot(world,port).items.get(0).isEmpty() && ItemStack.areEqual(snapshot(world,requester).items.get(0),cargo)
                    && snapshot(world,generator).energy==900,"Restored network lost components or duplicated payment");
            session.close();session=FactorySession.open(world,path);track(session,port,relay,far,provider,requester);process(session,port);
            context.assertTrue(snapshot(world,requester).items.get(0).getCount()==8 && snapshot(world,generator).energy==900,"Reload duplicated a completed remote delivery");context.complete();
        }finally{if(session!=null)session.close();clear(world,port,relay,far,provider,requester,generator);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void networkDiscoveryIsIncrementalBoundedAndDoesNotPersistIdleScans(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos port=origin(context);var positions=new ArrayList<BlockPos>();
        try {
            machine(world,port,"roboport");positions.add(port);
            try(var session=FactorySession.open(world,path(context,"budget"))) {
                session.track(port);for(int i=0;i<80;i++)session.track(port.add(1000+i,0,1000));
                String before=snapshot(world,port).encode(world.getRegistryManager());
                var runtime=runtime();var first=session.new Batch(runtime);var partial=FactoryRobotNetwork.resolve(first,port);first.commit();
                context.assertTrue(partial==null && runtime.budget().used().getOrDefault(TickBudget.Kind.SCAN_CELL,0)==64
                        && snapshot(world,port).encode(world.getRegistryManager()).equals(before),"Partial network discovery exceeded64 reads or persisted observational work");
                var second=session.new Batch(runtime());var complete=FactoryRobotNetwork.resolve(second,port);second.commit();
                context.assertTrue(complete!=null && complete.model().ports().size()==1 && snapshot(world,port).encode(world.getRegistryManager()).equals(before),"Bounded discovery did not resume without changing resources");
            }
            // One dense component must not silently truncate itself to the first32 ports.
            try(var session=FactorySession.open(world,path(context,"oversized"))) {
                session.track(port);
                for(int i=1;i<33;i++){BlockPos candidate=port.add(i%6,1+i/6,0);machine(world,candidate,"roboport");positions.add(candidate);session.track(candidate);}
                var batch=session.new Batch(runtime());context.assertTrue(FactoryRobotNetwork.resolve(batch,port)==null,"Oversized network was accepted as a truncated component");batch.commit();
            }context.complete();
        }finally{clear(world,positions.toArray(BlockPos[]::new));}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void unloadedNetworkCandidatesNeverCreateChunkTicketsOrConsumeCargo(TestContext context)throws Exception {
        var world=context.getWorld();int chunkX=76000,chunkZ=76000;world.getChunk(chunkX,chunkZ);
        while(world.isChunkLoaded(chunkX+1,chunkZ) && chunkX<76016)chunkX++;
        BlockPos port=new BlockPos(chunkX*16+13,world.getBottomY()+8,chunkZ*16+8),unloaded=port.east(3);
        try {
            context.assertTrue(!world.isChunkLoaded(unloaded),"Unloaded network fixture is already loaded");machine(world,port,"roboport");
            var state=snapshot(world,port);state.items.set(0,new ItemStack(Items.IRON_INGOT,8));restore(world,port,state);
            try(var session=FactorySession.open(world,path(context,"unloaded"))) {
                session.track(port);session.track(unloaded);var batch=session.new Batch(runtime());var network=FactoryRobotNetwork.resolve(batch,port);batch.commit();
                context.assertTrue(network!=null && network.model().ports().size()==1 && !world.isChunkLoaded(unloaded)
                        && snapshot(world,port).items.get(0).getCount()==8,"Network discovery loaded an unknown candidate or consumed cargo");
            }context.complete();
        }finally{clear(world,port);}
    }

    private static BlockPos origin(TestContext context){return context.getAbsolutePos(new BlockPos(24,2,24));}
    private static void machine(ServerWorld world,BlockPos pos,String kind){world.setBlockState(pos,FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING,Direction.EAST),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}
    private static FactoryNodeState snapshot(ServerWorld world,BlockPos pos){return ((FactoryNodeEntity)world.getBlockEntity(pos)).snapshot();}
    private static void restore(ServerWorld world,BlockPos pos,FactoryNodeState state){((FactoryNodeEntity)world.getBlockEntity(pos)).restore(state);}
    private static PerformanceRuntime runtime(){var runtime=new PerformanceRuntime(PerformanceConfig.balanced());runtime.beginTick(1);return runtime;}
    private static void process(FactorySession session,BlockPos pos)throws IOException{var batch=session.new Batch(runtime());FactoryLogistics.process(batch,pos);batch.commit();}
    private static void track(FactorySession session,BlockPos...positions){for(var pos:positions)session.track(pos);}
    private static void supply(ServerWorld world,BlockPos pos,int count){var node=snapshot(world,pos);node.items.set(0,new ItemStack(Items.IRON_INGOT,count));restore(world,pos,node);}
    private static void request(ServerWorld world,BlockPos pos,int amount,int reserve){var node=snapshot(world,pos);node.filter="minecraft:iron_ingot";var ports=FactoryPorts.defaults();ports.getAsJsonObject("request").addProperty("minecraft:iron_ingot",amount);ports.getAsJsonObject("reserve").addProperty("minecraft:iron_ingot",reserve);node.data.add("ports",ports);restore(world,pos,node);}
    private static int total(ServerWorld world,BlockPos pos){return snapshot(world,pos).items.stream().mapToInt(ItemStack::getCount).sum();}
    private static void flight(FactorySession session,BlockPos port)throws IOException{for(int i=0;i<8;i++){process(session,port);var batch=session.new Batch(null);if(batch.node(port).job.startsWith("logistics/deliver/")){session.configure(port,node->node.readyAt=0);process(session,port);return;}}throw new AssertionError("No paid robot flight was dispatched");}
    private static Path path(TestContext context,String name){return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory-tests/network-"+name+"-"+UUID.randomUUID()+".json");}
    private static void clear(ServerWorld world,BlockPos...positions){for(var pos:positions){if(world.getBlockEntity(pos) instanceof Inventory inventory)inventory.clear();world.setBlockState(pos,Blocks.AIR.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}}
}
