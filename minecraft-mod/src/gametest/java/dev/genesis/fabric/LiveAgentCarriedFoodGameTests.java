package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentFood;
import dev.genesis.core.agent.WorldAgentProtocol.*;
import dev.genesis.fabric.live.LiveNeeds;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Explicit executor tests, not claims that a learned policy autonomously chose food. */
public final class LiveAgentCarriedFoodGameTests implements FabricGameTest {
    private static final String ID = "resident-1", BREAD = "minecraft:bread", BERRY = "minecraft:sweet_berries", APPLE = "minecraft:apple";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_carried_food", tickLimit = 140)
    public void selectedCarriedBerryDoesNotConsumePreferredBreadOrRequireTheOldStandingCell(TestContext context) throws Exception {
        var f = new Fixture(context, "carried-berry-selection", Map.of(BERRY, 2, BREAD, 1), 70, new ItemStack(Items.BREAD, 3));
        boolean[] accepted = {false};
        run(context, f, 130, () -> {
            f.colony.tick(); balance(context, f);
            if (!accepted[0]) {
                f.accept(BERRY); accepted[0] = true;
                // Native displacement after acceptance. A body-local meal must not navigate back to its old cell.
                var body = f.colony.residents().getFirst(); var at = f.start.east(5);
                body.refreshPositionAndAngles(at.getX() + .5, at.getY(), at.getZ() + .5, 0, 0); return false;
            }
            if (!task(f).equals("IDLE")) return false;
            assertCompleted(context, f, BERRY, 1, 35);
            context.assertTrue(count(person(f.state()), "cargo", BREAD) == 1 && f.inventory().getStack(0).getCount() == 3,
                    "Explicit selected berry was replaced by carried bread or stockpile food");
            replayUnchanged(context, f); f.reopenExact(); balance(context, f); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_carried_food", tickLimit = 120)
    public void carriedBreadPaysOneItemForExactlyItsFiftyPointEffect(TestContext context) throws Exception {
        exactMeal(context, "carried-bread", BREAD, 70, 20);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_carried_food", tickLimit = 120)
    public void carriedAppleUsesItsThirtyFivePointEffectAndClampsHungerAtZero(TestContext context) throws Exception {
        exactMeal(context, "carried-apple", APPLE, 10, 0);
    }

    private static void exactMeal(TestContext context, String name, String item, double hunger, double expected) throws Exception {
        var f = new Fixture(context, name, Map.of(item, 2), hunger); boolean[] accepted = {false};
        run(context, f, 110, () -> {
            f.colony.tick(); balance(context, f);
            if (!accepted[0]) { f.accept(item); accepted[0] = true; return false; }
            if (!task(f).equals("IDLE")) return false;
            assertCompleted(context, f, item, 1, expected); replayUnchanged(context, f); f.reopenExact(); balance(context, f); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_carried_food", tickLimit = 100)
    public void FoodInStockpileDoesNotAuthorizeEatingAnUnownedItem(TestContext context) throws Exception {
        var f = new Fixture(context, "carried-unowned", Map.of("minecraft:wheat_seeds", 1), 70, new ItemStack(Items.BREAD, 3));
        run(context, f, 90, () -> {
            f.colony.tick(); var view = f.colony.observeAgent(ID, List.of()); var before = f.state(); var inventory = inventoryCounts(f);
            var result = f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.EAT_CARRIED, null, BREAD, 1));
            context.assertTrue(!result.accepted() && result.reason().equals("CARRIED_FOOD_UNAVAILABLE")
                            && f.state().equals(before) && inventoryCounts(f).equals(inventory),
                    "A stockpile item or seed authorized own-food consumption without ownership");
            balance(context, f); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_carried_food", tickLimit = 220)
    public void cancellationAndDiskContinuationRetainOneMealWithoutResettingPaidProgress(TestContext context) throws Exception {
        var f = new Fixture(context, "carried-cancel-resume", Map.of(BERRY, 1), 70);
        int[] phase = {0}; Intent[] cancelled = {null}; long[] after = {0};
        run(context, f, 210, () -> {
            f.colony.tick(); balance(context, f);
            if (phase[0] == 0) { f.accept(BERRY); cancelled[0] = f.last; phase[0] = 1; }
            else if (phase[0] == 1 && work(f) >= 4) {
                var view = f.colony.observeAgent(ID, List.of());
                context.assertTrue(f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.CANCEL, null)).accepted(),
                        "Could not cancel the pending own meal");
                context.assertTrue(count(person(f.state()), "cargo", BERRY) == 1 && count(f.state(), "consumed", BERRY) == 0
                                && person(f.state()).get("hunger").getAsDouble() > 69,
                        "Cancellation spent food or granted its hunger effect");
                f.reopenExact(); f.colony.setPaused(false); after[0] = context.getWorld().getTime() + 21; phase[0] = 2;
            } else if (phase[0] == 2 && context.getWorld().getTime() >= after[0]) {
                context.assertTrue(!f.colony.submitAgent(ID, cancelled[0]).accepted(), "Cancelled old meal replayed after disk reopen");
                f.accept(BERRY); phase[0] = 3;
            } else if (phase[0] == 3 && work(f) >= 4) {
                int progress = work(f); f.reopenExact();
                context.assertTrue(task(f).equals("AGENT_EAT_CARRIED") && work(f) == progress
                                && count(person(f.state()), "cargo", BERRY) == 1 && count(f.state(), "consumed", BERRY) == 0,
                        "Disk continuation reset accepted work or paid a meal before completion");
                f.colony.setPaused(false); phase[0] = 4;
            } else if (phase[0] == 4 && task(f).equals("IDLE")) {
                assertCompleted(context, f, BERRY, 0, 35); replayUnchanged(context, f); f.reopenExact(); balance(context, f); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_carried_food", tickLimit = 120)
    public void deathBeforeCompletionRetainsTheUneatenItemAndPermanentlyRejectsLateMeal(TestContext context) throws Exception {
        var f = new Fixture(context, "carried-death-pending", Map.of(BERRY, 1), 70); boolean[] accepted = {false};
        run(context, f, 110, () -> {
            f.colony.tick(); balance(context, f);
            if (!accepted[0]) { f.accept(BERRY); accepted[0] = true; return false; }
            if (work(f) < 4) return false;
            context.assertTrue(f.colony.residents().getFirst().damage(context.getWorld().getDamageSources().generic(), 1000), "Native death did not execute");
            context.assertTrue(count(person(f.state()), "cargo", BERRY) == 1 && count(f.state(), "consumed", BERRY) == 0
                            && person(f.state()).get("health").getAsDouble() == 0, "Death consumed or refunded the pending meal");
            var result = f.colony.submitAgent(ID, f.last);
            context.assertTrue(!result.accepted() && result.reason().equals("RESIDENT_DEAD"), "Dead eater retained action authority");
            f.reopenExact(); f.colony.setPaused(false); f.colony.tick();
            context.assertTrue(f.colony.residents().isEmpty() && count(person(f.state()), "cargo", BERRY) == 1
                            && count(f.state(), "consumed", BERRY) == 0 && person(f.state()).get("health").getAsDouble() == 0,
                    "Disk recovery resurrected the eater or spent/refunded its retained item");
            balance(context, f); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_carried_food", tickLimit = 120)
    public void deathAfterCompletionCannotRefundTheDurablyConsumedMeal(TestContext context) throws Exception {
        var f = new Fixture(context, "carried-death-completed", Map.of(BREAD, 1), 70); boolean[] accepted = {false};
        run(context, f, 110, () -> {
            f.colony.tick(); balance(context, f);
            if (!accepted[0]) { f.accept(BREAD); accepted[0] = true; return false; }
            if (!task(f).equals("IDLE")) return false;
            assertCompleted(context, f, BREAD, 0, 20);
            context.assertTrue(f.colony.residents().getFirst().damage(context.getWorld().getDamageSources().generic(), 1000), "Native death did not execute");
            f.reopenExact();
            context.assertTrue(count(person(f.state()), "cargo", BREAD) == 0 && count(f.state(), "consumed", BREAD) == 1
                            && person(f.state()).get("health").getAsDouble() == 0 && f.colony.residents().isEmpty(),
                    "Post-meal death/reopen refunded a paid item or recreated the deceased body");
            balance(context, f); return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_carried_food", tickLimit = 220)
    public void failedLogicalCommitRetainsFoodAndCanResumeExactlyOnceFromDisk(TestContext context) throws Exception {
        var f = new Fixture(context, "carried-failed-commit", Map.of(BERRY, 1), 70);
        int[] phase = {0}; BlockedJournal[] blocker = {null};
        run(context, f, 210, () -> {
            if (phase[0] == 2) {
                boolean failed = false;
                try { f.colony.tick(); } catch (IOException expected) { failed = true; }
                finally { blocker[0].close(); f.cleanup = null; }
                context.assertTrue(failed, "Injected unwritable journal destination did not interrupt the food commit");
                context.assertTrue(count(person(f.state()), "cargo", BERRY) == 1 && count(f.state(), "consumed", BERRY) == 0
                                && count(WorldTransactionStore.open(f.file).state(), "consumed", BERRY) == 0,
                        "A failed pre-publication commit spent the item or published a second economic authority");
                f.reopenExact(); f.colony.setPaused(false); phase[0] = 3; return false;
            }
            f.colony.tick(); balance(context, f);
            if (phase[0] == 0) { f.accept(BERRY); phase[0] = 1; }
            else if (phase[0] == 1 && work(f) == AgentFood.WORK_TICKS - 1) {
                blocker[0] = new BlockedJournal(f); f.cleanup = blocker[0]; phase[0] = 2;
            } else if (phase[0] == 3 && task(f).equals("IDLE")) {
                assertCompleted(context, f, BERRY, 0, 35); replayUnchanged(context, f); f.reopenExact(); balance(context, f); return true;
            }
            return false;
        });
    }

    private static void assertCompleted(TestContext context, Fixture f, String item, int remaining, double expectedHunger) {
        var resident = person(f.state()); double hunger = resident.get("hunger").getAsDouble();
        var feedback = f.colony.observeAgent(ID, List.of()).feedback();
        context.assertTrue(feedback.status().equals("COMPLETED") && feedback.sequence() == f.last.sequence()
                        && count(resident, "cargo", item) == remaining && count(f.state(), "consumed", item) == 1
                        && hunger >= expectedHunger && hunger < expectedHunger + .2,
                "Carried meal has wrong terminal state, item payment or physical hunger effect: " + feedback + " hunger=" + hunger);
        var memory = resident.getAsJsonObject("agentExperience").getAsJsonArray("episodes");
        var last = memory.get(memory.size() - 1).getAsJsonObject();
        context.assertTrue(last.getAsJsonObject("action").get("kind").getAsString().equals("EAT_CARRIED")
                        && last.getAsJsonObject("action").get("resourceId").getAsString().equals(item)
                        && last.getAsJsonObject("action").get("target").isJsonNull()
                        && last.get("result").getAsString().equals("COMPLETED"),
                "Completed carried meal lost its selected own item or fabricated a remote target");
    }
    private static void replayUnchanged(TestContext context, Fixture f) throws IOException {
        var before = f.state(); var inventory = inventoryCounts(f);
        context.assertTrue(!f.colony.submitAgent(ID, f.last).accepted() && before.equals(f.state()) && inventory.equals(inventoryCounts(f)),
                "An already accepted meal replayed or changed paid state");
    }
    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static int count(JsonObject state, String key, String item) { var values = state.getAsJsonObject(key); return values.has(item) ? values.get(item).getAsInt() : 0; }
    private static String task(Fixture f) { return person(f.state()).get("task").getAsString(); }
    private static int work(Fixture f) { return person(f.state()).get("work").getAsInt(); }
    private static Map<String,Integer> inventoryCounts(Fixture f) {
        var counts = new HashMap<String,Integer>(); var inventory = f.inventory();
        for (int i = 0; i < inventory.size(); i++) { var stack = inventory.getStack(i);
            if (!stack.isEmpty()) counts.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum); }
        return counts;
    }
    private static void balance(TestContext context, Fixture f) {
        var state = f.state(); var expected = new HashMap<String,Integer>(); var actual = inventoryCounts(f);
        for (String key : List.of("initialItems", "produced", "crafted", "imported")) state.getAsJsonObject(key).entrySet().forEach(e -> expected.merge(e.getKey(),e.getValue().getAsInt(),Integer::sum));
        for (String key : List.of("consumed", "exported")) state.getAsJsonObject(key).entrySet().forEach(e -> actual.merge(e.getKey(),e.getValue().getAsInt(),Integer::sum));
        person(state).getAsJsonObject("cargo").entrySet().forEach(e -> actual.merge(e.getKey(),e.getValue().getAsInt(),Integer::sum));
        person(state).getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item,1,Integer::sum));
        expected.entrySet().removeIf(e -> e.getValue()==0); actual.entrySet().removeIf(e -> e.getValue()==0);
        context.assertTrue(expected.equals(actual), "Carried-food item balance differs: " + expected + " vs " + actual);
    }
    @FunctionalInterface private interface Tick { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Tick action) {
        boolean[] done = {false}; context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { done[0]=true; f.close(); context.complete(); } }
            catch (Exception failure) { done[0]=true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0]=true; f.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> { if (done[0]) return; done[0]=true;
            var failure = new IllegalStateException("Carried-food executor timed out: " + f.colony.status()); f.failed(failure); throw failure; });
    }
    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel,start; final Path file; LiveSettlement colony; Intent last; boolean closed; AutoCloseable cleanup;
        Fixture(TestContext context, String name, Map<String,Integer> ownCargo, double hunger, ItemStack... supplies) throws IOException {
            this.context=context; barrel=SettlementFixture.prepare(context); start=barrel.south(2);
            context.getWorld().setBlockState(barrel,Blocks.BARREL.getDefaultState());
            for (int i=0;i<supplies.length;i++) inventory().setStack(i,supplies[i].copy());
            var directory=context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");Files.createDirectories(directory);
            file=directory.resolve(name+"-"+UUID.randomUUID()+".json");
            colony=LiveSettlement.create(context.getWorld(),barrel,1,file);colony.setPaused(true);
            colony.configureController("AGENT","test-carried-food-executor"); colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG);
            colony.residents().getFirst().refreshPositionAndAngles(start.getX()+.5,start.getY(),start.getZ()+.5,0,0); colony.close();
            var journal=WorldTransactionStore.open(file);var state=journal.state(); var resident=person(state);
            resident.addProperty("hunger",hunger);resident.addProperty("thirst",0);resident.addProperty("fatigue",0);
            ownCargo.forEach((item,count)->{resident.getAsJsonObject("cargo").addProperty(item,count);
                state.getAsJsonObject("initialItems").addProperty(item,count(state,"initialItems",item)+count);});
            journal.updateState(state);colony=LiveSettlement.open(context.getWorld().getServer(),file);colony.tick();colony.setPaused(false);
        }
        JsonObject state(){return colony.snapshot();}
        BarrelBlockEntity inventory(){return (BarrelBlockEntity)context.getWorld().getBlockEntity(barrel);}
        void accept(String item)throws IOException{var view=colony.observeAgent(ID,List.of());last=new Intent(view.token(),view.nextSequence(),Kind.EAT_CARRIED,null,item,1);
            var result=colony.submitAgent(ID,last);context.assertTrue(result.accepted(),"Own meal not accepted: "+result);}
        void reopenExact()throws IOException{colony.close();var saved=WorldTransactionStore.open(file).state();saved.addProperty("paused",true);
            colony=LiveSettlement.open(context.getWorld().getServer(),file);context.assertTrue(saved.equals(state()),"Disk reopening changed own-food paid state, progress or experience");colony.tick();}
        void failed(Throwable failure){try{close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}}
        @Override public void close()throws Exception{if(closed)return;closed=true;try{if(cleanup!=null)cleanup.close();}finally{colony.close();}}
    }
    /** Actual persistence failure before publication; no journal or prior evidence is deleted. */
    private static final class BlockedJournal implements AutoCloseable {
        final Object store; final Field path; final Path original; boolean restored;
        BlockedJournal(Fixture f)throws Exception{var field=LiveSettlement.class.getDeclaredField("store");field.setAccessible(true);store=field.get(f.colony);
            path=WorldTransactionStore.class.getDeclaredField("path");path.setAccessible(true);original=(Path)path.get(store);
            var blocked=f.file.resolveSibling(f.file.getFileName()+"-blocked-destination");Files.createDirectory(blocked);
            Files.writeString(blocked.resolve("fixture.txt"),"Deliberately nonempty directory prevents atomic replacement; retained as failure evidence.\n");path.set(store,blocked);}
        @Override public void close()throws IllegalAccessException{if(!restored){restored=true;path.set(store,original);}}
    }
}
