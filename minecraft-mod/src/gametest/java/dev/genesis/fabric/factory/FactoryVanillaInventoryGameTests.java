package dev.genesis.fabric.factory;

import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.*;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.ItemEntity;
import net.minecraft.inventory.DoubleInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

public final class FactoryVanillaInventoryGameTests implements FabricGameTest {
    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void itemConditionsUseActualHopperAndFurnaceInventorySizes(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos machine=origin(context),source=machine.west();
        try {
            machine(world,machine,"fast_inserter");
            try(var session=FactorySession.open(world,path(context,"conditions"))) {
                for(var block:List.of(Blocks.HOPPER,Blocks.FURNACE)) {
                    nativeBlock(world,source,block);var inventory=inventory(world,source);
                    var named=new ItemStack(Items.IRON_INGOT,3);named.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Observed components"));
                    inventory.setStack(inventory.size()-1,named);inventory.setStack(0,new ItemStack(Items.IRON_INGOT,2));
                    var batch=session.new Batch(runtime());var node=batch.node(machine);node.conditionItem="minecraft:iron_ingot";node.conditionBelow=6;
                    context.assertTrue(batch.condition(machine,node),"Condition ignored the final native slot or exceeded its inventory size");
                    node.conditionBelow=5;
                    context.assertTrue(!batch.condition(machine,node),"Condition failed to count the final native inventory slot");
                    context.assertTrue(FactorySession.count(batch.inventory(source),FactorySession.range(0,inventory.size()),"minecraft:iron_ingot")==2,
                            "Observation fix changed the ordinary-only recipe payment rule");batch.commit();
                    context.assertTrue(FactoryInspector.inspect(session,machine,runtime()).reason().equals("inventory_gate_closed"),
                            "Inspector did not agree with component-aware native inventory conditions");
                }
            }context.complete();
        }finally{clear(world,machine,source);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void poweredInserterUsesRealChestAndFiveSlotHopperWithPartialComponentPreservingTransfer(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos arm=origin(context),source=arm.west(),target=arm.east(),generator=arm.south();
        FactorySession session=null;
        try {
            machine(world,arm,"fast_inserter");machine(world,generator,"factory_generator");nativeBlock(world,source,Blocks.CHEST);nativeBlock(world,target,Blocks.HOPPER);
            var energy=node(world,generator).snapshot();energy.energy=1000;node(world,generator).restore(energy);
            var cargo=new ItemStack(Items.IRON_INGOT,10);cargo.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Original components"));inventory(world,source).setStack(0,cargo.copy());
            for(int slot=0;slot<4;slot++)inventory(world,target).setStack(slot,new ItemStack(Items.STONE,64));inventory(world,target).setStack(4,cargo.copyWithCount(62));
            Path path=path(context,"partial");session=FactorySession.open(world,path);var batch=session.new Batch(runtime());FactoryLogistics.process(batch,arm);batch.commit();
            context.assertTrue(node(world,arm).snapshot().items.get(0).getCount()==2 && inventory(world,target).getStack(4).getCount()==62
                    && inventory(world,source).getStack(0).getCount()==8 && node(world,generator).snapshot().energy==980,
                    "Inserter pickup did not retain its paid partial cargo in the real hand inventory");
            session.configure(arm,node->node.readyAt=0);batch=session.new Batch(runtime());FactoryLogistics.process(batch,arm);batch.commit();
            context.assertTrue(inventory(world,target).size()==5 && inventory(world,target).getStack(4).getCount()==64
                    && inventory(world,source).getStack(0).getCount()==8 && node(world,generator).snapshot().energy==980
                    && ItemStack.areItemsAndComponentsEqual(inventory(world,target).getStack(4),cargo),"Partial native transfer lost components, exceeded capacity or overcharged energy");
            session.close();session=FactorySession.open(world,path);batch=session.new Batch(runtime());FactoryLogistics.process(batch,arm);batch.commit();
            context.assertTrue(inventory(world,source).getStack(0).getCount()==8 && node(world,generator).snapshot().energy==980,"Full hopper or reload charged another unpaid transfer");context.complete();
        }finally{if(session!=null)session.close();clear(world,arm,source,target,generator);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void furnaceSidesRespectNativeFuelInputAndOutputAndResetWorkOnChangedIngredients(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos furnace=origin(context),top=furnace.up(),side=furnace.west(),below=furnace.down();
        try {
            nativeBlock(world,furnace,Blocks.FURNACE);nativeBlock(world,top,Blocks.CHEST);nativeBlock(world,side,Blocks.CHEST);nativeBlock(world,below,Blocks.CHEST);
            inventory(world,top).setStack(0,new ItemStack(Items.RAW_IRON,3));inventory(world,side).setStack(0,new ItemStack(Items.RAW_IRON,2));inventory(world,side).setStack(1,new ItemStack(Items.COAL,2));
            inventory(world,furnace).setStack(2,new ItemStack(Items.IRON_INGOT,2));
            var nbt=world.getBlockEntity(furnace).createNbtWithIdentifyingData(world.getRegistryManager());nbt.putShort("CookTime",(short)77);nbt.putString("CustomName","{\"text\":\"Persistent furnace\"}");world.getBlockEntity(furnace).read(nbt,world.getRegistryManager());
            try(var session=FactorySession.open(world,path(context,"furnace"))) {
                var batch=session.new Batch(runtime());
                context.assertTrue(batch.move(side,furnace,2,"minecraft:raw_iron")==0 && batch.move(side,furnace,2,"minecraft:coal")==2
                        && batch.move(top,furnace,3,"minecraft:raw_iron")==3 && batch.move(furnace,side,2,"minecraft:iron_ingot")==0
                        && batch.move(furnace,below,2,"minecraft:iron_ingot")==2,"Native furnace sided policy was bypassed");batch.commit();
                var saved=world.getBlockEntity(furnace).createNbtWithIdentifyingData(world.getRegistryManager());
                context.assertTrue(inventory(world,furnace).getStack(0).getCount()==3 && inventory(world,furnace).getStack(1).getCount()==2
                        && inventory(world,furnace).getStack(2).isEmpty() && inventory(world,below).getStack(0).getCount()==2
                        && saved.getShort("CookTime")==0 && saved.getString("CustomName").contains("Persistent furnace"),"Furnace transfer retained unrelated work progress or lost native metadata");
                inventory(world,furnace).setStack(1,ItemStack.EMPTY);inventory(world,side).setStack(2,new ItemStack(Items.BUCKET,5));
                batch=session.new Batch(runtime());context.assertTrue(batch.move(side,furnace,5,"minecraft:bucket")==1,
                        "Native furnace fuel slot accepted more than one empty bucket");batch.commit();
                context.assertTrue(inventory(world,furnace).getStack(1).isOf(Items.BUCKET) && inventory(world,furnace).getStack(1).getCount()==1
                        && inventory(world,side).getStack(2).getCount()==4,"Partial bucket transfer lost its uninserted remainder");
            }context.complete();
        }finally{clear(world,furnace,top,side,below);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void doubleChestUsesPhysicalHalvesAndFreezesItsNativeCombinedWrapper(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos first=origin(context),second=first.south(),source=first.west(2);
        try {
            nativeBlock(world,first,Blocks.CHEST);nativeBlock(world,second,Blocks.CHEST);nativeBlock(world,source,Blocks.HOPPER);
            for(int slot=0;slot<27;slot++)inventory(world,first).setStack(slot,new ItemStack(Items.STONE,64));inventory(world,source).setStack(0,new ItemStack(Items.IRON_INGOT,4));
            try(var session=FactorySession.open(world,path(context,"double"))) {
                var batch=session.new Batch(runtime());context.assertTrue(batch.previewMove(source,first,4,"")==0 && batch.move(source,second,4,"")==4,"Factory used the other chest half as hidden overflow");batch.commit();
                context.assertTrue(inventory(world,first).getStack(0).isOf(Items.STONE) && inventory(world,second).getStack(0).getCount()==4,"Physical chest halves were conflated");
            }
            var combined=new DoubleInventory(inventory(world,first),inventory(world,second));LiveInventoryProtection.bind(world,second,false);LiveInventoryProtection.setFrozen(world,second,true);
            var offered=new ItemStack(Items.IRON_INGOT,3);var remaining=HopperBlockEntity.transfer(inventory(world,source),combined,offered,Direction.UP);
            context.assertTrue(LiveInventoryProtection.isProtected(combined) && remaining.getCount()==3
                    && inventory(world,second).getStack(0).getCount()==4,"Native double-chest wrapper bypassed one half's pending protection");context.complete();
        }finally{LiveInventoryProtection.unbind(world,second);clear(world,first,second,source);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void shulkerPreservesItemAndContainerComponentsAndRejectsNestedShulkerBoxes(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos target=origin(context),source=target.west(2);
        try {
            nativeBlock(world,target,Blocks.BLUE_SHULKER_BOX);nativeBlock(world,source,Blocks.DROPPER);
            var diamond=new ItemStack(Items.DIAMOND,7);diamond.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Exact shulker cargo"));inventory(world,source).setStack(0,diamond.copy());inventory(world,source).setStack(1,new ItemStack(Items.RED_SHULKER_BOX));
            var nbt=world.getBlockEntity(target).createNbtWithIdentifyingData(world.getRegistryManager());nbt.putString("CustomName","{\"text\":\"Persistent box\"}");world.getBlockEntity(target).read(nbt,world.getRegistryManager());
            try(var session=FactorySession.open(world,path(context,"shulker"))) {
                var batch=session.new Batch(runtime());context.assertTrue(batch.move(source,target,7,"minecraft:diamond")==7
                        && batch.move(source,target,1,"minecraft:red_shulker_box")==0,"Shulker capacity/side policy accepted a nested box or rejected ordinary cargo");batch.commit();
                String encoded=FactoryVanillaInventory.encode(FactoryVanillaInventory.capture(world,target));
                var decoded=FactoryVanillaInventory.decode(world,target,encoded);
                context.assertTrue(ItemStack.areEqual(inventory(world,target).getStack(0),diamond) && inventory(world,source).getStack(1).isOf(Items.RED_SHULKER_BOX)
                        && decoded.nbt().contains("Persistent box") && FactoryVanillaInventory.encode(decoded).equals(encoded),"Shulker item or full native metadata changed in its journal round trip");
            }context.complete();
        }finally{clear(world,target,source);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void pendingNativeTransferFreezesFurnaceAndHopperAndRecoversExactNbtOnce(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos furnace=origin(context),hopper=furnace.down();FactorySession session=null;
        try {
            nativeBlock(world,furnace,Blocks.FURNACE);nativeBlock(world,hopper,Blocks.HOPPER);
            inventory(world,furnace).setStack(0,new ItemStack(Items.RAW_IRON,2));inventory(world,furnace).setStack(1,new ItemStack(Items.COAL,2));inventory(world,furnace).setStack(2,new ItemStack(Items.IRON_INGOT,3));
            Path path=path(context,"recovery");session=FactorySession.open(world,path);var global=session.snapshot();session.close();session=null;
            var from=FactoryVanillaInventory.capture(world,furnace);var to=FactoryVanillaInventory.capture(world,hopper);
            var fromItems=FactoryVanillaInventory.items(world,from);var toItems=FactoryVanillaInventory.items(world,to);toItems.set(0,fromItems.get(2).copy());fromItems.set(2,ItemStack.EMPTY);
            String fromBefore=FactoryVanillaInventory.encode(from),toBefore=FactoryVanillaInventory.encode(to);
            String fromAfter=FactoryVanillaInventory.encode(FactoryVanillaInventory.after(world,from,fromItems)),toAfter=FactoryVanillaInventory.encode(FactoryVanillaInventory.after(world,to,toItems));
            String first=FactorySession.key("container",furnace),second=FactorySession.key("container",hopper);int[] writes={0};
            try {
                WorldTransactionStore.open(path).transact(global,List.of(new WorldTransactionStore.Change(first,fromBefore,fromAfter),new WorldTransactionStore.Change(second,toBefore,toAfter)),new WorldTransactionStore.WorldAccess(){
                    public String read(String key){return FactoryVanillaInventory.encode(FactoryVanillaInventory.capture(world,FactorySession.position(key)));}
                    public void write(String key,String value)throws IOException{if(++writes[0]==2)throw new IOException("Injected native destination failure");FactoryVanillaInventory.write(world,FactorySession.position(key),FactoryVanillaInventory.decode(world,FactorySession.position(key),value));}
                    public void flush(){ }
                });throw new AssertionError("Native failure was not injected");
            }catch(IOException expected){context.assertTrue(writes[0]==2,"Failure did not follow the first native write");}
            session=FactorySession.open(world,path);String heldFurnace=FactoryVanillaInventory.encode(FactoryVanillaInventory.capture(world,furnace));String heldHopper=FactoryVanillaInventory.encode(FactoryVanillaInventory.capture(world,hopper));
            for(int i=0;i<5;i++){AbstractFurnaceBlockEntity.tick(world,furnace,world.getBlockState(furnace),(AbstractFurnaceBlockEntity)world.getBlockEntity(furnace));HopperBlockEntity.serverTick(world,hopper,world.getBlockState(hopper),(HopperBlockEntity)world.getBlockEntity(hopper));}
            var dropped=new ItemEntity(world,hopper.getX()+0.5,hopper.getY()+1,hopper.getZ()+0.5,new ItemStack(Items.DIAMOND));
            context.assertTrue(!HopperBlockEntity.extract(inventory(world,hopper),dropped) && dropped.getStack().getCount()==1
                    && FactoryVanillaInventory.encode(FactoryVanillaInventory.capture(world,furnace)).equals(heldFurnace)
                    && FactoryVanillaInventory.encode(FactoryVanillaInventory.capture(world,hopper)).equals(heldHopper),"Pending native endpoint processed fuel, changed cooldown or picked up an entity");dropped.discard();
            context.assertTrue(session.recover(),"Native inventory recovery did not finish");session.close();session=FactorySession.open(world,path);session.recover();
            context.assertTrue(FactoryVanillaInventory.encode(FactoryVanillaInventory.capture(world,furnace)).equals(fromAfter)
                    && FactoryVanillaInventory.encode(FactoryVanillaInventory.capture(world,hopper)).equals(toAfter),"Native WAL recovery lost full NBT or duplicated transferred output");context.complete();
        }finally{if(session!=null)session.close();clear(world,furnace,hopper);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void unopenedLootAndUnsupportedInventoriesAreNotTouchedAndFrozenDispensersDoNotFire(TestContext context)throws Exception {
        var world=context.getWorld();BlockPos chest=origin(context),foreign=chest.east(2),dispenser=chest.west(2),dropper=chest.north(2);
        try {
            nativeBlock(world,chest,Blocks.CHEST);nativeBlock(world,foreign,Blocks.BREWING_STAND);nativeBlock(world,dispenser,Blocks.DISPENSER);nativeBlock(world,dropper,Blocks.DROPPER);
            var loot=(LootableContainerBlockEntity)world.getBlockEntity(chest);loot.setLootTable(RegistryKey.of(RegistryKeys.LOOT_TABLE,Identifier.of("minecraft:chests/simple_dungeon")));loot.setLootTableSeed(42);
            String before=loot.createNbtWithIdentifyingData(world.getRegistryManager()).toString();
            try(var session=FactorySession.open(world,path(context,"whitelist"))) {
                var batch=session.new Batch(runtime());context.assertTrue(batch.inventory(chest)==null && batch.inventory(foreign)==null,"Adapter opened loot or accepted an unreviewed inventory");batch.commit();
                context.assertTrue(loot.createNbtWithIdentifyingData(world.getRegistryManager()).toString().equals(before),"Read-only discovery generated loot");
            }
            for(var pos:List.of(dispenser,dropper)) {
                inventory(world,pos).setStack(0,new ItemStack(Items.DIAMOND,2));LiveInventoryProtection.bind(world,pos,false);LiveInventoryProtection.setFrozen(world,pos,true);
                world.getBlockState(pos).scheduledTick(world,pos,world.getRandom());context.assertTrue(inventory(world,pos).getStack(0).getCount()==2,"Frozen dispenser/dropper consumed an item");
            }context.complete();
        }finally{LiveInventoryProtection.unbind(world,dispenser);LiveInventoryProtection.unbind(world,dropper);((LootableContainerBlockEntity)world.getBlockEntity(chest)).setLootTable(null);clear(world,chest,foreign,dispenser,dropper);}
    }

    private static BlockPos origin(TestContext context){return context.getAbsolutePos(new BlockPos(24,2,24));}
    private static void nativeBlock(ServerWorld world,BlockPos pos,Block block){world.setBlockState(pos,block.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}
    private static void machine(ServerWorld world,BlockPos pos,String kind){world.setBlockState(pos,FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING,Direction.EAST),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}
    private static FactoryNodeEntity node(ServerWorld world,BlockPos pos){return (FactoryNodeEntity)world.getBlockEntity(pos);}
    private static Inventory inventory(ServerWorld world,BlockPos pos){return (Inventory)world.getBlockEntity(pos);}
    private static PerformanceRuntime runtime(){var runtime=new PerformanceRuntime(PerformanceConfig.balanced());runtime.beginTick(1);return runtime;}
    private static Path path(TestContext context,String name){return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory-tests/vanilla-"+name+"-"+UUID.randomUUID()+".json");}
    private static void clear(ServerWorld world,BlockPos...positions){for(var pos:positions){if(world.getBlockEntity(pos) instanceof Inventory inventory)inventory.clear();world.setBlockState(pos,Blocks.AIR.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}}
}
