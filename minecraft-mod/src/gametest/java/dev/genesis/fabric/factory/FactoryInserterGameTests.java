package dev.genesis.fabric.factory;

import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.component.DataComponentTypes;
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
import java.util.List;
import java.util.UUID;

public final class FactoryInserterGameTests implements FabricGameTest {
    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=100)
    public void paidHandWaitsForDeadlineFullOutputAndReloadWithoutAnotherCharge(TestContext c)throws Exception {
        var w=c.getWorld();var p=base(c);var source=p.west();var target=p.east();var power=p.north();setup(w,p,"stack_inserter");
        Path path=path(c);var cargo=named(8,"held copper");
        try(var s=FactorySession.open(w,path)){
            s.configure(source,n->n.items.set(0,cargo.copy()));s.configure(power,n->n.energy=1000);process(s,p);
            c.assertTrue(count(w,source)==0&&count(w,p)==8&&count(w,target)==0&&state(w,p).cursor==8&&state(w,power).energy==920,"Pickup did not own real paid cargo");
            process(s,p);c.assertTrue(count(w,target)==0,"Arm delivered before movement deadline");
            s.configure(target,n->{for(int i=0;i<27;i++)n.items.set(i,new ItemStack(Items.STONE,64));});
        }
        try(var s=FactorySession.open(w,path)){
            s.configure(p,n->n.readyAt=0);process(s,p);
            c.assertTrue(count(w,p)==8&&state(w,power).energy==920,"Full output lost held cargo or charged twice");
            s.configure(target,n->n.items.set(0,ItemStack.EMPTY));process(s,p);process(s,p);
            c.assertTrue(count(w,p)==0&&count(w,target)==8&&ItemStack.areItemsAndComponentsEqual(cargo,state(w,target).items.get(0))&&state(w,power).energy==920,"Reload changed cargo, payment or components");
        }c.complete();
    }
    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=100)
    public void preflightSelectsExactComponentStackThatFitsTheDestination(TestContext c)throws Exception {
        var w=c.getWorld();var p=base(c);setup(w,p,"stack_inserter");var allowed=named(4,"allowed");
        try(var s=FactorySession.open(w,path(c))){
            s.configure(p.north(),n->n.energy=1000);
            s.configure(p.west(),n->{n.items.set(0,named(4,"blocked"));n.items.set(1,allowed.copy());});
            s.configure(p.east(),n->{for(int i=0;i<27;i++)n.items.set(i,new ItemStack(Items.STONE,64));n.items.set(0,allowed.copyWithCount(62));});
            process(s,p);
            c.assertTrue(state(w,p.west()).items.get(0).getCount()==4&&state(w,p.west()).items.get(1).getCount()==2&&ItemStack.areItemsAndComponentsEqual(state(w,p).items.get(0),allowed)&&state(w,p.north()).energy==980,"Pickup substituted a component variant or took more than destination space");
            s.configure(p,n->n.readyAt=0);process(s,p);
            c.assertTrue(state(w,p.east()).items.get(0).getCount()==64&&count(w,p)==0,"Exact planned hand did not unload");
        }c.complete();
    }
    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=100)
    public void interruptedPickupRecoversSourceHandAndEnergyOnce(TestContext c)throws Exception {
        var w=c.getWorld();var p=base(c);setup(w,p,"inserter");var source=p.west();var power=p.north();Path path=path(c);
        com.google.gson.JsonObject global;
        try(var s=FactorySession.open(w,path)){s.configure(source,n->n.items.set(0,named(1,"journal cargo")));s.configure(power,n->n.energy=100);global=s.snapshot();}
        var beforeSource=state(w,source);var afterSource=beforeSource.copy();afterSource.items.set(0,ItemStack.EMPTY);
        var beforeArm=state(w,p);var afterArm=beforeArm.copy();afterArm.items.set(0,beforeSource.items.get(0).copy());afterArm.job="transport/held";afterArm.link=FactorySession.key("node",p.east());afterArm.cursor=1;afterArm.readyAt=w.getTime()+20;
        var beforePower=state(w,power);var afterPower=beforePower.copy();afterPower.energy=90;
        var changes=List.of(change(w,source,beforeSource,afterSource),change(w,p,beforeArm,afterArm),change(w,power,beforePower,afterPower));int[] writes={0};
        try {
            WorldTransactionStore.open(path).transact(global,changes,new WorldTransactionStore.WorldAccess(){
                public String read(String key){return state(w,FactorySession.position(key)).encode(w.getRegistryManager());}
                public void write(String key,String value)throws IOException{if(++writes[0]==2)throw new IOException("Injected arm pickup failure");((FactoryNodeEntity)w.getBlockEntity(FactorySession.position(key))).restore(FactoryNodeState.decode(value,w.getRegistryManager()));}
                public void flush(){ }
            });throw new AssertionError("Expected pickup interruption");
        }catch(IOException expected){c.assertTrue(writes[0]==2,"Failure did not interrupt source-to-hand transition");}
        for(int reopen=0;reopen<2;reopen++)try(var s=FactorySession.open(w,path)){c.assertTrue(s.recover(),"Held pickup recovery could not complete");}
        c.assertTrue(count(w,source)==0&&count(w,p)==1&&state(w,power).energy==90,"Recovery duplicated hand or fuel payment");
        try(var s=FactorySession.open(w,path)){s.configure(p,n->n.readyAt=0);process(s,p);process(s,p);}
        c.assertTrue(count(w,p)==0&&count(w,p.east())==1&&state(w,power).energy==90,"Recovered hand paid or delivered twice");c.complete();
    }
    private static WorldTransactionStore.Change change(ServerWorld w,BlockPos p,FactoryNodeState before,FactoryNodeState after){return new WorldTransactionStore.Change(FactorySession.key("node",p),before.encode(w.getRegistryManager()),after.encode(w.getRegistryManager()));}
    private static BlockPos base(TestContext c){return c.getAbsolutePos(new BlockPos(20,4,20));}
    private static void setup(ServerWorld w,BlockPos p,String kind){machine(w,p,kind);machine(w,p.west(),"provider_chest");machine(w,p.east(),"requester_chest");machine(w,p.north(),"factory_generator");}
    private static void machine(ServerWorld w,BlockPos p,String k){w.setBlockState(p,FactoryContent.block(k).getDefaultState().with(FactoryNodeBlock.FACING,Direction.EAST),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}
    private static FactoryNodeState state(ServerWorld w,BlockPos p){return ((FactoryNodeEntity)w.getBlockEntity(p)).snapshot();}
    private static int count(ServerWorld w,BlockPos p){return state(w,p).items.stream().filter(stack->stack.isOf(Items.COPPER_INGOT)).mapToInt(ItemStack::getCount).sum();}
    private static ItemStack named(int count,String name){var result=new ItemStack(Items.COPPER_INGOT,count);result.set(DataComponentTypes.CUSTOM_NAME,Text.literal(name));return result;}
    private static void process(FactorySession s,BlockPos p)throws Exception{var b=s.new Batch(null);FactoryLogistics.process(b,p);b.commit();}
    private static Path path(TestContext c){return c.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest/hand-"+UUID.randomUUID()+".json");}
}
