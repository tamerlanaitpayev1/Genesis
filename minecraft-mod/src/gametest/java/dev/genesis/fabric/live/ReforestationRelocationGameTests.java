package dev.genesis.fabric.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;

/** Controlled remembered-stump fixtures; relocation, pickup, planting and replay use real production code. */
public final class ReforestationRelocationGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";
    private static final String SAPLING = "minecraft:oak_sapling";

    @GameTest(templateName = TEMPLATE, tickLimit = 900)
    public void relocationKeepsLocalStumpAndPlantsOneCarriedSaplingAfterReopen(TestContext context) throws IOException {
        Fixture fixture = relocationFixture(context);
        LiveSettlement[] colony = {LiveSettlement.open(context.getWorld().getServer(), fixture.journal)};
        colony[0].setPaused(false);
        colony[0].tick();
        JsonObject moved = colony[0].snapshot();
        context.assertTrue(colony[0].stockpile().equals(fixture.destination) && moved.get("relocation").isJsonNull(),
                "Late-HAUL fixture did not complete its already funded physical relocation");
        context.assertTrue(moved.getAsJsonArray("replantSites").size() == 1
                        && moved.getAsJsonArray("replantSites").contains(position(fixture.stump)),
                "Moving forgot a known local stump or retained out-of-range/reserved columns: " + moved.get("replantSites"));
        assertSaplingBalance(context, fixture.origin, fixture.destination, moved, 0);
        colony[0].close();
        colony[0] = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
        context.assertTrue(colony[0].snapshot().get("replantSites").equals(moved.get("replantSites")),
                "Reopening changed the retained forestry knowledge");
        colony[0].setPaused(false);
        boolean[] reopenedCargo = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                JsonObject worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                int consumed = count(state, "consumed", SAPLING);
                assertSaplingBalance(context, fixture.origin, fixture.destination, state, consumed);
                if (!reopenedCargo[0] && worker.get("task").getAsString().equals("PLANT")) {
                    context.assertTrue(count(worker, "cargo", SAPLING) == 1 && consumed == 0,
                            "Plant pickup failed to retain exactly one real unconsumed sapling");
                    colony[0].close();
                    colony[0] = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
                    JsonObject restored = colony[0].snapshot().getAsJsonArray("residents").get(0).getAsJsonObject();
                    context.assertTrue(restored.get("task").getAsString().equals("PLANT")
                                    && count(restored, "cargo", SAPLING) == 1,
                            "Cargo reload forgot the real sapling or planting target");
                    colony[0].setPaused(false); reopenedCargo[0] = true;
                    return;
                }
                if (consumed == 0) return;
                context.assertTrue(reopenedCargo[0] && consumed == 1
                                && context.getWorld().getBlockState(fixture.stump).isOf(Blocks.OAK_SAPLING),
                        "Retained stump was not planted exactly once through the real cargo workflow");
                context.assertTrue(state.getAsJsonArray("replantSites").isEmpty(), "Completed planting kept the outstanding stump");
                context.assertTrue(context.getWorld().getBlockState(fixture.reserved).isAir()
                                && context.getWorld().getBlockState(fixture.distant).isAir(),
                        "Reforestation planted in a reserved or out-of-range column");
                colony[0].close();
                try (var restored = LiveSettlement.open(context.getWorld().getServer(), fixture.journal)) {
                    restored.tick();
                    assertSaplingBalance(context, fixture.origin, fixture.destination, restored.snapshot(), 1);
                    context.assertTrue(restored.snapshot().getAsJsonArray("replantSites").isEmpty()
                                    && WorldTransactionStore.open(fixture.journal).pending().isEmpty(),
                            "Reopening resurrected a completed planting or left an unfinished resource operation");
                }
                done[0] = true; context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(890, () -> context.assertTrue(done[0], "Retained stump was never replanted: " + colony[0].status()
                + " | " + colony[0].snapshot().get("residents")));
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 200)
    public void savedPlantingTaskCannotOccupyFutureShelterAndRetainsItsSapling(TestContext context) throws IOException {
        BlockPos origin = ground(context);
        var world = context.getWorld();
        world.setBlockState(origin, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(origin)).setStack(0, new ItemStack(Items.OAK_SAPLING));
        Path journal = journal(context, "reserved-plant-task");
        JsonObject state;
        try (var initial = LiveSettlement.create(world, origin, 1, journal)) { state = initial.snapshot(); }
        BlockPos reserved = position(state.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject());
        // Simulate interruption after the single original item was picked up, before a
        // housing reservation became authoritative. No additional inventory is introduced.
        ((BarrelBlockEntity) world.getBlockEntity(origin)).clear();
        var worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
        worker.getAsJsonObject("cargo").addProperty(SAPLING, 1);
        worker.addProperty("task", "PLANT"); worker.add("target", position(reserved));
        worker.addProperty("x", reserved.getX() + 0.5); worker.addProperty("y", reserved.getY());
        worker.addProperty("z", reserved.getZ() - 0.5);
        state.getAsJsonArray("replantSites").add(position(reserved));
        LiveSnapshotValidator.validate(state); WorldTransactionStore.open(journal).updateState(state);
        var colony = LiveSettlement.open(world.getServer(), journal);
        colony.setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                assertSaplingBalance(context, origin, origin, colony.snapshot(), 0);
                context.assertTrue(world.getBlockState(reserved).isAir(), "A carried sapling occupied the future shelter");
                if (context.getTick() < 100) return;
                colony.close();
                try (var restored = LiveSettlement.open(world.getServer(), journal)) {
                    restored.tick();
                    assertSaplingBalance(context, origin, origin, restored.snapshot(), 0);
                }
                done[0] = true; context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
    }

    private static Fixture relocationFixture(TestContext context) throws IOException {
        BlockPos origin = ground(context), destination = origin.south(16);
        var world = context.getWorld();
        world.setBlockState(origin, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(origin)).setStack(0, new ItemStack(Items.OAK_SAPLING));
        Path journal = journal(context, "remembered-stump-move");
        JsonObject state;
        try (var initial = LiveSettlement.create(world, origin, 1, journal)) { state = initial.snapshot(); }
        // A late-HAUL fixture: the same finite sapling already resides in the real new barrel.
        // This test does not claim to exercise payment for the fixture's two barrels or workbench.
        world.setBlockState(destination, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(origin)).clear();
        ((BarrelBlockEntity) world.getBlockEntity(destination)).setStack(0, new ItemStack(Items.OAK_SAPLING));
        BlockPos bench = destination.east(3);
        world.setBlockState(bench, Blocks.CRAFTING_TABLE.getDefaultState());
        var shelters = LiveSitePlanner.shelters(world, destination, 1, Set.of(origin, destination, bench));
        JsonArray shelterJson = new JsonArray(); shelters.forEach(site -> shelterJson.add(position(site)));
        var moving = new JsonObject();
        moving.add("target", position(destination)); moving.add("workbench", position(bench)); moving.addProperty("phase", "HAUL");
        moving.add("shelterBlocks", shelterJson); moving.add("developmentPlan", new JsonArray()); moving.add("farmPlots", new JsonArray());
        state.add("relocation", moving);
        BlockPos stump = destination.west(5), distant = origin.north(10), reserved = shelters.getFirst();
        state.getAsJsonArray("replantSites").add(position(stump));
        state.getAsJsonArray("replantSites").add(position(distant));
        state.getAsJsonArray("replantSites").add(position(reserved));
        // A remembered column later used for old infrastructure must not acquire a new trunk.
        state.getAsJsonArray("replantSites").add(position(bench));
        var worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
        worker.addProperty("x", destination.getX() - 0.5); worker.addProperty("y", destination.getY());
        worker.addProperty("z", destination.getZ() + 0.5);
        LiveSnapshotValidator.validate(state); WorldTransactionStore.open(journal).updateState(state);
        return new Fixture(origin, destination, stump, distant, reserved, journal);
    }

    private static BlockPos ground(TestContext context) {
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++)
            context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        return context.getAbsolutePos(new BlockPos(24, 1, 16));
    }
    private static Path journal(TestContext context, String name) throws IOException {
        Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory); return directory.resolve(name + "-" + UUID.randomUUID() + ".json");
    }
    private static void assertSaplingBalance(TestContext context, BlockPos oldStore, BlockPos newStore, JsonObject state, int consumed) {
        int stored = saplings(context, oldStore) + (newStore.equals(oldStore) ? 0 : saplings(context, newStore));
        int carried = 0;
        for (var entry : state.getAsJsonArray("residents")) carried += count(entry.getAsJsonObject(), "cargo", SAPLING);
        context.assertTrue(count(state, "initialItems", SAPLING) == 1 && count(state, "produced", SAPLING) == 0
                        && count(state, "imported", SAPLING) == 0 && count(state, "consumed", SAPLING) == consumed
                        && stored + carried + consumed == 1,
                "Finite sapling imbalance: stock=" + stored + ", cargo=" + carried + ", consumed=" + consumed);
    }
    private static int saplings(TestContext context, BlockPos position) {
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(position); int total = 0;
        for (int slot = 0; slot < barrel.size(); slot++) if (barrel.getStack(slot).isOf(Items.OAK_SAPLING)) total += barrel.getStack(slot).getCount();
        return total;
    }
    private static int count(JsonObject object, String category, String item) {
        var items = object.getAsJsonObject(category); return items.has(item) ? items.get(item).getAsInt() : 0;
    }
    private static JsonObject position(BlockPos position) {
        var result = new JsonObject(); result.addProperty("x", position.getX()); result.addProperty("y", position.getY()); result.addProperty("z", position.getZ()); return result;
    }
    private static BlockPos position(JsonObject position) {
        return new BlockPos(position.get("x").getAsInt(), position.get("y").getAsInt(), position.get("z").getAsInt());
    }
    private record Fixture(BlockPos origin, BlockPos destination, BlockPos stump, BlockPos distant, BlockPos reserved, Path journal) { }
}
