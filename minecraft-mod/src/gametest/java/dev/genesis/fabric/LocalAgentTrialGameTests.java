package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveLocalAgentRuntime;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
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
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Real packaged weights and real Minecraft execution; prepared terrain and initial needs are explicit fixtures. */
public final class LocalAgentTrialGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_trained_policy", tickLimit = 680)
    public void trainedModelMeetsPhysicalNeedsWithoutAnInjectedActionScript(TestContext context) throws Exception {
        Trial trial = new Trial(context, "trained-needs", 1, true);
        trial.run(650, 580, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_trained_policy", tickLimit = 1780)
    public void tenTrainedResidentsContinueFromDiskWithTheirOwnResultsAndNoResourceReset(TestContext context) throws Exception {
        Trial trial = new Trial(context, "trained-ten-reopen", 10, false);
        trial.run(1750, 1600, true);
    }

    private static final class Trial implements AutoCloseable {
        private final TestContext context;
        private final Path file, trace;
        private final int population;
        private final boolean urgent;
        private LiveSettlement colony;
        private LiveLocalAgentRuntime runtime;
        private boolean done, reopening, reopened, shuttingDown;
        private long activeTicks, nextSample, acceptedBeforeReopen;
        private JsonObject saved;

        Trial(TestContext context, String name, int population, boolean urgent) throws IOException {
            this.context = context; this.population = population; this.urgent = urgent;
            BlockPos barrel = SettlementFixture.prepare(context);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            var storage = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
            // Explicit initial resources. Counts enter the settlement's initial ledger before any action.
            storage.setStack(0, new ItemStack(Items.SWEET_BERRIES, 64));
            storage.setStack(1, new ItemStack(Items.SWEET_BERRIES, 64));
            for (int dz = -3; dz <= 3; dz++) {
                context.getWorld().setBlockState(barrel.add(-2, -1, dz), Blocks.WATER.getDefaultState());
                context.getWorld().setBlockState(barrel.add(3, 0, dz),
                        Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
            }
            Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-trained-trials");
            Files.createDirectories(directory);
            String unique = name + "-" + UUID.randomUUID();
            file = directory.resolve(unique + ".json"); trace = directory.resolve(unique + ".jsonl");
            colony = LiveSettlement.create(context.getWorld(), barrel, population, file);
            try {
                colony.setPaused(true);
                var model = LiveLocalAgentRuntime.bundledModel();
                colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
                for (int i = 0; i < population; i++) {
                    BlockPos start = urgent ? barrel.south()
                            : barrel.add(i % 3 - 1, 0, i < 6 ? 1 + i / 3 : -1 - (i - 6) / 3);
                    colony.residents().get(i).refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0);
                }
                colony.close();
                var journal = WorldTransactionStore.open(file);
                var initial = journal.state();
                int i = 0;
                for (var element : initial.getAsJsonArray("residents")) {
                    var resident = element.getAsJsonObject();
                    resident.addProperty("hunger", urgent ? 94 : 65 + i % 4 * 5);
                    resident.addProperty("thirst", urgent ? 94 : 65 + i % 3 * 5);
                    resident.addProperty("fatigue", urgent ? 80 : 45 + i % 5 * 5);
                    i++;
                }
                journal.updateState(initial);
                colony = LiveSettlement.open(context.getWorld().getServer(), file); colony.tick();
                runtime = new LiveLocalAgentRuntime(colony, model);
                var header = new JsonObject();
                header.addProperty("evidence", "Physical Minecraft GameTest; packaged trained model; prepared map and needs; no action script");
                header.addProperty("modelIdentity", runtime.identity()); header.addProperty("population", population);
                header.add("initialState", colony.snapshot());
                Files.writeString(trace, header + "\n", StandardOpenOption.CREATE_NEW);
                colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }

        void run(int timeout, int duration, boolean reload) {
            context.runAtEveryTick(() -> {
                if (done) return;
                try {
                    if (shuttingDown) {
                        runtime.tick();
                        if (runtime.computationExited() && runtime.workerTerminated()) {
                            sample("completed"); done = true; context.complete();
                        }
                        return;
                    }
                    if (reopening) {
                        runtime.tick();
                        if (!runtime.computationExited() || !runtime.workerTerminated()) return;
                        colony.close(); saved = WorldTransactionStore.open(file).state();
                        colony = LiveSettlement.open(context.getWorld().getServer(), file); colony.tick();
                        var loaded = colony.snapshot();
                        context.assertTrue(loaded.get("paused").getAsBoolean()
                                        && saved.getAsJsonArray("residents").equals(loaded.getAsJsonArray("residents"))
                                        && saved.getAsJsonObject("produced").equals(loaded.getAsJsonObject("produced"))
                                        && saved.getAsJsonObject("consumed").equals(loaded.getAsJsonObject("consumed")),
                                "Disk reopen changed resident identities, memories, tasks or accounting");
                        runtime = new LiveLocalAgentRuntime(colony, LiveLocalAgentRuntime.bundledModel());
                        context.assertTrue(runtime.identity().equals(colony.controllerId()), "Disk reopened under different trained weights");
                        sample("disk-reopened-paused"); colony.setPaused(false); reopening = false; reopened = true;
                        return;
                    }
                    colony.tick(); runtime.tick();
                    long elapsed = ++activeTicks;
                    context.assertTrue(runtime.diagnostics().get("queueSize").getAsInt() <= 1, "Inference queue grew unbounded");
                    if (elapsed >= nextSample) { sample("running"); nextSample = elapsed + 50; }
                    if (reload && !reopened && elapsed >= duration / 2) {
                        acceptedBeforeReopen = runtime.diagnostics().get("accepted").getAsLong();
                        sample("before-disk-reopen"); colony.setPaused(true); runtime.close(); reopening = true; return;
                    }
                    if (elapsed < duration) return;
                    verify(reload);
                    colony.setPaused(true); runtime.close(); colony.close(); shuttingDown = true;
                } catch (Exception failure) { done = true; failed(failure); throw new RuntimeException(failure); }
                catch (Error failure) { done = true; failed(failure); throw failure; }
            });
            context.runAtTick(timeout, () -> {
                if (done) return;
                done = true; var failure = new IllegalStateException("Packaged model trial timed out: " + runtime.status());
                failed(failure); throw failure;
            });
        }

        private void verify(boolean reload) {
            JsonObject state = colony.snapshot();
            context.assertTrue(state.getAsJsonArray("residents").size() == population, "Population identity count changed");
            for (var element : state.getAsJsonArray("residents")) {
                var resident = element.getAsJsonObject();
                context.assertTrue(resident.get("health").getAsDouble() > 0, "Prepared trained-model trial lost " + resident.get("id"));
                context.assertTrue(resident.get("agentSequence").getAsLong() > 0
                                && resident.getAsJsonObject("agentExperience").get("ownerId").equals(resident.get("id")),
                        "A resident received no learned decision or another person's experience");
                if (urgent) context.assertTrue(resident.get("hunger").getAsDouble() < 70
                                && resident.get("thirst").getAsDouble() < 70 && resident.get("fatigue").getAsDouble() < 70,
                        "Trained choices failed to relieve all three urgent physical needs");
            }
            context.assertTrue(state.getAsJsonObject("consumed").has("minecraft:sweet_berries"), "Model never consumed real food");
            context.assertTrue(runtime.diagnostics().get("accepted").getAsLong() > 0, "No learned action was accepted");
            if (reload) context.assertTrue(reopened && acceptedBeforeReopen > 0, "Trial omitted a real disk reopen between learned actions");
        }

        private void sample(String phase) throws IOException {
            var entry = new JsonObject(); entry.addProperty("phase", phase);
            entry.addProperty("worldTick", context.getWorld().getTime());
            entry.add("runtime", runtime.diagnostics()); entry.add("state", colony.snapshot());
            Files.writeString(trace, entry + "\n", StandardOpenOption.APPEND);
        }

        private void failed(Throwable failure) {
            try { if (runtime != null && Files.exists(trace)) sample("failed: " + failure.getMessage()); }
            catch (Exception outputFailure) { failure.addSuppressed(outputFailure); }
            try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
        }

        @Override public void close() throws IOException {
            if (runtime != null) runtime.close();
            if (colony != null) colony.close();
        }
    }
}
