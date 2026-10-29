package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentWorkRegistry;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.core.biology.EnvironmentalBurden;
import dev.genesis.fabric.factory.FactoryEnvironment;
import dev.genesis.fabric.factory.FactoryRuntime;
import dev.genesis.fabric.factory.FactorySession;
import dev.genesis.fabric.live.LiveNeeds;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Native physical body tests with explicitly seeded, committed air and near-threshold burden fixtures.
 * Each distinct batch ID owns the runtime world slot exclusively; all previous runtime state is restored.
 * These tests prove causal executor/body behaviour, not autonomous learning or production fuel consumption.
 */
public final class LiveEnvironmentalBurdenGameTests implements FabricGameTest {
    private static final String ID = "resident-1";
    private static final int AIR = 1_600;

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_environment_body_01", tickLimit = 100)
    public void twentyNativeBodyTicksMatchBoundedDoseAndLegacyRecoveryCannotEraseDamage(TestContext context) throws Exception {
        var f = new Fixture(context, "twenty-ticks", EnvironmentalBurden.HARM_LOAD - 4, 100);
        int[] ticks = {0};
        run(context, f, 90, () -> {
            if (!f.activeTick()) return false;
            if (++ticks[0] < 20) return false;
            var expected = EnvironmentalBurden.step(f.initial, OptionalInt.of(AIR), 20, true);
            assertBurden(context, f, expected.state());
            near(context, f.health(), 100 - expected.healthLoss(), "Native body failed to apply air damage exactly once");
            near(context, f.fatigue(), 20 * f.colony.needsConfig().fatiguePerTick() + expected.fatigueGain(),
                    "Native fatigue omitted or duplicated environmental work");
            near(context, nativeHealth(f.entity()), f.health(), "Native entity and durable health disagree");
            context.assertTrue(f.health() < 99.98, "LEGACY recovery cancelled every air damage tick");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_environment_body_02", tickLimit = 150)
    public void leavingPollutedTileDecaysBurdenWhilePauseAndUnknownAirFreezeIt(TestContext context) throws Exception {
        var f = new Fixture(context, "clean-pause-unknown", 2_000, 100);
        int[] phase = {0}, ticks = {0};
        JsonObject[] pausedBody = {null};
        EnvironmentalBurden.State[] expected = {f.initial};
        double[] unknownFatigue = {0};
        run(context, f, 140, () -> {
            if (phase[0] == 2) {
                long before = f.tick(); f.colony.tick();
                context.assertTrue(f.tick() == before && pausedBody[0].equals(body(f.person())),
                        "Paused body advanced its dose, needs or health");
                if (++ticks[0] < 10) return false;
                f.binding.hide(); f.colony.setPaused(false); ticks[0] = 0; phase[0] = 3;
                unknownFatigue[0] = f.fatigue(); return false;
            }
            if (!f.activeTick()) return false;
            ticks[0]++;
            if (phase[0] == 0) {
                expected[0] = EnvironmentalBurden.step(expected[0], OptionalInt.of(AIR), 1, true).state();
                assertBurden(context, f, expected[0]);
                if (ticks[0] < 10) return false;
                BlockPos clean = f.start.east(16);
                f.entity().refreshPositionAndAngles(clean.getX() + 0.5, clean.getY(), clean.getZ() + 0.5, 0, 0);
                context.assertTrue(FactoryRuntime.pollutionAt(f.world, clean).orElse(-1) == 0, "Clean exit is not a distinct known clean tile");
                ticks[0] = 0; phase[0] = 1; return false;
            }
            if (phase[0] == 1) {
                expected[0] = EnvironmentalBurden.step(expected[0], OptionalInt.of(0), 1, true).state();
                assertBurden(context, f, expected[0]);
                near(context, f.health(), 100, "Clean air invented delayed direct air damage");
                if (ticks[0] < 10) return false;
                f.colony.setPaused(true); pausedBody[0] = body(f.person()); ticks[0] = 0; phase[0] = 2; return false;
            }
            assertBurden(context, f, expected[0]);
            context.assertTrue(FactoryRuntime.pollutionAt(f.world, f.entity().getBlockPos()).isEmpty(), "Unknown-air fixture acquired a session");
            near(context, f.fatigue(), unknownFatigue[0] + ticks[0] * f.colony.needsConfig().fatiguePerTick(),
                    "Unknown air applied an unobserved environmental fatigue effect");
            return ticks[0] >= 10;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_environment_body_03", tickLimit = 120)
    public void tenTicksDiskReopenAndTenTicksMatchContinuousBurdenAndEffects(TestContext context) throws Exception {
        var f = new Fixture(context, "split-disk", EnvironmentalBurden.HARM_LOAD - 4, 100);
        int[] ticks = {0};
        run(context, f, 110, () -> {
            if (!f.activeTick()) return false;
            ticks[0]++;
            if (ticks[0] == 10) {
                var saved = body(f.person()); long before = f.tick();
                f.reopenPaused();
                context.assertTrue(saved.equals(body(f.person())) && f.tick() == before,
                        "Journal reopen changed dose/health/fatigue or caught up unloaded time");
                f.colony.setPaused(false); return false;
            }
            if (ticks[0] < 20) return false;
            var expected = EnvironmentalBurden.step(f.initial, OptionalInt.of(AIR), 20, true);
            assertBurden(context, f, expected.state());
            near(context, f.health(), 100 - expected.healthLoss(), "Split disk run changed total air damage");
            near(context, f.fatigue(), 20 * f.colony.needsConfig().fatiguePerTick() + expected.fatigueGain(),
                    "Split disk run changed total environmental fatigue");
            var saved = body(f.person()); f.reopenPaused();
            context.assertTrue(saved.equals(body(f.person())), "Second journal reopen lost the retained burden");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_environment_body_04", tickLimit = 80)
    public void oneNativeInjuryAndOneAirTickAreEachCountedExactlyOnce(TestContext context) throws Exception {
        var f = new Fixture(context, "native-hit-plus-air", EnvironmentalBurden.HARM_LOAD, 100);
        boolean[] injured = {false}; double[] afterHit = {0};
        run(context, f, 70, () -> {
            if (!injured[0]) {
                context.assertTrue(f.entity().damage(f.world.getDamageSources().generic(), 4), "Prepared native hit was rejected");
                afterHit[0] = nativeHealth(f.entity());
                near(context, f.health(), afterHit[0], "Native injury was not reconciled before exposure");
                context.assertTrue(afterHit[0] < 100, "Native fixture caused no injury");
                injured[0] = true;
            }
            if (!f.activeTick()) return false;
            var expected = EnvironmentalBurden.step(f.initial, OptionalInt.of(AIR), 1, true);
            near(context, f.health(), afterHit[0] - expected.healthLoss(), "Native injury or air consequence was double-counted");
            near(context, nativeHealth(f.entity()), f.health(), "Body health was not projected after air consequence");
            assertBurden(context, f, expected.state());
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_environment_body_05", tickLimit = 100)
    public void airDeathRevokesWorkAndRetainsTerminalBodyAcrossReopen(TestContext context) throws Exception {
        var f = new Fixture(context, "air-terminal", EnvironmentalBurden.MAX_LOAD, 0.01);
        var stopped = new AtomicInteger();
        AgentWorkRegistry.Ticket ticket = f.colony.trackAgentWork(ID, stopped::incrementAndGet);
        var observed = f.colony.observeAgent(ID, List.of());
        var stale = new WorldAgentProtocol.Intent(observed.token(), observed.nextSequence(), WorldAgentProtocol.Kind.WAIT, null);
        int[] phase = {0}; JsonObject[] dead = {null};
        run(context, f, 90, () -> {
            if (phase[0] == 0) {
                if (!f.activeTick()) return false;
                context.assertTrue(f.health() == 0 && f.colony.residents().isEmpty() && stopped.get() == 1 && !ticket.active(),
                        "Air death did not terminate body/work: health=" + f.health() + ", projections="
                                + f.colony.residents().size() + ", stops=" + stopped.get() + ", ticket=" + ticket.active());
                dead[0] = body(f.person());
                context.assertTrue(f.colony.submitAgent(ID, stale).reason().equals("RESIDENT_DEAD"), "Air death retained an action capability");
                f.reopenPaused(); phase[0] = 1; return false;
            }
            f.colony.setPaused(false); f.colony.tick();
            context.assertTrue(dead[0].equals(body(f.person())) && f.colony.residents().isEmpty() && stopped.get() == 1,
                    "Reload or environmental decay revived or advanced the dead body");
            context.assertTrue(f.colony.submitAgent(ID, stale).reason().equals("RESIDENT_DEAD"), "Disk reopen renewed dead action authority");
            return true;
        });
    }

    private static void assertBurden(TestContext context, Fixture f, EnvironmentalBurden.State expected) {
        var saved = f.person().getAsJsonObject("environmentalBurden");
        context.assertTrue(saved != null && saved.get("version").getAsInt() == expected.version()
                        && saved.get("load").getAsInt() == expected.load(),
                "Physical burden differs from actual observed duration: expected=" + expected + ", saved=" + saved);
    }

    private static JsonObject body(JsonObject person) {
        var result = new JsonObject();
        for (String field : List.of("health", "fatigue", "hunger", "thirst", "environmentalBurden"))
            result.add(field, person.get(field).deepCopy());
        return result;
    }
    private static double nativeHealth(LiveResident entity) { return 100.0 * entity.getHealth() / entity.getMaxHealth(); }
    private static void near(TestContext context, double actual, double expected, String message) {
        context.assertTrue(Math.abs(actual - expected) < 0.0001, message + ": actual=" + actual + ", expected=" + expected);
    }
    @FunctionalInterface private interface Tick { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Tick action) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { done[0] = true; f.close(); context.complete(); } }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Native environmental body fixture stalled: " + f.colony.status());
            f.failed(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final ServerWorld world; final BlockPos barrel, start; final Path file;
        final EnvironmentalBurden.State initial;
        LiveSettlement colony; FactorySession factory; FactoryBinding binding; boolean closed;

        Fixture(TestContext context, String label, int initialLoad, double initialHealth) throws Exception {
            this.context = context; world = context.getWorld(); barrel = SettlementFixture.prepare(context); start = barrel.south(3);
            initial = new EnvironmentalBurden.State(EnvironmentalBurden.VERSION, initialLoad);
            var directory = world.getServer().getSavePath(WorldSavePath.ROOT)
                    .resolve("genesis/environment-body-tests/" + label + "-" + UUID.randomUUID());
            Files.createDirectories(directory); file = directory.resolve("colony.json");
            try {
                world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
                colony = LiveSettlement.create(world, barrel, 1, file);
                colony.setPaused(true); colony.configureController("AGENT", "gametest-environment");
                colony.configureNeeds(LiveNeeds.Profile.LEGACY);
                colony.residents().getFirst().refreshPositionAndAngles(start.getX() + 0.5, start.getY(), start.getZ() + 0.5, 0, 0);
                colony.setPaused(true); colony.close();
                var journal = WorldTransactionStore.open(file); var saved = journal.state();
                var person = saved.getAsJsonArray("residents").get(0).getAsJsonObject();
                var burden = new JsonObject(); burden.addProperty("version", initial.version()); burden.addProperty("load", initial.load());
                person.add("environmentalBurden", burden); person.addProperty("health", initialHealth);
                person.addProperty("hunger", 0); person.addProperty("thirst", 0); person.addProperty("fatigue", 0);
                journal.updateState(saved);
                colony = LiveSettlement.open(world.getServer(), file); colony.tick();
                factory = FactorySession.open(world, directory.resolve("factory.json"));
                factory.pause(true); // Stop source transport/absorption, not the observed pre-existing air.
                binding = new FactoryBinding(world, factory);
                Constructor<FactorySession.Batch> constructor = FactorySession.Batch.class
                        .getDeclaredConstructor(FactorySession.class, PerformanceRuntime.class);
                constructor.setAccessible(true);
                var emission = constructor.newInstance(factory, (Object) null);
                FactoryEnvironment.emit(emission, start, AIR); emission.commit();
                context.assertTrue(FactoryRuntime.pollutionAt(world, start).orElse(-1) == AIR, "Real runtime could not observe committed air fixture");
                var trace = new JsonObject(); trace.addProperty("fixture", label);
                trace.addProperty("source", "Explicit committed FactoryEnvironment.emit fixture; no production fuel-burning claim");
                trace.addProperty("initialBurden", initialLoad); trace.addProperty("initialHealth", initialHealth);
                trace.addProperty("airConcentration", AIR); trace.addProperty("bodyProfile", "LEGACY");
                trace.addProperty("controller", "AGENT scripted test inputs; no learned-behaviour claim");
                trace.addProperty("worldSeed", world.getSeed()); trace.addProperty("position", start.toShortString());
                Files.writeString(directory.resolve("initial-conditions.json"), trace + "\n", StandardCharsets.UTF_8);
                colony.setPaused(false);
            } catch (Exception | Error failure) { failed(failure); throw failure; }
        }

        JsonObject person() { return colony.snapshot().getAsJsonArray("residents").get(0).getAsJsonObject(); }
        double health() { return person().get("health").getAsDouble(); }
        double fatigue() { return person().get("fatigue").getAsDouble(); }
        long tick() { return colony.snapshot().get("tick").getAsLong(); }
        LiveResident entity() { return colony.residents().stream().filter(value -> value.residentId().equals(ID)).findFirst().orElseThrow(); }
        boolean activeTick() throws Exception {
            long before = tick(); var burden = person().get("environmentalBurden").deepCopy();
            colony.tick(); long advanced = tick() - before;
            context.assertTrue(advanced == 0 || advanced == 1, "One native callback advanced more than one body tick");
            if (advanced == 0) context.assertTrue(burden.equals(person().get("environmentalBurden")), "Inactive chunk time changed burden");
            return advanced == 1;
        }
        void reopenPaused() throws Exception {
            colony.close(); colony = LiveSettlement.open(world.getServer(), file);
            long before = tick(); colony.tick();
            context.assertTrue(colony.snapshot().get("paused").getAsBoolean() && tick() == before,
                    "Paused disk projection refresh advanced body time");
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws Exception {
            if (closed) return; closed = true;
            try { if (colony != null) colony.close(); }
            finally {
                try { if (factory != null) factory.close(); }
                finally { if (binding != null) binding.close(); }
            }
        }
    }

    /** Test-only binding: actual FactoryRuntime lookup, preserved previous state, no production access API. */
    private static final class FactoryBinding implements AutoCloseable {
        private final Map<ServerWorld, Object> worlds;
        private final ServerWorld world;
        private final Object previous, owned;
        private boolean hidden;
        @SuppressWarnings("unchecked")
        FactoryBinding(ServerWorld world, FactorySession session) throws Exception {
            this.world = world;
            Field mapField = FactoryRuntime.class.getDeclaredField("WORLDS"); mapField.setAccessible(true);
            worlds = (Map<ServerWorld, Object>) mapField.get(null); previous = worlds.get(world);
            Class<?> stateType = Class.forName("dev.genesis.fabric.factory.FactoryRuntime$State");
            Constructor<?> constructor = stateType.getDeclaredConstructor(ServerWorld.class); constructor.setAccessible(true);
            owned = constructor.newInstance(world);
            Field sessionField = stateType.getDeclaredField("session"); sessionField.setAccessible(true); sessionField.set(owned, session);
            worlds.put(world, owned);
        }
        void hide() {
            if (worlds.get(world) != owned) throw new IllegalStateException("Fixture lost exclusive factory runtime ownership");
            worlds.remove(world); hidden = true;
        }
        @Override public void close() {
            Object current = worlds.get(world);
            if (current != owned && !(hidden && current == null))
                throw new IllegalStateException("Refusing to overwrite an unrelated runtime binding during cleanup");
            if (previous == null) worlds.remove(world); else worlds.put(world, previous);
        }
    }
}
