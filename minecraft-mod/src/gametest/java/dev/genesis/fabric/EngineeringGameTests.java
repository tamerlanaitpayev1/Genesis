package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.geology.MineralCatalog;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.fabric.live.LiveSawmill;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.block.PillarBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Engineering uses real stations, blocks, work, cargo and inventories through the production WAL. */
public final class EngineeringGameTests implements FabricGameTest {
    private static final String PREFIX = "minecraft:";

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 8100)
    public void namedStarterPickDoesNotPreventCraftingAndUsingAnOrdinaryPick(TestContext context) throws IOException {
        BlockPos barrel = prepare(context, true);
        var world = context.getWorld();
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        ItemStack named = new ItemStack(Items.WOODEN_PICKAXE);
        named.setDamage(17);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Keep this keepsake"));
        inventory.setStack(6, named.copy());
        inventory.setStack(7, new ItemStack(Items.STICK, 2));
        BlockPos quarry = barrel.add(12, 0, -8);
        BlockPos stone = quarry.east();
        world.setBlockState(stone, Blocks.STONE.getDefaultState());
        Path journal = freshJournal(context, "engineering-named-pick-starvation");
        LiveSettlement[] colony = {LiveSettlement.create(world, barrel, 1, journal)};
        colony[0].develop();
        colony[0].configureQuarry(quarry);
        colony[0].setPaused(false);
        long[] reloadedAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                var actual = ((BarrelBlockEntity) world.getBlockEntity(barrel)).getStack(6);
                context.assertTrue(actual.getCount() == 1 && ItemStack.areItemsAndComponentsEqual(actual, named),
                        "Tool selection consumed, renamed or changed the damage of the named starter pick");
                if (inventoryCount(context, barrel, "cobblestone") != 1) return;
                context.assertTrue(world.getBlockState(stone).isAir() && count(state, "produced", "cobblestone") == 1,
                        "The ordinary pick did not remove and deliver exactly one real stone block");
                context.assertTrue(count(state, "crafted", "wooden_pickaxe") == 1
                                && toolUses(worker(state), "wooden_pickaxe") == 58
                                && count(state, "consumed", "wooden_pickaxe") == 0,
                        "The named pick blocked ordinary production or replaced the newly crafted pick");
                if (reloadedAt[0] < 0) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    var restored = ((BarrelBlockEntity) world.getBlockEntity(barrel)).getStack(6);
                    context.assertTrue(restored.getCount() == 1 && ItemStack.areItemsAndComponentsEqual(restored, named),
                            "Reload changed the exact named pick stack");
                    colony[0].setPaused(false);
                    reloadedAt[0] = context.getTick();
                }
                if (context.getTick() - reloadedAt[0] < 60) return;
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(8000, () -> context.assertTrue(done[0], "Named starter pick prevented ordinary mining: "
                + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 12100)
    public void waterSawmillRetainsInterruptedInputAndBuildsAfterDoubleReload(TestContext context) throws IOException {
        BlockPos barrel = prepare(context, false);
        Path journal = freshJournal(context, "engineering-sawmill");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].develop();
        BlockPos station = barrel.add(-12, 0, -10);
        assembleSawmill(context, station);
        colony[0].configureSawmill(station);
        colony[0].setPaused(false);
        boolean[] stopped = {false};
        boolean[] reloadedWork = {false};
        boolean[] converted = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                JsonObject worker = worker(before);
                if (!stopped[0] && sawCraft(worker) && worker.get("work").getAsInt() >= 20) {
                    context.getWorld().setBlockState(station.east(), Blocks.GLASS.getDefaultState());
                    context.assertTrue(!LiveSawmill.inspect(context.getWorld(), station).powered(), "Blocked flow still powered the sawmill");
                    colony[0].tick();
                    JsonObject interrupted = colony[0].snapshot();
                    context.assertTrue(count(interrupted, "crafted", "oak_planks") == count(before, "crafted", "oak_planks")
                                    && count(interrupted, "consumed", "oak_log") == count(before, "consumed", "oak_log"),
                            "Loss of power consumed an input or completed a recipe");
                    context.assertTrue(count(worker(interrupted), "cargo", "oak_log") == 1,
                            "The interrupted worker must retain the exact input log");
                    context.assertTrue(!sawCraft(worker(interrupted)), "An unpowered craft kept working");
                    assertConserved(context, barrel, interrupted);
                    colony[0] = reopenTwice(context, colony[0], journal);
                    context.getWorld().setBlockState(station.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 1));
                    context.assertTrue(LiveSawmill.inspect(context.getWorld(), station).powered(), "Restored flow did not restart the drive");
                    colony[0].setPaused(false);
                    stopped[0] = true;
                    return;
                }
                colony[0].tick();
                JsonObject after = colony[0].snapshot();
                assertConserved(context, barrel, after);
                int planks = count(after, "crafted", "oak_planks") - count(before, "crafted", "oak_planks");
                if (planks > 0) {
                    context.assertTrue(sawCraft(worker) && worker.get("work").getAsInt() == 79,
                            "Sawn planks must require all eighty powered work ticks");
                    context.assertTrue(planks == 6
                                    && count(after, "consumed", "oak_log") - count(before, "consumed", "oak_log") == 1,
                            "The powered sawmill must consume exactly one log for six planks");
                    converted[0] = true;
                }
                if (stopped[0] && !reloadedWork[0] && sawCraft(worker(after)) && worker(after).get("work").getAsInt() >= 10) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                    reloadedWork[0] = true;
                }
                if (!stopped[0] || !reloadedWork[0] || !converted[0] || !allBuilt(context, after)) return;
                context.assertTrue(LiveSawmill.inspect(context.getWorld(), station).powered(), "The physical flow did not remain stable");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(12000, () -> context.assertTrue(done[0], "Sawmill cycle stalled: stopped=" + stopped[0]
                + ", reloaded=" + reloadedWork[0] + ", converted=" + converted[0] + ", " + colony[0].status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 12100)
    public void finiteQuarryWearsPickAndDeliversOnceAcrossFailedCheckpoint(TestContext context) throws Exception {
        BlockPos barrel = prepare(context, true);
        BlockPos quarry = barrel.add(12, 0, -8);
        BlockPos stone = quarry.east();
        BlockPos coal = quarry.south();
        var world = context.getWorld();
        world.setBlockState(stone, Blocks.STONE.getDefaultState());
        world.setBlockState(coal, Blocks.COAL_ORE.getDefaultState());
        Path journal = freshJournal(context, "engineering-quarry");
        LiveSettlement[] colony = {LiveSettlement.create(world, barrel, 1, journal)};
        colony[0].develop();
        colony[0].configureQuarry(quarry);
        colony[0].setPaused(false);
        var failureField = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        failureField.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<IOException> failures = (AtomicReference<IOException>) failureField.get(world.getServer());
        boolean[] recovered = {false};
        boolean[] reloadedCargo = {false};
        Set<String> carried = new HashSet<>();
        long[] exhaustedAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                JsonObject worker = worker(before);
                String task = worker.get("task").getAsString();
                int finishAt = -1;
                if (task.equals("MINE")) {
                    BlockPos target = pos(worker.getAsJsonObject("target"));
                    finishAt = MineralCatalog.findByBlock(Registries.BLOCK.getId(world.getBlockState(target).getBlock()).toString())
                            .map(mineral -> mineral.workTicks() - 1).orElse(-1);
                }
                if (!recovered[0] && finishAt >= 0 && worker.get("work").getAsInt() == finishAt) {
                    colony[0] = recoverFailedMine(context, colony[0], journal, failures);
                    colony[0].setPaused(false);
                    recovered[0] = true;
                } else colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                for (String item : Set.of("cobblestone", "coal")) {
                    int mined = count(state, "produced", item) - count(before, "produced", item);
                    if (mined > 0) {
                        context.assertTrue(mined == 1 && count(worker(state), "cargo", item) == 1,
                                "Mining must put one real block yield into resident cargo");
                        context.assertTrue(world.getBlockState(item.equals("coal") ? coal : stone).isAir(),
                                "Mining added cargo without removing the real block");
                        int remaining = toolUses(worker(state), "wooden_pickaxe");
                        int total = count(state, "produced", "cobblestone") + count(state, "produced", "coal");
                        context.assertTrue(remaining == 2 - total, "Mining did not spend exactly one pickaxe use");
                        carried.add(item);
                    }
                }
                if (!reloadedCargo[0] && count(worker(state), "cargo", "coal") > 0) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                    reloadedCargo[0] = true;
                }
                if (!recovered[0] || !reloadedCargo[0] || carried.size() != 2
                        || inventoryCount(context, barrel, "cobblestone") != 1 || inventoryCount(context, barrel, "coal") != 1) return;
                context.assertTrue(count(state, "consumed", "wooden_pickaxe") == 1,
                        "The starter pick with two uses must break on the second mined block");
                context.assertTrue(world.getBlockState(stone).isAir() && world.getBlockState(coal).isAir(),
                        "An exhausted deposit regenerated");
                context.assertTrue(count(state, "produced", "cobblestone") == 1 && count(state, "produced", "coal") == 1,
                        "An exhausted or replayed deposit produced duplicate resources");
                if (exhaustedAt[0] < 0) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                    exhaustedAt[0] = context.getTick();
                }
                if (context.getTick() - exhaustedAt[0] < 120) return;
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(12000, () -> context.assertTrue(done[0], "Quarry cycle stalled: carried=" + carried
                + ", recovered=" + recovered[0] + ", cargoReload=" + reloadedCargo[0] + ", " + colony[0].status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void driveRequiresFlowAndAlignedSupportedShaft(TestContext context) {
        BlockPos barrel = SettlementFixture.prepare(context);
        BlockPos station = barrel.add(-12, 0, -10);
        var world = context.getWorld();
        assembleSawmill(context, station);
        var running = LiveSawmill.inspect(world, station);
        context.assertTrue(running.assembled() && running.powered() && running.capacity() == 8 && running.load() == 4,
                "A complete physical drive must power exactly one station");
        world.setBlockState(station.east(), Blocks.WATER.getDefaultState());
        var still = LiveSawmill.inspect(world, station);
        context.assertTrue(still.assembled() && !still.powered() && still.capacity() == 0,
                "Source water must not count as a flowing drive");
        world.setBlockState(station.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 1));
        world.setBlockState(station.west(), Blocks.OAK_LOG.getDefaultState());
        context.assertTrue(!LiveSawmill.inspect(world, station).assembled(), "A vertical log cannot transmit horizontal power");
        world.setBlockState(station.west(), Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
        world.setBlockState(station.west().down(), Blocks.AIR.getDefaultState());
        context.assertTrue(!LiveSawmill.inspect(world, station).powered(), "An unsupported shaft cannot power the sawmill");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 6100)
    public void enclosedPoweredSawmillFallsBackBeforeTakingItsInput(TestContext context) throws IOException {
        BlockPos barrel = prepare(context, false);
        BlockPos station = barrel.add(-12, 0, -10);
        Path journal = freshJournal(context, "engineering-unreachable-sawmill");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].develop();
        assembleSawmill(context, station);
        // The drive remains intact inside a closed room. No exterior standing position is within
        // work reach, and its roof is too high to work through from above.
        for (int dx = -4; dx <= 4; dx++) for (int dz = -4; dz <= 4; dz++) {
            if (Math.max(Math.abs(dx), Math.abs(dz)) == 4) {
                for (int dy = 0; dy < 4; dy++) {
                    context.getWorld().setBlockState(station.add(dx, dy, dz), Blocks.GLASS.getDefaultState());
                }
            }
            context.getWorld().setBlockState(station.add(dx, 4, dz), Blocks.GLASS.getDefaultState());
        }
        colony[0].configureSawmill(station);
        boolean[] routeChecked = {false};
        boolean[] done = {false};
        context.runAtTick(5, () -> {
            context.assertTrue(colony[0].residents().getFirst().canPlanRoute(), "Resident has not reached supported ground");
            context.assertTrue(LiveSawmill.inspect(context.getWorld(), station).powered(), "Enclosing the drive interrupted its water supply");
            context.assertTrue(!colony[0].residents().getFirst().canReach(station, 2.4), "The supposedly enclosed station has a navigable approach");
            routeChecked[0] = true;
            try { colony[0].setPaused(false); }
            catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                context.assertTrue(!sawRecipe(worker(state)), "An unreachable sawmill reserved a recipe or took its input");
                assertConserved(context, barrel, state);
                int planks = count(state, "crafted", "oak_planks") - count(before, "crafted", "oak_planks");
                if (planks == 0) return;
                context.assertTrue(routeChecked[0] && planks == 4
                                && count(state, "consumed", "oak_log") - count(before, "consumed", "oak_log") == 1,
                        "An inaccessible powered sawmill must allow the ordinary one-log/four-plank recipe");
                context.assertTrue(LiveSawmill.inspect(context.getWorld(), station).powered(), "Fallback was caused by missing power instead of a blocked route");
                colony[0] = reopenTwice(context, colony[0], journal);
                context.assertTrue(pos(colony[0].snapshot().getAsJsonObject("sawmill")).equals(station),
                        "Fallback or reload silently disconnected the configured sawmill");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(6000, () -> context.assertTrue(done[0], "Unreachable-station fallback stalled: " + colony[0].status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 6100)
    public void disablingSawmillRetainsCarriedInputAcrossReloadAndAllowsOrdinaryCraft(TestContext context) throws IOException {
        BlockPos barrel = prepare(context, false);
        BlockPos station = barrel.add(-12, 0, -10);
        Path journal = freshJournal(context, "engineering-disabled-sawmill");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].develop();
        assembleSawmill(context, station);
        colony[0].configureSawmill(station);
        colony[0].setPaused(false);
        boolean[] disabled = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                if (!disabled[0] && sawCraft(worker(state)) && worker(state).get("work").getAsInt() >= 10) {
                    context.assertTrue(count(worker(state), "cargo", "oak_log") == 1, "Sawmill worker never received its real input");
                    colony[0].configureSawmill(null);
                    JsonObject disconnected = colony[0].snapshot();
                    context.assertTrue(!sawRecipe(worker(disconnected)) && count(worker(disconnected), "cargo", "oak_log") == 1,
                            "Disabling the sawmill failed to cancel work while preserving its carried log");
                    for (String ledger : Set.of("initialItems", "produced", "crafted", "consumed")) {
                        context.assertTrue(disconnected.getAsJsonObject(ledger).equals(state.getAsJsonObject(ledger)),
                                "Disabling the sawmill changed the " + ledger + " ledger");
                    }
                    context.assertTrue(LiveSawmill.inspect(context.getWorld(), station).powered(), "Disabling the assignment modified the real drive");
                    colony[0] = reopenTwice(context, colony[0], journal);
                    JsonObject restored = colony[0].snapshot();
                    context.assertTrue((!restored.has("sawmill") || restored.get("sawmill").isJsonNull())
                                    && count(worker(restored), "cargo", "oak_log") == 1,
                            "Reload restored a disabled assignment or lost its input");
                    colony[0].setPaused(false);
                    disabled[0] = true;
                    return;
                }
                if (!disabled[0]) return;
                context.assertTrue(!sawRecipe(worker(state)), "A disabled sawmill received another job");
                int planks = count(state, "crafted", "oak_planks") - count(before, "crafted", "oak_planks");
                if (planks == 0) return;
                context.assertTrue(planks == 4
                                && count(state, "consumed", "oak_log") - count(before, "consumed", "oak_log") == 1,
                        "After disabling the sawmill, the retained log must fund the ordinary four-plank recipe");
                colony[0] = reopenTwice(context, colony[0], journal);
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(6000, () -> context.assertTrue(done[0], "Disabling the carried-input job stalled: disabled="
                + disabled[0] + ", " + colony[0].status()));
    }

    private static BlockPos prepare(TestContext context, boolean mining) {
        BlockPos barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.OAK_LOG, 64));
        inventory.setStack(1, new ItemStack(Items.SWEET_BERRIES, 64));
        inventory.setStack(2, new ItemStack(Items.WOODEN_AXE));
        inventory.setStack(3, new ItemStack(Items.WOODEN_HOE));
        if (mining) {
            inventory.setStack(4, new ItemStack(Items.OAK_PLANKS, 32));
            inventory.setStack(5, new ItemStack(Items.CRAFTING_TABLE));
            ItemStack pick = new ItemStack(Items.WOODEN_PICKAXE);
            pick.setDamage(pick.getMaxDamage() - 2);
            inventory.setStack(6, pick);
        }
        world.setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        return barrel;
    }

    /** One source feeds one non-source cell in a contained channel; ordinary fluid ticks keep it alive. */
    private static void assembleSawmill(TestContext context, BlockPos station) {
        var world = context.getWorld();
        world.setBlockState(station, Blocks.STONECUTTER.getDefaultState());
        world.setBlockState(station.west(), Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
        for (int x = 1; x <= 2; x++) {
            world.setBlockState(station.add(x, 0, -1), Blocks.GLASS.getDefaultState());
            world.setBlockState(station.add(x, 0, 1), Blocks.GLASS.getDefaultState());
        }
        world.setBlockState(station.east(3), Blocks.GLASS.getDefaultState());
        world.setBlockState(station.east(2), Blocks.WATER.getDefaultState());
        world.setBlockState(station.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 1));
    }

    private static LiveSettlement recoverFailedMine(TestContext context, LiveSettlement colony, Path journal,
                                                     AtomicReference<IOException> failures) throws IOException {
        IOException prior = failures.get();
        context.assertTrue(prior == null, "Server already has a real chunk-save failure");
        boolean rejected = false;
        failures.set(new IOException("Injected quarry checkpoint failure"));
        try { colony.tick(); }
        catch (IOException expected) { rejected = true; }
        finally { failures.set(prior); }
        context.assertTrue(rejected, "MINE did not report its failed checkpoint");
        WorldTransactionStore pending = WorldTransactionStore.open(journal);
        context.assertTrue(!pending.pending().isEmpty(), "Failed mining lost its write-ahead entry");
        JsonObject expected = pending.state();
        expected.addProperty("paused", true);
        colony.residents().forEach(Entity::discard);
        LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
        context.assertTrue(restored.snapshot().equals(expected), "Recovery changed committed mining output or pick wear");
        context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Recovery left pending mining changes");
        return reopenTwice(context, restored, journal);
    }

    private static LiveSettlement reopenTwice(TestContext context, LiveSettlement colony, Path journal) throws IOException {
        LiveSettlement current = colony;
        for (int attempt = 0; attempt < 2; attempt++) {
            current.close();
            JsonObject expected = WorldTransactionStore.open(journal).state();
            expected.addProperty("paused", true);
            current = LiveSettlement.open(context.getWorld().getServer(), journal);
            context.assertTrue(current.snapshot().equals(expected), "Reopening changed work, cargo, items or tool durability");
            assertConserved(context, current.stockpile(), current.snapshot());
        }
        return current;
    }

    private static boolean allBuilt(TestContext context, JsonObject state) {
        for (var entry : state.getAsJsonArray("shelterBlocks")) {
            if (!context.getWorld().getBlockState(pos(entry.getAsJsonObject())).isOf(Blocks.OAK_LOG)) return false;
        }
        for (var entry : state.getAsJsonArray("developmentPlan")) {
            JsonObject cell = entry.getAsJsonObject();
            if (!Registries.BLOCK.getId(context.getWorld().getBlockState(pos(cell.getAsJsonObject("position"))).getBlock())
                    .toString().equals(cell.get("block").getAsString())) return false;
        }
        return true;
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
            context.assertTrue(actual == expected, "Engineering resource balance failed for " + item + ": " + actual + " != " + expected);
        }
    }

    private static int inventoryCount(TestContext context, BlockPos barrel, String item) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        int count = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (Registries.ITEM.getId(stack.getItem()).toString().equals(PREFIX + item)) count += stack.getCount();
        }
        return count;
    }

    private static JsonObject worker(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }

    private static boolean sawCraft(JsonObject worker) {
        return worker.get("task").getAsString().equals("CRAFT") && sawRecipe(worker);
    }

    private static boolean sawRecipe(JsonObject worker) {
        return worker.has("recipe")
                && !worker.get("recipe").isJsonNull() && worker.get("recipe").getAsString().equals(ProductionCatalog.SAWN_PLANKS);
    }

    private static int toolUses(JsonObject worker, String item) { return count(worker, "tools", item); }

    private static int count(JsonObject state, String category, String item) {
        JsonObject values = state.getAsJsonObject(category);
        return values == null || !values.has(PREFIX + item) ? 0 : values.get(PREFIX + item).getAsInt();
    }

    private static BlockPos pos(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }

    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        return directory.resolve(name + "-" + UUID.randomUUID() + ".json");
    }
}
