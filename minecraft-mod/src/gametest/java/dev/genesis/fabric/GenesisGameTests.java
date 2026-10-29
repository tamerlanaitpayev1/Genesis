package dev.genesis.fabric;

import dev.genesis.core.Simulation;
import dev.genesis.persistence.StateStore;
import dev.genesis.persistence.WorldTransactionStore;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveEcology;
import dev.genesis.fabric.live.LiveSnapshotValidator;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.entity.Entity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;

/** Integration tests run by Minecraft's actual TestServer, not a mocked world. */
public final class GenesisGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 400)
    public void liveCommandsReopenPauseAndSurviveChunkUnload(TestContext context) throws IOException {
        var world = context.getWorld();
        var server = world.getServer();
        var barrel = new BlockPos(8192, 80, 8192);
        var bounds = new Box(barrel).expand(30);
        var path = server.getSavePath(WorldSavePath.ROOT).resolve("genesis/live.json");
        var previous = Files.exists(path) ? WorldTransactionStore.open(path).state() : null;
        forceArea(world, barrel, true);
        if (previous == null) {
            for (int x = -16; x <= 16; x++) for (int z = -16; z <= 16; z++) {
                world.setBlockState(barrel.add(x, -1, z), Blocks.DIRT.getDefaultState());
            }
            world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
        }
        var source = server.getCommandSource().withWorld(world).withPosition(Vec3d.of(barrel)).withLevel(4);
        context.assertTrue(command(source, "genesis live start 8192 80 8192 10") == (previous == null ? 1 : 0),
                "Live start must preserve an existing colony");
        long[] pausedTick = {0};
        var residents = new ArrayList<LiveResident>();
        var positions = new ArrayList<Vec3d>();
        int[] phase = {0};
        long[] next = {0};
        com.google.gson.JsonObject[] unloaded = {null};
        context.runAtTick(5, () -> {
            command(source, "genesis live save");
            var restored = liveState(path);
            if (previous != null) {
                context.assertTrue(restored.get("paused").getAsBoolean(), "World reopen must pause the live colony");
                previous.addProperty("paused", true);
                // Compare all versions in the current schema, including newly added inert defaults.
                // The original JSON remains available for reporting and is not rewritten here.
                var compatible = LiveSnapshotValidator.upgrade(previous);
                context.assertTrue(restored.equals(compatible), "Server restart changed the saved live colony");
            }
            context.assertTrue(command(source, "genesis live exchange input 8192 80 8192") == 0
                    && command(source, "genesis live status") == 1,
                    "Invalid exchange command permanently failed the live session");
            var inputPort = barrel.add(0, 0, 8);
            var outputPort = barrel.add(0, 0, 10);
            world.setBlockState(inputPort, Blocks.BARREL.getDefaultState());
            world.setBlockState(outputPort, Blocks.BARREL.getDefaultState());
            context.assertTrue(command(source, "genesis live exchange input 8192 80 8200") == 1
                    && command(source, "genesis live exchange output 8192 80 8202") == 1,
                    "Dispatcher failed to configure real exchange barrels");
            context.assertTrue(command(source, "genesis live exchange output 8192 80 8200") == 0
                    && command(source, "genesis live exchange") == 1,
                    "Overlapping port command was accepted or broke exchange status");
            context.assertTrue(command(source, "genesis live exchange export oak_log 3") == 1,
                    "Dispatcher failed to set an export reserve");
            command(source, "genesis live save");
            context.assertTrue(liveState(path).getAsJsonObject("exportReserves").get("minecraft:oak_log").getAsInt() == 3,
                    "Command export reserve was not saved");
            context.assertTrue(command(source, "genesis live exchange unexport oak_log") == 1
                    && command(source, "genesis live exchange input off") == 1
                    && command(source, "genesis live exchange output off") == 1,
                    "Dispatcher failed to disable exchange settings");
            command(source, "genesis live pause");
            command(source, "genesis live save");
            pausedTick[0] = liveState(path).get("tick").getAsLong();
            residents.addAll(world.getEntitiesByClass(LiveResident.class, bounds, Entity::isAlive));
            context.assertTrue(residents.size() == 10, "Live command must display ten residents");
            residents.forEach(resident -> positions.add(resident.getPos()));
        });
        context.runAtTick(30, () -> {
            command(source, "genesis live save");
            context.assertTrue(liveState(path).get("tick").getAsLong() == pausedTick[0], "Live pause still advances needs");
            for (int i = 0; i < residents.size(); i++) {
                context.assertTrue(residents.get(i).getPos().distanceTo(positions.get(i)) < 0.01,
                        "Paused live resident moved");
            }
            command(source, "genesis live resume");
        });
        context.runAtTick(50, () -> {
            command(source, "genesis live save");
            context.assertTrue(liveState(path).get("tick").getAsLong() > pausedTick[0], "Live resume did not tick");
            forceArea(world, barrel, false);
            phase[0] = 1;
        });
        context.runAtEveryTick(() -> {
            if (phase[0] == 1) {
                if (world.isChunkLoaded(barrel) || residents.stream().anyMatch(r -> world.isChunkLoaded(r.getBlockPos()))) return;
                command(source, "genesis live save");
                unloaded[0] = liveState(path);
                next[0] = context.getTick() + 25;
                phase[0] = 2;
            } else if (phase[0] == 2 && context.getTick() >= next[0]) {
                command(source, "genesis live save");
                context.assertTrue(liveState(path).equals(unloaded[0]), "Unloaded colony advanced needs, cargo, or work");
                context.assertTrue(residents.stream().allMatch(Entity::isRemoved), "Unloaded resident entity remained alive");
                forceArea(world, barrel, true);
                next[0] = context.getTick() + 10;
                phase[0] = 3;
            } else if (phase[0] == 3 && context.getTick() >= next[0]) {
                command(source, "genesis live pause");
                command(source, "genesis live save");
                var after = world.getEntitiesByClass(LiveResident.class, bounds, Entity::isAlive);
                context.assertTrue(after.size() == 10, "Live chunk reload duplicated or lost residents: " + after.size());
                var oldIds = residents.stream().map(Entity::getUuid).toList();
                context.assertTrue(after.stream().allMatch(r -> oldIds.contains(r.getUuid())), "Live reload lost resident identity");
                forceArea(world, barrel, false);
                phase[0] = 4;
                context.complete();
            }
        });
    }

    private static com.google.gson.JsonObject liveState(java.nio.file.Path path) {
        try { return WorldTransactionStore.open(path).state(); }
        catch (IOException exception) { throw new RuntimeException(exception); }
    }

    private static void forceArea(net.minecraft.server.world.ServerWorld world, BlockPos center, boolean force) {
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
            int chunkX = (center.getX() >> 4) + x;
            int chunkZ = (center.getZ() >> 4) + z;
            world.setChunkForced(chunkX, chunkZ, force);
            if (force) world.getChunk(chunkX, chunkZ);
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void harvestedBerriesRegrowThroughVanillaRandomTicks(TestContext context) {
        SettlementFixture.prepare(context);
        SettlementFixture.berries(context, 10, 10);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        var bush = context.getAbsolutePos(new BlockPos(10, 1, 10));
        var harvest = LiveEcology.planBerries(world, bush).orElseThrow();
        context.assertTrue(harvest.yields().size() == 1 && harvest.yields().getFirst().getCount() == 2,
                "Mature bush must yield two real berries");
        harvest.changes().forEach(change -> world.setBlockState(change.position(), change.after()));
        context.assertTrue(world.getBlockState(bush).get(SweetBerryBushBlock.AGE) == 1,
                "Harvest must leave a young bush for renewal");
        context.assertTrue(LiveEcology.planBerries(world, bush).isEmpty(), "Unripe bush was harvestable twice");
        // GameTest has no nearby player; execute the same vanilla random tick used by normal worlds.
        for (int i = 0; i < 500 && !LiveEcology.ripeBerries(world.getBlockState(bush)); i++) {
            world.getBlockState(bush).randomTick(world, bush, world.random);
        }
        context.assertTrue(LiveEcology.ripeBerries(world.getBlockState(bush)), "Native berry regrowth failed");
        context.assertTrue(LiveEcology.planBerries(world, bush).isPresent(), "Regrown bush cannot be harvested");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 300)
    public void residentWalksAroundObstacleWithoutTeleporting(TestContext context) {
        var start = SettlementFixture.prepare(context);
        var target = start.add(7, 0, 0);
        for (int z = -3; z <= 3; z++) for (int y = 0; y <= 1; y++) {
            context.getWorld().setBlockState(start.add(3, y, z), Blocks.STONE.getDefaultState());
        }
        var resident = new LiveResident(context.getWorld(), "navigation-test", "Walker", Vec3d.ofBottomCenter(start));
        context.assertTrue(context.getWorld().spawnEntity(resident), "Resident did not spawn");
        // Ask navigation for the same action reach that the arrival assertion requires.
        context.runAtTick(5, () -> context.assertTrue(resident.moveNear(target, 0.8, 2), "No navigation path around the wall"));
        Vec3d[] previous = {resident.getPos()};
        context.runAtEveryTick(() -> {
            double moved = resident.getPos().distanceTo(previous[0]);
            context.assertTrue(moved < 1.5, "Resident teleported instead of walking: " + moved);
            previous[0] = resident.getPos();
            if (!resident.near(target, 2)) return;
            context.assertTrue(context.getTick() >= 5, "Resident arrived without physical travel");
            resident.discard();
            context.complete();
        });
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 400)
    public void projectionSurvivesRealChunkUnloadAndReload(TestContext context) {
        var world = context.getWorld();
        var center = new BlockPos(4096, 80, 4096);
        var state = Simulation.create(42, 10).state();
        var bounds = new Box(center).expand(40);
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
            world.getChunk((center.getX() >> 4) + x, (center.getZ() >> 4) + z);
        }
        var view = new ProjectionView(world, Vec3d.of(center), state);
        var oldResidents = world.getEntitiesByClass(VillagerEntity.class, bounds, Entity::isAlive);
        context.assertTrue(oldResidents.size() == 10, "Expected ten residents before unload");
        long[] reloadedAt = {-1};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            if (reloadedAt[0] < 0) {
                if (oldResidents.stream().anyMatch(entity -> world.isChunkLoaded(entity.getBlockPos()))) return;
                view.update(state);
                context.assertTrue(oldResidents.stream().allMatch(Entity::isRemoved), "Unloaded projection left live entities");
                for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
                    world.setChunkForced((center.getX() >> 4) + x, (center.getZ() >> 4) + z, true);
                    world.getChunk((center.getX() >> 4) + x, (center.getZ() >> 4) + z);
                }
                reloadedAt[0] = context.getTick();
                return;
            }
            if (context.getTick() < reloadedAt[0] + 5) return;
            try {
                view.update(state);
                var reloaded = world.getEntitiesByClass(VillagerEntity.class, bounds, Entity::isAlive);
                context.assertTrue(reloaded.size() == 10, "Reload must recreate exactly ten residents; got " + reloaded.size());
                context.assertTrue(reloaded.stream().noneMatch(oldResidents::contains), "Reload reused an unloaded entity");
                done[0] = true;
                context.complete();
            } finally {
                view.close();
                for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
                    world.setChunkForced((center.getX() >> 4) + x, (center.getZ() >> 4) + z, false);
                }
            }
        });
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void projectionIsDisposableAndDoesNotDuplicate(TestContext context) {
        var world = context.getWorld();
        var center = context.getAbsolutePos(new BlockPos(4, 2, 4));
        var bounds = new Box(center).expand(40);
        var state = Simulation.create(42, 10).state();
        // The projection has a 32x32 logical footprint and must only use already-loaded chunks.
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
            world.getChunk(center.getX() / 16 + x, center.getZ() / 16 + z);
        }
        try (var view = new ProjectionView(world, Vec3d.of(center), state)) {
            var residents = world.getEntitiesByClass(VillagerEntity.class, bounds, Entity::isAlive);
            context.assertTrue(residents.size() == 10, "Expected ten displayed residents, got " + residents.size());
            context.assertTrue(residents.stream().noneMatch(Entity::shouldSave), "Projection residents must not persist as vanilla villagers");
            var ids = residents.stream().map(Entity::getUuid).toList();
            view.update(state);
            var repeated = world.getEntitiesByClass(VillagerEntity.class, bounds, Entity::isAlive);
            context.assertTrue(repeated.size() == 10, "Repeated render duplicated residents");
            context.assertTrue(repeated.stream().allMatch(entity -> ids.contains(entity.getUuid())), "Repeated render replaced residents");
        }
        context.assertTrue(world.getEntitiesByClass(VillagerEntity.class, bounds, Entity::isAlive).isEmpty(), "Hide left resident entities alive");
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void commandsStartPauseStepSaveAndResume(TestContext context) throws Exception {
        var server = context.getWorld().getServer();
        var source = server.getCommandSource().withWorld(context.getWorld())
                .withPosition(Vec3d.of(context.getAbsolutePos(new BlockPos(4, 2, 4)))).withLevel(4);
        var path = server.getSavePath(WorldSavePath.ROOT).resolve("genesis/state.json");
        // Re-running against the same test world must exercise the restored session too.
        var previousSession = Files.exists(path) ? StateStore.load(path) : null;
        context.assertTrue(command(source, "genesis start 42") == (previousSession == null ? 1 : 0),
                "Start must create a new session or refuse to reset the existing one");
        command(source, "genesis save");
        if (previousSession != null) {
            context.assertTrue(StateStore.load(path).equals(previousSession),
                    "Reopening the world must restore the exact snapshot and remain paused");
        }
        command(source, "genesis pause");
        command(source, "genesis save");
        long before = StateStore.load(path).tick();
        command(source, "genesis step 7");
        command(source, "genesis save");
        context.assertTrue(StateStore.load(path).tick() == before + 7, "Paused step did not advance exactly seven simulation ticks");
        context.runAtTick(25, () -> {
            command(source, "genesis save");
            context.assertTrue(loadTick(path) == before + 7, "Paused simulation continued ticking");
            command(source, "genesis resume");
        });
        context.runAtTick(50, () -> {
            command(source, "genesis pause");
            command(source, "genesis save");
            context.assertTrue(loadTick(path) > before + 7, "Resume did not restart simulation");
            context.complete();
        });
    }

    private static int command(ServerCommandSource source, String command) {
        try { return source.getServer().getCommandManager().getDispatcher().execute(command, source); }
        catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) {
            throw new RuntimeException("Test command failed: " + command, exception);
        }
    }

    private static long loadTick(java.nio.file.Path path) {
        try { return StateStore.load(path).tick(); }
        catch (IOException exception) { throw new RuntimeException(exception); }
    }
}
