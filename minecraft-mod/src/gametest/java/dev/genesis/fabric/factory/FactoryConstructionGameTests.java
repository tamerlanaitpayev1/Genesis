package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.RespawnAnchorBlock;
import net.minecraft.block.enums.SlabType;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

public final class FactoryConstructionGameTests implements FabricGameTest {
    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void compositeSolidStatesPayAndReturnEveryPlacementItemAndDoNotCopyAnchorCharge(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),generator=builder.south(),source=builder.west(3),target=builder.east(3),legacy=builder.east().north();
        try {
            builder(world,builder);energy(world,generator,1000);clear(world,target);
            var doubleSlab=Blocks.STONE_SLAB.getDefaultState().with(SlabBlock.TYPE,SlabType.DOUBLE);world.setBlockState(source,doubleSlab);
            try(var session=FactorySession.open(world,path(context,"composite"))) {
                FactoryConstruction.capture(session,world,builder,source,source);FactoryConstruction.place(session,world,builder,target,0);
                session.configure(builder,node->node.items.set(0,new ItemStack(Items.STONE_SLAB)));process(session,builder);
                context.assertTrue(world.getBlockState(target).isAir() && snapshot(world,builder).items.get(0).getCount()==1
                        && snapshot(world,generator).energy==1000,"One slab created a double slab");
                session.configure(builder,node->node.items.set(0,new ItemStack(Items.STONE_SLAB,2)));process(session,builder);
                context.assertTrue(world.getBlockState(target).equals(doubleSlab) && snapshot(world,builder).items.get(0).isEmpty()
                        && snapshot(world,generator).energy==800,"Double slab did not consume both physical slabs");
                FactoryConstruction.mode(session,world,builder,"remove");process(session,builder);
                context.assertTrue(world.getBlockState(target).isAir() && snapshot(world,builder).items.get(9).isOf(Items.STONE_SLAB)
                        && snapshot(world,builder).items.get(9).getCount()==2 && snapshot(world,generator).energy==600,"Double slab removal lost a constituent slab");
                world.setBlockState(target,Blocks.STONE.getDefaultState());FactoryConstruction.mode(session,world,builder,"upgrade");
                session.configure(builder,node->node.items.set(0,new ItemStack(Items.STONE_SLAB,2)));process(session,builder);
                context.assertTrue(world.getBlockState(target).equals(doubleSlab) && snapshot(world,builder).items.get(0).isEmpty()
                        && snapshot(world,builder).items.get(9).getCount()==2 && snapshot(world,builder).items.get(10).isOf(Items.STONE)
                        && snapshot(world,generator).energy==400,"Composite upgrade did not pay both slabs and return the old block");
                var before=snapshot(world,builder);
                for(var unsupported:List.of(Blocks.TNT.getDefaultState(),Blocks.SAND.getDefaultState(),Blocks.ICE.getDefaultState(),
                        Blocks.REDSTONE_BLOCK.getDefaultState(),Blocks.RESPAWN_ANCHOR.getDefaultState().with(RespawnAnchorBlock.CHARGES,1))) {
                    world.setBlockState(source,unsupported,Block.NOTIFY_LISTENERS|Block.FORCE_STATE);
                    try{FactoryConstruction.capture(session,world,builder,source,source);throw new AssertionError("Active, charged or falling state was captured");}catch(IllegalArgumentException expected){ }
                }
                context.assertTrue(snapshot(world,builder).sameAs(before),"Rejected charged state changed its saved plan");
                clear(world,legacy);world.setBlockState(legacy.down(),Blocks.STONE.getDefaultState());
                session.configure(builder,node->{node.data.remove("blueprint");node.recipe="minecraft:tnt";node.cursor=0;node.items.set(0,new ItemStack(Items.TNT));});
                var batch=session.new Batch(runtime());FactoryUtilities.process(batch,builder);batch.commit();
                context.assertTrue(world.getBlockState(legacy).isAir() && snapshot(world,builder).items.get(0).isOf(Items.TNT)
                        && snapshot(world,generator).energy==400,"Legacy builder bypassed the inert construction whitelist");
            }context.complete();
        }finally{clear(world,builder,generator,source,target,legacy,legacy.down());}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void survivalBlueprintCommandsRequireNearbyBuildersAndBoundedAvailableSelection(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),source=builder.west(3),target=builder.east(3),copy=builder.north(2);
        var player=context.createMockPlayer(GameMode.SURVIVAL);player.setPosition(Vec3d.ofCenter(builder.up()));
        try {
            builder(world,builder);builder(world,copy);world.setBlockState(source,Blocks.STONE.getDefaultState());clear(world,target);
            var dispatcher=world.getServer().getCommandManager().getDispatcher();var commandSource=player.getCommandSource().withLevel(0);
            context.assertTrue(dispatcher.execute("factory blueprint capture "+xyz(builder)+" "+xyz(source)+" "+xyz(source),commandSource)==1
                    && snapshot(world,builder).data.has("blueprint"),"Survival player could not capture a nearby blueprint without operator permission");
            context.assertTrue(dispatcher.execute("factory blueprint place "+xyz(builder)+" "+xyz(target)+" 1",commandSource)==1
                    && dispatcher.execute("factory blueprint copy "+xyz(builder)+" "+xyz(copy),commandSource)==1,"Survival placement/copy command failed");
            context.assertTrue(dispatcher.execute("factory blueprint export "+xyz(builder),commandSource)==0,"Portable export created a blueprint without a real item");
            player.setStackInHand(Hand.MAIN_HAND,item("blueprint",1));
            context.assertTrue(dispatcher.execute("factory blueprint export "+xyz(builder),commandSource)==1
                    && dispatcher.execute("factory blueprint import "+xyz(copy),commandSource)==1
                    && player.getMainHandStack().getCount()==1,"Survival portable commands did not preserve the real paid blueprint");
            var saved=snapshot(world,builder);player.setPosition(Vec3d.ofCenter(builder.east(20)));
            context.assertTrue(dispatcher.execute("factory blueprint mode "+xyz(builder)+" remove",player.getCommandSource().withLevel(0))==0
                    && snapshot(world,builder).sameAs(saved),"Distant player changed a builder");
            player.setPosition(Vec3d.ofCenter(builder.up()));BlockPos far=builder.east(17);world.setBlockState(far,Blocks.STONE.getDefaultState());
            context.assertTrue(dispatcher.execute("factory blueprint capture "+xyz(builder)+" "+xyz(far)+" "+xyz(far),player.getCommandSource().withLevel(0))==0
                    && snapshot(world,builder).sameAs(saved),"Survival capture exceeded the sixteen-block observation area");clear(world,far);
            context.complete();
        }finally{player.discard();clear(world,builder,source,target,copy);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void portableBlueprintPreservesItsItemComponentsButCarriesNoEconomicStateAndSurvivesReload(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),destination=builder.north(2),generator=destination.north(),source=builder.west(3),target=destination.east(3);FactorySession session=null;
        try {
            builder(world,builder);builder(world,destination);energy(world,generator,200);machine(world,source,"assembler");clear(world,target);
            var sourceState=snapshot(world,source);sourceState.energy=1234;sourceState.items.set(0,new ItemStack(Items.DIAMOND,11));sourceState.recipe="genesis:gear";restore(world,source,sourceState);
            Path path=path(context,"portable");session=FactorySession.open(world,path);FactoryConstruction.capture(session,world,builder,source,source);
            var blueprint=item("blueprint",1);blueprint.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Portable factory design"));
            NbtComponent.set(DataComponentTypes.CUSTOM_DATA,blueprint,data->data.putString("UnrelatedOwnerNote","Keep this component"));
            FactoryConstruction.exportToStack(world,builder,blueprint);
            String payload=blueprint.get(DataComponentTypes.CUSTOM_DATA).getNbt().getString(FactoryConstruction.ITEM_DATA);
            context.assertTrue(!payload.contains("origin") && !payload.contains("energy") && !payload.contains("identity") && !payload.contains("diamond")
                    && blueprint.get(DataComponentTypes.CUSTOM_DATA).getNbt().getString("UnrelatedOwnerNote").equals("Keep this component"),"Portable design copied stock/location/identity or discarded unrelated metadata");
            var reloaded=ItemStack.fromNbt(world.getRegistryManager(),blueprint.encode(world.getRegistryManager())).orElseThrow();
            context.assertTrue(ItemStack.areEqual(blueprint,reloaded),"Native item serialization changed the portable plan");
            FactoryConstruction.importFromStack(session,world,destination,reloaded);
            var imported=snapshot(world,destination);context.assertTrue(imported.data.getAsJsonObject("blueprint").get("mode").getAsString().equals("off")
                    && imported.items.get(0).isEmpty() && imported.energy==0,"Import started construction or copied economic state");
            var invalid=reloaded.copy();NbtComponent.set(DataComponentTypes.CUSTOM_DATA,invalid,data->data.putString(FactoryConstruction.ITEM_DATA,"{\"version\":1,\"cells\":[],\"energy\":999}"));
            try{FactoryConstruction.importFromStack(session,world,destination,invalid);throw new AssertionError("Invalid portable plan imported");}catch(IllegalArgumentException expected){ }
            context.assertTrue(snapshot(world,destination).sameAs(imported),"Rejected item changed its destination builder");
            session.close();session=FactorySession.open(world,path);
            session.configure(destination,node->{node.items.set(0,item("assembler",1));node.items.set(19,reloaded.copy());});
            FactoryConstruction.place(session,world,destination,target,0);process(session,destination);
            context.assertTrue(world.getBlockEntity(target) instanceof FactoryNodeEntity && snapshot(world,target).recipe.equals("genesis:gear") && snapshot(world,target).energy==0
                    && snapshot(world,target).items.stream().allMatch(ItemStack::isEmpty) && snapshot(world,destination).items.get(0).isEmpty()
                    && snapshot(world,destination).energy==0 && snapshot(world,generator).energy==0 && ItemStack.areEqual(snapshot(world,destination).items.get(19),reloaded),
                    "Portable item did not authorize one paid build or was consumed/duplicated");context.complete();
        }finally{if(session!=null)session.close();clear(world,builder,destination,generator,source,target);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void upgradesWaitForAnEmptyMachineAndReturnTheOldBlockExactlyOnceAcrossReload(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),generator=builder.south(),source=builder.west(3),target=builder.east(3);FactorySession session=null;
        try {
            builder(world,builder);energy(world,generator,1000);machine(world,source,"assembler");machine(world,target,"heat_exchanger");
            var originalIdentity=snapshot(world,target).identity;Path path=path(context,"upgrade");session=FactorySession.open(world,path);
            session.configure(builder,node->node.items.set(0,item("assembler",2)));FactoryConstruction.capture(session,world,builder,source,source);
            FactoryConstruction.place(session,world,builder,target,0);FactoryConstruction.mode(session,world,builder,"upgrade");
            session.configure(target,node->{node.items.set(0,new ItemStack(Items.IRON_INGOT));node.energy=1;node.job="busy";node.fluids.put("genesis:water",1);node.data.add("thermal",heat(1));});
            process(session,builder);context.assertTrue(snapshot(world,generator).energy==1000 && snapshot(world,builder).items.get(0).getCount()==2,"Upgrade consumed resources from a stocked machine");
            session.configure(target,node->{node.items.set(0,ItemStack.EMPTY);node.energy=0;node.job="";node.fluids.clear();});process(session,builder);
            context.assertTrue(FactoryContent.kind(world.getBlockState(target)).equals("heat_exchanger") && snapshot(world,generator).energy==1000,"Upgrade discarded stored heat");
            session.configure(target,node->node.data.add("thermal",heat(0)));
            session.configure(builder,node->{for(int slot=9;slot<18;slot++)node.items.set(slot,new ItemStack(Items.STONE,64));});process(session,builder);
            context.assertTrue(snapshot(world,target).identity.equals(originalIdentity) && snapshot(world,generator).energy==1000,"Full output discarded the old machine");
            session.configure(builder,node->node.items.set(9,ItemStack.EMPTY));process(session,builder);
            String upgraded=snapshot(world,target).identity;
            context.assertTrue(FactoryContent.kind(world.getBlockState(target)).equals("assembler") && !upgraded.equals(originalIdentity)
                    && snapshot(world,builder).items.get(0).getCount()==1 && snapshot(world,builder).items.get(9).isOf(FactoryContent.ITEMS.get("heat_exchanger"))
                    && snapshot(world,builder).items.get(9).getCount()==1 && snapshot(world,generator).energy==800,"Upgrade did not exchange exactly one machine and paid energy");
            session.close();session=FactorySession.open(world,path);session.configure(builder,node->node.readyAt=0);process(session,builder);
            context.assertTrue(snapshot(world,target).identity.equals(upgraded) && snapshot(world,builder).items.get(0).getCount()==1
                    && snapshot(world,builder).items.get(9).getCount()==1 && snapshot(world,generator).energy==800,"Reload repeated an already completed upgrade");context.complete();
        }finally{if(session!=null)session.close();clear(world,builder,generator,source,target);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void interruptedUpgradeRecoversTheNewMachineOldReturnAndPaymentWithoutDuplication(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),target=builder.east(3);FactorySession session=null;
        try {
            builder(world,builder);machine(world,target,"heat_pipe");Path path=path(context,"upgrade-recovery");session=FactorySession.open(world,path);
            session.configure(builder,node->{node.items.set(0,item("heat_exchanger",1));node.energy=200;});JsonObject global=session.snapshot();session.close();session=null;
            var before=snapshot(world,builder);var after=before.copy();after.items.set(0,ItemStack.EMPTY);after.items.set(9,item("heat_pipe",1));after.energy=0;
            var created=new FactoryNodeState();var cellBefore=FactoryCellCodec.encode(world,FactoryCellCodec.read(world,target));
            var cellAfter=FactoryCellCodec.encode(world,new FactoryCellCodec.Cell(FactoryContent.block("heat_exchanger").getDefaultState(),created));
            String cellKey=FactorySession.key("cell",target),nodeKey=FactorySession.key("node",builder);int[] writes={0};
            try {
                WorldTransactionStore.open(path).transact(global,List.of(new WorldTransactionStore.Change(cellKey,cellBefore,cellAfter),
                        new WorldTransactionStore.Change(nodeKey,before.encode(world.getRegistryManager()),after.encode(world.getRegistryManager()))),new WorldTransactionStore.WorldAccess(){
                    public String read(String key)throws IOException{return key.equals(cellKey)?FactoryCellCodec.encode(world,FactoryCellCodec.read(world,target)):snapshot(world,builder).encode(world.getRegistryManager());}
                    public void write(String key,String value)throws IOException{if(++writes[0]==2)throw new IOException("Injected after machine replacement");FactoryCellCodec.write(world,target,FactoryCellCodec.decode(world,value));}
                    public void flush(){ }
                });throw new AssertionError("Upgrade fault was not injected");
            }catch(IOException expected){context.assertTrue(writes[0]==2,"Upgrade failure preceded cell replacement");}
            session=FactorySession.open(world,path);context.assertTrue(!world.breakBlock(target,true) && session.recover(),"Pending upgrade was breakable or did not recover");
            session.close();session=FactorySession.open(world,path);session.recover();
            context.assertTrue(FactoryContent.kind(world.getBlockState(target)).equals("heat_exchanger") && snapshot(world,target).identity.equals(created.identity)
                    && snapshot(world,builder).items.get(0).isEmpty() && snapshot(world,builder).items.get(9).isOf(FactoryContent.ITEMS.get("heat_pipe"))
                    && snapshot(world,builder).items.get(9).getCount()==1 && snapshot(world,builder).energy==0,"Repeated recovery duplicated the old return or new machine/payment");context.complete();
        }finally{if(session!=null)session.close();clear(world,builder,target);}
    }
    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void machineBlueprintPaysOneBlockAndCopiesSettingsWithoutItsSourceInventory(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),generator=builder.south(),source=builder.west(3),target=builder.east(3);
        FactorySession session=null;
        try {
            builder(world,builder);energy(world,generator,1000);machine(world,source,"assembler");clear(world,target);
            var sourceState=snapshot(world,source);sourceState.recipe="genesis:gear";sourceState.filter="minecraft:iron_ingot";
            sourceState.conditionItem="minecraft:copper_ingot";sourceState.conditionBelow=12;sourceState.energy=1234;
            var ports=FactoryPorts.defaults();ports.addProperty("slots",12);ports.getAsJsonObject("reserve").addProperty("minecraft:iron_ingot",3);sourceState.data.add("ports",ports);
            sourceState.items.set(0,new ItemStack(Items.IRON_INGOT,17));sourceState.job="unrelated source work";sourceState.readyAt=123;restore(world,source,sourceState);
            Path path=path(context,"paid-copy");session=FactorySession.open(world,path);session.track(builder);
            session.configure(builder,node->node.items.set(0,item("assembler",2)));
            FactoryConstruction.capture(session,world,builder,source,source);FactoryConstruction.place(session,world,builder,target,1);process(session,builder);
            var placed=snapshot(world,target);
            context.assertTrue(world.getBlockState(target).get(FactoryNodeBlock.FACING)==Direction.SOUTH
                    && placed.recipe.equals("genesis:gear") && placed.filter.equals("minecraft:iron_ingot") && placed.conditionBelow==12
                    && !placed.identity.equals(sourceState.identity) && placed.items.stream().allMatch(ItemStack::isEmpty)
                    && placed.energy==0 && placed.fluids.isEmpty() && placed.job.isEmpty() && placed.data.size()==1
                    && placed.data.getAsJsonObject("ports").equals(ports),"Blueprint copied stock, old identity/work or lost rotated machine/port configuration");
            context.assertTrue(snapshot(world,builder).items.get(0).getCount()==1 && snapshot(world,generator).energy==800
                    && snapshot(world,source).sameAs(sourceState),"Blueprint did not pay exactly one real machine and energy or changed its source");
            String identity=placed.identity;session.close();session=FactorySession.open(world,path);session.track(builder);
            for(int i=0;i<3;i++){session.configure(builder,node->node.readyAt=0);process(session,builder);}
            context.assertTrue(snapshot(world,target).identity.equals(identity) && snapshot(world,builder).items.get(0).getCount()==1
                    && snapshot(world,generator).energy==800,"Reload rebuilt an occupied machine or charged again");context.complete();
        }finally{if(session!=null)session.close();clear(world,builder,generator,source,target);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void constructionWaitsForExactMaterialsPowerAndOccupiedTerrain(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),generator=builder.south(),source=builder.west(3),target=builder.east(3);
        try {
            builder(world,builder);energy(world,generator,0);world.setBlockState(source,Blocks.STONE.getDefaultState());clear(world,target);
            try(var session=FactorySession.open(world,path(context,"blocked"))) {
                session.track(builder);FactoryConstruction.capture(session,world,builder,source,source);FactoryConstruction.place(session,world,builder,target,0);
                var named=new ItemStack(Items.STONE,2);named.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Reserved building sample"));
                session.configure(builder,node->node.items.set(0,named.copy()));process(session,builder);
                context.assertTrue(world.getBlockState(target).isAir() && ItemStack.areEqual(snapshot(world,builder).items.get(0),named),"Unpaid or component-bearing construction input was consumed");
                session.configure(generator,node->node.energy=400);process(session,builder);
                context.assertTrue(world.getBlockState(target).isAir() && snapshot(world,generator).energy==400,"Named material authorized paid construction");
                session.configure(builder,node->node.items.set(1,new ItemStack(Items.STONE,2)));world.setBlockState(target,Blocks.IRON_BLOCK.getDefaultState());process(session,builder);
                context.assertTrue(world.getBlockState(target).isOf(Blocks.IRON_BLOCK) && snapshot(world,generator).energy==400,"Occupied terrain was overwritten or charged");
                clear(world,target);process(session,builder);
                context.assertTrue(world.getBlockState(target).isOf(Blocks.STONE) && snapshot(world,builder).items.get(1).getCount()==1
                        && ItemStack.areEqual(snapshot(world,builder).items.get(0),named) && snapshot(world,generator).energy==200,"Available ordinary material did not pay one construction step");
            }context.complete();
        }finally{clear(world,builder,generator,source,target);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void dismantlingWaitsForStockEnergyHeatAndOutputCapacityThenReturnsOneMachine(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),generator=builder.south(),target=builder.east(3);
        try {
            builder(world,builder);energy(world,generator,1000);machine(world,target,"heat_exchanger");
            try(var session=FactorySession.open(world,path(context,"dismantle"))) {
                session.track(builder);FactoryConstruction.capture(session,world,builder,target,target);FactoryConstruction.mode(session,world,builder,"remove");
                session.configure(target,node->{node.items.set(0,new ItemStack(Items.IRON_INGOT));node.energy=1;node.data.add("thermal",heat(1));});
                process(session,builder);context.assertTrue(snapshot(world,generator).energy==1000,"Stocked machine was dismantled");
                session.configure(target,node->{node.items.set(0,ItemStack.EMPTY);node.energy=0;});process(session,builder);
                context.assertTrue(snapshot(world,generator).energy==1000 && FactoryThermal.storedHeat(snapshot(world,target))==1,"A charged heat buffer was dismantled");
                session.configure(target,node->node.data.add("thermal",heat(0)));
                session.configure(builder,node->{for(int slot=9;slot<18;slot++)node.items.set(slot,new ItemStack(Items.STONE,64));});process(session,builder);
                context.assertTrue(world.getBlockEntity(target) instanceof FactoryNodeEntity && snapshot(world,generator).energy==1000,"Full output lost a returned machine");
                session.configure(builder,node->node.items.set(9,ItemStack.EMPTY));process(session,builder);
                context.assertTrue(world.getBlockState(target).isAir() && snapshot(world,builder).items.get(9).isOf(FactoryContent.ITEMS.get("heat_exchanger"))
                        && snapshot(world,builder).items.get(9).getCount()==1 && snapshot(world,generator).energy==800,"Dismantling did not return exactly one paid machine");
                session.configure(builder,node->node.readyAt=0);process(session,builder);
                context.assertTrue(snapshot(world,builder).items.get(9).getCount()==1 && snapshot(world,generator).energy==800,"Repeated dismantling duplicated a machine");
            }context.complete();
        }finally{clear(world,builder,generator,target);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void repairPaysRealPacksAndPowerUntilADisabledMachineWorksAgainAcrossReload(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),generator=builder.south(),target=builder.east(3);FactorySession session=null;
        try {
            builder(world,builder);energy(world,generator,1200);machine(world,target,"assembler");Path path=path(context,"repair");
            session=FactorySession.open(world,path);session.track(builder);session.configure(target,node->FactoryDefense.damage(node,100));
            session.configure(builder,node->node.items.set(0,item("repair_pack",6)));
            FactoryConstruction.capture(session,world,builder,target,target);FactoryConstruction.mode(session,world,builder,"repair");
            for(int step=1;step<=5;step++) {
                session.configure(builder,node->node.readyAt=0);process(session,builder);
                context.assertTrue(FactoryDefense.damage(snapshot(world,target))==100-step*20 && snapshot(world,builder).items.get(0).getCount()==6-step
                        && snapshot(world,generator).energy==1200-step*200,"Repair did not pay exactly one pack and power for real damage");
                if(step==3){session.close();session=FactorySession.open(world,path);session.track(builder);}
            }
            session.configure(builder,node->node.readyAt=0);process(session,builder);
            context.assertTrue(FactoryDefense.operational(snapshot(world,target)) && snapshot(world,builder).items.get(0).getCount()==1
                    && snapshot(world,generator).energy==200,"Healthy machine consumed extra repair packs");context.complete();
        }finally{if(session!=null)session.close();clear(world,builder,generator,target);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void interruptedCellCreationRecoversItsJournaledIdentityAndMaterialExactlyOnce(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),target=builder.east(3);FactorySession session=null;
        try {
            builder(world,builder);clear(world,target);Path path=path(context,"cell-recovery");session=FactorySession.open(world,path);
            session.configure(builder,node->{node.items.set(0,item("assembler",1));node.energy=200;});JsonObject global=session.snapshot();session.close();session=null;
            var before=snapshot(world,builder);var after=before.copy();after.items.set(0,ItemStack.EMPTY);after.energy=0;
            var created=new FactoryNodeState();created.recipe="genesis:gear";
            var cellBefore=FactoryCellCodec.encode(world,FactoryCellCodec.read(world,target));
            var cellAfter=FactoryCellCodec.encode(world,new FactoryCellCodec.Cell(FactoryContent.block("assembler").getDefaultState(),created));
            String cellKey=FactorySession.key("cell",target),nodeKey=FactorySession.key("node",builder);
            var store=WorldTransactionStore.open(path);int[] writes={0};
            try {
                store.transact(global,List.of(new WorldTransactionStore.Change(cellKey,cellBefore,cellAfter),
                        new WorldTransactionStore.Change(nodeKey,before.encode(world.getRegistryManager()),after.encode(world.getRegistryManager()))),new WorldTransactionStore.WorldAccess(){
                    public String read(String key)throws IOException{return key.equals(cellKey)?FactoryCellCodec.encode(world,FactoryCellCodec.read(world,target)):snapshot(world,builder).encode(world.getRegistryManager());}
                    public void write(String key,String value)throws IOException{if(++writes[0]==2)throw new IOException("Injected after cell creation");FactoryCellCodec.write(world,target,FactoryCellCodec.decode(world,value));}
                    public void flush(){ }
                });throw new AssertionError("Fault was not injected");
            }catch(IOException expected){context.assertTrue(writes[0]==2,"Failure did not occur after the new cell was created");}
            context.assertTrue(snapshot(world,target).identity.equals(created.identity),"Constructor leaked a random intermediate identity into the world");
            session=FactorySession.open(world,path);
            context.assertTrue(!world.breakBlock(target,true) && session.recover(),"Pending machine could be broken or its cell failed recovery");session.close();session=FactorySession.open(world,path);session.recover();
            context.assertTrue(snapshot(world,target).identity.equals(created.identity) && snapshot(world,builder).items.get(0).isEmpty()
                    && snapshot(world,builder).energy==0,"Repeated recovery duplicated machine material or its payment");context.complete();
        }finally{if(session!=null)session.close();clear(world,builder,target);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void blueprintRejectsInvalidCoordinatesPropertiesSchemaAndUnsupportedInventories(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos builder=origin(context),source=builder.west(3);
        try {
            builder(world,builder);world.setBlockState(source,Blocks.STONE.getDefaultState());
            try(var session=FactorySession.open(world,path(context,"validation"))) {
                FactoryConstruction.capture(session,world,builder,source,source);var valid=snapshot(world,builder).data.getAsJsonObject("blueprint");
                var bad=valid.deepCopy();bad.addProperty("turns","1");rejected(bad);
                bad=valid.deepCopy();bad.getAsJsonArray("cells").get(0).getAsJsonObject().addProperty("x",17);rejected(bad);
                bad=valid.deepCopy();bad.getAsJsonArray("cells").get(0).getAsJsonObject().getAsJsonObject("properties").addProperty("facing","invalid");rejected(bad);
                bad=valid.deepCopy();bad.addProperty("inventory","copy everything");rejected(bad);
                world.setBlockState(source,Blocks.BARREL.getDefaultState());
                try{FactoryConstruction.capture(session,world,builder,source,source);throw new AssertionError("Foreign inventory was captured");}catch(IllegalArgumentException expected){ }
                context.assertTrue(snapshot(world,builder).data.getAsJsonObject("blueprint").equals(valid),"Rejected capture overwrote the saved blueprint");
            }context.complete();
        }finally{clear(world,builder,source);}
    }

    private static void rejected(JsonObject data){try{FactoryConstruction.validate(data);throw new AssertionError("Malformed blueprint accepted");}catch(IllegalArgumentException expected){}}
    private static JsonObject heat(int amount){var value=new JsonObject();value.addProperty("version",1);value.addProperty("heat",amount);value.addProperty("transferAt",0);value.addProperty("port",0);return value;}
    private static BlockPos origin(TestContext context){return context.getAbsolutePos(new BlockPos(24,2,24));}
    private static String xyz(BlockPos pos){return pos.getX()+" "+pos.getY()+" "+pos.getZ();}
    private static void machine(ServerWorld world,BlockPos pos,String kind){world.setBlockState(pos,FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING,Direction.EAST),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}
    private static void builder(ServerWorld world,BlockPos pos){machine(world,pos,"blueprint_builder");var state=snapshot(world,pos);state.items.set(18,item("construction_robot",1));state.items.set(19,item("blueprint",1));restore(world,pos,state);}
    private static void energy(ServerWorld world,BlockPos pos,int amount){machine(world,pos,"factory_generator");var state=snapshot(world,pos);state.energy=amount;restore(world,pos,state);}
    private static ItemStack item(String name,int count){return new ItemStack(FactoryContent.ITEMS.get(name),count);}
    private static FactoryNodeState snapshot(ServerWorld world,BlockPos pos){return ((FactoryNodeEntity)world.getBlockEntity(pos)).snapshot();}
    private static void restore(ServerWorld world,BlockPos pos,FactoryNodeState state){((FactoryNodeEntity)world.getBlockEntity(pos)).restore(state);}
    private static void process(FactorySession session,BlockPos builder)throws IOException{var runtime=new PerformanceRuntime(PerformanceConfig.balanced());runtime.beginTick(1);var batch=session.new Batch(runtime);FactoryConstruction.process(batch,builder);batch.commit();}
    private static PerformanceRuntime runtime(){var runtime=new PerformanceRuntime(PerformanceConfig.balanced());runtime.beginTick(1);return runtime;}
    private static Path path(TestContext context,String name){return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory-tests/construction-"+name+"-"+UUID.randomUUID()+".json");}
    private static void clear(ServerWorld world,BlockPos...positions){for(var pos:positions){if(world.getBlockEntity(pos) instanceof Inventory inventory)inventory.clear();world.setBlockState(pos,Blocks.AIR.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}}
}
