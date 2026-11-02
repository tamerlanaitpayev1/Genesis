package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import dev.genesis.ai.BerryGrowthClockV1;
import dev.genesis.core.agent.AgentSensorV3;
import dev.genesis.core.agent.CandidatePolicyV4;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.GameRules;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Opt-in, sequential, manually directed native mechanism probes. Never learned autonomy or natural growth. */
public final class BerryRenewalNativeParityGameTests implements FabricGameTest {
    private static final String BERRY = "minecraft:sweet_berries", CONTROLLER = "p3-native-mechanism-probe";
    private static final Position CANONICAL_PLOT = new Position(2, 64, 0);
    private static final long DEVELOPMENT_SEED = 23;
    private static final int FLAGS = Block.NOTIFY_LISTENERS | Block.FORCE_STATE;

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_p3_renewal_parity", tickLimit = 2500)
    public void keyedNativeGrowthAndPaidSecondHarvestMealMatchDeclaredContracts(TestContext context) throws IOException {
        var fixture = new Fixture(context);
        context.runAtEveryTick(() -> {
            if (fixture.done) return;
            try { fixture.checkWall(); fixture.pump(); if (!fixture.done) fixture.checkWall(); }
            catch (Exception failure) { fixture.fail(failure); throw new RuntimeException(failure); }
            catch (Error failure) { fixture.fail(failure); throw failure; }
        });
        context.runAtTick(2450, () -> {
            if (fixture.done) return;
            var failure = new IllegalStateException("Native berry contract exceeded its bounded fixture clock, phase=" + fixture.phase);
            fixture.fail(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context;
        final BlockPos barrel, start, plot, bright, dark;
        final Path directory, colonyFile, trace;
        final int originalRandomTickSpeed;
        final long setupWorldTick;
        final long startedNanos = System.nanoTime();
        LiveSettlement colony;
        String id;
        boolean done, closed, started;
        int phase, pauseRemaining, traceBytes;
        int rngComparisons, brightRuleCases, darkRuleCases, paidPlants, harvests, usefulMeals;
        long initialActiveTick, pausedActiveTick;
        int pausedAge;
        Intent pending;
        double lastMealRelief;

        Fixture(TestContext context) throws IOException {
            this.context = context; var world = context.getWorld();
            originalRandomTickSpeed = world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED);
            directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-p3-native-contracts").resolve(UUID.randomUUID().toString());
            Files.createDirectories(directory); colonyFile = directory.resolve("colony.json"); trace = directory.resolve("observed-growth-and-actions.ndjson");
            barrel = context.getAbsolutePos(new BlockPos(24, 1, 24)); start = barrel.south(3); plot = start.east(2);
            bright = context.getAbsolutePos(new BlockPos(12, 3, 12)); dark = context.getAbsolutePos(new BlockPos(17, 3, 12));
            setupWorldTick = world.getTime();
            try {
                // The optional build selector requires this test to run alone in its disposable server world.
                world.getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(0, world.getServer());
                for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.BEDROCK);
                world.setBlockState(barrel, Blocks.BARREL.getDefaultState(), FLAGS);
                world.setBlockState(plot.down(), Blocks.DIRT.getDefaultState(), FLAGS); world.setBlockState(plot, Blocks.AIR.getDefaultState(), FLAGS);
                for (BlockPos p : BlockPos.iterate(bright.add(-1, 0, -1), bright.add(1, 3, 1))) world.setBlockState(p, Blocks.AIR.getDefaultState(), FLAGS);
                world.setBlockState(bright.down(), Blocks.DIRT.getDefaultState(), FLAGS);
                world.setBlockState(bright.east(2).up(), Blocks.GLOWSTONE.getDefaultState(), FLAGS);
                for (BlockPos p : BlockPos.iterate(dark.add(-1, -1, -1), dark.add(1, 2, 1))) world.setBlockState(p, Blocks.STONE.getDefaultState(), FLAGS);
                world.setBlockState(dark.down(), Blocks.DIRT.getDefaultState(), FLAGS);
                world.setBlockState(dark, Blocks.AIR.getDefaultState(), FLAGS); world.setBlockState(dark.up(), Blocks.AIR.getDefaultState(), FLAGS);
                var header = new JsonObject(); header.addProperty("evidence", "manually-directed-native-contract-not-learning");
                header.addProperty("growthProfile", BerryGrowthClockV1.CONTRACT); header.addProperty("developmentSeed", DEVELOPMENT_SEED);
                header.addProperty("normalRandomTickSpeedBefore", originalRandomTickSpeed); header.addProperty("fixtureRandomTickSpeed", 0);
                header.addProperty("clock", "targeted-before-work-every20-active-colony-ticks-pauses-with-fixture;ordinary-Minecraft-growth-does-not-follow-colony-pause");
                header.addProperty("lightQuery", "getBaseLightLevel(actualPlot.up(),0)"); write(header);
                checkWall();
            } catch (IOException | RuntimeException | Error failure) { fail(failure); throw failure; }
        }

        void pump() throws IOException {
            if (!started) {
                if (context.getWorld().getTime() - setupWorldTick < 12) return;
                verifyNativeRuleAndRng(); startColony(); started = true; return;
            }
            context.assertTrue(context.getWorld().getGameRules().getInt(GameRules.RANDOM_TICK_SPEED) == 0, "Another fixture changed isolated random tick rule");
            if (pauseRemaining > 0) {
                colony.tick(); context.assertTrue(colony.agentTick() == pausedActiveTick && age(plot) == pausedAge,
                        "Explicitly paused targeted fixture advanced despite randomTickSpeed0");
                if (--pauseRemaining == 0) colony.setPaused(false);
                return;
            }
            long before = colony.agentTick(), elapsedNext = before + 1 - initialActiveTick;
            if (elapsedNext > 2400) throw new IllegalStateException("Measured active-tick bound exceeded");
            if (elapsedNext % BerryGrowthClockV1.INTERVAL_TICKS == 0) grow(plot, elapsedNext / BerryGrowthClockV1.INTERVAL_TICKS);
            double hungerBefore = hunger(); colony.tick();
            context.assertTrue(colony.agentTick() == before + 1, "Native active clock skipped a targeted growth opportunity");
            balance();
            if (pending != null) {
                if (!person().get("task").getAsString().equals("IDLE")) return;
                var result = colony.observeAgent(id, List.of()); var episode = result.memory().episodes().getLast();
                context.assertTrue(result.feedback().sequence() == pending.sequence() && result.feedback().status().equals("COMPLETED")
                                && episode.after() != null && episode.action().kind() == pending.kind() && episode.controllerId().equals(CONTROLLER),
                        "A manually requested native primitive failed or lost its real outcome: " + result.feedback());
                if (pending.kind() == Kind.EAT_CARRIED) {
                    double noMealHunger = Math.min(100, hungerBefore + colony.needsConfig().hungerPerTick());
                    lastMealRelief = noMealHunger - hunger();
                    context.assertTrue(Math.abs(lastMealRelief - Math.min(35, noMealHunger)) <= 1e-7 && lastMealRelief >= 5,
                            "Actual completed meal did not apply exactly the declared clamped 35 relief or had no useful relief");
                    usefulMeals++;
                }
                if (pending.kind() == Kind.PLACE) paidPlants++;
                if (pending.kind() == Kind.HARVEST) harvests++;
                var row = new JsonObject(); row.addProperty("kind", pending.kind().name()); row.addProperty("sequence", pending.sequence());
                row.addProperty("activeTick", colony.agentTick()); row.addProperty("hungerRelief", pending.kind() == Kind.EAT_CARRIED ? lastMealRelief : 0);
                row.addProperty("hungerBeforeActiveTick", hungerBefore); row.addProperty("nativeHungerIncrement", colony.needsConfig().hungerPerTick());
                row.addProperty("result", result.feedback().status()); row.addProperty("hunger", hunger());
                row.add("cargo", person().getAsJsonObject("cargo").deepCopy());
                var observedState = colony.snapshot(); for (String ledger : List.of("initialItems", "produced", "consumed")) row.add(ledger, observedState.getAsJsonObject(ledger).deepCopy());
                write(row);
                JsonObject beforeReplay = colony.snapshot(); context.assertTrue(!colony.submitAgent(id, pending).accepted() && beforeReplay.equals(colony.snapshot()), "Stale native intent repeated its resource effect");
                Kind finished = pending.kind(); pending = null;
                if (phase == 1) {
                    context.assertTrue(finished == Kind.PLACE && age(plot) == 0 && cargo() == 0 && amount("consumed") == 1 && amount("produced") == 0,
                            "Native planting did not spend exactly one berry into age0");
                    colony.setPaused(true); pauseRemaining = 20; pausedActiveTick = colony.agentTick(); pausedAge = age(plot); phase = 2; return;
                }
                if (phase == 3) {
                    context.assertTrue(finished == Kind.HARVEST && age(plot) == 1 && cargo() == 2 && amount("produced") == 2, "First native harvest differs from age3-to1-plus2");
                    phase = 4; submit(Kind.EAT_CARRIED); return;
                }
                if (phase == 4) { context.assertTrue(cargo() == 1 && amount("consumed") == 2, "First meal payment mismatch"); phase = 5; submit(Kind.EAT_CARRIED); return; }
                if (phase == 5) {
                    context.assertTrue(cargo() + stored() == 0 && amount("consumed") == 3, "Prior berry stock was not exhausted before the second harvest"); phase = 6;
                } else if (phase == 7) {
                    context.assertTrue(finished == Kind.HARVEST && age(plot) == 1 && cargo() == 2 && amount("produced") == 4, "Second native harvest differs from age3-to1-plus2");
                    phase = 8; submit(Kind.EAT_CARRIED); return;
                } else if (phase == 8) {
                    context.assertTrue(cargo() == 1 && stored() == 0 && amount("consumed") == 4 && amount("produced") == 4,
                            "One planted berry, four harvested berries and three real meals do not balance");
                    colony.setPaused(true); var saved = colony.snapshot(); colony.close(); colony = LiveSettlement.open(context.getWorld().getServer(), colonyFile);
                    context.assertTrue(saved.equals(colony.snapshot()) && WorldTransactionStore.open(colonyFile).pending().isEmpty(), "Native disk reopen changed the completed renewable-food state");
                    balance(); long observedActiveTicks = colony.agentTick() - initialActiveTick; close(); checkWall();
                    context.assertTrue(context.getWorld().getGameRules().getInt(GameRules.RANDOM_TICK_SPEED) == originalRandomTickSpeed, "Fixture rule was not restored");
                    var complete = new JsonObject(); complete.addProperty("type", "contract-complete");
                    complete.addProperty("nativeGrowthRuleProbesPassed", true); complete.addProperty("rngDrawProbes", rngComparisons); complete.addProperty("nativeRuleProbes", brightRuleCases + darkRuleCases);
                    complete.addProperty("actualPaidSecondHarvestUsefulMeal", true);
                    complete.addProperty("secondHarvestMealRelief", lastMealRelief); complete.addProperty("oldStockBeforeSecondHarvest", 0);
                    complete.addProperty("naturalGrowthOrLearnedAutonomyClaim", false); complete.addProperty("restoredRandomTickSpeed", originalRandomTickSpeed); write(complete);
                    checkWall(); writeVerification(saved, observedActiveTicks); checkWall(); done = true; context.complete(); return;
                }
            }
            if (phase == 0) { phase = 1; submit(Kind.PLACE); }
            else if (phase == 2 && age(plot) == 3) { phase = 3; submit(Kind.HARVEST); }
            else if (phase == 6 && age(plot) == 3) {
                context.assertTrue(cargo() + stored() == 0, "Mixed prior stock invalidated the conservative second-harvest proof"); phase = 7; submit(Kind.HARVEST);
            }
        }

        void verifyNativeRuleAndRng() throws IOException {
            var world = context.getWorld(); int brightLight = world.getBaseLightLevel(bright.up(), 0), darkLight = world.getBaseLightLevel(dark.up(), 0);
            context.assertTrue(brightLight >= 9 && darkLight < 9, "Native lighting fixture did not expose the required bright/dark cases");
            int successOpportunity = -1, failureOpportunity = -1;
            for (int i = 1; i <= 128; i++) {
                int declared = BerryGrowthClockV1.draw(DEVELOPMENT_SEED, CANONICAL_PLOT, i);
                int nativeDraw = Random.create(BerryGrowthClockV1.opportunitySeed(DEVELOPMENT_SEED, CANONICAL_PLOT, i)).nextInt(5);
                context.assertTrue(declared == nativeDraw, "Native keyed RNG and declared fixture RNG differ at opportunity " + i); rngComparisons++;
                if (declared == 0 && successOpportunity < 0) successOpportunity = i;
                if (declared != 0 && failureOpportunity < 0) failureOpportunity = i;
            }
            context.assertTrue(successOpportunity > 0 && failureOpportunity > 0, "Development rule probes lack both RNG branches");
            for (BlockPos p : List.of(bright, dark)) for (int initialAge = 0; initialAge <= 3; initialAge++)
                for (int opportunity : new int[]{successOpportunity, failureOpportunity}) {
                    world.setBlockState(p, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, initialAge), FLAGS);
                    grow(p, opportunity);
                    if (p.equals(bright)) brightRuleCases++; else darkRuleCases++;
                }
            world.setBlockState(bright, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3), FLAGS);
            var plan = LiveEcology.planBerries(world, bright).orElseThrow();
            context.assertTrue(plan.changes().size() == 1 && plan.changes().getFirst().after().get(SweetBerryBushBlock.AGE) == 1
                    && plan.yields().size() == 1 && Registries.ITEM.getId(plan.yields().getFirst().getItem()).toString().equals(BERRY)
                    && plan.yields().getFirst().getCount() == 2 && age(bright) == 3, "Genesis harvest planning changed the world or its fixed native yield");
        }
        void startColony() throws IOException {
            colony = LiveSettlement.create(context.getWorld(), barrel, 1, colonyFile); colony.setPaused(true);
            colony.configureController("AGENT", CONTROLLER); colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG);
            id = colony.agentResidentIds().getFirst(); var body = colony.residents().getFirst();
            body.refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0); colony.close();
            var journal = WorldTransactionStore.open(colonyFile); var state = journal.state(); var person = state.getAsJsonArray("residents").get(0).getAsJsonObject();
            person.addProperty("hunger", 85); person.addProperty("thirst", 35); person.addProperty("fatigue", 20); person.addProperty("health", 100);
            person.getAsJsonObject("cargo").addProperty(BERRY, 1); state.getAsJsonObject("initialItems").addProperty(BERRY, 1);
            LiveSnapshotValidator.validate(state); journal.updateState(state);
            colony = LiveSettlement.open(context.getWorld().getServer(), colonyFile); colony.tick(); colony.setPaused(false); initialActiveTick = colony.agentTick(); balance();
        }
        void grow(BlockPos actualCell, long opportunity) throws IOException {
            var world = context.getWorld(); context.assertTrue(world.isChunkLoaded(actualCell), "Parity fixture may not load remote chunks");
            int before = age(actualCell), light = world.getBaseLightLevel(actualCell.up(), 0);
            int expected = BerryGrowthClockV1.nextAge(before, light, BerryGrowthClockV1.draw(DEVELOPMENT_SEED, CANONICAL_PLOT, opportunity));
            var nativeRandom = Random.create(BerryGrowthClockV1.opportunitySeed(DEVELOPMENT_SEED, CANONICAL_PLOT, opportunity));
            if (before >= 0) world.getBlockState(actualCell).randomTick(world, actualCell, nativeRandom);
            int after = age(actualCell); context.assertTrue(after == expected, "Actual native randomTick disagrees with declared age/light/draw transition");
            var row = new JsonObject(); row.addProperty("type", "targeted-growth-opportunity"); row.addProperty("opportunity", opportunity);
            row.addProperty("nativeRandomTickInvoked", before >= 0); row.addProperty("phase", started ? "active-colony-fixture" : "manual-rule-probe");
            row.addProperty("before", before); row.addProperty("after", after); row.addProperty("baseLightAbove", light);
            row.addProperty("actualCell", actualCell.toShortString()); row.addProperty("canonicalCell", CANONICAL_PLOT.toString()); write(row);
        }
        void submit(Kind kind) throws IOException {
            var body = colony.residents().getFirst(); var view = colony.observeAgent(id, AgentSensorV3.targets(LiveAgentView.position(body.getBlockPos())));
            pending = CandidatePolicyV4.candidates(view).stream().filter(i -> i.kind() == kind
                    && (kind == Kind.EAT_CARRIED ? i.resourceId().equals(BERRY) : LiveAgentView.position(plot).equals(i.target()))
                    && (kind != Kind.PLACE || i.resourceId().equals(BERRY))).findFirst().orElseThrow(() -> new IllegalStateException("Actual R2 observation lacks requested primitive: " + kind));
            context.assertTrue(colony.submitAgent(id, pending).accepted(), "Native executor refused the manually selected legal primitive");
        }
        int age(BlockPos p) { var state = context.getWorld().getBlockState(p); return state.isOf(Blocks.SWEET_BERRY_BUSH) ? state.get(SweetBerryBushBlock.AGE) : -1; }
        JsonObject person() { return colony.snapshot().getAsJsonArray("residents").get(0).getAsJsonObject(); }
        int cargo() { return count(person().getAsJsonObject("cargo"), BERRY); }
        double hunger() { return person().get("hunger").getAsDouble(); }
        int amount(String key) { return count(colony.snapshot().getAsJsonObject(key), BERRY); }
        int stored() {
            var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel); int total = 0;
            for (int slot = 0; slot < inventory.size(); slot++) { var stack = inventory.getStack(slot); if (!stack.isEmpty() && Registries.ITEM.getId(stack.getItem()).toString().equals(BERRY)) total += stack.getCount(); }
            return total;
        }
        void balance() {
            context.assertTrue(amount("initialItems") == 1 && amount("imported") == 0 && amount("exported") == 0 && amount("crafted") == 0
                    && 1 + amount("produced") == cargo() + stored() + amount("consumed"), "Native berry conservation changed");
        }
        static int count(JsonObject map, String item) { return map.has(item) ? map.get(item).getAsInt() : 0; }
        void checkWall() {
            if (System.nanoTime() - startedNanos >= 120_000_000_000L) throw new IllegalStateException("Native parity exceeded its 120-second cooperative wall cap");
        }
        void writeVerification(JsonObject finalState, long activeTicks) throws IOException {
            context.assertTrue(rngComparisons == 128 && brightRuleCases == 8 && darkRuleCases == 8 && paidPlants == 1 && harvests == 2 && usefulMeals == 3,
                    "Native evidence counts differ from the completed mechanism probes");
            byte[] traceData;
            try (var input = Files.newInputStream(trace)) { traceData = input.readNBytes(256 * 1024 + 1); }
            if (traceData.length != traceBytes || traceData.length > 256 * 1024) throw new IOException("Closed native trace size differs");
            var value = new JsonObject(); value.addProperty("format", "genesis-p3-native-berry-parity-v1"); value.addProperty("status", "CHECKS_COMPLETED");
            value.addProperty("directedOnly", true); value.addProperty("learnedAutonomyClaim", false); value.addProperty("naturalGrowthClaim", false); value.addProperty("fullTrajectoryEqualityClaim", false);
            value.addProperty("completedStateDiskReopen", true); value.addProperty("pendingWorkReopen", false); value.addProperty("deathBeforeEffect", false); value.addProperty("chunkUnload", false);
            value.addProperty("rngDrawComparisons", rngComparisons); value.addProperty("brightRuleCases", brightRuleCases); value.addProperty("darkRuleCases", darkRuleCases);
            value.addProperty("paidPlantOperations", paidPlants); value.addProperty("harvestOperations", harvests); value.addProperty("completedUsefulMeals", usefulMeals);
            value.addProperty("secondHarvestUsefulMeals", 1); value.addProperty("secondHarvestHungerRelief", lastMealRelief); value.addProperty("priorBerryStockBeforeSecondHarvest", 0);
            value.addProperty("initialBerries", count(finalState.getAsJsonObject("initialItems"), BERRY)); value.addProperty("producedBerries", count(finalState.getAsJsonObject("produced"), BERRY));
            value.addProperty("plantedBerries", paidPlants); value.addProperty("eatenBerries", usefulMeals);
            value.addProperty("retainedBerries", count(finalState.getAsJsonArray("residents").get(0).getAsJsonObject().getAsJsonObject("cargo"), BERRY));
            value.addProperty("randomTickRuleOriginal", originalRandomTickSpeed); value.addProperty("randomTickRuleAtCompletion", context.getWorld().getGameRules().getInt(GameRules.RANDOM_TICK_SPEED));
            value.addProperty("randomTickRuleRestored", true); value.addProperty("growthProfile", BerryGrowthClockV1.CONTRACT); value.addProperty("growthIntervalTicks", BerryGrowthClockV1.INTERVAL_TICKS);
            value.addProperty("nativeLightingQuery", "getBaseLightLevel(cell.up(),0)"); value.addProperty("developmentSeed", DEVELOPMENT_SEED);
            value.addProperty("activeTicks", activeTicks); value.addProperty("wallMillis", (System.nanoTime() - startedNanos) / 1_000_000);
            value.addProperty("traceFile", trace.getFileName().toString()); value.addProperty("traceSha256", sha256(traceData)); value.addProperty("traceBytes", traceData.length);
            value.addProperty("growthHelperClassResourceSha256", classResourceHash(BerryGrowthClockV1.class));
            value.addProperty("nativeFixtureClassResourceSha256", classResourceHash(BerryRenewalNativeParityGameTests.class)); value.addProperty("nativeFixtureInnerClassResourceSha256", classResourceHash(Fixture.class));
            byte[] bytes = (value + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 8 * 1024) throw new IOException("Parity verification exceeds its small flat-object bound");
            Files.write(directory.resolve("verification.json"), bytes, StandardOpenOption.CREATE_NEW);
        }
        static String classResourceHash(Class<?> type) throws IOException {
            try (var input = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
                if (input == null) throw new IOException("Missing parity class resource"); byte[] bytes = input.readNBytes(1_048_577);
                if (bytes.length > 1_048_576) throw new IOException("Oversized parity class resource"); return sha256(bytes);
            }
        }
        static String sha256(byte[] bytes) {
            try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
            catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        }
        void write(JsonObject row) throws IOException {
            byte[] bytes = (row + "\n").getBytes(StandardCharsets.UTF_8);
            if (traceBytes + bytes.length > 256 * 1024) throw new IOException("Native contract trace cap reached");
            Files.write(trace, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND); traceBytes += bytes.length;
        }
        void fail(Throwable failure) {
            done = true;
            try { var row = new JsonObject(); row.addProperty("type", "failure"); row.addProperty("phase", phase); row.addProperty("reason", failure.toString()); write(row); }
            catch (Exception logging) { failure.addSuppressed(logging); }
            try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
        }
        @Override public void close() throws IOException {
            if (closed) return; closed = true;
            try { if (colony != null) colony.close(); }
            finally { context.getWorld().getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(originalRandomTickSpeed, context.getWorld().getServer()); }
        }
    }
}
