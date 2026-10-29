package dev.genesis.fabric.factory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.factory.ResearchCatalog;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import java.nio.file.Path;
import java.util.UUID;

public final class FactoryExpansionGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void legacySnapshotKeepsExactWalBytesAndModulesAreDeepCopied(TestContext context) {
        var world = context.getWorld(); var state = new FactoryNodeState();
        var nbt = new NbtCompound(); Inventories.writeNbt(nbt, state.items, world.getRegistryManager());
        String legacy = "{\"version\":1,\"identity\":\"" + state.identity + "\",\"items\":\"" + nbt + "\",\"energy\":0,\"fluids\":{},\"recipe\":\"\",\"filter\":\"\",\"job\":\"\",\"readyAt\":0,\"cursor\":0,\"turn\":0,\"completed\":0,\"conditionItem\":\"\",\"conditionBelow\":0,\"link\":\"\",\"productivityProgress\":0}";
        context.assertTrue(legacy.equals(state.encode(world.getRegistryManager())), "Legacy WAL snapshot changed bytes");
        context.assertTrue(legacy.equals(FactoryNodeState.decode(legacy, world.getRegistryManager()).encode(world.getRegistryManager())), "Legacy round trip changed");
        state.data.add("thermal", JsonParser.parseString("{\"version\":1,\"heat\":2000,\"transferAt\":0,\"port\":0}"));
        String encoded = state.encode(world.getRegistryManager());
        var restored = FactoryNodeState.decode(encoded, world.getRegistryManager());
        context.assertTrue(encoded.equals(restored.encode(world.getRegistryManager())) && encoded.startsWith("{\"version\":2"), "Module snapshot did not round-trip");
        var copy = restored.copy(); copy.data.getAsJsonObject("thermal").addProperty("heat", 1);
        context.assertTrue(FactoryThermal.storedHeat(restored) == 2000 && !copy.sameAs(restored), "Module copy aliases state");
        context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void moduleStateRejectsOversizedAndInvalidStructures(TestContext context) {
        var unknown = new JsonObject(); unknown.add("unexpected", new JsonObject()); reject(context, unknown);
        var scalar = new JsonObject(); scalar.addProperty("rocket", 1); reject(context, scalar);
        var large = new JsonObject(); var array = new JsonArray(); for(int i=0;i<257;i++)array.add(i);
        var holder = new JsonObject(); holder.add("array", array); large.add("statistics", holder); reject(context, large);
        var deep = new JsonObject(); var next = new JsonObject(); deep.add("statistics", next);
        for(int i=0;i<9;i++){var child=new JsonObject();next.add("nested",child);next=child;} reject(context, deep);
        var invalid = new JsonObject(); invalid.add("thermal", JsonParser.parseString("{\"version\":1,\"heat\":-1,\"transferAt\":0,\"port\":0}")); reject(context, invalid);
        context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void allFluidCanistersConserveVolumeAndContainerAcrossReload(TestContext context) throws Exception {
        var world=context.getWorld(); var pos=base(context); var generator=pos.north(); machine(world,pos,"fluid_filler"); machine(world,generator,"factory_generator");
        Path path=path(context);
        for(var fluid:FactoryFluidContainers.FILLED.entrySet()){
            try(var session=FactorySession.open(world,path)){
                session.configure(generator,n->n.energy=1000);
                session.configure(pos,n->{n.items=net.minecraft.util.collection.DefaultedList.ofSize(27,ItemStack.EMPTY);n.items.set(0,item("genesis:empty_canister",1));n.fluids.clear();n.fluids.put(fluid.getKey(),1000);n.job="";n.readyAt=0;});
                process(session,pos); finish(session,pos); process(session,pos);
                context.assertTrue(count(world,pos,fluid.getValue())==1 && snapshot(world,pos).fluidAmount()==0 && snapshot(world,generator).energy==960,"Filling did not conserve " + fluid);
            }
            var filled=snapshot(world,pos); machine(world,pos,"fluid_emptier");
            try(var session=FactorySession.open(world,path)){
                session.configure(pos,n->{n.items.set(0,filled.items.get(9).copy());});
                process(session,pos); finish(session,pos); process(session,pos); process(session,pos);
                context.assertTrue(count(world,pos,"genesis:empty_canister")==1 && snapshot(world,pos).fluids.getOrDefault(fluid.getKey(),0)==1000 && snapshot(world,generator).energy==920,"Empty/reload duplicated container or fluid " + fluid);
            }
            machine(world,pos,"fluid_filler");
        }
        context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void blockedFillerAndUnpoweredEmptierLeaveInputsUntouched(TestContext context) throws Exception {
        var world=context.getWorld();var pos=base(context);machine(world,pos,"fluid_filler");
        try(var session=FactorySession.open(world,path(context))){
            session.configure(pos,n->{n.items.set(0,item("genesis:empty_canister",1));n.fluids.put("genesis:water",1000);for(int i=9;i<18;i++)n.items.set(i,new ItemStack(Items.STONE,64));});
            String before=snapshot(world,pos).encode(world.getRegistryManager());process(session,pos);
            context.assertTrue(before.equals(snapshot(world,pos).encode(world.getRegistryManager())),"Blocked filler changed payment/state");
            machine(world,pos,"fluid_emptier");session.configure(pos,n->n.items.set(0,item("genesis:water_canister",1)));
            process(session,pos);finish(session,pos);process(session,pos);
            context.assertTrue(count(world,pos,"genesis:water_canister")==1 && snapshot(world,pos).fluids.isEmpty(),"Unpowered conversion consumed canister");
        }context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void undergroundFluidBridgeConservesTypedVolumeAndWaitsForFullOutput(TestContext context) throws Exception {
        var world=context.getWorld();var pos=base(context);var target=pos.east(5);machine(world,pos,"underground_pipe");machine(world,target,"underground_pipe");
        try(var session=FactorySession.open(world,path(context))){
            session.configure(pos,n->n.fluids.put("genesis:crude_oil",1000));process(session,pos);
            context.assertTrue(snapshot(world,pos).fluidAmount()==600 && snapshot(world,target).fluidAmount()==400,"Underground bridge did not transfer exactly400");
            session.configure(target,n->{n.fluids.clear();n.fluids.put("genesis:water",1000);n.readyAt=0;});finish(session,pos);process(session,pos);
            context.assertTrue(snapshot(world,pos).fluidAmount()==600 && snapshot(world,target).fluidAmount()==1000,"Incompatible fluid mixed");
        }context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void upgradedAssemblerUsesSamePaidRecipeAtShorterDuration(TestContext context) throws Exception {
        var world=context.getWorld();var pos=base(context);var generator=pos.north();machine(world,pos,"assembler_3");machine(world,generator,"factory_generator");
        try(var session=FactorySession.open(world,path(context))){
            unlock(session);session.configure(generator,n->n.energy=10000);session.configure(pos,n->{n.recipe="genesis:gear";n.items.set(0,item("genesis:iron_plate",2));});
            process(session,pos);long duration=snapshot(world,pos).readyAt-Math.max(0,world.getTime());
            context.assertTrue(duration>0 && duration<dev.genesis.core.factory.FactoryCatalog.recipe("genesis:gear").orElseThrow().ticks(),"Upgraded assembler is not faster");
            finish(session,pos);process(session,pos);
            context.assertTrue(count(world,pos,"genesis:gear")==1 && count(world,pos,"genesis:iron_plate")==0,"Tier3 recipe bypassed payment/output");
        }context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void rocketLaunchConsumesPaidPartsOnceAcrossSessionReload(TestContext context) throws Exception {
        var world=context.getWorld();var pos=base(context);var generator=pos.north();machine(world,pos,"rocket_silo");machine(world,generator,"factory_generator");Path path=path(context);
        try(var session=FactorySession.open(world,path)){
            unlock(session);session.configure(generator,n->n.energy=128000);session.configure(pos,n->{n.items.set(0,item("genesis:rocket_part",64));n.items.set(1,item("genesis:rocket_part",36));n.items.set(2,item("genesis:rocket_fuel",10));n.items.set(3,item("genesis:satellite",1));});
            process(session,pos);context.assertTrue(snapshot(world,pos).job.equals("rocket/launch") && count(world,pos,"genesis:rocket_part")==100,"Launch consumed uncompleted work");
        }
        try(var session=FactorySession.open(world,path)){
            finish(session,pos);process(session,pos);process(session,pos);
            context.assertTrue(count(world,pos,"genesis:science_space")==100 && count(world,pos,"genesis:rocket_part")==0 && count(world,pos,"genesis:rocket_fuel")==0 && count(world,pos,"genesis:satellite")==0 && snapshot(world,generator).energy==8000 && snapshot(world,pos).completed==1,"Launch repeated or omitted material/energy payment");
        }context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void portQuotasPreviewAndCommitAgreeAcrossStacks(TestContext context) throws Exception {
        var world=context.getWorld();var source=base(context);var target=source.east();machine(world,source,"provider_chest");machine(world,target,"requester_chest");
        try(var session=FactorySession.open(world,path(context))){
            session.configure(source,n->{n.items.set(0,new ItemStack(Items.IRON_INGOT,8));n.items.set(1,new ItemStack(Items.IRON_INGOT,8));n.data.add("ports",FactoryPorts.configure(JsonParser.parseString("{\"reserve\":{\"minecraft:iron_ingot\":10}}").getAsJsonObject()));});
            session.configure(target,n->n.data.add("ports",FactoryPorts.configure(JsonParser.parseString("{\"request\":{\"minecraft:iron_ingot\":7},\"slots\":1}").getAsJsonObject())));
            var batch=session.new Batch(null);int preview=batch.previewMove(source,target,16,"");
            context.assertTrue(preview==6 && FactorySession.count(batch.inventory(source),FactorySession.range(0,27),"minecraft:iron_ingot")==16,"Preview depleted inventory or bypassed cross-stack reserve");
            context.assertTrue(batch.move(source,target,16,"")==preview,"Preview differs from actual quota transfer");batch.commit();
            context.assertTrue(count(world,source,"minecraft:iron_ingot")==10&&count(world,target,"minecraft:iron_ingot")==6,"Reserve or requested quantity changed incorrectly");
            session.configure(source,n->n.items.set(2,new ItemStack(Items.IRON_INGOT,8)));
            batch=session.new Batch(null);context.assertTrue(batch.move(source,target,8,"")==1,"Target request cap ignored");batch.commit();
        }context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void burnerInserterConsumesFuelOnlyForSuccessfulTransfer(TestContext context) throws Exception {
        var world=context.getWorld();var pos=base(context);var source=pos.west();var target=pos.east();machine(world,pos,"burner_inserter");machine(world,source,"provider_chest");machine(world,target,"provider_chest");
        try(var session=FactorySession.open(world,path(context))){
            session.configure(source,n->n.items.set(0,new ItemStack(Items.IRON_INGOT,2)));session.configure(pos,n->n.items.set(18,new ItemStack(Items.COAL,1)));
            var batch=session.new Batch(null);FactoryLogistics.process(batch,pos);batch.commit();
            int fuel=dev.genesis.core.industry.IndustrialRecipes.fuel("minecraft:coal").orElseThrow().energy();
            context.assertTrue(count(world,pos,"minecraft:iron_ingot")==1 && count(world,target,"minecraft:iron_ingot")==0,"Burner bypassed held cargo");
            session.configure(pos,n->n.readyAt=0);batch=session.new Batch(null);FactoryLogistics.process(batch,pos);batch.commit();
            context.assertTrue(count(world,target,"minecraft:iron_ingot")==1 && count(world,pos,"minecraft:coal")==0 && snapshot(world,pos).energy==fuel-10,"Burner did not pay finite fuel");
            session.configure(target,n->{for(int i=0;i<27;i++)n.items.set(i,new ItemStack(Items.STONE,64));});
            batch=session.new Batch(null);FactoryLogistics.process(batch,pos);batch.commit();
            context.assertTrue(snapshot(world,pos).energy==fuel-10 && count(world,source,"minecraft:iron_ingot")==1,"Blocked burner consumed energy or cargo");
        }context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void decliningOilReservoirNeverRestartsAfterReload(TestContext context) throws Exception {
        var world=context.getWorld();var pos=base(context);var deposit=pos.west();var power=pos.north();machine(world,pos,"fluid_pump");machine(world,power,"factory_generator");
        world.setBlockState(deposit,dev.genesis.fabric.industry.IndustryContent.OIL_RESERVOIR.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);
        Path path=path(context);int total=0;
        for(int pressure=8;pressure>=1;pressure--){
            try(var session=FactorySession.open(world,path)){
                session.configure(power,n->n.energy=1000);session.configure(pos,n->{n.fluids.clear();n.readyAt=0;});process(session,pos);finish(session,pos);process(session,pos);
                int amount=snapshot(world,pos).fluids.getOrDefault("genesis:crude_oil",0);context.assertTrue(amount==pressure*125,"Oil debit or reload pressure changed");total+=amount;
            }
        }
        context.assertTrue(total==4500&&world.getBlockState(deposit).isAir(),"Finite reservoir did not exhaust exactly4500units");
        try(var session=FactorySession.open(world,path)){session.configure(pos,n->{n.fluids.clear();n.readyAt=0;});process(session,pos);finish(session,pos);process(session,pos);context.assertTrue(snapshot(world,pos).fluids.isEmpty(),"Depleted reservoir regenerated after reload");}
        context.complete();
    }
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void researchQueueAdvancesOnlyAfterSciencePayment(TestContext context) throws Exception {
        var world=context.getWorld();var pos=base(context);var power=pos.north();machine(world,pos,"lab");machine(world,power,"factory_generator");Path path=path(context);
        try(var session=FactorySession.open(world,path)){
            session.configure(power,n->n.energy=10000);session.configure(pos,n->{n.items.set(0,item("genesis:science_red",10));n.data.add("science",JsonParser.parseString("{\"version\":1,\"queue\":[\"genesis:automation\",\"genesis:steel_processing\"]}").getAsJsonObject());});
            for(int i=0;i<10;i++){var batch=session.new Batch(null);FactoryUtilities.process(batch,pos);batch.commit();finish(session,pos);batch=session.new Batch(null);FactoryUtilities.process(batch,pos);batch.commit();}
            context.assertTrue(session.snapshot().getAsJsonObject("technologies").has("genesis:automation")&&count(world,pos,"genesis:science_red")==0&&snapshot(world,power).energy==9000,"Research queue bypassed science or energy");
        }
        try(var session=FactorySession.open(world,path)){var batch=session.new Batch(null);FactoryUtilities.process(batch,pos);batch.commit();context.assertTrue(snapshot(world,pos).recipe.equals("genesis:steel_processing")&&!session.snapshot().getAsJsonObject("technologies").has("genesis:steel_processing"),"Queue did not resume or granted next technology without payment");}
        context.complete();
    }
    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=100)
    public void orbitalMiningRecoveryConsumesTenActualOreBlocksAndKeepsFractionAcrossReload(TestContext context)throws Exception {
        var world=context.getWorld();var pos=base(context);var power=pos.north();machine(world,pos,"electric_drill");machine(world,power,"factory_generator");var ores=new java.util.ArrayList<BlockPos>();
        for(int i=0;i<10;i++){var ore=pos.add(i%5-2,-1,i/5);world.setBlockState(ore,Blocks.COAL_ORE.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);ores.add(ore);}
        Path path=path(context);
        try(var session=FactorySession.open(world,path)){
            unlock(session);session.configure(power,n->n.energy=10000);session.configure(pos,n->n.filter="minecraft:coal_ore");
            for(int i=0;i<200&&snapshot(world,pos).completed<5;i++){process(session,pos);finish(session,pos);}
            context.assertTrue(snapshot(world,pos).completed==5&&count(world,pos,"minecraft:coal")==5&&snapshot(world,pos).productivityProgress==5,"Partial mining recovery did not persist its paid fraction");
        }
        try(var session=FactorySession.open(world,path)){
            for(int i=0;i<200&&snapshot(world,pos).completed<10;i++){process(session,pos);finish(session,pos);}
            context.assertTrue(ores.stream().allMatch(p->world.getBlockState(p).isAir())&&count(world,pos,"minecraft:coal")==11&&snapshot(world,pos).productivityProgress==0&&snapshot(world,power).energy==6000,"Mining productivity duplicated a source, lost fraction or bypassed energy");
            for(int i=0;i<20;i++)process(session,pos);
            context.assertTrue(count(world,pos,"minecraft:coal")==11&&snapshot(world,power).energy==6000,"Exhausted ore continued to produce");
        }context.complete();
    }
    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=100)
    public void brokenBeaconCannotContinueItsPaidLeaseUntilRepaired(TestContext context)throws Exception {
        var world=context.getWorld();var pos=base(context);var beacon=pos.east();machine(world,pos,"assembler");machine(world,beacon,"beacon");machine(world,beacon.north(),"factory_generator");
        try(var session=FactorySession.open(world,path(context))){
            session.configure(beacon.north(),n->n.energy=1000);session.configure(beacon,n->n.items.set(18,item("genesis:speed_module",2)));var batch=session.new Batch(null);FactoryAdvanced.process(batch,beacon);batch.commit();
            context.assertTrue(FactoryAdvanced.effects(session.new Batch(null),pos).speed()==2,"Paid beacon did not provide its effect");
            session.configure(beacon,n->FactoryDefense.damage(n,100));
            context.assertTrue(FactoryAdvanced.effects(session.new Batch(null),pos).speed()==0,"Destroyed beacon continued to transmit");
            session.configure(beacon,n->FactoryDefense.repair(n,20));
            context.assertTrue(FactoryAdvanced.effects(session.new Batch(null),pos).speed()==2&&snapshot(world,beacon.north()).energy==900,"Repair duplicated payment or lost the remaining paid lease");
        }context.complete();
    }
    @GameTest(templateName=EMPTY_STRUCTURE,tickLimit=100)
    public void brokenAdjacentControllerStopsAnOtherwiseOpenMachineAndExternalDriver(TestContext context)throws Exception {
        var world=context.getWorld();var pos=base(context);var gate=pos.north();machine(world,pos,"train_station");machine(world,gate,"circuit_controller");
        var runtime=new dev.genesis.fabric.performance.PerformanceRuntime(dev.genesis.fabric.performance.PerformanceConfig.low());
        try(var session=FactorySession.open(world,path(context))){
            context.assertTrue(session.allowsExternal(pos,runtime),"Unconfigured intact controller incorrectly closed the machine");
            session.configure(gate,n->FactoryDefense.damage(n,100));
            String before=session.snapshot().toString();String machineBefore=snapshot(world,pos).encode(world.getRegistryManager());
            context.assertTrue(!session.allowsExternal(pos,runtime)&&!session.new Batch(runtime).condition(pos,snapshot(world,pos)),"Broken adjacent controller failed open");
            context.assertTrue(before.equals(session.snapshot().toString())&&machineBefore.equals(snapshot(world,pos).encode(world.getRegistryManager())),"External eligibility check mutated persistent resources");
            session.configure(gate,n->FactoryDefense.repair(n,20));
            context.assertTrue(session.allowsExternal(pos,runtime),"Repaired controller did not release the machine");
            session.pause(true);context.assertTrue(!session.allowsExternal(pos,runtime),"External controller bypassed factory pause");
        }context.complete();
    }
    private static void reject(TestContext context,JsonObject data){boolean rejected=false;try{FactoryModuleData.validate(data);}catch(IllegalArgumentException expected){rejected=true;}context.assertTrue(rejected,"Invalid module data accepted");}
    private static BlockPos base(TestContext c){return c.getAbsolutePos(new BlockPos(20,4,20));}
    private static void machine(ServerWorld w,BlockPos p,String kind){w.setBlockState(p,FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING,Direction.EAST),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);}
    private static FactoryNodeState snapshot(ServerWorld w,BlockPos p){return ((FactoryNodeEntity)w.getBlockEntity(p)).snapshot();}
    private static ItemStack item(String id,int n){return new ItemStack(Registries.ITEM.get(Identifier.of(id)),n);}
    private static int count(ServerWorld w,BlockPos p,String id){return FactorySession.count(snapshot(w,p).items,FactorySession.range(0,27),id);}
    private static void finish(FactorySession s,BlockPos p)throws Exception{s.configure(p,n->n.readyAt=0);}
    private static void process(FactorySession s,BlockPos p)throws Exception{var b=s.new Batch(null);if(!FactoryAdvanced.process(b,p) && !FactoryThermal.process(b,p))FactoryProduction.process(b,p);b.commit();}
    private static void unlock(FactorySession s)throws Exception{var b=s.new Batch(null);ResearchCatalog.all().keySet().forEach(id->b.global.getAsJsonObject("technologies").addProperty(id,true));b.commit();}
    private static Path path(TestContext c){return c.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest/expansion-"+UUID.randomUUID()+".json");}
}
