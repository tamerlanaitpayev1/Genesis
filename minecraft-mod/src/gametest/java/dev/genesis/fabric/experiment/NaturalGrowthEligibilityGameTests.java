package dev.genesis.fabric.experiment;

import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.GameRules;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

/** Native eligibility/lifecycle probe only: no growth, colony, action selection or learning claim. */
public final class NaturalGrowthEligibilityGameTests implements FabricGameTest {
    private static final int MAX_MEASURED_TICKS = 100;
    private static final long MIN_INTERVAL_NANOS = 50_000_000L;
    private static final long MAX_WALL_NANOS = 30_000_000_000L;

    @GameTest(templateName = EMPTY_STRUCTURE, batchId = "genesis_natural_growth_eligibility", tickLimit = 120)
    public void forcedChunkNeedsRegisteredNativePlayerAndReturnsToIneligible(TestContext context) throws IOException {
        var fixture = new Fixture(context);
        context.runAtEveryTick(() -> {
            if (fixture.done) return;
            try { fixture.pump(); }
            catch (Exception failure) { fixture.fail(failure); throw new RuntimeException(failure); }
            catch (Error failure) { fixture.fail(failure); throw failure; }
        });
        context.runAtTick(110, () -> {
            if (fixture.done) return;
            var failure = new IllegalStateException("Eligibility probe exceeded its measured-tick bound");
            fixture.fail(failure); throw failure;
        });
    }

    private static final class Fixture {
        final TestContext context;
        final BlockPos anchor;
        final ChunkPos chunk;
        final Path directory, trace;
        final int originalRandomTickSpeed, originalViewDistance, originalSimulationDistance;
        final boolean originallyForced;
        final long startedNanos = System.nanoTime();
        ServerPlayerEntity mock;
        boolean done, cleaned, mockAdded, mockRemoved, connectionClosed;
        int phase, measuredTicks, phaseTicks, forcedOnlySamples, readySamples, removedSamples, nativeGateSamples, traceBytes;
        long previousWorldTime = Long.MIN_VALUE, firstWorldTime, lastPumpNanos;
        long minimumMeasuredIntervalNanos = Long.MAX_VALUE;

        Fixture(TestContext context) throws IOException {
            this.context = context;
            var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            anchor = context.getAbsolutePos(new BlockPos(1, 2, 1)); chunk = new ChunkPos(anchor);
            originalRandomTickSpeed = world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED);
            originalViewDistance = manager.getViewDistance(); originalSimulationDistance = manager.getSimulationDistance();
            originallyForced = world.getForcedChunks().contains(chunk.toLong());
            directory = world.getServer().getSavePath(WorldSavePath.ROOT)
                    .resolve("genesis-natural-growth-eligibility").resolve(UUID.randomUUID().toString());
            Files.createDirectories(directory); trace = directory.resolve("native-eligibility.ndjson");
            try {
                require(manager.getPlayerList().isEmpty() && world.getPlayers().isEmpty(), "Disposable test must start without players");
                manager.setViewDistance(2); manager.setSimulationDistance(2);
                world.getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(3, world.getServer());
                world.setChunkForced(chunk.x, chunk.z, true);
                var header = new JsonObject(); header.addProperty("type", "scope");
                header.addProperty("contract", "genesis-native-growth-eligibility-v1");
                header.addProperty("scope", "native-player-ticket-predicate-and-short-lifecycle-only");
                header.addProperty("ordinaryGrowthObserved", false);
                header.addProperty("manualGrowthCalls", 0); header.addProperty("explicitHarnessBlockOrInventoryWrites", 0);
                header.addProperty("pacing", "at-most-20-measured-world-ticks-per-second-no-catch-up");
                header.addProperty("maxMeasuredTicks", MAX_MEASURED_TICKS); header.addProperty("maxFixtureWallSeconds", 30);
                header.addProperty("originalRandomTickSpeed", originalRandomTickSpeed);
                header.addProperty("originallyForced", originallyForced);
                header.addProperty("nativeGate", "ServerChunkLoadingManager.getPlayersWatchingChunk(ChunkPos):nonempty");
                write(header); checkWall();
            } catch (IOException | RuntimeException | Error failure) { fail(failure); throw failure; }
        }

