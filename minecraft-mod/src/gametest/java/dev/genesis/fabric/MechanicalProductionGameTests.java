package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.fabric.live.LiveEcology;
import dev.genesis.fabric.live.LiveSawmill;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.block.LeavesBlock;
import net.minecraft.block.PillarBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.Entity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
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

/** Mechanical topology affects real resident work, paid inputs and the existing transaction journal. */
public final class MechanicalProductionGameTests implements FabricGameTest {
    private static final String PREFIX = "minecraft:";

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 12100)
    public void longDriveBreakAndOverloadRetainOneLogAndDeliverSixPlanksOnce(TestContext context) throws Exception {
        BlockPos barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        world.setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        // Normal construction spends 24 logs and 15 planks, leaving exactly the one test input.
        inventory.setStack(0, new ItemStack(Items.OAK_LOG, 25));
        inventory.setStack(1, new ItemStack(Items.OAK_PLANKS, 15));
        inventory.setStack(2, new ItemStack(Items.CRAFTING_TABLE));
        inventory.setStack(3, new ItemStack(Items.WOODEN_AXE));
        inventory.setStack(4, new ItemStack(Items.WOODEN_HOE));
        inventory.setStack(5, new ItemStack(Items.BREAD, 64));
        Path journal = freshJournal(context, "mechanical-production");
        LiveSettlement[] colony = {LiveSettlement.create(world, barrel, 1, journal)};
        colony[0].develop();
        BlockPos station = barrel.add(-12, 0, -10);
        BlockPos gear = assembleLongDrive(context, station);
        BlockPos breakAt = station.west(2);
        colony[0].setPaused(false);
        var failureField = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        failureField.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<IOException> failures = (AtomicReference<IOException>) failureField.get(world.getServer());
        boolean[] prepared = {false};
        boolean[] broken = {false};
        boolean[] overloaded = {false};
        boolean[] resumedWork = {false};
        boolean[] converted = {false};
        boolean[] recovered = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = colony[0].snapshot();
                JsonObject worker = worker(before);
                if (prepared[0] && !broken[0] && sawCraft(worker) && worker.get("work").getAsInt() == 20) {
                    world.setBlockState(breakAt, Blocks.AIR.getDefaultState());
                    context.assertTrue(!LiveSawmill.inspect(world, station).powered(), "A gap in the long shaft still transmitted power");
                    colony[0].tick();
                    assertInterrupted(context, barrel, before, colony[0].snapshot());
                    colony[0] = reopenTwice(context, colony[0], journal);
                    world.setBlockState(breakAt, Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
                    assertDrive(context, station, 8, 4, true);
                    colony[0].setPaused(false);
                    broken[0] = true;
                    return;
                }
                if (broken[0] && !overloaded[0] && sawCraft(worker) && worker.get("work").getAsInt() == 20) {
                    world.setBlockState(gear.south(), Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.Z));
                    world.setBlockState(gear.south(2), Blocks.STONECUTTER.getDefaultState());
                    world.setBlockState(gear.west(), Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
                    world.setBlockState(gear.west(2), Blocks.STONECUTTER.getDefaultState());
                    assertDrive(context, station, 8, 12, false);
                    colony[0].tick();
                    assertInterrupted(context, barrel, before, colony[0].snapshot());
                    // Leave the third machine physically present, but uncouple it from the common drive.
                    world.setBlockState(gear.west(), Blocks.AIR.getDefaultState());
                    assertDrive(context, station, 8, 8, true);
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                    overloaded[0] = true;
                    return;
                }
                if (overloaded[0] && !resumedWork[0] && sawCraft(worker) && worker.get("work").getAsInt() == 40) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    context.assertTrue(worker(colony[0].snapshot()).get("work").getAsInt() == 40,
                            "Reload reset the unfinished powered work");
                    colony[0].setPaused(false);
                    resumedWork[0] = true;
                    return;
                }
                if (converted[0] && !recovered[0] && worker.get("task").getAsString().equals("DEPOSIT")
                        && count(worker, "cargo", "oak_planks") == 6 && worker.get("work").getAsInt() == 11) {
                    colony[0] = recoverFailedDeposit(context, colony[0], journal, failures);
                    recovered[0] = true;
                } else colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                if (!prepared[0]) {
                    if (!allBuilt(context, state)) return;
                    context.assertTrue(inventoryCount(context, barrel, "oak_log") == 1
                                    && inventoryCount(context, barrel, "oak_planks") == 0
                                    && count(state, "consumed", "oak_log") == 24
                                    && count(state, "consumed", "oak_planks") == 15,
                            "Construction did not leave exactly one real log and no planks");
                    colony[0].configureSawmill(station);
                    assertDrive(context, station, 8, 4, true);
                    BlockPos repair = state.getAsJsonArray("developmentPlan").asList().stream()
                            .map(entry -> entry.getAsJsonObject())
                            .filter(cell -> cell.get("project").getAsString().equals("GRANARY")
                                    && cell.get("block").getAsString().equals(PREFIX + "oak_planks"))
                            .map(cell -> pos(cell.getAsJsonObject("position"))).findFirst().orElseThrow();
                    world.setBlockState(repair, Blocks.AIR.getDefaultState());
                    prepared[0] = true;
                    return;
                }
                int output = count(state, "crafted", "oak_planks") - count(before, "crafted", "oak_planks");
                if (output > 0) {
                    context.assertTrue(broken[0] && overloaded[0] && resumedWork[0]
                                    && sawCraft(worker) && worker.get("work").getAsInt() == 79,
                            "The connected drive completed before eighty work ticks after both interruptions");
                    context.assertTrue(output == 6 && count(state, "consumed", "oak_log") == 25
                                    && count(worker(state), "cargo", "oak_planks") == 6,
                            "One log did not become exactly six carried planks");
                    converted[0] = true;
                }
                if (!recovered[0]) return;
                context.assertTrue(inventoryCount(context, barrel, "oak_planks") == 6
                                && inventoryCount(context, barrel, "oak_log") == 0
                                && count(state, "crafted", "oak_planks") == 6
                                && count(state, "consumed", "oak_log") == 25
                                && worker(state).getAsJsonObject("cargo").isEmpty(),
                        "Recovered six-plank delivery duplicated or lost a resource");
                assertDrive(context, station, 8, 8, true);
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(12000, () -> context.assertTrue(done[0], "Mechanical production stalled: prepared=" + prepared[0]
                + ", broken=" + broken[0] + ", overloaded=" + overloaded[0] + ", resumed=" + resumedWork[0]
                + ", converted=" + converted[0] + ", recovered=" + recovered[0] + ", " + colony[0].status()
                + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 450)
    public void horizontalShaftUnderNaturalLeavesIsNotHarvestedAsATree(TestContext context) throws IOException {
        BlockPos barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new ItemStack(Items.BREAD, 64));
        BlockPos start = barrel.add(-12, 0, -8);
        Set<BlockPos> shafts = new HashSet<>();
        for (int offset = 0; offset < 7; offset++) {
            BlockPos shaft = start.east(offset);
            shafts.add(shaft);
            world.setBlockState(shaft, Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
            world.setBlockState(shaft.up(), Blocks.OAK_LEAVES.getDefaultState().with(LeavesBlock.PERSISTENT, false).with(LeavesBlock.DISTANCE, 1));
            world.setBlockState(shaft.up(2), Blocks.OAK_LEAVES.getDefaultState().with(LeavesBlock.PERSISTENT, false).with(LeavesBlock.DISTANCE, 2));
            context.assertTrue(!LiveEcology.naturalOakRoot(world, shaft) && LiveEcology.planOakTree(world, shaft).isEmpty(),
                    "A horizontal mechanical shaft under leaves was accepted as a natural trunk");
        }
        // Same rooted oak and leaves, changing only the axis, proves the fixture exercises the guard.
        world.setBlockState(start, Blocks.OAK_LOG.getDefaultState());
        context.assertTrue(LiveEcology.planOakTree(world, start).isPresent(), "The control vertical trunk lacks natural-tree conditions");
        world.setBlockState(start, Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
        Path journal = freshJournal(context, "mechanical-shaft-tree-guard");
        var colony = LiveSettlement.create(world, barrel, 1, journal);
        colony.setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject state = colony.snapshot();
                context.assertTrue(!worker(state).get("task").getAsString().equals("WOOD")
                                && count(state, "produced", "oak_log") == 0 && count(worker(state), "cargo", "oak_log") == 0,
                        "A wood-starved resident tried to turn the unconfigured horizontal shaft into tree resources");
                for (BlockPos shaft : shafts) context.assertTrue(world.getBlockState(shaft).isOf(Blocks.OAK_LOG)
                                && world.getBlockState(shaft).get(PillarBlock.AXIS) == Direction.Axis.X,
                        "A resident damaged a horizontal shaft outside the configured-network protection");
                if (context.getTick() < 400) return;
                assertConserved(context, barrel, state);
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    private static BlockPos assembleLongDrive(TestContext context, BlockPos station) {
        var world = context.getWorld();
        world.setBlockState(station, Blocks.STONECUTTER.getDefaultState());
        for (int step = 1; step <= 4; step++) {
            world.setBlockState(station.west(step), Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
        }
        BlockPos gear = station.west(5);
        world.setBlockState(gear, Blocks.STRIPPED_OAK_WOOD.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.Y));
        for (int step = 1; step <= 3; step++) {
            world.setBlockState(gear.north(step), Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.Z));
        }
        for (int step = 4; step <= 5; step++) {
            world.setBlockState(gear.north(step).west(), Blocks.GLASS.getDefaultState());
            world.setBlockState(gear.north(step).east(), Blocks.GLASS.getDefaultState());
        }
        world.setBlockState(gear.north(6), Blocks.GLASS.getDefaultState());
        world.setBlockState(gear.north(5), Blocks.WATER.getDefaultState());
        world.setBlockState(gear.north(4), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 1));
        return gear;
    }

    private static void assertDrive(TestContext context, BlockPos station, int capacity, int load, boolean powered) {
        var report = LiveSawmill.inspect(context.getWorld(), station);
        context.assertTrue(report.assembled() && report.capacity() == capacity && report.load() == load && report.powered() == powered,
                "Unexpected connected drive state: " + report);
    }

    private static void assertInterrupted(TestContext context, BlockPos barrel, JsonObject before, JsonObject after) {
        context.assertTrue(!sawCraft(worker(after)) && count(worker(after), "cargo", "oak_log") == 1,
                "Interrupted mechanical work lost its exact input log");
        context.assertTrue(before.getAsJsonObject("consumed").equals(after.getAsJsonObject("consumed"))
                        && before.getAsJsonObject("crafted").equals(after.getAsJsonObject("crafted"))
                        && count(after, "crafted", "oak_planks") == 0,
                "A stopped drive consumed input or produced output");
        assertConserved(context, barrel, after);
    }

    private static LiveSettlement recoverFailedDeposit(TestContext context, LiveSettlement colony, Path journal,
                                                        AtomicReference<IOException> failures) throws IOException {
        IOException prior = failures.get();
        context.assertTrue(prior == null, "Server already has a real chunk-save failure");
        boolean rejected = false;
        failures.set(new IOException("Injected mechanical output delivery checkpoint failure"));
        try { colony.tick(); }
        catch (IOException expected) { rejected = true; }
        finally { failures.set(prior); }
        context.assertTrue(rejected, "Delivery checkpoint failure was not reported");
        WorldTransactionStore pending = WorldTransactionStore.open(journal);
        context.assertTrue(!pending.pending().isEmpty(), "Failed delivery lost its durable world journal");
        JsonObject expected = pending.state();
        expected.addProperty("paused", true);
        colony.residents().forEach(Entity::discard);
        LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
        context.assertTrue(restored.snapshot().equals(expected), "Recovery changed the committed six-plank delivery");
        context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Recovery left unfinished inventory mutations");
        return reopenTwice(context, restored, journal);
    }

    private static LiveSettlement reopenTwice(TestContext context, LiveSettlement colony, Path journal) throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            colony.close();
            JsonObject expected = WorldTransactionStore.open(journal).state();
            expected.addProperty("paused", true);
            colony = LiveSettlement.open(context.getWorld().getServer(), journal);
            context.assertTrue(colony.snapshot().equals(expected), "Reload changed mechanical work, cargo or ledger");
            assertConserved(context, colony.stockpile(), colony.snapshot());
        }
        return colony;
    }

    private static boolean allBuilt(TestContext context, JsonObject state) {
        if (state.getAsJsonArray("built").size() != 12 || state.getAsJsonArray("developmentBuilt").size() != 28) return false;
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
            int expected = count(state, "initialItems", item) + count(state, "produced", item) + count(state, "crafted", item)
                    + count(state, "imported", item) - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(actual == expected, "Mechanical production resource imbalance for " + item + ": " + actual + " != " + expected);
        }
    }

    private static int inventoryCount(TestContext context, BlockPos barrel, String item) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        int result = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (Registries.ITEM.getId(stack.getItem()).toString().equals(PREFIX + item)) result += stack.getCount();
        }
        return result;
    }

    private static boolean sawCraft(JsonObject worker) {
        return worker.get("task").getAsString().equals("CRAFT") && !worker.get("recipe").isJsonNull()
                && worker.get("recipe").getAsString().equals(ProductionCatalog.SAWN_PLANKS);
    }

    private static JsonObject worker(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }

    private static int count(JsonObject state, String category, String item) {
        JsonObject values = state.getAsJsonObject(category);
        return values.has(PREFIX + item) ? values.get(PREFIX + item).getAsInt() : 0;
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
