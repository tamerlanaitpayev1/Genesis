package dev.genesis.fabric.factory;

import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/** Queries observe actual persisted factory air; they cannot initialize a factory or mutate its pollution ledger. */
public final class FactoryPollutionObservationGameTests implements FabricGameTest {
    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void unrelatedNativeInventoryCommitRetainsAirIndexAndEmissionInvalidatesIt(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos pos = context.getAbsolutePos(new BlockPos(16, 2, 16));
        var original = world.getBlockState(pos);
        world.setBlockState(pos, FactoryContent.block("transport_belt").getDefaultState());
        try (var session = FactorySession.open(world, path(world, "index-cost"))) {
            var initialAir = session.new Batch(null); FactoryEnvironment.emit(initialAir, pos, 500); initialAir.commit();
            long indexed = session.pollutionIndexBuilds();
            session.configure(pos, node -> node.items.set(0, new ItemStack(Items.COBBLESTONE, 4)));
            context.assertTrue(world.getBlockEntity(pos) instanceof FactoryNodeEntity node && node.getStack(0).getCount() == 4,
                    "Regression did not perform a real native inventory commit");
            context.assertTrue(session.pollutionIndexBuilds() == indexed && session.pollutionAt(pos).orElse(-1) == 500,
                    "Unrelated inventory commit rebuilt or changed the pollution observation index");
            var changedAir = session.new Batch(null); FactoryEnvironment.emit(changedAir, pos, 250); changedAir.commit();
            context.assertTrue(session.pollutionIndexBuilds() == indexed + 1 && session.pollutionAt(pos).orElse(-1) == 750,
                    "Actual committed emission did not refresh the pollution observation index once");
        } finally {
            if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear();
            world.setBlockState(pos, original);
        }
        context.complete();
    }

    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void localCommittedAirIsStableAcrossQueriesPauseCloseAndReload(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos pos = context.getAbsolutePos(new BlockPos(16, 2, 16));
        BlockPos remote = new BlockPos(29_000_000, 80, 29_000_000);
        Path path = path(world, "read-only");
        var session = FactorySession.open(world, path);
        try {
            context.assertTrue(session.pollutionAt(pos).orElse(-1) == 0, "Healthy loaded empty tile is not known clean");
            var batch = session.new Batch(null);
            FactoryEnvironment.emit(batch, pos, 500);
            FactoryEnvironment.emit(batch, remote, 200);
            context.assertTrue(session.pollutionAt(pos).orElse(-1) == 0, "Observation exposed an uncommitted emission");
            batch.commit();
            var before = session.snapshot();
            int loaded = world.getChunkManager().getLoadedChunkCount();
            for (int sample = 0; sample < 1_000; sample++) {
                context.assertTrue(session.pollutionAt(pos).orElse(-1) == 500, "Committed local concentration changed during reads");
                context.assertTrue(session.pollutionAt(remote).isEmpty(), "Unloaded polluted tile was reported as observed");
            }
            context.assertTrue(before.equals(session.snapshot()) && loaded == world.getChunkManager().getLoadedChunkCount()
                    && !world.isChunkLoaded(remote), "Query changed the ledger or loaded remote terrain");
            session.pause(true);
            context.assertTrue(session.pollutionAt(pos).orElse(-1) == 500, "Pausing production erased existing air pollution");
        } finally { session.close(); }
        context.assertTrue(session.pollutionAt(pos).isEmpty(), "Closed session still published observations");
        try (var reopened = FactorySession.open(world, path)) {
            context.assertTrue(reopened.pollutionAt(pos).orElse(-1) == 500, "Reload did not rebuild the committed pollution lookup");
        }
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void runtimeQueryDoesNotOpenAFactoryInAnotherWorldOrLoadTerrain(TestContext context) throws Exception {
        var world = context.getWorld().getServer().getWorld(World.END);
        context.assertTrue(world != null, "Vanilla End fixture is missing");
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(
                world.getRegistryKey().getValue().toString().getBytes(StandardCharsets.UTF_8));
        Path journal = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory/" + id + ".json");
        boolean existed = Files.exists(journal);
        int loaded = world.getChunkManager().getLoadedChunkCount();
        BlockPos remote = new BlockPos(29_000_000, 80, 29_000_000);
        context.assertTrue(!world.isChunkLoaded(remote), "Unloaded-query fixture is already loaded");
        for (int sample = 0; sample < 1_000; sample++)
            context.assertTrue(FactoryRuntime.pollutionAt(world, remote).isEmpty(), "Unknown world air was invented as known clean");
        context.assertTrue(Files.exists(journal) == existed && loaded == world.getChunkManager().getLoadedChunkCount()
                && !world.isChunkLoaded(remote), "Read-only runtime query created factory state or loaded terrain");
        context.complete();
    }

    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void interruptedAndFailedRecoveryAirRemainsUnknownUntilRecoveryCompletes(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos pos = context.getAbsolutePos(new BlockPos(16, 2, 16));
        var original = world.getBlockState(pos);
        Path path = path(world, "pending");
        try (var created = FactorySession.open(world, path)) {
            var emission = created.new Batch(null); FactoryEnvironment.emit(emission, pos, 700); emission.commit();
        }
        var journal = WorldTransactionStore.open(path);
        String key = FactorySession.key("block", pos);
        String before = NbtHelper.fromBlockState(original).toString();
        String after = NbtHelper.fromBlockState(Blocks.STONE.getDefaultState()).toString();
        try {
            journal.transact(journal.state(), List.of(new WorldTransactionStore.Change(key, before, after)),
                    new WorldTransactionStore.WorldAccess() {
                        @Override public String read(String ignored) { return before; }
                        @Override public void write(String ignored, String value) throws IOException { throw new IOException("Injected air fixture interruption"); }
                        @Override public void flush() { }
                    });
            throw new AssertionError("Expected native journal interruption");
        } catch (IOException expected) {
            context.assertTrue(expected.getMessage().contains("Injected"), "Unexpected journal setup failure");
        }
        // Deliberately conflict with the allowed block values before the pending session acquires protection.
        world.setBlockState(pos, Blocks.DIAMOND_BLOCK.getDefaultState());
        FactorySession interrupted = FactorySession.open(world, path);
        try {
            context.assertTrue(interrupted.pending() && interrupted.pollutionAt(pos).isEmpty(), "Pending air was published");
            var runtime = new dev.genesis.fabric.performance.PerformanceRuntime(dev.genesis.fabric.performance.PerformanceConfig.low());
            runtime.beginTick(0);
            boolean failed = false;
            try { interrupted.cycle(runtime); } catch (IOException | RuntimeException expected) { failed = true; }
            context.assertTrue(failed && interrupted.pollutionAt(pos).isEmpty(), "Failed recovery published stale air");
            try (var permit = WorldMutationProtection.permit(path.toAbsolutePath().normalize().toString())) {
                world.setBlockState(pos, original);
            }
            context.assertTrue(interrupted.recover() && interrupted.pollutionAt(pos).orElse(-1) == 700,
                    "Successful recovery did not restore committed air observation");
        } finally {
            // Retain the journal; complete the known fixture recovery before restoring its original terrain.
            if (interrupted.pending()) {
                try (var permit = WorldMutationProtection.permit(path.toAbsolutePath().normalize().toString())) {
                    world.setBlockState(pos, original);
                }
                interrupted.recover();
            }
            interrupted.close();
            world.setBlockState(pos, original);
        }
        context.complete();
    }

    private static Path path(ServerWorld world, String label) {
        return world.getServer().getSavePath(WorldSavePath.ROOT)
                .resolve("genesis/pollution-observation-tests/" + label + "-" + UUID.randomUUID() + ".json");
    }
}
