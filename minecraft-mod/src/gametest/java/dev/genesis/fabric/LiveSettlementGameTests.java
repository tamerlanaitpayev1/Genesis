package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.live.LiveEcology;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;

/** Real navigation, blocks, physical barrel inventory and production persistence. */
public final class LiveSettlementGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void malformedLiveSnapshotIsRejectedWithoutReplacement(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
        var journal = freshJournal(context, "invalid-snapshot");
        LiveSettlement.create(context.getWorld(), barrel, 1, journal).close();
        var document = com.google.gson.JsonParser.parseString(Files.readString(journal)).getAsJsonObject();
        document.getAsJsonObject("state").getAsJsonArray("residents").get(0).getAsJsonObject().remove("x");
        Files.writeString(journal, document.toString());
        byte[] original = Files.readAllBytes(journal);
        boolean rejected = false;
        try { LiveSettlement.open(context.getWorld().getServer(), journal); }
        catch (IllegalArgumentException | IOException expected) { rejected = true; }
        context.assertTrue(rejected, "Snapshot missing a resident coordinate was accepted");
        context.assertTrue(java.util.Arrays.equals(original, Files.readAllBytes(journal)), "Rejected save was overwritten");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 1000)
    public void failedChunkSaveKeepsHarvestJournalAndReplaysWithoutDuplication(TestContext context) throws Exception {
        var barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        SettlementFixture.oak(context, 20, 20);
        var tree = context.getAbsolutePos(new BlockPos(20, 1, 20));
        var journal = freshJournal(context, "interrupted-harvest");
        var colony = LiveSettlement.create(world, barrel, 1, journal);
        colony.setPaused(false);
        var field = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var failures = (java.util.concurrent.atomic.AtomicReference<IOException>) field.get(world.getServer());
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                var worker = colony.snapshot().getAsJsonArray("residents").get(0).getAsJsonObject();
                if (!worker.get("task").getAsString().equals("WOOD") || worker.get("work").getAsInt() != 39) {
                    colony.tick();
                    return;
                }
                IOException prior = failures.get();
                context.assertTrue(prior == null, "Server already has a real chunk-save failure");
                boolean rejected = false;
                failures.set(new IOException("Injected GameTest failure between harvest and durable world checkpoint"));
                try { colony.tick(); }
                catch (IOException expected) { rejected = true; }
                finally { failures.set(prior); }
                context.assertTrue(rejected, "Chunk save failure was ignored");
                context.assertTrue(!WorldTransactionStore.open(journal).pending().isEmpty(), "Failure discarded recovery journal");
                context.assertTrue(world.getBlockState(tree).isAir(), "Failure was not injected after the physical harvest");
                // Discard transient entities without close/save: the persisted WAL is the only recovery authority.
                colony.residents().forEach(net.minecraft.entity.Entity::discard);
                for (int attempt = 0; attempt < 2; attempt++) {
                    try (var restored = LiveSettlement.open(world.getServer(), journal)) {
                        restored.tick();
                        var state = restored.snapshot();
                        context.assertTrue(count(state, "produced", "minecraft:oak_log") == 4,
                                "Recovery duplicated harvest production");
                        context.assertTrue(carried(state, "minecraft:oak_log") + stock(context, barrel, Items.OAK_LOG) == 4,
                                "Recovery duplicated or lost physical harvested logs");
                        context.assertTrue(world.getBlockState(tree).isAir(), "Recovery recreated harvested tree");
                        context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Successful world flush did not checkpoint journal");
                    }
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 6000)
    public void realSaplingIsSpentPlantedGrownAndHarvestedAgain(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new net.minecraft.item.ItemStack(Items.OAK_SAPLING));
        SettlementFixture.oak(context, 18, 15);
        for (int x : new int[]{18, 22, 26}) SettlementFixture.berries(context, x, 34);
        world.setBlockState(barrel.add(-4, -1, 0), Blocks.WATER.getDefaultState());
        var tree = context.getAbsolutePos(new BlockPos(18, 1, 15));
        var colony = LiveSettlement.create(world, barrel, 1, freshJournal(context, "oak-renewal"));
        colony.setPaused(false);
        boolean[] plantedAndGrown = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                var state = colony.snapshot();
                if (!plantedAndGrown[0] && world.getBlockState(tree).isOf(Blocks.OAK_SAPLING)) {
                    context.assertTrue(count(state, "consumed", "minecraft:oak_sapling") == 1,
                            "Planting did not consume the real sapling");
                    context.assertTrue(stock(context, barrel, Items.OAK_SAPLING) == 0
                                    && carried(state, "minecraft:oak_sapling") == 0,
                            "Planted sapling remained in an inventory");
                    // This isolates native oak growth from its random waiting time, not from its world checks.
                    for (int attempt = 0; attempt < 1000 && world.getBlockState(tree).isOf(Blocks.OAK_SAPLING); attempt++) {
                        world.getBlockState(tree).randomTick(world, tree, world.random);
                    }
                    context.assertTrue(world.getBlockState(tree).isOf(Blocks.OAK_LOG), "Vanilla sapling failed to become an oak");
                    context.assertTrue(LiveEcology.naturalOakRoot(world, tree), "Vanilla grown tree was not recognized as a natural oak root");
                    // Force the low-canopy case after real vanilla growth. These four natural,
                    // trunk-connected leaves block every adjacent head position without decaying.
                    for (var direction : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
                        var head = tree.offset(direction).up();
                        context.assertTrue(world.getBlockState(head).isAir()
                                || world.getBlockState(head).isOf(Blocks.OAK_LEAVES), "Unexpected branch in low-canopy fixture");
                        world.setBlockState(head, Blocks.OAK_LEAVES.getDefaultState()
                                .with(net.minecraft.block.LeavesBlock.PERSISTENT, false)
                                .with(net.minecraft.block.LeavesBlock.DISTANCE, 1));
                    }
                    context.assertTrue(LiveEcology.standingPositions(world, tree).isEmpty(),
                            "Low-canopy fixture did not block the immediate approaches");
                    plantedAndGrown[0] = true;
                }
                if (!plantedAndGrown[0] || count(state, "produced", "minecraft:oak_log") <= 4) return;
                context.assertTrue(!world.getBlockState(tree).isOf(Blocks.OAK_LOG), "Renewed tree was not actually felled");
                context.assertTrue(java.util.stream.StreamSupport.stream(state.getAsJsonArray("history").spliterator(), false)
                        .anyMatch(event -> event.getAsString().contains("harvested LEAVES")),
                        "Low canopy must be cleared through a real journaled leaf harvest");
                context.assertTrue(count(state, "produced", "minecraft:oak_log")
                        == stock(context, barrel, Items.OAK_LOG) + carried(state, "minecraft:oak_log")
                        + count(state, "consumed", "minecraft:oak_log"), "Clearing and regrowth duplicated logs");
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(5990, () -> context.assertTrue(done[0], "Oak renewal failed: planted/grown="
                + plantedAndGrown[0] + ", root=" + world.getBlockState(tree)
                + ", natural=" + LiveEcology.naturalOakRoot(world, tree)
                + ", approach=" + LiveEcology.standingPositions(world, tree).size()
                + ", plan=" + LiveEcology.planOakTree(world, tree).map(plan -> plan.changes().size()).orElse(0)
                + ", " + colony.status()));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 24100)
    public void tenResidentsLiveFromRealRenewableFood(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        for (int x : new int[]{8, 14, 20, 26, 32, 38}) {
            SettlementFixture.oak(context, x, 8);
            SettlementFixture.oak(context, x, 14);
        }
        var bushes = new ArrayList<BlockPos>();
        for (int x = 10; x <= 38; x += 4) for (int z : new int[]{30, 33, 36, 39, 42}) {
            SettlementFixture.berries(context, x, z);
            bushes.add(context.getAbsolutePos(new BlockPos(x, 1, z)));
        }
        world.setBlockState(barrel.add(-4, -1, 0), Blocks.WATER.getDefaultState());
        var colony = LiveSettlement.create(world, barrel, 10, freshJournal(context, "ten-residents"));
        var originalShelters = colony.snapshot().getAsJsonArray("shelterBlocks").deepCopy();
        colony.setPaused(false);
        var harvested = new HashSet<BlockPos>();
        var renewed = new HashSet<BlockPos>();
        var growthSchedule = new java.util.Random(42);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                for (BlockPos bush : bushes) {
                    var state = world.getBlockState(bush);
                    if (!state.isOf(Blocks.SWEET_BERRY_BUSH)) continue;
                    if (state.get(SweetBerryBushBlock.AGE) < 3) harvested.add(bush);
                    if (growthSchedule.nextInt(4096) < 3) {
                        // No player drives random chunk ticks in TestServer. Match vanilla's default
                        // expected 3/4096 random ticks per block per game tick, with a seeded schedule.
                        state.randomTick(world, bush, world.random);
                    }
                    if (harvested.contains(bush) && world.getBlockState(bush).get(SweetBerryBushBlock.AGE) == 3) renewed.add(bush);
                }
                if (context.getTick() < 24000) return;
                var state = colony.snapshot();
                int population = state.getAsJsonArray("residents").size();
                context.assertTrue(population >= 10 && population <= 32, "Population exceeded the bounded family model");
                var ids = new HashSet<String>();
                for (var resident : state.getAsJsonArray("residents")) {
                    var person = resident.getAsJsonObject();
                    ids.add(person.get("id").getAsString());
                    context.assertTrue(person.get("health").getAsDouble() > 90,
                            "Resident failed to survive autonomously: " + person);
                    context.assertTrue(person.get("hunger").getAsDouble() < 85 && person.get("thirst").getAsDouble() < 85,
                            "Resident has an unresolved critical need: " + person);
                }
                for (int founder = 1; founder <= 10; founder++)
                    context.assertTrue(ids.contains("resident-" + founder), "Original founder disappeared: resident-" + founder);
                context.assertTrue(colony.residents().size() == population && colony.residents().stream().allMatch(net.minecraft.entity.Entity::isAlive),
                        "A healthy recorded resident has no living physical entity");
                int births = 0;
                for (var entry : state.getAsJsonObject("society").getAsJsonArray("people")) {
                    var biography = entry.getAsJsonObject();
                    if (biography.get("bornAtTick").getAsLong() < 0) continue;
                    births++;
                    context.assertTrue(biography.getAsJsonArray("parents").size() == 2 && biography.get("alive").getAsBoolean(),
                            "Population growth lacks a living child's birth record");
                }
                context.assertTrue(births == population - 10, "Additional residents were not created through recorded births");
                context.assertTrue(!renewed.isEmpty(), "No harvested food plant regrew");
                context.assertTrue(count(state, "produced", "minecraft:sweet_berries") > bushes.size() * 2,
                        "Colony never harvested beyond the initial food crop: " + colony.status());
                context.assertTrue(count(state, "consumed", "minecraft:sweet_berries") >= 70,
                        "Twenty-four thousand ticks must exercise repeated eating: " + colony.status());
                int built = state.getAsJsonArray("built").size(), planned = state.getAsJsonArray("shelterBlocks").size();
                context.assertTrue(built >= 36 && built <= planned && planned <= 96,
                        "Initial housing is unfinished or expanded beyond its bounds: " + colony.status());
                for (var cell : originalShelters) {
                    var pos = cell.getAsJsonObject();
                    BlockPos block = new BlockPos(pos.get("x").getAsInt(), pos.get("y").getAsInt(), pos.get("z").getAsInt());
                    context.assertTrue(state.getAsJsonArray("built").contains(cell)
                            && world.getBlockState(block).isOf(Blocks.OAK_LOG), "An original shelter cell was not completed in the real world");
                }
                JsonObject metrics = new JsonObject();
                metrics.addProperty("serverTestTicks", context.getTick());
                metrics.addProperty("colonyTicks", state.get("tick").getAsLong());
                metrics.addProperty("timeOfDayAtStart", 6000);
                metrics.addProperty("timeOfDayAtEnd", world.getTimeOfDay());
                metrics.addProperty("daylightCycle", world.getGameRules().getBoolean(net.minecraft.world.GameRules.DO_DAYLIGHT_CYCLE));
                metrics.addProperty("initialBerryBushes", bushes.size());
                metrics.addProperty("regrownBerryBushes", renewed.size());
                metrics.addProperty("initialPopulation", 10);
                metrics.addProperty("currentPopulation", population);
                metrics.addProperty("births", births);
                metrics.addProperty("completedShelterCells", built);
                metrics.addProperty("plannedShelterCells", planned);
                metrics.addProperty("cropTickSampling", "seed 42, per-bush probability 3/4096 each server tick; vanilla randomTick");
                metrics.add("finalState", state);
                var metricsPath = world.getServer().getSavePath(WorldSavePath.ROOT)
                        .resolve("genesis-gametest/survival-metrics.json");
                Files.writeString(metricsPath, new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(metrics));
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 6000)
    public void treeToBarrelToShelterSurvivesReloads(TestContext context) throws IOException {
        var barrel = SettlementFixture.prepare(context);
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
        for (int x : new int[]{12, 18, 30, 36}) SettlementFixture.oak(context, x, 15);
        for (int x = 12; x <= 36; x += 3) SettlementFixture.berries(context, x, 34);
        context.getWorld().setBlockState(barrel.add(-4, -1, 0), Blocks.WATER.getDefaultState());
        var journal = freshJournal(context, "one-resident");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].setPaused(false);
        boolean[] reloads = new boolean[3];
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                int carried = carried(state, "minecraft:oak_log");
                int stock = stock(context, barrel, Items.OAK_LOG);
                int used = count(state, "consumed", "minecraft:oak_log");
                if ((!reloads[0] && carried > 0) || (reloads[0] && !reloads[1] && stock > 0)
                        || (reloads[1] && !reloads[2] && used > 0 && used < 12)) {
                    int phase = !reloads[0] ? 0 : !reloads[1] ? 1 : 2;
                    colony[0].close();
                    colony[0] = LiveSettlement.open(context.getWorld().getServer(), journal);
                    context.assertTrue(colony[0].snapshot().get("paused").getAsBoolean(), "Reload must start paused");
                    context.assertTrue(carried(colony[0].snapshot(), "minecraft:oak_log") == carried,
                            "Reload changed carried logs in phase " + phase);
                    context.assertTrue(stock(context, barrel, Items.OAK_LOG) == stock,
                            "Reload changed physical barrel logs in phase " + phase);
                    context.assertTrue(count(colony[0].snapshot(), "consumed", "minecraft:oak_log") == used,
                            "Reload duplicated building resources in phase " + phase);
                    reloads[phase] = true;
                    colony[0].setPaused(false);
                }
                if (used < 12) return;
                context.assertTrue(reloads[0] && reloads[1] && reloads[2], "Not all interruptions were exercised");
                var built = colony[0].snapshot().getAsJsonArray("built");
                context.assertTrue(built.size() == 12, "Shelter ledger must contain twelve blocks");
                for (var block : built) {
                    var pos = block.getAsJsonObject();
                    context.assertTrue(context.getWorld().getBlockState(new BlockPos(pos.get("x").getAsInt(),
                            pos.get("y").getAsInt(), pos.get("z").getAsInt())).isOf(Blocks.OAK_LOG),
                            "Shelter log exists in ledger but not in Minecraft world");
                }
                int produced = count(colony[0].snapshot(), "produced", "minecraft:oak_log");
                context.assertTrue(produced == stock(context, barrel, Items.OAK_LOG)
                        + carried(colony[0].snapshot(), "minecraft:oak_log") + used,
                        "Wood conservation failed after interrupted complete cycle");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(5990, () -> context.assertTrue(done[0], "Full cycle did not finish: "
                + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents").get(0)));
    }

    private static Path freshJournal(TestContext context, String name) throws IOException {
        var root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(root);
        // A unique file preserves failed-run journals for diagnosis instead of silently resetting them.
        return root.resolve(name + "-" + java.util.UUID.randomUUID() + ".json");
    }

    private static int count(JsonObject state, String category, String item) {
        var values = state.getAsJsonObject(category);
        return values == null || !values.has(item) ? 0 : values.get(item).getAsInt();
    }

    private static int carried(JsonObject state, String item) {
        int result = 0;
        for (var resident : state.getAsJsonArray("residents")) {
            result += count(resident.getAsJsonObject(), "cargo", item);
        }
        return result;
    }

    private static int stock(TestContext context, BlockPos barrel, Item item) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        int result = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (inventory.getStack(slot).isOf(item)) result += inventory.getStack(slot).getCount();
        }
        return result;
    }
}