        void pump() throws IOException {
            checkWall(); pace();
            var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            long now = world.getTime();
            if (previousWorldTime == Long.MIN_VALUE) firstWorldTime = now;
            else require(now == previousWorldTime + 1, "Expected exactly one native world tick between callbacks");
            previousWorldTime = now;
            require(++measuredTicks <= MAX_MEASURED_TICKS, "Measured world-tick budget exceeded");
            phaseTicks++;
            require(world.getForcedChunks().contains(chunk.toLong()), "Fixture chunk lost its force-load ticket");
            require(world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED) == 3, "Default random tick rate changed");
            // This public native method uses the same ticket and canTickChunk predicates as package-private shouldTick.
            // It does not call tickChunk, sample random positions, or invoke any block's growth method.
            var watching = world.getChunkManager().chunkLoadingManager.getPlayersWatchingChunk(chunk);
            nativeGateSamples++;
            boolean worldTicking = world.getTickManager().shouldTick();
            boolean entityGate = world.shouldTick(chunk);
            boolean blockGate = world.shouldTickBlocksInChunk(chunk.toLong());
            boolean ready = worldTicking && entityGate && blockGate && !watching.isEmpty();
            var row = new JsonObject(); row.addProperty("type", "sample"); row.addProperty("phase", phase);
            row.addProperty("measuredTick", measuredTicks); row.addProperty("worldTime", now);
            row.addProperty("elapsedNanos", System.nanoTime() - startedNanos);
            row.addProperty("nativeMatchingPlayers", watching.size());
            row.addProperty("registeredPlayers", manager.getPlayerList().size()); row.addProperty("worldPlayers", world.getPlayers().size());
            row.addProperty("worldTicking", worldTicking); row.addProperty("entityGate", entityGate);
            row.addProperty("blockGate", blockGate); row.addProperty("allNativeEligibilityGates", ready);
            write(row);
            if (phase == 0) {
                require(manager.getPlayerList().isEmpty() && world.getPlayers().isEmpty(), "Unexpected initial player");
                require(watching.isEmpty() && !ready, "Forced chunk alone was falsely treated as random-tick eligible");
                forcedOnlySamples++;
                if (phaseTicks == 5) { addPlayer(); phase = 1; phaseTicks = 0; }
            } else if (phase == 1) {
                require(mock != null && manager.getPlayerList().contains(mock) && world.getPlayers().contains(mock), "Native mock player disappeared");
                require(!mock.isSpectator() && mock.isCreative() && !mock.isRemoved(), "Mock is not a live creative observer");
                require(mock.networkHandler.isConnectionOpen(), "Native mock connection closed during the short probe");
                if (ready) { require(watching.contains(mock), "Eligible player is not our registered mock"); readySamples++; }
                else require(readySamples == 0, "Native eligibility was lost while observer remained present");
                if (readySamples == 10) { removePlayer(); phase = 2; phaseTicks = 0; }
                else require(phaseTicks < 60, "Native player never activated all chunk eligibility gates");
            } else {
                require(manager.getPlayerList().isEmpty() && world.getPlayers().isEmpty(), "Mock removal left a registered player");
                require(watching.isEmpty() && !ready, "Native eligibility persisted after observer removal");
                removedSamples++;
                if (phaseTicks == 5) { complete(); return; }
            }
            checkWall();
        }

        void addPlayer() {
            checkWall(); var world = context.getWorld();
            mock = context.createMockCreativeServerPlayerInWorld(); mockAdded = true;
            mock.setNoGravity(true);
            mock.setPosition(anchor.getX() + 0.5, anchor.getY(), anchor.getZ() + 0.5);
            // Normal observer movement/ticket bookkeeping; no block ticking or growth is performed here.
            world.getChunkManager().updatePosition(mock);
            checkWall();
        }

        void removePlayer() {
            if (mock == null) return;
            var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            try {
                if (mock.networkHandler.isConnectionOpen())
                    mock.networkHandler.disconnect(Text.literal("Genesis short eligibility probe finished"));
            } finally {
                if (manager.getPlayerList().contains(mock)) manager.remove(mock);
            }
            connectionClosed = !mock.networkHandler.isConnectionOpen();
            mockRemoved = !manager.getPlayerList().contains(mock) && !world.getPlayers().contains(mock) && mock.isRemoved();
            require(connectionClosed && mockRemoved, "Native mock connection/player cleanup incomplete");
        }

        void pace() {
            if (lastPumpNanos != 0) {
                long remaining;
                while ((remaining = MIN_INTERVAL_NANOS - (System.nanoTime() - lastPumpNanos)) > 0) {
                    checkWall(); require(!Thread.currentThread().isInterrupted(), "Eligibility probe interrupted");
                    LockSupport.parkNanos(Math.min(remaining, 5_000_000L));
                }
            }
            long now = System.nanoTime();
            if (lastPumpNanos != 0) minimumMeasuredIntervalNanos = Math.min(minimumMeasuredIntervalNanos, now - lastPumpNanos);
            lastPumpNanos = now; checkWall();
        }

        void checkWall() { require(System.nanoTime() - startedNanos <= MAX_WALL_NANOS, "Eligibility fixture exceeded 30 wall seconds"); }

        void complete() throws IOException {
            require(forcedOnlySamples == 5 && readySamples == 10 && removedSamples == 5, "Incomplete native eligibility phases");
            require(minimumMeasuredIntervalNanos >= MIN_INTERVAL_NANOS, "Measured callbacks ran faster than 20 TPS");
            require(previousWorldTime - firstWorldTime == measuredTicks - 1, "Measured world-time accounting differs");
            Throwable cleanupFailure = cleanup();
            if (cleanupFailure != null) throw new IllegalStateException("Native probe cleanup failed", cleanupFailure);
            checkWall();
            var tail = summary("CHECKS_COMPLETED", null); tail.addProperty("type", "contract-complete"); write(tail);
            var verification = summary("CHECKS_COMPLETED", null);
            verification.addProperty("traceFile", trace.getFileName().toString());
            verification.addProperty("traceBytes", Files.size(trace)); verification.addProperty("traceSha256", sha256(Files.readAllBytes(trace)));
            byte[] bytes = verification.toString().getBytes(StandardCharsets.UTF_8);
            require(bytes.length <= 8192, "Verification size bound exceeded");
            Files.write(directory.resolve("verification.json"), bytes, StandardOpenOption.CREATE_NEW);
            done = true; context.complete();
        }

        Throwable cleanup() {
            if (cleaned) return null;
            cleaned = true; Throwable failure = null;
            try { removePlayer(); } catch (Throwable problem) { failure = problem; }
            var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            try { world.getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(originalRandomTickSpeed, world.getServer()); }
            catch (Throwable problem) { failure = append(failure, problem); }
            try { world.setChunkForced(chunk.x, chunk.z, originallyForced); }
            catch (Throwable problem) { failure = append(failure, problem); }
            try { manager.setViewDistance(originalViewDistance); manager.setSimulationDistance(originalSimulationDistance); }
            catch (Throwable problem) { failure = append(failure, problem); }
            try { require(restored(), "Native fixture settings were not fully restored"); }
            catch (Throwable problem) { failure = append(failure, problem); }
            return failure;
        }

        boolean restored() {
            var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            return world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED) == originalRandomTickSpeed
                    && world.getForcedChunks().contains(chunk.toLong()) == originallyForced
                    && manager.getViewDistance() == originalViewDistance && manager.getSimulationDistance() == originalSimulationDistance;
        }

        JsonObject summary(String status, Throwable failure) {
            var result = new JsonObject(); result.addProperty("format", "genesis-native-growth-eligibility-v1");
            result.addProperty("status", status); result.addProperty("measuredTicks", measuredTicks);
            result.addProperty("wallMillis", (System.nanoTime() - startedNanos) / 1_000_000L);
            result.addProperty("minimumMeasuredIntervalNanos", minimumMeasuredIntervalNanos == Long.MAX_VALUE ? 0 : minimumMeasuredIntervalNanos);
            result.addProperty("forcedOnlyIneligibleSamples", forcedOnlySamples); result.addProperty("registeredPlayerEligibleSamples", readySamples);
            result.addProperty("removedPlayerIneligibleSamples", removedSamples); result.addProperty("mockAdded", mockAdded);
            result.addProperty("mockRemoved", mockRemoved); result.addProperty("mockConnectionClosed", connectionClosed);
            result.addProperty("settingsRestored", restored()); result.addProperty("originalRandomTickSpeed", originalRandomTickSpeed);
            result.addProperty("randomTickSpeedAfter", context.getWorld().getGameRules().getInt(GameRules.RANDOM_TICK_SPEED));
            result.addProperty("nativeEligibilityPredicateObserved", nativeGateSamples > 0);
            result.addProperty("nativeEligibilityPredicateSamples", nativeGateSamples);
            result.addProperty("nativeRandomTickDispatchObserved", false);
            result.addProperty("ordinaryGrowthObserved", false); result.addProperty("learnedAutonomyClaim", false);
            result.addProperty("longConnectionLifecycleProven", false); result.addProperty("manualGrowthCalls", 0);
            result.addProperty("explicitHarnessBlockOrInventoryWrites", 0);
            if (failure != null) result.addProperty("error", failure.toString());
            return result;
        }

        void fail(Throwable failure) {
            done = true;
            Throwable cleanupFailure = cleanup(); if (cleanupFailure != null && cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            try {
                var row = summary("FAILED", failure); row.addProperty("type", "failure"); write(row);
                Files.writeString(directory.resolve("failure.json"), row.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            } catch (IOException | RuntimeException writeFailure) { failure.addSuppressed(writeFailure); }
        }

        void write(JsonObject object) throws IOException {
            byte[] bytes = (object + "\n").getBytes(StandardCharsets.UTF_8);
            require(traceBytes + bytes.length <= 65536, "Eligibility trace exceeded 64 KiB");
            Files.write(trace, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND); traceBytes += bytes.length;
        }

        static Throwable append(Throwable first, Throwable next) { if (first == null) return next; first.addSuppressed(next); return first; }
        static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
        static String sha256(byte[] bytes) {
            try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
            catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        }
    }
}
