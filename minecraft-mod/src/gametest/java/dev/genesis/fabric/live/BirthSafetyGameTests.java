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
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A controlled child/cargo fixture reproduces construction suffocation without disabling native damage. */
public final class BirthSafetyGameTests implements FabricGameTest {
    private static final String LOG = "minecraft:oak_log";

    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 2200)
    public void restoredBuilderWalksOffBarrelBeforeClosingGranaryRoof(TestContext context) throws IOException {
        var world = context.getWorld();
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        world.setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.OAK_PLANKS, 9));
        inventory.setStack(1, new ItemStack(Items.WOODEN_HOE));
        inventory.setStack(2, new ItemStack(Items.WOODEN_AXE));
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("builder-roof-clearance-" + UUID.randomUUID() + ".json");
        JsonObject state;
        try (var created = LiveSettlement.create(world, barrel, 1, journal)) {
            created.develop(); state = created.snapshot();
        }
        // Existing fixture buildings/frame are explicit geometry. The nine absent roof
        // blocks alone must be funded and built from the nine real starting planks.
        JsonArray shelters = new JsonArray(), development = new JsonArray();
        List<BlockPos> roof = new ArrayList<>();
        for (var entry : state.getAsJsonArray("shelterBlocks")) {
            world.setBlockState(position(entry.getAsJsonObject()), Blocks.OAK_LOG.getDefaultState()); shelters.add(entry.deepCopy());
        }
        for (var entry : state.getAsJsonArray("developmentPlan")) {
            var cell = entry.getAsJsonObject(); BlockPos part = position(cell.getAsJsonObject("position"));
            if (cell.get("project").getAsString().equals("GRANARY") && cell.get("block").getAsString().equals("minecraft:oak_planks")) {
                roof.add(part); continue;
            }
            world.setBlockState(part, Registries.BLOCK.get(Identifier.of(cell.get("block").getAsString())).getDefaultState());
            development.add(cell.get("position").deepCopy());
        }
        state.add("built", shelters); state.add("developmentBuilt", development);
        inventory.getStack(0).decrement(1);
        var worker = person(state, 0);
        worker.getAsJsonObject("cargo").addProperty("minecraft:oak_planks", 1);
        worker.addProperty("task", "BUILD_EXTRA"); worker.add("target", position(roof.getFirst()));
        worker.addProperty("material", "minecraft:oak_planks"); worker.addProperty("work", 11);
        coordinates(worker, barrel.getX() + 0.5, barrel.getY() + 1, barrel.getZ() + 0.5);
        LiveSnapshotValidator.validate(state); WorldTransactionStore.open(journal).updateState(state);
        var colony = LiveSettlement.open(world.getServer(), journal); colony.tick(); colony.setPaused(false);
        Vec3d[] previousPosition = {entity(colony, "resident-1").getPos()};
        double[] walked = {0}; int[] placed = {0}; boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick(); var current = colony.snapshot(); var resident = entity(colony, "resident-1");
                double distance = resident.getPos().distanceTo(previousPosition[0]);
                context.assertTrue(distance <= 1, "Roof construction teleported its worker");
                walked[0] += distance; previousPosition[0] = resident.getPos();
                context.assertTrue(resident.isAlive() && person(current, 0).get("health").getAsDouble() > 99,
                        "Construction trapped or injured the worker on the barrel");
                int consumed = count(current, "consumed", "minecraft:oak_planks");
                int carried = count(person(current, 0), "cargo", "minecraft:oak_planks");
                int stored = 0;
                for (int slot = 0; slot < inventory.size(); slot++) if (inventory.getStack(slot).isOf(Items.OAK_PLANKS)) stored += inventory.getStack(slot).getCount();
                context.assertTrue(stored + carried + consumed == 9, "Roof construction changed its finite plank balance");
                if (consumed > placed[0]) {
                    context.assertTrue(walked[0] > 0.1 && roof.stream().noneMatch(cell -> resident.getBoundingBox().intersects(new Box(cell))),
                            "A roof block closed around the worker before it walked to a safe work position");
                    placed[0] = consumed;
                }
                if (consumed != 9) return;
                context.assertTrue(roof.stream().allMatch(cell -> world.getBlockState(cell).isOf(Blocks.OAK_PLANKS)),
                        "Paid roof did not physically finish");
                colony.close();
                try (var reopened = LiveSettlement.open(world.getServer(), journal)) {
                    reopened.tick();
                    context.assertTrue(count(reopened.snapshot(), "consumed", "minecraft:oak_planks") == 9
                                    && WorldTransactionStore.open(journal).pending().isEmpty(),
                            "Completed roof changed after disk reopen");
                }
                done[0] = true; context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(2190, () -> context.assertTrue(done[0], "Roof worker did not find a real safe approach: "
                + colony.status() + " | " + colony.snapshot().get("residents")));
    }

    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 900)
    public void constructionWaitsForChildBoundingBoxAcrossReloadThenBuildsAfterRealWalk(TestContext context) throws IOException {
        var world = context.getWorld();
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
        world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new ItemStack(Items.OAK_LOG));
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("child-construction-safety-" + UUID.randomUUID() + ".json");
        JsonObject state;
        try (var created = LiveSettlement.create(world, barrel, 2, journal)) { state = created.snapshot(); }
        BlockPos target = position(state.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject());
        // All other shelter cells are existing fixture geometry. Only this final missing
        // block is paid for by the single original item, already picked up by the worker.
        JsonArray built = new JsonArray();
        for (var entry : state.getAsJsonArray("shelterBlocks")) {
            BlockPos part = position(entry.getAsJsonObject());
            if (part.equals(target)) continue;
            world.setBlockState(part, Blocks.OAK_LOG.getDefaultState()); built.add(entry.deepCopy());
        }
        state.add("built", built);
        ((BarrelBlockEntity) world.getBlockEntity(barrel)).clear();
        JsonObject worker = person(state, 0), child = person(state, 1);
        worker.getAsJsonObject("cargo").addProperty(LOG, 1);
        worker.addProperty("task", "BUILD"); worker.add("target", position(target)); worker.addProperty("work", 11);
        coordinates(worker, target.getX() - 1.5, target.getY(), target.getZ() + 0.5);
        // Child feet belong to the neighbouring cell, but its real torso intersects the
        // future block. Comparing only getBlockPos() would miss the construction hazard.
        coordinates(child, target.getX() - 0.1, target.getY(), target.getZ() + 0.5);
        child.addProperty("task", "REST"); child.add("target", position(target.west())); child.addProperty("fatigue", 90);
        var founders = LiveSociety.founders(42, 0, List.of("resident-1", "resident-2"));
        var people = new ArrayList<>(founders.people());
        var previous = people.get(1); var biology = previous.biology();
        people.set(1, new LiveSociety.Person(previous.id(), new BiologicalProfile(12, biology.sexDevelopment(),
                biology.reproductiveCapabilities(), biology.sexualOrientation(), biology.reproductiveHealth(), biology.genotype()),
                List.of(), List.of("resident-1"), -1, -1, true, -1, 0, LiveSociety.Readiness.CHILD,
                previous.memory(), previous.relationships(), List.of()));
        var society = new LiveSociety.State(42, founders.config(), 0, 0, 1, 1, people, List.of(), List.of());
        state.add("society", new GsonBuilder().serializeNulls().create().toJsonTree(society));
        LiveSnapshotValidator.validate(state); WorldTransactionStore.open(journal).updateState(state);
        LiveSettlement[] colony = {LiveSettlement.open(world.getServer(), journal)};
        colony[0].tick();
        var baby = entity(colony[0], "resident-2");
        context.assertTrue(baby.isBaby() && !baby.getBlockPos().equals(target) && baby.getBoundingBox().intersects(new Box(target)),
                "Fixture does not place a child's actual bounding box across the construction boundary");
        colony[0].setPaused(false); colony[0].tick();
        context.assertTrue(world.getBlockState(target).isAir() && count(person(colony[0].snapshot(), 0), "cargo", LOG) == 1,
                "A block was placed through the child or a rejected build spent its carried log");
        colony[0].close(); colony[0] = LiveSettlement.open(world.getServer(), journal);
        context.assertTrue(count(person(colony[0].snapshot(), 0), "cargo", LOG) == 1,
                "Reload lost the rejected construction's material");
        colony[0].tick(); // Recreate native entities while the reopened settlement remains paused.
        colony[0].setPaused(false);
        boolean[] released = {false}, done = {false};
        Vec3d[] previousPosition = {entity(colony[0], "resident-2").getPos()};
        double[] walked = {0};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                var current = colony[0].snapshot();
                var resident = entity(colony[0], "resident-2");
                double distance = resident.getPos().distanceTo(previousPosition[0]);
                context.assertTrue(distance <= 1, "Construction safety moved the child by a position jump");
                if (released[0]) walked[0] += distance;
                previousPosition[0] = resident.getPos();
                context.assertTrue(resident.isAlive() && person(current, 1).get("health").getAsDouble() > 99,
                        "Construction injured the dependent child");
                int consumed = count(current, "consumed", LOG);
                int carried = count(person(current, 0), "cargo", LOG) + count(person(current, 1), "cargo", LOG);
                context.assertTrue(stored(world, barrel) + carried + consumed == 1, "Construction lost or duplicated its finite log");
                if (!released[0]) {
                    context.assertTrue(world.getBlockState(target).isAir() && consumed == 0,
                            "Waiting builder filled the child's occupied cell");
                    if (context.getTick() < 80) return;
                    // A controlled follow goal ends the stationary-observer fixture; coordinates
                    // are preserved. Native navigation, not a teleport, must clear the work site.
                    colony[0].close();
                    JsonObject follow = WorldTransactionStore.open(journal).state();
                    var childTask = person(follow, 1);
                    childTask.addProperty("task", "CHILD_FOLLOW"); childTask.add("target", position(target.west(5)));
                    childTask.addProperty("work", 0); childTask.addProperty("stalled", 0);
                    LiveSnapshotValidator.validate(follow); WorldTransactionStore.open(journal).updateState(follow);
                    colony[0] = LiveSettlement.open(world.getServer(), journal); colony[0].tick(); colony[0].setPaused(false);
                    previousPosition[0] = entity(colony[0], "resident-2").getPos(); released[0] = true;
                    return;
                }
                if (!world.getBlockState(target).isOf(Blocks.OAK_LOG)) return;
                context.assertTrue(walked[0] > 0.1 && !resident.getBoundingBox().intersects(new Box(target)) && consumed == 1,
                        "Builder did not wait for real clearance before consuming its one log");
                context.assertTrue(current.getAsJsonArray("built").size() == 12, "Cleared final shelter cell was not completed");
                colony[0].close();
                try (var restored = LiveSettlement.open(world.getServer(), journal)) {
                    restored.tick();
                    context.assertTrue(count(restored.snapshot(), "consumed", LOG) == 1
                                    && person(restored.snapshot(), 1).get("health").getAsDouble() > 99
                                    && WorldTransactionStore.open(journal).pending().isEmpty(),
                            "Reopening lost child health or duplicated the finished building operation");
                }
                done[0] = true; context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(890, () -> context.assertTrue(done[0], "Construction did not resume after the child walked clear: "
                + colony[0].status() + " | " + colony[0].snapshot().get("residents")));
    }

    private static LiveResident entity(LiveSettlement colony, String id) {
        return colony.residents().stream().filter(person -> person.residentId().equals(id)).findFirst().orElseThrow();
    }
    private static int stored(net.minecraft.server.world.ServerWorld world, BlockPos pos) {
        var barrel = (BarrelBlockEntity) world.getBlockEntity(pos); int result = 0;
        for (int slot = 0; slot < barrel.size(); slot++) if (barrel.getStack(slot).isOf(Items.OAK_LOG)) result += barrel.getStack(slot).getCount();
        return result;
    }
    private static JsonObject person(JsonObject state, int index) { return state.getAsJsonArray("residents").get(index).getAsJsonObject(); }
    private static void coordinates(JsonObject resident, double x, double y, double z) {
        resident.addProperty("x", x); resident.addProperty("y", y); resident.addProperty("z", z);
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
}
