package dev.genesis.fabric;

import com.google.gson.JsonObject;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** Repairs follow completed construction and use real world damage, inventories, paths and WAL recovery. */
public final class RepairGameTests implements FabricGameTest {
    private static final String LOG = "minecraft:oak_log";
    private static final String PLANK = "minecraft:oak_planks";
    private static final String TABLE = "minecraft:crafting_table";

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 10100)
    public void damagedShelterWorkshopAndGranaryUseNewMaterialsWithoutDuplicatingMarkers(TestContext context) throws IOException {
        BlockPos barrel = prepare(context, 26, 17, false);
        Path journal = freshJournal(context, "repair-three-buildings");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].develop();
        colony[0].setPaused(false);
        BlockPos[] damaged = new BlockPos[3];
        int[] stage = {0};
        long[] repairedAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                if (stage[0] == 0) {
                    if (!allBuilt(context, state, true)) return;
                    assertSpent(context, state, 24, 15, 1);
                    damaged[0] = pos(state.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject());
                    damaged[1] = developmentCell(state, "WORKSHOP", PLANK);
                    damaged[2] = developmentCell(state, "GRANARY", PLANK);
                    for (BlockPos target : damaged) context.getWorld().setBlockState(target, Blocks.AIR.getDefaultState());
                    assertSpent(context, colony[0].snapshot(), 24, 15, 1);
                    context.assertTrue(colony[0].status().contains("shelter blocks=11/12")
                                    && colony[0].status().contains("development=26/28")
                                    && colony[0].status().contains("repairs=3"),
                            "Status must report actual damage before the next settlement tick");
                    stage[0] = 1;
                    return;
                }
                assertMarkers(context, state, true);
                if (stage[0] == 1) {
                    if (!allBuilt(context, state, true)) return;
                    assertSpent(context, state, 25, 17, 1);
                    context.assertTrue(state.getAsJsonObject("produced").isEmpty()
                                    && state.getAsJsonObject("crafted").isEmpty(),
                            "Repairs with sufficient stock must not invent or unnecessarily craft resources");
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                    repairedAt[0] = context.getTick();
                    stage[0] = 2;
                }
                if (stage[0] != 2 || context.getTick() < repairedAt[0] + 100) return;
                assertSpent(context, colony[0].snapshot(), 25, 17, 1);
                assertMarkers(context, colony[0].snapshot(), true);
                context.assertTrue(allBuilt(context, colony[0].snapshot(), true), "Reload undid a repaired building");
                context.assertTrue(colony[0].status().contains("repairs=0"), "Completed repairs remain in the damage counter");
                context.assertTrue(held(context, barrel, colony[0].snapshot(), LOG) == 1,
                        "Repair consumed the spare log a second time");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(10000, () -> context.assertTrue(done[0], "Three-building repair stalled at stage "
                + stage[0] + ": " + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 12100)
    public void destroyedWorkbenchAndEmptyStockTriggerRealHarvestAndReplacementRecipes(TestContext context) throws IOException {
        BlockPos barrel = prepare(context, 24, 15, true);
        BlockPos tree = context.getAbsolutePos(new BlockPos(12, 1, 8));
        Path journal = freshJournal(context, "repair-workbench-production");
        var colony = LiveSettlement.create(context.getWorld(), barrel, 1, journal);
        colony.develop();
        colony.setPaused(false);
        BlockPos[] targets = new BlockPos[2];
        boolean[] damaged = {false};
        boolean[] craftedWithoutBench = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject state = colony.snapshot();
                assertConserved(context, barrel, state);
                if (!damaged[0]) {
                    if (!allBuilt(context, state, true)) return;
                    assertSpent(context, state, 24, 15, 1);
                    context.assertTrue(held(context, barrel, state, LOG) == 0
                                    && held(context, barrel, state, PLANK) == 0
                                    && held(context, barrel, state, TABLE) == 0,
                            "Repair production fixture must start with no spare construction materials");
                    context.assertTrue(count(state, "produced", LOG) == 0, "Tree was harvested before repair demand existed");
                    targets[0] = developmentCell(state, "WORKSHOP", TABLE);
                    targets[1] = developmentCell(state, "GRANARY", PLANK);
                    for (BlockPos target : targets) context.getWorld().setBlockState(target, Blocks.AIR.getDefaultState());
                    damaged[0] = true;
                    return;
                }
                assertMarkers(context, state, true);
                if (count(state, "crafted", TABLE) == 1 && context.getWorld().getBlockState(targets[0]).isAir()) {
                    craftedWithoutBench[0] = true;
                }
                if (!allBuilt(context, state, true)) return;
                context.assertTrue(craftedWithoutBench[0], "Destroyed workbench was not replaced through its bench-free recipe");
                context.assertTrue(context.getWorld().getBlockState(tree).isAir()
                                && count(state, "produced", LOG) == 4,
                        "Repair must harvest exactly the four real tree logs");
                context.assertTrue(count(state, "crafted", PLANK) == 8 && count(state, "crafted", TABLE) == 1,
                        "Repair recipes must produce two batches of planks and one replacement crafting table");
                assertSpent(context, state, 26, 20, 2);
                context.assertTrue(held(context, barrel, state, LOG) == 2 && held(context, barrel, state, PLANK) == 3,
                        "Repair failed to retain unused harvested and crafted materials");
                try (var restored = reopenTwice(context, colony, journal)) {
                    assertConserved(context, barrel, restored.snapshot());
                    assertSpent(context, restored.snapshot(), 26, 20, 2);
                    context.assertTrue(allBuilt(context, restored.snapshot(), true), "Recovered workbench is absent after reload");
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(12000, () -> context.assertTrue(done[0], "Repair production stalled: "
                + colony.status() + " | " + colony.snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 7100)
    public void occupiedRepairRetainsCargoAndMatchingExternalReplacementCostsNothing(TestContext context) throws IOException {
        BlockPos barrel = prepare(context, 12, 0, true);
        Path journal = freshJournal(context, "repair-occupied-target");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].setPaused(false);
        BlockPos[] target = {null};
        int[] stage = {0};
        long[] holdUntil = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                JsonObject worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                assertConserved(context, barrel, state);
                if (stage[0] == 0) {
                    if (!allBuilt(context, state, false)) return;
                    context.assertTrue(count(state, "consumed", LOG) == 12, "Initial shelter did not consume twelve logs");
                    context.assertTrue(held(context, barrel, state, LOG) == 0 && count(state, "produced", LOG) == 0,
                            "Shelter repair fixture must have no remaining logs before damage");
                    target[0] = pos(state.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject());
                    context.getWorld().setBlockState(target[0], Blocks.AIR.getDefaultState());
                    stage[0] = 1;
                    return;
                }
                assertMarkers(context, state, false);
                if (stage[0] == 1 && worker.get("task").getAsString().equals("BUILD")
                        && count(worker, "cargo", LOG) == 1) {
                    context.assertTrue(count(state, "produced", LOG) == 4,
                            "A completed shelter with empty stock did not trigger real tree harvesting for repair");
                    context.getWorld().setBlockState(target[0], Blocks.STONE.getDefaultState());
                    stage[0] = 2;
                    return;
                }
                if (stage[0] == 2 && worker.get("task").getAsString().equals("IDLE")) {
                    context.assertTrue(count(worker, "cargo", LOG) == 1 && count(state, "consumed", LOG) == 12,
                            "Blocked repair lost or consumed the carried log");
                    colony[0] = reopenTwice(context, colony[0], journal);
                    context.assertTrue(count(colony[0].snapshot().getAsJsonArray("residents").get(0).getAsJsonObject(), "cargo", LOG) == 1,
                            "Reload lost the material from the cancelled repair");
                    colony[0].setPaused(false);
                    holdUntil[0] = context.getTick() + 100;
                    stage[0] = 3;
                    return;
                }
                if (stage[0] == 3) {
                    context.assertTrue(context.getWorld().getBlockState(target[0]).isOf(Blocks.STONE),
                            "Resident replaced an occupied repair target");
                    context.assertTrue(count(state, "consumed", LOG) == 12 && held(context, barrel, state, LOG) == 4,
                            "Waiting for an occupied repair target changed its material balance");
                    if (context.getTick() < holdUntil[0]) return;
                    context.getWorld().setBlockState(target[0], Blocks.OAK_LOG.getDefaultState());
                    holdUntil[0] = context.getTick() + 100;
                    stage[0] = 4;
                    return;
                }
                if (stage[0] == 4) {
                    context.assertTrue(count(state, "consumed", LOG) == 12 && held(context, barrel, state, LOG) == 4,
                            "An externally restored matching block charged the settlement for a repair");
                    if (context.getTick() < holdUntil[0]) return;
                    context.getWorld().setBlockState(target[0], Blocks.AIR.getDefaultState());
                    stage[0] = 5;
                    return;
                }
                if (stage[0] == 5 && worker.get("task").getAsString().equals("BUILD")
                        && count(worker, "cargo", LOG) == 1) {
                    // Also cover a matching external placement racing a repair after material pickup.
                    context.getWorld().setBlockState(target[0], Blocks.OAK_LOG.getDefaultState());
                    holdUntil[0] = context.getTick() + 100;
                    stage[0] = 6;
                    return;
                }
                if (stage[0] == 6) {
                    context.assertTrue(count(state, "consumed", LOG) == 12 && held(context, barrel, state, LOG) == 4,
                            "A matching block placed during BUILD consumed the carried repair material");
                    if (context.getTick() < holdUntil[0]) return;
                    context.getWorld().setBlockState(target[0], Blocks.AIR.getDefaultState());
                    stage[0] = 7;
                    return;
                }
                if (stage[0] != 7 || !context.getWorld().getBlockState(target[0]).isOf(Blocks.OAK_LOG)) return;
                context.assertTrue(count(state, "consumed", LOG) == 13 && held(context, barrel, state, LOG) == 3,
                        "Clearing the target did not consume exactly the preserved repair log");
                colony[0] = reopenTwice(context, colony[0], journal);
                assertMarkers(context, colony[0].snapshot(), false);
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(7000, () -> context.assertTrue(done[0], "Occupied repair stalled at stage " + stage[0]
                + ": " + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 10100)
    public void shelterAndDevelopmentRepairsRecoverFailedCheckpointsExactlyOnce(TestContext context) throws Exception {
        BlockPos barrel = prepare(context, 25, 16, false);
        Path journal = freshJournal(context, "repair-checkpoint-recovery");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].develop();
        colony[0].setPaused(false);
        var field = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var failures = (AtomicReference<IOException>) field.get(context.getWorld().getServer());
        Set<String> interrupted = new HashSet<>();
        Set<String> recovered = new HashSet<>();
        boolean[] damaged = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject worker = colony[0].snapshot().getAsJsonArray("residents").get(0).getAsJsonObject();
                String task = worker.get("task").getAsString();
                if (damaged[0] && Set.of("BUILD", "BUILD_EXTRA").contains(task)
                        && worker.get("work").getAsInt() == 3 && interrupted.add(task)) {
                    colony[0] = reopenTwice(context, colony[0], journal);
                    colony[0].setPaused(false);
                }
                if (damaged[0] && Set.of("BUILD", "BUILD_EXTRA").contains(task)
                        && worker.get("work").getAsInt() == 11 && recovered.add(task)) {
                    colony[0] = recoverFailedCommit(context, colony[0], journal, failures, task);
                    colony[0].setPaused(false);
                } else colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                if (!damaged[0]) {
                    if (!allBuilt(context, state, true)) return;
                    assertSpent(context, state, 24, 15, 1);
                    context.getWorld().setBlockState(pos(state.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject()),
                            Blocks.AIR.getDefaultState());
                    context.getWorld().setBlockState(developmentCell(state, "GRANARY", PLANK), Blocks.AIR.getDefaultState());
                    damaged[0] = true;
                    return;
                }
                assertMarkers(context, state, true);
                if (recovered.size() != 2 || interrupted.size() != 2 || !allBuilt(context, state, true)) return;
                assertSpent(context, state, 25, 16, 1);
                context.assertTrue(held(context, barrel, state, LOG) == 0 && held(context, barrel, state, PLANK) == 0,
                        "Repair checkpoint replay duplicated a consumed material");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(10000, () -> context.assertTrue(done[0], "Repair recovery stalled: interrupted="
                + interrupted + ", recovered=" + recovered + ", " + colony[0].status()
                + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    private static BlockPos prepare(TestContext context, int logs, int planks, boolean tree) {
        BlockPos barrel = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        world.setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.OAK_LOG, logs));
        if (planks > 0) {
            inventory.setStack(1, new ItemStack(Items.OAK_PLANKS, planks));
            inventory.setStack(2, new ItemStack(Items.CRAFTING_TABLE));
        }
        inventory.setStack(3, new ItemStack(Items.WOODEN_HOE));
        inventory.setStack(4, new ItemStack(Items.WOODEN_AXE));
        inventory.setStack(5, new ItemStack(Items.BREAD, 64));
        if (tree) SettlementFixture.oak(context, 12, 8);
        return barrel;
    }

    private static boolean allBuilt(TestContext context, JsonObject state, boolean development) {
        if (state.getAsJsonArray("built").size() != 12
                || development && state.getAsJsonArray("developmentBuilt").size() != 28) return false;
        for (var entry : state.getAsJsonArray("shelterBlocks")) {
            if (!context.getWorld().getBlockState(pos(entry.getAsJsonObject())).isOf(Blocks.OAK_LOG)) return false;
        }
        if (development) for (var entry : state.getAsJsonArray("developmentPlan")) {
            JsonObject cell = entry.getAsJsonObject();
            String actual = Registries.BLOCK.getId(context.getWorld().getBlockState(pos(cell.getAsJsonObject("position"))).getBlock()).toString();
            if (!actual.equals(cell.get("block").getAsString())) return false;
        }
        return true;
    }

    private static void assertMarkers(TestContext context, JsonObject state, boolean development) {
        for (String field : development ? new String[]{"built", "developmentBuilt"} : new String[]{"built"}) {
            Set<BlockPos> unique = new HashSet<>();
            state.getAsJsonArray(field).forEach(entry -> unique.add(pos(entry.getAsJsonObject())));
            int expected = field.equals("built") ? 12 : 28;
            context.assertTrue(state.getAsJsonArray(field).size() == expected && unique.size() == expected,
                    "Repair removed or duplicated historical completion markers in " + field);
        }
    }

    private static BlockPos developmentCell(JsonObject state, String project, String material) {
        for (var entry : state.getAsJsonArray("developmentPlan")) {
            JsonObject cell = entry.getAsJsonObject();
            if (cell.get("project").getAsString().equals(project) && cell.get("material").getAsString().equals(material)) {
                return pos(cell.getAsJsonObject("position"));
            }
        }
        throw new AssertionError("Missing fixture cell: " + project + " " + material);
    }

    private static LiveSettlement reopenTwice(TestContext context, LiveSettlement colony, Path journal) throws IOException {
        colony.close();
        JsonObject expected = WorldTransactionStore.open(journal).state();
        expected.addProperty("paused", true);
        for (int attempt = 0; attempt < 2; attempt++) {
            LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
            context.assertTrue(restored.snapshot().equals(expected), "Reload changed repair work, cargo or the material ledger");
            assertConserved(context, restored.stockpile(), restored.snapshot());
            if (attempt == 1) return restored;
            restored.close();
        }
        throw new AssertionError("unreachable");
    }

    private static LiveSettlement recoverFailedCommit(TestContext context, LiveSettlement colony, Path journal,
            AtomicReference<IOException> failures, String task) throws IOException {
        IOException prior = failures.get();
        context.assertTrue(prior == null, "Server already has a real chunk-save failure");
        boolean rejected = false;
        failures.set(new IOException("Injected repair checkpoint failure: " + task));
        try { colony.tick(); }
        catch (IOException expected) { rejected = true; }
        finally { failures.set(prior); }
        context.assertTrue(rejected, "Repair checkpoint failure was not reported for " + task);
        WorldTransactionStore pending = WorldTransactionStore.open(journal);
        context.assertTrue(!pending.pending().isEmpty(), "Interrupted repair lost its durable journal");
        JsonObject expected = pending.state();
        expected.addProperty("paused", true);
        colony.residents().forEach(net.minecraft.entity.Entity::discard);
        for (int attempt = 0; attempt < 2; attempt++) {
            LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
            context.assertTrue(restored.snapshot().equals(expected), "Repair recovery changed the committed " + task + " state");
            context.assertTrue(WorldTransactionStore.open(journal).pending().isEmpty(), "Repair recovery did not checkpoint its journal");
            assertConserved(context, restored.stockpile(), restored.snapshot());
            assertMarkers(context, restored.snapshot(), true);
            if (attempt == 1) return restored;
            restored.close();
        }
        throw new AssertionError("unreachable");
    }

    private static void assertSpent(TestContext context, JsonObject state, int logs, int planks, int tables) {
        context.assertTrue(count(state, "consumed", LOG) == logs && count(state, "consumed", PLANK) == planks
                        && count(state, "consumed", TABLE) == tables,
                "Unexpected construction/repair expenditure: " + state.getAsJsonObject("consumed"));
    }

    private static void assertConserved(TestContext context, BlockPos barrel, JsonObject state) {
        Map<String, Integer> actual = heldItems(context, barrel, state);
        var items = new HashSet<>(actual.keySet());
        for (String category : new String[]{"initialItems", "produced", "crafted", "imported", "consumed", "exported"}) {
            items.addAll(state.getAsJsonObject(category).keySet());
        }
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Repair resource imbalance for " + item
                    + ": ledger=" + expected + ", actual=" + actual.getOrDefault(item, 0));
        }
    }

    private static Map<String, Integer> heldItems(TestContext context, BlockPos barrel, JsonObject state) {
        Map<String, Integer> actual = new HashMap<>();
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (!stack.isEmpty()) actual.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        for (var entry : state.getAsJsonArray("residents")) {
            JsonObject worker = entry.getAsJsonObject();
            worker.getAsJsonObject("cargo").entrySet().forEach(item -> actual.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
            worker.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        return actual;
    }

    private static int held(TestContext context, BlockPos barrel, JsonObject state, String item) {
        return heldItems(context, barrel, state).getOrDefault(item, 0);
    }

    private static int count(JsonObject state, String category, String item) {
        JsonObject values = state.getAsJsonObject(category);
        return values == null || !values.has(item) ? 0 : values.get(item).getAsInt();
    }

    private static BlockPos pos(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }

    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(root);
        return root.resolve(name + "-" + java.util.UUID.randomUUID() + ".json");
    }
}
