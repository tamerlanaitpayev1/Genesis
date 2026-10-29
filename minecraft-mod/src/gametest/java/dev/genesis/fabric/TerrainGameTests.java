package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveEcology;
import dev.genesis.fabric.live.LiveSettlement;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.LeavesBlock;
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

/** Real terrain, vanilla navigation and durable cargo; residents are never repositioned by a test. */
public final class TerrainGameTests implements FabricGameTest {
    private static final String LOG = "minecraft:oak_log";

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 300)
    public void failedReachabilityProbeDoesNotReplaceAnActiveRoute(TestContext context) throws IOException {
        BlockPos barrel = prepare(context);
        wall(context, 21, 27, 18, 22, 4);
        BlockPos enclosed = oak(context, 24, 1, 20);
        BlockPos destination = context.getAbsolutePos(new BlockPos(13, 1, 25));
        var colony = LiveSettlement.create(context.getWorld(), barrel, 1, freshJournal(context, "isolated-path-probe"));
        boolean[] moving = {false};
        // Give vanilla physics time to put the spawned resident on the ground.
        context.runAtTick(5, () -> {
            var worker = colony.residents().getFirst();
            context.assertTrue(worker.moveNear(destination, 0.6), "Fixture needs a real active vanilla route");
            var route = worker.getNavigation().getCurrentPath();
            BlockPos target = worker.getNavigation().getTargetPos();
            context.assertTrue(route != null && target != null, "Active route is missing");
            for (int attempt = 0; attempt < 2; attempt++) {
                context.assertTrue(!worker.canReach(enclosed, 2.4), "An isolated tree became reachable through a cached route");
                context.assertTrue(worker.getNavigation().getCurrentPath() == route
                                && target.equals(worker.getNavigation().getTargetPos()),
                        "Read-only path probe replaced the resident's active navigation state");
            }
            assertConserved(context, barrel, colony.snapshot());
            context.assertTrue(colony.snapshot().getAsJsonObject("produced").isEmpty()
                            && colony.snapshot().getAsJsonObject("consumed").isEmpty(),
                    "Path probes must not create or spend resources");
            moving[0] = true;
        });
        context.runAtEveryTick(() -> {
            if (!moving[0]) return;
            var worker = colony.residents().getFirst();
            if (!worker.near(destination, 2.4)) {
                context.assertTrue(!worker.getNavigation().isIdle(),
                        "Navigation finished outside action reach instead of completing its final step");
                return;
            }
            try {
                assertConserved(context, barrel, colony.snapshot());
                colony.close();
                moving[0] = false;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4000)
    public void workerClimbsFiveBlockTerraceAndReturnsRealLogs(TestContext context) throws IOException {
        BlockPos barrel = prepare(context);
        // A five-block terrace lies outside the old observation window (+4).
        for (int x = 18; x <= 30; x++) for (int z = 4; z <= 12; z++) {
            column(context, x, z, 5);
        }
        for (int z = 13; z <= 16; z++) for (int x = 21; x <= 27; x++) {
            column(context, x, z, 17 - z);
        }
        BlockPos tree = oak(context, 24, 6, 8);
        var colony = LiveSettlement.create(context.getWorld(), barrel, 1, freshJournal(context, "terrace-logs"));
        colony.setPaused(false);
        double[] highest = {barrel.getY()};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                for (var worker : colony.residents()) highest[0] = Math.max(highest[0], worker.getY());
                JsonObject state = colony.snapshot();
                assertConserved(context, barrel, state);
                if (stock(context, barrel, LOG) < 4) return;
                context.assertTrue(highest[0] >= barrel.getY() + 4.5, "Worker did not physically climb the terrace");
                context.assertTrue(context.getWorld().getBlockState(tree).isAir(), "Terrace trunk was not removed");
                context.assertTrue(count(state, "produced", LOG) == 4 && carried(state, LOG) == 0,
                        "Terrace harvest was duplicated or not deposited");
                context.assertTrue(colony.residents().getFirst().getY() < barrel.getY() + 1,
                        "Worker deposited the harvest without descending to the barrel");
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(3990, () -> context.assertTrue(done[0], "Terrace delivery did not finish: "
                + colony.status() + " | " + colony.snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 3000)
    public void inaccessibleNearTreeIsNotHarvestedThroughWallAndFarTreeIsUsed(TestContext context) throws IOException {
        BlockPos barrel = prepare(context);
        // Initial spawn is north of the barrel, within work reach of this trunk, but behind a wall.
        BlockPos enclosed = oak(context, 24, 1, 21);
        wall(context, 21, 27, 18, 22, 4);
        BlockPos reachable = oak(context, 13, 1, 17);
        context.assertTrue(!LiveEcology.standingPositions(context.getWorld(), enclosed).isEmpty(),
                "Enclosed tree must have real approaches inside its wall");
        var colony = LiveSettlement.create(context.getWorld(), barrel, 1, freshJournal(context, "unreachable-tree"));
        context.assertTrue(colony.residents().getFirst().squaredDistanceTo(net.minecraft.util.math.Vec3d.ofCenter(enclosed)) <= 2.4 * 2.4,
                "Fixture must exercise interaction distance across a solid wall");
        colony.setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject state = colony.snapshot();
                assertConserved(context, barrel, state);
                context.assertTrue(context.getWorld().getBlockState(enclosed).isOf(Blocks.OAK_LOG),
                        "Worker harvested an unreachable tree through a wall");
                if (stock(context, barrel, LOG) < 4) return;
                context.assertTrue(context.getWorld().getBlockState(reachable).isAir(),
                        "Worker did not choose the reachable alternative tree");
                context.assertTrue(count(state, "produced", LOG) == 4 && carried(state, LOG) == 0,
                        "Alternative harvest must deliver exactly the four actual logs");
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(2990, () -> context.assertTrue(done[0], "Reachable alternative was not used: "
                + colony.status() + " | " + colony.snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 4000)
    public void blockedReturnPathRetainsCargoAcrossCancellationAndReload(TestContext context) throws IOException {
        BlockPos barrel = prepare(context);
        wall(context, 8, 20, 8, 20, 4);
        gate(context, false);
        BlockPos tree = oak(context, 14, 1, 14);
        Path journal = freshJournal(context, "blocked-cargo");
        LiveSettlement[] colony = {LiveSettlement.create(context.getWorld(), barrel, 1, journal)};
        colony[0].setPaused(false);
        long[] closedAt = {-1};
        boolean[] reopened = {false};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                JsonObject worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                assertConserved(context, barrel, state);
                if (closedAt[0] < 0 && carried(state, LOG) == 4 && worker.get("task").getAsString().equals("DEPOSIT")) {
                    context.assertTrue(colony[0].residents().getFirst().getX()
                                    < context.getAbsolutePos(new BlockPos(19, 1, 14)).getX(),
                            "Worker left enclosure before the return path was interrupted");
                    gate(context, true);
                    closedAt[0] = context.getTick();
                }
                if (closedAt[0] >= 0 && !reopened[0] && context.getTick() > closedAt[0] + 5
                        && worker.get("task").getAsString().equals("IDLE")) {
                    context.assertTrue(carried(state, LOG) == 4 && stock(context, barrel, LOG) == 0,
                            "Cancellation lost cargo or delivered it through the closed gate");
                    context.assertTrue(count(state, "produced", LOG) == 4 && count(state, "consumed", LOG) == 0,
                            "Cancelled return changed the material ledger");
                    colony[0].close();
                    colony[0] = LiveSettlement.open(context.getWorld().getServer(), journal);
                    JsonObject restored = colony[0].snapshot();
                    context.assertTrue(restored.get("paused").getAsBoolean() && carried(restored, LOG) == 4,
                            "Reload failed to retain the four carried logs while paused");
                    assertConserved(context, barrel, restored);
                    gate(context, false);
                    reopened[0] = true;
                    colony[0].setPaused(false);
                }
                if (!reopened[0] || stock(context, barrel, LOG) < 4) return;
                context.assertTrue(context.getWorld().getBlockState(tree).isAir(), "Reload recreated the harvested tree");
                context.assertTrue(count(state, "produced", LOG) == 4 && carried(state, LOG) == 0,
                        "Reopened route duplicated or lost the original cargo");
                assertConserved(context, barrel, state);
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(3990, () -> context.assertTrue(done[0], "Interrupted delivery did not recover: gateClosed="
                + closedAt[0] + ", reopened=" + reopened[0] + ", " + colony[0].status()
                + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 12000)
    public void buildingsUseSeparateReachableTerracesAndKeepPlansAcrossReload(TestContext context) throws IOException {
        SettlementFixture.prepare(context);
        // Rugged columns are deliberately unsuitable for horizontal buildings. Only the barrel
        // courtyard and two small connected terraces have room; each terrace fits one project.
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) {
            column(context, x, z, (x + z) % 2 == 0 ? 8 : 10);
        }
        for (int x = 22; x <= 26; x++) for (int z = 22; z <= 26; z++) carveFloor(context, x, z, 0);
        for (int x = 12; x <= 16; x++) for (int z = 22; z <= 25; z++) carveFloor(context, x, z, 3);
        for (int x = 32; x <= 36; x++) for (int z = 22; z <= 25; z++) carveFloor(context, x, z, 6);
        for (int x = 17; x <= 21; x++) carveFloor(context, x, 24, Math.max(0, 19 - x));
        for (int x = 27; x <= 31; x++) carveFloor(context, x, 24, x - 26);
        BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
        var world = context.getWorld();
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        world.setBlockState(context.getAbsolutePos(new BlockPos(22, 0, 22)), Blocks.WATER.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        // Real starter inventory isolates site planning and hauling from resource discovery.
        // Exactly these building materials must disappear into the forty placed blocks.
        inventory.setStack(0, new ItemStack(Items.OAK_LOG, 24));
        inventory.setStack(1, new ItemStack(Items.OAK_PLANKS, 15));
        inventory.setStack(2, new ItemStack(Items.CRAFTING_TABLE));
        inventory.setStack(3, new ItemStack(Items.WOODEN_HOE));
        inventory.setStack(4, new ItemStack(Items.WOODEN_AXE));
        inventory.setStack(5, new ItemStack(Items.BREAD, 64));
        Path journal = freshJournal(context, "terrace-buildings");
        LiveSettlement[] colony = {LiveSettlement.create(world, barrel, 1, journal)};
        colony[0].develop();
        JsonObject planned = colony[0].snapshot();
        int shelterY = Integer.MAX_VALUE;
        int workshopY = Integer.MAX_VALUE;
        int granaryY = Integer.MAX_VALUE;
        for (var entry : planned.getAsJsonArray("shelterBlocks")) {
            shelterY = Math.min(shelterY, pos(entry.getAsJsonObject()).getY());
        }
        for (var entry : planned.getAsJsonArray("developmentPlan")) {
            JsonObject cell = entry.getAsJsonObject();
            int y = pos(cell.getAsJsonObject("position")).getY();
            if (cell.get("project").getAsString().equals("WORKSHOP")) workshopY = Math.min(workshopY, y);
            else granaryY = Math.min(granaryY, y);
        }
        context.assertTrue(shelterY > barrel.getY() && workshopY > barrel.getY() && shelterY != workshopY,
                "Shelter and workshop must occupy the two distinct elevated terraces");
        context.assertTrue(granaryY == barrel.getY(), "Granary moved away from the real existing barrel");
        context.assertTrue(planned.getAsJsonArray("built").isEmpty()
                        && planned.getAsJsonArray("developmentBuilt").isEmpty(),
                "Planning must not create completed blocks");
        assertConserved(context, barrel, planned);
        colony[0].close();
        colony[0] = LiveSettlement.open(world.getServer(), journal);
        context.assertTrue(colony[0].snapshot().getAsJsonArray("shelterBlocks").equals(planned.getAsJsonArray("shelterBlocks"))
                        && colony[0].snapshot().getAsJsonArray("developmentPlan").equals(planned.getAsJsonArray("developmentPlan")),
                "Reload replanned buildings or changed their terrace coordinates");
        colony[0].setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, barrel, state);
                if (state.getAsJsonArray("built").size() != 12 || state.getAsJsonArray("developmentBuilt").size() != 28) return;
                for (var entry : state.getAsJsonArray("built")) {
                    context.assertTrue(world.getBlockState(pos(entry.getAsJsonObject())).isOf(Blocks.OAK_LOG),
                            "Finished terrace shelter has no real log block");
                }
                for (var entry : state.getAsJsonArray("developmentPlan")) {
                    JsonObject cell = entry.getAsJsonObject();
                    String actual = Registries.BLOCK.getId(world.getBlockState(pos(cell.getAsJsonObject("position"))).getBlock()).toString();
                    context.assertTrue(actual.equals(cell.get("block").getAsString()),
                            "Finished terrace project does not match its persisted blueprint");
                }
                context.assertTrue(count(state, "consumed", LOG) == 24
                                && count(state, "consumed", "minecraft:oak_planks") == 15
                                && count(state, "consumed", "minecraft:crafting_table") == 1,
                        "Terrace construction did not consume exactly its real building materials");
                context.assertTrue(stock(context, barrel, LOG) == 0 && carried(state, LOG) == 0,
                        "Finished buildings retained spent logs");
                context.assertTrue(state.getAsJsonObject("produced").size() == 0 && state.getAsJsonObject("crafted").size() == 0,
                        "Site planning generated resources or silently crafted extra materials");
                context.assertTrue(world.getBlockState(context.getAbsolutePos(new BlockPos(14, 3, 24))).isOf(Blocks.DIRT)
                                && world.getBlockState(context.getAbsolutePos(new BlockPos(34, 6, 24))).isOf(Blocks.DIRT),
                        "Construction replaced the natural terrace foundations");
                colony[0].close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(11990, () -> context.assertTrue(done[0], "Terrace buildings did not finish: "
                + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    private static BlockPos prepare(TestContext context) {
        BlockPos barrel = SettlementFixture.prepare(context);
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
        return barrel;
    }

    private static void column(TestContext context, int x, int z, int floorY) {
        for (int y = 1; y <= floorY; y++) context.setBlockState(new BlockPos(x, y, z), Blocks.DIRT);
    }

    private static void carveFloor(TestContext context, int x, int z, int floorY) {
        for (int y = floorY + 1; y <= 10; y++) context.setBlockState(new BlockPos(x, y, z), Blocks.AIR);
    }

    private static BlockPos oak(TestContext context, int x, int rootY, int z) {
        for (int y = rootY; y < rootY + 4; y++) context.setBlockState(new BlockPos(x, y, z), Blocks.OAK_LOG);
        // One attached natural crown keeps the fixture bounded and never supplies an extra trunk.
        context.setBlockState(new BlockPos(x, rootY + 4, z), Blocks.OAK_LEAVES.getDefaultState()
                .with(LeavesBlock.PERSISTENT, false).with(LeavesBlock.DISTANCE, 1));
        return context.getAbsolutePos(new BlockPos(x, rootY, z));
    }

    private static void wall(TestContext context, int minX, int maxX, int minZ, int maxZ, int height) {
        for (int y = 1; y <= height; y++) {
            for (int x = minX; x <= maxX; x++) {
                context.setBlockState(new BlockPos(x, y, minZ), Blocks.STONE);
                context.setBlockState(new BlockPos(x, y, maxZ), Blocks.STONE);
            }
            for (int z = minZ; z <= maxZ; z++) {
                context.setBlockState(new BlockPos(minX, y, z), Blocks.STONE);
                context.setBlockState(new BlockPos(maxX, y, z), Blocks.STONE);
            }
        }
    }

    private static void gate(TestContext context, boolean closed) {
        for (int z = 14; z <= 16; z++) for (int y = 1; y <= 4; y++) {
            context.setBlockState(new BlockPos(20, y, z), closed ? Blocks.STONE : Blocks.AIR);
        }
    }

    private static void assertConserved(TestContext context, BlockPos barrel, JsonObject state) {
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
        var items = new HashSet<>(actual.keySet());
        for (String category : new String[]{"initialItems", "produced", "crafted", "imported", "consumed", "exported"}) {
            items.addAll(state.getAsJsonObject(category).keySet());
        }
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Resource imbalance for " + item
                    + ": ledger=" + expected + ", actual=" + actual.getOrDefault(item, 0));
        }
    }

    private static int count(JsonObject state, String category, String item) {
        JsonObject values = state.getAsJsonObject(category);
        return values == null || !values.has(item) ? 0 : values.get(item).getAsInt();
    }

    private static int carried(JsonObject state, String item) {
        int result = 0;
        for (var entry : state.getAsJsonArray("residents")) result += count(entry.getAsJsonObject(), "cargo", item);
        return result;
    }

    private static int stock(TestContext context, BlockPos barrel, String item) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        int result = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (!stack.isEmpty() && Registries.ITEM.getId(stack.getItem()).toString().equals(item)) result += stack.getCount();
        }
        return result;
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
