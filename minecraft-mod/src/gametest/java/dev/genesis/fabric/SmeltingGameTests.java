package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveGeology;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.live.LiveSmelter;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.AbstractFurnaceBlock;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.FurnaceBlockEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ExperienceOrbEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Native station ownership, mining tiers and journaled processing operate on real world state. */
public final class SmeltingGameTests implements FabricGameTest {
    private static final String PREFIX = "minecraft:";
    private static final String IRON_BATCH = "genesis:smelt_iron_8";

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 16100)
    public void paidBatchFurnaceRetainsRawAndFuelAndCommitsEightIngotsOnce(TestContext context) throws Exception {
        BlockPos barrel = prepareBatch(context);
        BlockPos station = barrel.add(-10, 0, -10);
        var world = context.getWorld();
        Path journal = freshJournal(context, "smelting-paid-batch");
        LiveSettlement[] colony = {LiveSettlement.create(world, barrel, 1, journal)};
        colony[0].develop();
        colony[0].configureSmelter(station);
        context.assertTrue(world.getBlockState(station).isAir(), "Selecting a smelter site created a free furnace");
        colony[0].setPaused(false);
        var field = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<IOException> failures = (AtomicReference<IOException>) field.get(world.getServer());
        boolean[] blocked = {false};
        boolean[] reloadedWork = {false};
        boolean[] converted = {false};
        boolean[] recoveredDeposit = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                JsonObject worker = worker(before);
                if (!blocked[0] && batchWork(worker) && worker.get("work").getAsInt() >= 20) {
                    var furnace = (FurnaceBlockEntity) world.getBlockEntity(station);
                    furnace.setStack(0, new ItemStack(Items.COBBLESTONE));
                    var nativeBefore = furnace.createNbt(world.getRegistryManager());
                    colony[0].tick();
                    JsonObject interrupted = colony[0].snapshot();
                    context.assertTrue(!batchWork(worker(interrupted)) && count(worker(interrupted), "cargo", "raw_iron") == 8
                                    && count(worker(interrupted), "cargo", "coal") == 1,
                            "Native furnace occupation must cancel Genesis work while retaining all raw material and fuel");
                    for (String ledger : Set.of("crafted", "consumed")) {
                        context.assertTrue(interrupted.getAsJsonObject(ledger).equals(before.getAsJsonObject(ledger)),
                                "Interrupted smelting changed the " + ledger + " ledger");
                    }
                    context.assertTrue(furnace.createNbt(world.getRegistryManager()).equals(nativeBefore),
                            "Genesis touched the player's native furnace stack or timers");
                    colony[0] = reopenTwice(context, colony[0], journal);
                    context.assertTrue(furnace.getStack(0).isOf(Items.COBBLESTONE) && furnace.getStack(0).getCount() == 1,
                            "Reload stole the player's furnace input");
                    furnace.setStack(0, ItemStack.EMPTY);
                    colony[0].setPaused(false);
                    blocked[0] = true;
                    return;
                }
                if (converted[0] && !recoveredDeposit[0] && worker.get("task").getAsString().equals("DEPOSIT")
                        && count(worker, "cargo", "iron_ingot") == 8 && worker.get("work").getAsInt() == 11) {
                    colony[0] = recoverFailedDeposit(context, colony[0], journal, failures);
                    colony[0].setPaused(false);
                    recoveredDeposit[0] = true;
                } else colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                if (world.getBlockState(station).isOf(Blocks.FURNACE)) {
                    context.assertTrue(count(state, "crafted", "furnace") == 1 && count(state, "consumed", "furnace") == 1
                                    && count(state, "consumed", "cobblestone") == 8,
                            "Physical furnace placement must spend one crafted furnace and its eight cobblestones");
                    context.assertTrue(LiveSmelter.inspect(world, station).usable(), "Genesis unexpectedly lit or filled the native furnace");
                }
                int ingots = count(state, "crafted", "iron_ingot") - count(before, "crafted", "iron_ingot");
                if (ingots > 0) {
                    context.assertTrue(batchWork(worker) && worker.get("work").getAsInt() == 1599,
                            "The batch completed before all 1600 work ticks");
                    context.assertTrue(ingots == 8
                                    && count(state, "consumed", "raw_iron") - count(before, "consumed", "raw_iron") == 8
                                    && count(state, "consumed", "coal") - count(before, "consumed", "coal") == 1,
                            "The eight-ingot batch must consume exactly eight raw iron and one coal");
                    converted[0] = true;
                }
                if (blocked[0] && !reloadedWork[0] && batchWork(worker(state)) && worker(state).get("work").getAsInt() >= 80) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                    reloadedWork[0] = true;
                }
                if (!blocked[0] || !reloadedWork[0] || !converted[0] || !recoveredDeposit[0]) return;
                context.assertTrue(inventoryCount(context, barrel, "iron_ingot") == 8
                                && count(state, "crafted", "iron_ingot") == 8
                                && count(state, "consumed", "raw_iron") == 8 && count(state, "consumed", "coal") == 1,
                        "Recovered delivery lost or duplicated a smelting batch");
                colony[0] = reopenTwice(context, colony[0], journal);
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(16000, () -> context.assertTrue(done[0], "Smelting stalled: blocked=" + blocked[0]
                + ", reloaded=" + reloadedWork[0] + ", converted=" + converted[0]
                + ", recovered=" + recoveredDeposit[0] + ", " + colony[0].status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void furnaceInspectionRejectsNativeWorkWithoutTouchingItsInventoryOrTimers(TestContext context) {
        BlockPos station = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(station, Blocks.FURNACE.getDefaultState());
        var furnace = (FurnaceBlockEntity) world.getBlockEntity(station);
        var idle = furnace.createNbt(world.getRegistryManager());
        context.assertTrue(LiveSmelter.inspect(world, station).usable(), "A supported empty idle furnace must be usable");
        context.assertTrue(furnace.createNbt(world.getRegistryManager()).equals(idle), "Inspection mutated the idle native furnace");
        for (int slot = 0; slot < 3; slot++) {
            furnace.setStack(slot, new ItemStack(Items.COAL));
            var occupied = furnace.createNbt(world.getRegistryManager());
            context.assertTrue(!LiveSmelter.inspect(world, station).usable(), "Occupied native slot " + slot + " was accepted");
            context.assertTrue(furnace.createNbt(world.getRegistryManager()).equals(occupied), "Inspection consumed or moved native contents");
            furnace.setStack(slot, ItemStack.EMPTY);
        }
        world.setBlockState(station, Blocks.FURNACE.getDefaultState().with(AbstractFurnaceBlock.LIT, true));
        context.assertTrue(!LiveSmelter.inspect(world, station).usable(), "An empty lit furnace was accepted");
        world.setBlockState(station, Blocks.FURNACE.getDefaultState());
        for (String timer : new String[]{"BurnTime", "CookTime"}) {
            var active = furnace.createNbt(world.getRegistryManager());
            active.putShort("BurnTime", (short) 0);
            active.putShort("CookTime", (short) 0);
            active.putShort(timer, (short) 40);
            furnace.read(active, world.getRegistryManager());
            var before = furnace.createNbt(world.getRegistryManager());
            context.assertTrue(!LiveSmelter.inspect(world, station).usable(), "An unlit furnace with native " + timer + " was accepted");
            context.assertTrue(furnace.createNbt(world.getRegistryManager()).equals(before), "Inspection changed native " + timer);
        }
        furnace.read(idle, world.getRegistryManager());
        context.assertTrue(LiveSmelter.inspect(world, station).usable(), "An idle furnace did not become usable after native work ended");
        world.setBlockState(station.down(), Blocks.AIR.getDefaultState());
        context.assertTrue(!LiveSmelter.inspect(world, station).usable(), "A furnace without a foundation was accepted");
        BlockPos unknown = new BlockPos(750008, 80, 750008);
        context.assertTrue(!world.isChunkLoaded(unknown), "Unknown station fixture is unexpectedly loaded");
        context.assertTrue(!LiveSmelter.inspect(world, unknown).usable(), "Inspection accepted an unloaded furnace");
        context.assertTrue(!world.isChunkLoaded(unknown), "Furnace inspection forced a chunk load");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void nativeMetalDropsRequireTheRightPickaxeAndPlanningEmitsNoItemsOrExperience(TestContext context) {
        BlockPos target = SettlementFixture.prepare(context);
        var world = context.getWorld();
        Block[] ores = {Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE, Blocks.COPPER_ORE,
                Blocks.DEEPSLATE_COPPER_ORE, Blocks.GOLD_ORE, Blocks.DEEPSLATE_GOLD_ORE};
        Item[] drops = {Items.RAW_IRON, Items.RAW_IRON, Items.RAW_COPPER, Items.RAW_COPPER, Items.RAW_GOLD, Items.RAW_GOLD};
        Box area = new Box(target).expand(4);
        int items = world.getEntitiesByClass(ItemEntity.class, area, entity -> true).size();
        int experience = world.getEntitiesByClass(ExperienceOrbEntity.class, area, entity -> true).size();
        for (int index = 0; index < ores.length; index++) {
            world.setBlockState(target, ores[index].getDefaultState());
            context.assertTrue(LiveGeology.planMine(world, target, Set.of()).isEmpty(), "Legacy wood-only mining accepted metal ore");
            context.assertTrue(LiveGeology.planMine(world, target, Set.of(), "minecraft:iron_axe").isEmpty(), "An axe was treated as a pickaxe");
            boolean gold = index >= 4;
            if (gold) {
                context.assertTrue(LiveGeology.planMine(world, target, Set.of(), "minecraft:stone_pickaxe").isEmpty(),
                        "A stone pickaxe mined gold");
            }
            String pickaxe = gold ? "minecraft:iron_pickaxe" : "minecraft:stone_pickaxe";
            var plan = LiveGeology.planMine(world, target, Set.of(), pickaxe).orElseThrow();
            context.assertTrue(plan.changes().size() == 1 && plan.changes().getFirst().before().isOf(ores[index])
                            && plan.changes().getFirst().after().isAir(), "Metal mining plan did not describe one exact block removal");
            int quantity = 0;
            for (ItemStack stack : plan.yields()) {
                context.assertTrue(stack.isOf(drops[index]), "Native metal loot had an unexpected material");
                quantity += stack.getCount();
            }
            context.assertTrue(index == 2 || index == 3 ? quantity >= 2 && quantity <= 5 : quantity == 1,
                    "Native unenchanted ore yield is outside its vanilla range");
            context.assertTrue(world.getBlockState(target).isOf(ores[index]), "Planning removed ore before its WAL commit");
            context.assertTrue(LiveGeology.planMine(world, target, Set.of(target), pickaxe).isEmpty(), "A stronger pick bypassed a protected cell");
        }
        context.assertTrue(LiveGeology.findMineable(world, target, 2, 1, Set.of(), pos -> {
            throw new AssertionError("An insufficient tier must be rejected before probing a path");
        }).isEmpty(), "Stone-tier search accepted deep gold");
        context.assertTrue(LiveGeology.findMineable(world, target, 2, 2, Set.of(), pos -> true).orElseThrow().equals(target),
                "Iron-tier search could not see the exposed deep gold");
        context.assertTrue(world.getEntitiesByClass(ItemEntity.class, area, entity -> true).size() == items,
                "Planning spawned unjournaled item entities");
        context.assertTrue(world.getEntitiesByClass(ExperienceOrbEntity.class, area, entity -> true).size() == experience,
                "Planning spawned unjournaled experience");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 14100)
    public void residentMinesStoneUpgradesPickReturnsItsDamageAndUnlocksRealMetalOre(TestContext context) throws IOException {
        BlockPos barrel = prepareBatch(context);
        var world = context.getWorld();
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(4, new ItemStack(Items.WOODEN_AXE));
        inventory.setStack(5, new ItemStack(Items.WOODEN_HOE));
        inventory.setStack(6, ItemStack.EMPTY);
        inventory.setStack(7, ItemStack.EMPTY);
        inventory.setStack(8, ItemStack.EMPTY);
        ItemStack starterPick = new ItemStack(Items.WOODEN_PICKAXE);
        starterPick.setDamage(7);
        inventory.setStack(9, starterPick);
        // No starter cobblestone, sticks, stone tools or metal: every upgrade material must be earned.
        BlockPos quarry = barrel.add(12, 0, -8);
        BlockPos[] rocks = {quarry.east(), quarry.west(), quarry.north()};
        for (BlockPos rock : rocks) world.setBlockState(rock, Blocks.STONE.getDefaultState());
        BlockPos iron = quarry.south();
        BlockPos copper = quarry.east(3);
        BlockPos gold = quarry.south(3);
        world.setBlockState(iron, Blocks.DEEPSLATE_IRON_ORE.getDefaultState());
        world.setBlockState(copper, Blocks.COPPER_ORE.getDefaultState());
        world.setBlockState(gold, Blocks.GOLD_ORE.getDefaultState());
        Path journal = freshJournal(context, "smelting-tool-progression");
        LiveSettlement[] colony = {LiveSettlement.create(world, barrel, 1, journal)};
        colony[0].develop();
        colony[0].configureQuarry(quarry);
        colony[0].setPaused(false);
        boolean[] upgraded = {false};
        boolean[] reloadedCopper = {false};
        long[] metalsDeliveredAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                JsonObject worker = worker(state);
                assertConserved(context, barrel, state);
                if (!upgraded[0] && count(worker, "tools", "stone_pickaxe") > 0) {
                    context.assertTrue(count(state, "produced", "cobblestone") == 3
                                    && count(state, "consumed", "cobblestone") == 3
                                    && count(state, "crafted", "stone_pickaxe") == 1,
                            "The stone pick must spend three actually mined cobblestones");
                    context.assertTrue(count(state, "crafted", "stick") == 4 && count(state, "consumed", "stick") == 2,
                            "The upgrade must craft its missing sticks from real stock");
                    context.assertTrue(count(worker, "tools", "stone_pickaxe") == 131 && count(worker, "tools", "wooden_pickaxe") == 0,
                            "The upgrade did not equip exactly one fresh stone pick");
                    assertReturnedPick(context, barrel);
                    context.assertTrue(count(state, "consumed", "wooden_pickaxe") == 0, "Upgrading destroyed the old usable pick");
                    colony[0] = reopenTwice(context, colony[0], journal);
                    assertReturnedPick(context, barrel);
                    colony[0].setPaused(false);
                    upgraded[0] = true;
                }
                for (String raw : Set.of("raw_iron", "raw_copper")) {
                    if (count(state, "produced", raw) == count(before, "produced", raw)) continue;
                    context.assertTrue(upgraded[0] && count(worker(before), "tools", "stone_pickaxe") > 0,
                            "A resident mined metal before equipping its stone pick");
                    context.assertTrue(world.getBlockState(raw.equals("raw_iron") ? iron : copper).isAir(),
                            "Resident metal cargo did not correspond to a removed real ore block");
                    int metalBlocks = (count(state, "produced", "raw_iron") > 0 ? 1 : 0)
                            + (count(state, "produced", "raw_copper") > 0 ? 1 : 0);
                    context.assertTrue(count(worker, "tools", "stone_pickaxe") == 131 - metalBlocks,
                            "Metal mining did not spend one stone-pick use per ore block");
                }
                if (!reloadedCopper[0] && count(worker, "cargo", "raw_copper") > 0) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                    reloadedCopper[0] = true;
                }
                if (!upgraded[0] || !reloadedCopper[0] || inventoryCount(context, barrel, "raw_iron") != 1) return;
                int copperYield = count(state, "produced", "raw_copper");
                if (copperYield < 2 || inventoryCount(context, barrel, "raw_copper") != copperYield) return;
                context.assertTrue(copperYield <= 5, "Unenchanted copper mining exceeded the native yield");
                for (BlockPos rock : rocks) context.assertTrue(world.getBlockState(rock).isAir(), "Mined stone regenerated");
                context.assertTrue(world.getBlockState(gold).isOf(Blocks.GOLD_ORE) && count(state, "produced", "raw_gold") == 0,
                        "A stone pick gained access to gold");
                assertReturnedPick(context, barrel);
                if (metalsDeliveredAt[0] < 0) metalsDeliveredAt[0] = context.getTick();
                if (context.getTick() - metalsDeliveredAt[0] < 80) return;
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(14000, () -> context.assertTrue(done[0], "Tool progression stalled: upgraded=" + upgraded[0]
                + ", copperReload=" + reloadedCopper[0] + ", " + colony[0].status()));
    }

    private static BlockPos prepareBatch(TestContext context) {
        BlockPos barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.OAK_LOG, 64));
        inventory.setStack(1, new ItemStack(Items.OAK_PLANKS, 32));
        inventory.setStack(2, new ItemStack(Items.CRAFTING_TABLE));
        inventory.setStack(3, new ItemStack(Items.SWEET_BERRIES, 64));
        inventory.setStack(4, new ItemStack(Items.STONE_AXE));
        inventory.setStack(5, new ItemStack(Items.STONE_HOE));
        inventory.setStack(6, new ItemStack(Items.COBBLESTONE, 8));
        inventory.setStack(7, new ItemStack(Items.RAW_IRON, 8));
        inventory.setStack(8, new ItemStack(Items.COAL));
        world.setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        return barrel;
    }

    private static LiveSettlement recoverFailedDeposit(TestContext context, LiveSettlement colony, Path journal,
                                                        AtomicReference<IOException> failures) throws IOException {
        IOException prior = failures.get();
        context.assertTrue(prior == null, "Server already has a real chunk-save failure");
        boolean rejected = false;
        failures.set(new IOException("Injected smelting delivery checkpoint failure"));
        try { colony.tick(); }
        catch (IOException expected) { rejected = true; }
        finally { failures.set(prior); }
        context.assertTrue(rejected, "Smelting delivery did not report its failed checkpoint");
        var pending = WorldTransactionStore.open(journal);
        context.assertTrue(!pending.pending().isEmpty(), "Failed delivery lost its pending inventory write");
        JsonObject expected = pending.state();
        expected.addProperty("paused", true);
        colony.residents().forEach(Entity::discard);
        var restored = LiveSettlement.open(context.getWorld().getServer(), journal);
        context.assertTrue(restored.snapshot().equals(expected), "Recovery changed the committed batch or material ledger");
        context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Recovery did not checkpoint the delivered batch");
        return reopenTwice(context, restored, journal);
    }

    private static LiveSettlement reopenTwice(TestContext context, LiveSettlement colony, Path journal) throws IOException {
        var current = colony;
        for (int attempt = 0; attempt < 2; attempt++) {
            current.close();
            JsonObject expected = WorldTransactionStore.open(journal).state();
            expected.addProperty("paused", true);
            current = LiveSettlement.open(context.getWorld().getServer(), journal);
            context.assertTrue(current.snapshot().equals(expected), "Reload changed smelting work, cargo or tool durability");
            assertConserved(context, current.stockpile(), current.snapshot());
        }
        return current;
    }

    private static void assertConserved(TestContext context, BlockPos barrel, JsonObject state) {
        Set<String> items = new HashSet<>();
        for (String category : Set.of("initialItems", "produced", "crafted", "consumed", "imported", "exported")) {
            state.getAsJsonObject(category).keySet().forEach(item -> items.add(item.substring(PREFIX.length())));
        }
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        for (int slot = 0; slot < inventory.size(); slot++) if (!inventory.getStack(slot).isEmpty()) {
            items.add(Registries.ITEM.getId(inventory.getStack(slot).getItem()).getPath());
        }
        for (var entry : state.getAsJsonArray("residents")) {
            for (String category : Set.of("cargo", "tools")) entry.getAsJsonObject().getAsJsonObject(category)
                    .keySet().forEach(item -> items.add(item.substring(PREFIX.length())));
        }
        for (String item : items) {
            int actual = inventoryCount(context, barrel, item);
            for (var entry : state.getAsJsonArray("residents")) {
                JsonObject resident = entry.getAsJsonObject();
                actual += count(resident, "cargo", item);
                if (resident.getAsJsonObject("tools").has(PREFIX + item)) actual++;
            }
            int expected = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(actual == expected, "Smelting resource balance failed for " + item + ": " + actual + " != " + expected);
        }
    }

    private static int inventoryCount(TestContext context, BlockPos barrel, String item) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        int result = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            var stack = inventory.getStack(slot);
            if (Registries.ITEM.getId(stack.getItem()).toString().equals(PREFIX + item)) result += stack.getCount();
        }
        return result;
    }

    private static void assertReturnedPick(TestContext context, BlockPos barrel) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        int returned = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (!stack.isOf(Items.WOODEN_PICKAXE)) continue;
            returned += stack.getCount();
            context.assertTrue(stack.getDamage() == 10, "Returned wooden pick lost its seven initial damage plus three mining uses");
        }
        context.assertTrue(returned == 1, "Tool upgrade lost or duplicated the returned wooden pick");
    }

    private static JsonObject worker(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }

    private static boolean batchWork(JsonObject worker) {
        return worker.get("task").getAsString().equals("CRAFT") && worker.has("recipe")
                && !worker.get("recipe").isJsonNull() && worker.get("recipe").getAsString().equals(IRON_BATCH);
    }

    private static int count(JsonObject state, String category, String item) {
        JsonObject values = state.getAsJsonObject(category);
        return values == null || !values.has(PREFIX + item) ? 0 : values.get(PREFIX + item).getAsInt();
    }

    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        return directory.resolve(name + "-" + UUID.randomUUID() + ".json");
    }
}
