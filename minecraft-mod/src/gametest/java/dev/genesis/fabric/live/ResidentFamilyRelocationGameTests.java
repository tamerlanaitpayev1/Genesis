package dev.genesis.fabric.live;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.biology.BiologicalProfile;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Controlled late-relocation fixtures; care uses real barrels, navigation and the production journal. */
public final class ResidentFamilyRelocationGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 900)
    public void childMealUsesRelocationDestinationBarrelAndSurvivesCargoReload(TestContext context) throws IOException {
        Fixture fixture = prepare(context, true);
        var world = context.getWorld();
        LiveSettlement[] colony = {LiveSettlement.open(world.getServer(), fixture.journal)};
        colony[0].setPaused(false);
        boolean[] reloaded = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                var state = colony[0].snapshot();
                context.assertTrue(!state.get("relocation").isJsonNull(), "Fixture completed relocation before testing care during HAUL");
                context.assertTrue(bread(world, fixture.origin) == 0, "Childcare moved or recreated food in the emptied old barrel");
                if (!reloaded[0]) {
                    for (var entry : state.getAsJsonArray("residents")) {
                        var worker = entry.getAsJsonObject();
                        if (!worker.get("task").getAsString().equals("FEED_CHILD")) continue;
                        context.assertTrue(bread(world, fixture.destination) == 7 && count(state, "consumed", "minecraft:bread") == 0
                                        && count(worker, "cargo", "minecraft:bread") == 1,
                                "Meal pickup did not debit exactly one real item from the relocation destination");
                        String id = worker.get("id").getAsString();
                        colony[0].close();
                        colony[0] = LiveSettlement.open(world.getServer(), fixture.journal);
                        context.assertTrue(person(colony[0].snapshot(), id).get("task").getAsString().equals("FEED_CHILD")
                                        && count(person(colony[0].snapshot(), id), "cargo", "minecraft:bread") == 1,
                                "Reload lost the child's carried meal or delivery task");
                        colony[0].setPaused(false);
                        reloaded[0] = true;
                        return;
                    }
                    return;
                }
                if (count(state, "consumed", "minecraft:bread") == 0) return;
                context.assertTrue(count(state, "consumed", "minecraft:bread") == 1 && bread(world, fixture.destination) == 7
                                && person(state, "resident-3").get("hunger").getAsDouble() < 20,
                        "Relocating caregiver failed to feed the child exactly once");
                for (var entry : state.getAsJsonArray("residents")) context.assertTrue(
                        count(entry.getAsJsonObject(), "cargo", "minecraft:bread") == 0, "Consumed child meal remained in cargo");
                colony[0].close();
                try (var restored = LiveSettlement.open(world.getServer(), fixture.journal)) {
                    restored.tick();
                    context.assertTrue(count(restored.snapshot(), "consumed", "minecraft:bread") == 1
                                    && bread(world, fixture.destination) == 7 && bread(world, fixture.origin) == 0,
                            "Repeated paused load duplicated relocation care resources");
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(890, () -> context.assertTrue(done[0], "Relocation childcare stalled: " + colony[0].status()
                + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 500)
    public void childWithinFollowDistanceStillWalksInsideTheRelocationArrivalBoundary(TestContext context) throws IOException {
        Fixture fixture = prepare(context, false);
        var world = context.getWorld();
        var colony = LiveSettlement.open(world.getServer(), fixture.journal);
        colony.tick();
        var child = entity(colony, "resident-3");
        var start = child.getPos();
        var destinationCenter = net.minecraft.util.math.Vec3d.ofCenter(fixture.destination);
        double arrivalGap = start.distanceTo(destinationCenter) - 6;
        context.assertTrue(child.squaredDistanceTo(entity(colony, "resident-1")) < 16
                        && arrivalGap > 0 && !child.near(fixture.destination, 6),
                "Fixture must reproduce a child inside following distance but outside colony arrival distance");
        colony.setPaused(false);
        var previous = new net.minecraft.util.math.Vec3d[]{start};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                var state = colony.snapshot();
                var task = person(state, "resident-3").get("task").getAsString();
                context.assertTrue(child.getPos().squaredDistanceTo(previous[0]) <= 1,
                        "Child crossed the arrival boundary by a position jump instead of a continuous walk");
                previous[0] = child.getPos();
                context.assertTrue(Set.of("IDLE", "CHILD_FOLLOW", "DRINK", "REST").contains(task), "Relocation assigned adult hauling work to a child");
                if (!colony.stockpile().equals(fixture.destination)) return;
                // Completion clears transient tasks immediately. The required distance is the
                // actual initial gap to the six-block boundary, not an arbitrary longer walk.
                context.assertTrue(child.near(fixture.destination, 6) && child.getPos().distanceTo(start) >= arrivalGap - 1e-6,
                        "Relocation completed without the child's real arrival walk: gap=" + arrivalGap
                                + ", moved=" + child.getPos().distanceTo(start));
                context.assertTrue(state.get("relocation").isJsonNull() && colony.residents().size() == 3,
                        "Child arrival lost a resident or left relocation unfinished");
                colony.close();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(490, () -> context.assertTrue(done[0], "Child halted colony arrival while close to caregiver: "
                + colony.snapshot().getAsJsonArray("residents")));
    }

    private static Fixture prepare(TestContext context, boolean hungryChild) throws IOException {
        var world = context.getWorld();
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++)
            context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        BlockPos origin = context.getAbsolutePos(new BlockPos(24, 1, 24));
        BlockPos destination = origin.south(16);
        world.setBlockState(origin, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(origin)).setStack(0, new ItemStack(Items.BREAD, 8));
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("family-relocation-" + UUID.randomUUID() + ".json");
        int population = hungryChild ? 4 : 3;
        JsonObject state;
        try (var initial = LiveSettlement.create(world, origin, population, journal)) { state = initial.snapshot(); }
        // The fixture begins after its existing eight meals have already been moved, with both
        // physical endpoints present. No additional resource is introduced into the journal.
        world.setBlockState(destination, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(origin)).clear();
        ((BarrelBlockEntity) world.getBlockEntity(destination)).setStack(0, new ItemStack(Items.BREAD, 8));
        BlockPos workbench = destination.east(3);
        world.setBlockState(workbench, Blocks.CRAFTING_TABLE.getDefaultState());
        var moving = new JsonObject();
        moving.add("target", position(destination)); moving.add("workbench", position(workbench)); moving.addProperty("phase", "HAUL");
        var shelters = new JsonArray();
        for (BlockPos site : LiveSitePlanner.shelters(world, destination, 1, Set.of(origin, destination, workbench))) shelters.add(position(site));
        moving.add("shelterBlocks", shelters); moving.add("developmentPlan", new JsonArray()); moving.add("farmPlots", new JsonArray());
        state.add("relocation", moving);
        var ids = java.util.stream.IntStream.rangeClosed(1, population).mapToObj(index -> "resident-" + index).toList();
        var founders = LiveSociety.founders(42, 0, ids);
        var people = new ArrayList<>(founders.people());
        var previous = people.get(2); var biology = previous.biology();
        people.set(2, new LiveSociety.Person(previous.id(), new BiologicalProfile(12, biology.sexDevelopment(),
                biology.reproductiveCapabilities(), biology.sexualOrientation(), biology.reproductiveHealth(), biology.genotype()),
                List.of("resident-1", "resident-2"), List.of("resident-1", "resident-2"), 0, -1, true, -1,
                0, LiveSociety.Readiness.CHILD, previous.memory(), previous.relationships(), List.of()));
        var society = new LiveSociety.State(founders.seed(), founders.config(), 0, 0, founders.nextPlanId(), founders.nextEventId(),
                people, List.of(), List.of());
        state.add("society", new GsonBuilder().serializeNulls().create().toJsonTree(society));
        for (int index = 0; index < 3; index++) {
            var resident = person(state, "resident-" + (index + 1));
            resident.addProperty("x", destination.getX() + 0.5);
            resident.addProperty("y", destination.getY());
            resident.addProperty("z", destination.getZ() + (index < 2 ? -1.7 : -5.69));
        }
        person(state, "resident-3").addProperty("hunger", hungryChild ? 60 : 10);
        if (hungryChild) {
            var resting = person(state, "resident-4");
            resting.addProperty("fatigue", 69);
            resting.addProperty("task", "REST");
            resting.add("target", position(BlockPos.ofFloored(resting.get("x").getAsDouble(), resting.get("y").getAsDouble(), resting.get("z").getAsDouble())));
        }
        LiveSnapshotValidator.validate(state);
        WorldTransactionStore.open(journal).updateState(state);
        return new Fixture(origin, destination, journal);
    }

    private static JsonObject position(BlockPos pos) {
        var result = new JsonObject(); result.addProperty("x", pos.getX()); result.addProperty("y", pos.getY()); result.addProperty("z", pos.getZ()); return result;
    }
    private static JsonObject person(JsonObject state, String id) {
        for (var entry : state.getAsJsonArray("residents")) if (entry.getAsJsonObject().get("id").getAsString().equals(id)) return entry.getAsJsonObject();
        throw new AssertionError("Missing " + id);
    }
    private static LiveResident entity(LiveSettlement colony, String id) {
        return colony.residents().stream().filter(resident -> resident.residentId().equals(id)).findFirst().orElseThrow();
    }
    private static int count(JsonObject state, String field, String item) {
        return state.getAsJsonObject(field).has(item) ? state.getAsJsonObject(field).get(item).getAsInt() : 0;
    }
    private static int bread(net.minecraft.server.world.ServerWorld world, BlockPos pos) {
        var barrel = (BarrelBlockEntity) world.getBlockEntity(pos); int count = 0;
        for (int slot = 0; slot < barrel.size(); slot++) if (barrel.getStack(slot).isOf(Items.BREAD)) count += barrel.getStack(slot).getCount();
        return count;
    }
    private record Fixture(BlockPos origin, BlockPos destination, Path journal) { }
}
