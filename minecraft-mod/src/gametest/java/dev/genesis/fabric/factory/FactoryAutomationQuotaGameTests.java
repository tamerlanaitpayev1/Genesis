package dev.genesis.fabric.factory;

import dev.genesis.fabric.live.LiveInventoryProtection;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.fabricmc.fabric.api.transfer.v1.item.InventoryStorage;
import net.fabricmc.fabric.api.transfer.v1.item.ItemVariant;
import net.fabricmc.fabric.api.transfer.v1.transaction.Transaction;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

public final class FactoryAutomationQuotaGameTests implements FabricGameTest {
    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void nativeBulkInsertionRespectsSharedRequestAndSlotLimitsWithoutTruncatingTheOffer(TestContext context) {
        var world=context.getWorld();BlockPos chest=origin(context),belt=chest.east(3);
        try {
            machine(world,chest,"requester_chest");machine(world,belt,"transport_belt");
            ItemStack sample=sample(64);var target=node(world,chest);var state=target.snapshot();state.items.set(0,sample.copyWithCount(60));
            state.data.add("ports",ports(2,70,0));target.restore(state);
            var remaining=HopperBlockEntity.transfer(null,target,sample.copy(),Direction.UP);
            context.assertTrue(remaining.getCount()==54 && ItemStack.areItemsAndComponentsEqual(remaining,sample)
                    && total(target)==70 && target.getStack(0).getCount()==64 && target.getStack(1).getCount()==6
                    && target.getStack(2).isEmpty(),"Native bulk merge exceeded its total request/slot limit or discarded the remainder");
            var lane=node(world,belt);state=lane.snapshot();state.data.add("ports",ports(27,3,0));lane.restore(state);
            remaining=HopperBlockEntity.transfer(null,lane,sample.copy(),null);
            context.assertTrue(remaining.getCount()==61 && total(lane)==3 && lane.getStack(6).getCount()==3
                    && lane.getStack(7).isEmpty() && ItemStack.areItemsAndComponentsEqual(lane.getStack(6),sample),
                    "Belt's eight-item cell cap bypassed its smaller shared request quota");
            remaining=HopperBlockEntity.transfer(null,lane,sample.copy(),null);
            context.assertTrue(remaining.getCount()==64 && total(lane)==3,"Satisfied native quota accepted another bulk stack");context.complete();
        }finally{clear(world,chest,belt);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void fabricBulkQuotaSeesAllCurrentSlotsAndNestedRollbackRestoresTheOriginalInventory(TestContext context) {
        var world=context.getWorld();BlockPos pos=origin(context);
        try {
            machine(world,pos,"storage_chest");var target=node(world,pos);ItemStack sample=sample(60);var state=target.snapshot();
            state.items.set(0,sample.copy());state.data.add("ports",ports(2,70,65));target.restore(state);
            var storage=InventoryStorage.of(target,Direction.UP);var variant=ItemVariant.of(sample);
            try(var outer=Transaction.openOuter()) {
                try(var nested=outer.openNested()) {
                    context.assertTrue(storage.insert(variant,999,nested)==10 && total(target)==70,
                            "Fabric insertion applied request independently per slot");nested.commit();
                }
                context.assertTrue(storage.insert(variant,999,outer)==0 && total(target)==70,"Nested committed overlay was not included in the request limit");
            }
            context.assertTrue(total(target)==60 && ItemStack.areEqual(target.getStack(0),sample) && target.getStack(1).isEmpty(),
                    "Outer abort did not restore exact stacks after nested insertion");
            try(var transaction=Transaction.openOuter()) {
                context.assertTrue(storage.insert(variant,999,transaction)==10,"Committed insertion did not use the restored quota");transaction.commit();
            }
            try(var transaction=Transaction.openOuter()) {
                context.assertTrue(storage.extract(variant,999,transaction)==5 && total(target)==65
                        && storage.extract(variant,999,transaction)==0,"Fabric bulk extraction crossed the shared reserve");
            }
            context.assertTrue(total(target)==70,"Aborted extraction lost reserved stock");
            try(var transaction=Transaction.openOuter()) {
                context.assertTrue(storage.extract(variant,999,transaction)==5,"Committed extraction ignored its restored reserve");transaction.commit();
            }
            context.assertTrue(total(target)==65 && ItemStack.areItemsAndComponentsEqual(target.getStack(0),sample),"Final reserve or components changed");
            try(var transaction=Transaction.openOuter()) {
                try{InventoryStorage.of(target,null).getSlot(0).extract(variant,-1,transaction);throw new AssertionError("Negative native maximum was silently accepted");}catch(IllegalArgumentException expected){ }
            }
            context.complete();
        }finally{clear(world,pos);}
    }

    @GameTest(templateName="genesis-gametest:settlement",tickLimit=100)
    public void cachedFabricSlotsHonorChangedQuotasLegacyStackRollbackAndPendingProtection(TestContext context) {
        var world=context.getWorld();BlockPos pos=origin(context);
        try {
            machine(world,pos,"transport_belt");var target=node(world,pos);ItemStack sample=sample(64);var state=target.snapshot();
            state.items.set(8,sample.copy());state.data.add("ports",ports(8,70,60));target.restore(state);
            var storage=InventoryStorage.of(target,null);var cached=storage.getSlot(8);var variant=ItemVariant.of(sample);
            try(var transaction=Transaction.openOuter()) {
                context.assertTrue(cached.extract(variant,64,transaction)==4 && target.getStack(8).getCount()==60,
                        "Legacy slot extraction bypassed the reserve or eight-item rollback handling");
            }
            context.assertTrue(ItemStack.areEqual(target.getStack(8),sample),"Legacy64 was truncated during transaction abort");
            state=target.snapshot();state.data.getAsJsonObject("ports").getAsJsonObject("reserve").addProperty("minecraft:iron_ingot",64);target.restore(state);
            try(var transaction=Transaction.openOuter()) {
                context.assertTrue(cached.extract(variant,64,transaction)==0,"Cached wrapper retained obsolete reserve settings");
            }
            LiveInventoryProtection.bind(world,pos,false);LiveInventoryProtection.setFrozen(world,pos,true);
            try(var transaction=Transaction.openOuter()) {
                context.assertTrue(cached.extract(variant,64,transaction)==0 && storage.insert(variant,64,transaction)==0,
                        "Amount hooks bypassed a cached pending-inventory freeze");transaction.commit();
            }
            var remainder=HopperBlockEntity.transfer(null,target,sample.copy(),null);
            context.assertTrue(remainder.getCount()==64 && ItemStack.areEqual(target.getStack(8),sample),"Native quota handling modified a frozen legacy inventory");context.complete();
        }finally{LiveInventoryProtection.unbind(world,pos);clear(world,pos);}
    }

    private static com.google.gson.JsonObject ports(int slots,int request,int reserve) {
        var data=FactoryPorts.defaults();data.addProperty("slots",slots);data.getAsJsonObject("request").addProperty("minecraft:iron_ingot",request);
        data.getAsJsonObject("reserve").addProperty("minecraft:iron_ingot",reserve);return data;
    }
    private static ItemStack sample(int count){var item=new ItemStack(Items.IRON_INGOT,count);item.set(DataComponentTypes.CUSTOM_NAME,Text.literal("Quota component sample"));return item;}
    private static BlockPos origin(TestContext context){return context.getAbsolutePos(new BlockPos(24,2,24));}
    private static void machine(ServerWorld world,BlockPos pos,String kind){world.setBlockState(pos,FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING,Direction.EAST),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}
    private static FactoryNodeEntity node(ServerWorld world,BlockPos pos){return (FactoryNodeEntity)world.getBlockEntity(pos);}
    private static int total(FactoryNodeEntity node){int result=0;for(int slot=0;slot<node.size();slot++)result+=node.getStack(slot).getCount();return result;}
    private static void clear(ServerWorld world,BlockPos...positions){for(var pos:positions){if(world.getBlockEntity(pos) instanceof Inventory inventory)inventory.clear();world.setBlockState(pos,Blocks.AIR.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}}
}
