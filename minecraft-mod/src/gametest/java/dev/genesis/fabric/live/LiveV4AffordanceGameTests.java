package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentSensorV3;
import dev.genesis.core.agent.CandidatePolicyV3;
import dev.genesis.core.agent.CandidatePolicyV4;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.CropBlock;
import net.minecraft.block.FarmlandBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Hand-weighted model/interface proofs on actual R2 observations, not training or autonomous farming evidence. */
public final class LiveV4AffordanceGameTests implements FabricGameTest {
    private static final String ID = "resident-1", HOE = "minecraft:wooden_hoe", SEED = "minecraft:wheat_seeds";
    private static final int FLAGS = Block.NOTIFY_LISTENERS | Block.FORCE_STATE;
    private static final String TEMPLATE = "genesis-gametest:settlement", BATCH = "genesis_v4_affordance";

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 180)
    public void actualR2ViewAndV4ScoreChooseTillAndSpendExactlyOneOwnHoeUse(TestContext context) throws IOException {
        var f = new Fixture(context, "weighted-till", fixturePolicy("v4.till.bias"));
        var soil = f.start.east(2).down(); context.getWorld().setBlockState(soil, Blocks.DIRT.getDefaultState(), FLAGS);
        context.getWorld().setBlockState(soil.east(), Blocks.WATER.getDefaultState(), FLAGS);
        f.prepare(state -> { person(state).getAsJsonObject("tools").addProperty(HOE, 5); state.getAsJsonObject("initialItems").addProperty(HOE, 1); });
        Intent[] issued = {null};
        run(context, f, 170, () -> {
            if (issued[0] == null) {
                var view = f.observe(); f.assertR2(view);
                context.assertTrue(view.blocks().stream().anyMatch(c -> c.position().equals(pos(soil)) && c.blockId().equals("minecraft:dirt"))
                                && view.blocks().stream().anyMatch(c -> c.position().equals(pos(soil.up())) && c.blockId().equals("minecraft:air")),
                        "Native R2 observation did not actually expose both tilling cells");
                context.assertTrue(CandidatePolicyV3.candidates(view).stream().noneMatch(a -> a.kind() == Kind.TILL),
                        "Frozen V3 farming vocabulary unexpectedly changed");
                var choice = f.model.decide(view).intent();
                context.assertTrue(choice.kind() == Kind.TILL && choice.target().equals(pos(soil)), "Actual V4 scoring did not select the only paid tilling affordance");
                context.assertTrue(f.colony.submitAgent(ID, choice).accepted(), "Model-selected tilling failed native submission");
                issued[0] = choice; return false;
            }
            if (!f.idle()) return false;
            f.assertCompleted(issued[0]);
            context.assertTrue(context.getWorld().getBlockState(soil).isOf(Blocks.FARMLAND)
                            && count(f.person(), "tools", HOE) == 4 && count(f.state(), "consumed", HOE) == 0,
                    "Model-selected tilling did not apply the exact physical soil change and one tool use");
            f.assertReplayRejected(issued[0]); f.reopenExact();
            context.assertTrue(count(f.person(), "tools", HOE) == 4 && context.getWorld().getBlockState(soil).isOf(Blocks.FARMLAND),
                    "Reopening changed the paid tilling result or repeated tool wear");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 200)
    public void actualR2ViewAndV4ScoreChooseOwnedSeedAndPersistOneAgeZeroPlant(TestContext context) throws IOException {
        var f = new Fixture(context, "weighted-seed", fixturePolicy("v4.plant.bias"));
        var plant = f.start.east(2); prepareField(context, plant);
        f.prepare(state -> { person(state).getAsJsonObject("cargo").addProperty(SEED, 2); state.getAsJsonObject("initialItems").addProperty(SEED, 2); });
        Intent[] issued = {null};
        run(context, f, 190, () -> {
            if (issued[0] == null) {
                var view = f.observe(); f.assertR2(view);
                context.assertTrue(view.blocks().stream().anyMatch(c -> c.position().equals(pos(plant.down())) && c.blockId().equals("minecraft:farmland"))
                                && view.blocks().stream().anyMatch(c -> c.position().equals(pos(plant)) && c.blockId().equals("minecraft:air")),
                        "Native R2 observation did not actually expose the planting support and air cell");
                context.assertTrue(CandidatePolicyV3.candidates(view).stream().noneMatch(a -> a.kind() == Kind.PLACE && a.resourceId().equals(SEED)),
                        "Frozen V3 acquired seed-planting choices");
                var choice = f.model.decide(view).intent();
                context.assertTrue(choice.kind() == Kind.PLACE && choice.resourceId().equals(SEED) && choice.target().equals(pos(plant)) && choice.count() == 1,
                        "Actual V4 scoring did not select the observed owned-seed placement");
                context.assertTrue(f.colony.submitAgent(ID, choice).accepted(), "Model-selected seed placement failed native submission");
                issued[0] = choice; return false;
            }
            if (!f.idle()) return false;
            f.assertCompleted(issued[0]);
            context.assertTrue(context.getWorld().getBlockState(plant).isOf(Blocks.WHEAT)
                            && context.getWorld().getBlockState(plant).get(CropBlock.AGE) == 0
                            && count(f.person(), "cargo", SEED) == 1 && count(f.state(), "consumed", SEED) == 1,
                    "The model-selected plant was free, mature, absent or paid more than once");
            context.assertTrue(f.state().getAsJsonArray("agentBlocks").isEmpty() && f.state().getAsJsonArray("farmPlots").isEmpty(),
                    "Primitive choice silently enabled a scripted farming plan");
            f.assertReplayRejected(issued[0]); f.reopenExact();
            context.assertTrue(count(f.person(), "cargo", SEED) == 1 && count(f.state(), "consumed", SEED) == 1
                            && context.getWorld().getBlockState(plant).isOf(Blocks.WHEAT),
                    "Disk reopen lost or duplicated the model-selected paid plant");
            return true;
        });
    }

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 90)
    public void changedWorldRejectsAFormerlyValidModelSelectedPlantWithoutSpendingSeed(TestContext context) throws IOException {
        var f = new Fixture(context, "weighted-stale-seed", fixturePolicy("v4.plant.bias"));
        var plant = f.start.east(2); prepareField(context, plant);
        f.prepare(state -> { person(state).getAsJsonObject("cargo").addProperty(SEED, 1); state.getAsJsonObject("initialItems").addProperty(SEED, 1); });
        run(context, f, 80, () -> {
            var view = f.observe(); f.assertR2(view); var choice = f.model.decide(view).intent();
            context.assertTrue(choice.kind() == Kind.PLACE && choice.resourceId().equals(SEED) && choice.target().equals(pos(plant)),
                    "Stale-world fixture did not begin with an actual model-selected planting affordance");
            context.getWorld().setBlockState(plant, Blocks.STONE.getDefaultState(), FLAGS);
            var before = f.state(); var result = f.colony.submitAgent(ID, choice);
            context.assertTrue(!result.accepted() && before.equals(f.state()) && count(f.person(), "cargo", SEED) == 1
                            && count(f.state(), "consumed", SEED) == 0 && context.getWorld().getBlockState(plant).isOf(Blocks.STONE),
                    "A stale model observation authorized overwriting the world or spending the seed");
            var current = f.observe();
            context.assertTrue(CandidatePolicyV4.candidates(current).stream().noneMatch(a -> a.kind() == Kind.PLACE && a.resourceId().equals(SEED) && pos(plant).equals(a.target())),
                    "A fresh local observation still offered the occupied planting cell");
            f.reopenExact(); return true;
        });
    }

    private static CandidatePolicyV4 fixturePolicy(String feature) {
        var values = new double[CandidatePolicyV4.FEATURES.size()]; int index = CandidatePolicyV4.FEATURES.indexOf(feature);
        if (index < 0) throw new IllegalStateException("Missing declared V4 fixture feature: " + feature);
        values[index] = 1; return CandidatePolicyV4.fromWeights(values);
    }
    private static void prepareField(TestContext context, BlockPos plant) {
        context.getWorld().setBlockState(plant.down(), Blocks.FARMLAND.getDefaultState().with(FarmlandBlock.MOISTURE, 7), FLAGS);
        context.getWorld().setBlockState(plant.down().east(), Blocks.WATER.getDefaultState(), FLAGS);
        context.getWorld().setBlockState(plant, Blocks.AIR.getDefaultState(), FLAGS);
        context.getWorld().setBlockState(plant.east(2).up(), Blocks.GLOWSTONE.getDefaultState(), FLAGS);
    }
    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static int count(JsonObject state, String key, String item) { var map = state.getAsJsonObject(key); return map.has(item) ? map.get(item).getAsInt() : 0; }
    private static Position pos(BlockPos point) { return LiveAgentView.position(point); }
    @FunctionalInterface private interface Step { boolean tick() throws Exception; }
    private static void run(TestContext context, Fixture fixture, int timeout, Step step) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                if (!fixture.advance()) return;
                fixture.assertBalance();
                if (step.tick()) { fixture.assertBalance(); fixture.close(); done[0] = true; context.complete(); }
            } catch (Exception failure) { done[0] = true; fixture.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; fixture.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("V4 hand-weighted native affordance timed out: " + fixture.colony.status());
            fixture.failed(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel, start; final Path file; final CandidatePolicyV4 model;
        LiveSettlement colony; boolean ready, closed; long readyWorldTick;
        Fixture(TestContext context, String name, CandidatePolicyV4 model) throws IOException {
            this.context = context; this.model = model;
            // Declared setup has one subsequently placed farmable cell. The rest cannot crowd it out.
            for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.STONE);
            barrel = context.getAbsolutePos(new BlockPos(24, 1, 24)); start = barrel.south(3);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState(), FLAGS);
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-v4-affordance");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, 1, file); colony.setPaused(true);
            colony.configureController("AGENT", LiveLocalAgentRuntime.identity(model));
        }
        void prepare(Consumer<JsonObject> declaredFixtureState) throws IOException {
            colony.close(); var store = WorldTransactionStore.open(file); var state = store.state();
            declaredFixtureState.accept(state); store.updateState(state); colony = LiveSettlement.open(context.getWorld().getServer(), file);
        }
        boolean advance() throws IOException {
            colony.tick();
            if (!ready) {
                if (colony.residents().isEmpty()) return false;
                body().refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0);
                colony.setPaused(false); ready = true; readyWorldTick = context.getWorld().getTime(); return false;
            }
            // Let real native lighting settle; this is not a forced growth or borrowed test tick.
            return colony.agentTick() > 0 && context.getWorld().getTime() - readyWorldTick >= 8
                    && context.getWorld().isChunkLoaded(body().getBlockPos()) && context.getWorld().shouldTickEntity(body().getBlockPos());
        }
        LiveResident body() { return colony.residents().getFirst(); }
        JsonObject state() { return colony.snapshot(); }
        JsonObject person() { return LiveV4AffordanceGameTests.person(state()); }
        boolean idle() { return person().get("task").getAsString().equals("IDLE"); }
        Observation observe() { return colony.observeAgent(ID, AgentSensorV3.targets(pos(body().getBlockPos()))); }
        void assertR2(Observation view) {
            var geometry = AgentSensorV3.targets(view.position());
            context.assertTrue(geometry.size() == 64 && view.blocks().stream().allMatch(b -> geometry.contains(b.position())),
                    "V4 used observations outside the shared bounded R2 geometry");
        }
        void assertCompleted(Intent intent) {
            var feedback = colony.observeAgent(ID, List.of()).feedback();
            context.assertTrue(feedback.sequence() == intent.sequence() && feedback.status().equals("COMPLETED"),
                    "Model-selected physical action did not complete: " + feedback);
            var episode = colony.observeAgent(ID, List.of()).memory().episodes().getLast();
            context.assertTrue(episode.after() != null && episode.sequence() == intent.sequence()
                            && episode.controllerId().equals(LiveLocalAgentRuntime.identity(model)) && episode.action().kind() == intent.kind(),
                    "Own outcome history lost model identity or the confirmed action");
        }
        void assertReplayRejected(Intent intent) throws IOException {
            var before = state(); context.assertTrue(!colony.submitAgent(ID, intent).accepted() && before.equals(state()),
                    "A stale selected intent replayed or changed durable state");
        }
        void reopenExact() throws IOException {
            colony.close(); var stored = WorldTransactionStore.open(file).state(); stored.addProperty("paused", true);
            colony = LiveSettlement.open(context.getWorld().getServer(), file);
            context.assertTrue(stored.equals(state()) && state().get("controllerId").getAsString().equals(LiveLocalAgentRuntime.identity(model))
                            && WorldTransactionStore.open(file).pending().isEmpty(),
                    "Reopen changed state/model identity or retained an unfinished operation");
        }
        void assertBalance() {
            var state = state(); var expected = new HashMap<String, Integer>(); var actual = new HashMap<String, Integer>();
            for (String key : List.of("initialItems", "produced", "crafted", "imported"))
                state.getAsJsonObject(key).entrySet().forEach(e -> expected.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
            for (String key : List.of("consumed", "exported"))
                state.getAsJsonObject(key).entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
            person().getAsJsonObject("cargo").entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
            person().getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
            var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
            context.assertTrue(inventory != null, "Fixture barrel disappeared");
            for (int slot = 0; slot < inventory.size(); slot++) { var stack = inventory.getStack(slot);
                if (!stack.isEmpty()) actual.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum); }
            expected.entrySet().removeIf(e -> e.getValue() == 0); actual.entrySet().removeIf(e -> e.getValue() == 0);
            context.assertTrue(expected.equals(actual), "V4 native affordance resource ledger differs: " + expected + " vs " + actual);
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (!closed) { closed = true; colony.close(); } }
    }
}
