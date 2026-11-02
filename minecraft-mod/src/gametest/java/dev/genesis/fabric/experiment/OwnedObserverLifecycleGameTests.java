package dev.genesis.fabric.experiment;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufHolder;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.entity.Entity;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.NetworkSide;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ConnectedClientData;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.server.world.ServerWorld;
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
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;

/** Owned, drained observer connection. Native eligibility only; no crop or real-client lifecycle claim. */
public final class OwnedObserverLifecycleGameTests implements FabricGameTest {
    private static final long INTERVAL_NS = 50_000_000L, WALL_NS = 60_000_000_000L;
    private static final int MAX_TICKS = 1200, TARGET_READY_SAMPLES = 1000;
    private static final long HEAP_LIMIT = 1024L * 1024 * 1024;

    @GameTest(templateName = EMPTY_STRUCTURE, batchId = "genesis_owned_observer_lifecycle", tickLimit = 1220)
    public void ownedObserverStaysEligibleWithReleasedOutboundTraffic(TestContext context) throws IOException {
        var fixture = new Fixture(context);
        context.runAtEveryTick(() -> {
            if (fixture.done) return;
            try { fixture.pump(); }
            catch (Exception failure) { fixture.fail(failure); throw new RuntimeException(failure); }
            catch (Error failure) { fixture.fail(failure); throw failure; }
        });
        context.runAtTick(1210, () -> {
            if (fixture.done) return;
            var failure = new IllegalStateException("Owned observer exceeded measured-tick limit");
            fixture.fail(failure); throw failure;
        });
    }

    /** Owns exactly the outbound reference handed to write; never forwards or retains the message. */
    private static final class OutboundSink extends ChannelOutboundHandlerAdapter {
        static final long MESSAGE_LIMIT = 65_536, REFERENCE_BYTE_LIMIT = 16L * 1024 * 1024;
        final long messageLimit, referenceByteLimit;
        long messages, referenceMessages, referenceBytes, completedPromises, voidPromises;
        final Map<String, Long> firstTypes = new TreeMap<>();
        long otherTypes;
        String violation = "";

        OutboundSink() { this(MESSAGE_LIMIT, REFERENCE_BYTE_LIMIT); }
        OutboundSink(long messageLimit, long referenceByteLimit) {
            require(messageLimit >= 1 && messageLimit <= MESSAGE_LIMIT && referenceByteLimit >= 1 && referenceByteLimit <= REFERENCE_BYTE_LIMIT,
                    "Sink budgets can only be bounded downward for pure ownership probes");
            this.messageLimit = messageLimit; this.referenceByteLimit = referenceByteLimit;
        }

        @Override public synchronized void write(ChannelHandlerContext context, Object message, ChannelPromise promise) {
            messages = Math.min(messageLimit + 1, messages + 1);
            if (messages > messageLimit) problem("outbound message budget exceeded");
            String type = message.getClass().getName();
            if (firstTypes.containsKey(type) || firstTypes.size() < 16)
                firstTypes.merge(type, 1L, (a, b) -> Math.min(MESSAGE_LIMIT + 1, a + b));
            else otherTypes = Math.min(MESSAGE_LIMIT + 1, otherTypes + 1);
            Throwable failure = null;
            try {
                if (message instanceof ReferenceCounted) referenceMessages = Math.min(MESSAGE_LIMIT + 1, referenceMessages + 1);
                long bytes = message instanceof ByteBuf buffer ? buffer.readableBytes()
                        : message instanceof ByteBufHolder holder ? holder.content().readableBytes() : 0;
                referenceBytes = Math.min(referenceByteLimit + 1, referenceBytes + bytes);
                if (referenceBytes > referenceByteLimit) problem("reference-counted outbound byte budget exceeded");
            } catch (Throwable error) { failure = error; problem("outbound accounting failed: " + error.getClass().getSimpleName()); }
            try { ReferenceCountUtil.release(message); }
            catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); problem("outbound release failed"); }
            if (failure == null && !violation.isEmpty()) failure = new IllegalStateException(violation);
            if (failure != null) {
                context.close(); promise.tryFailure(failure); return;
            }
            boolean completed = promise.trySuccess();
            if (promise.isVoid()) voidPromises = Math.min(MESSAGE_LIMIT + 1, voidPromises + 1);
            else if (completed && promise.isSuccess()) completedPromises = Math.min(MESSAGE_LIMIT + 1, completedPromises + 1);
            else problem("outbound promise did not complete successfully exactly once");
        }
        private void problem(String message) { if (violation.isEmpty()) violation = message; }
        synchronized void check() { require(violation.isEmpty(), violation); }
        synchronized JsonObject metrics() {
            var result = new JsonObject(); result.addProperty("messages", messages);
            result.addProperty("messageLimit", messageLimit); result.addProperty("referenceByteLimit", referenceByteLimit);
            result.addProperty("referenceCountedMessages", referenceMessages); result.addProperty("referenceCountedReadableBytes", referenceBytes);
            result.addProperty("completedNonvoidPromises", completedPromises); result.addProperty("voidPromises", voidPromises);
            result.addProperty("otherMessageTypes", otherTypes); result.addProperty("violation", violation);
            var types = new JsonObject(); firstTypes.forEach(types::addProperty); result.add("first16MessageTypes", types);
            return result;
        }
    }

    /** Same public constructor and creative/non-spectator predicates as Minecraft's native test helper. */
    private static final class ObserverPlayer extends ServerPlayerEntity {
        ObserverPlayer(MinecraftServer server, ServerWorld world, GameProfile profile, SyncedClientOptions options) {
            super(server, world, profile, options);
        }
        @Override public boolean isSpectator() { return false; }
        @Override public boolean isCreative() { return true; }
    }

    private static void verifyReferenceOwnership() {
        var sink = new OutboundSink(); var channel = new EmbeddedChannel(sink);
        ByteBuf buffer = Unpooled.buffer(8, 8).writeLong(23);
        try {
            ChannelPromise promise = channel.newPromise(); channel.writeAndFlush(buffer, promise);
            sink.check(); require(promise.isSuccess(), "Sink probe promise incomplete");
            require(buffer.refCnt() == 0, "Sink did not release its one owned ByteBuf reference");
            require(channel.outboundMessages().isEmpty(), "Sink forwarded a message into EmbeddedChannel retention");
            require(sink.messages == 1 && sink.referenceMessages == 1 && sink.referenceBytes == 8 && sink.completedPromises == 1,
                    "Sink ownership counters differ");
        } finally {
            channel.finishAndReleaseAll();
            if (buffer.refCnt() > 0) ReferenceCountUtil.safeRelease(buffer);
        }
    }

    private static void verifyLimitRefusal() {
        var sink = new OutboundSink(1, 7); var channel = new EmbeddedChannel(sink);
        ByteBuf buffer = Unpooled.buffer(8, 8).writeLong(23);
        try {
            ChannelPromise promise = channel.newPromise(); channel.writeAndFlush(buffer, promise);
            require(promise.isDone() && !promise.isSuccess() && promise.cause() != null, "Over-budget promise was not failed immediately");
            require(buffer.refCnt() == 0 && !channel.isOpen(), "Over-budget buffer or channel was not released/closed");
            require(channel.outboundMessages().isEmpty() && !sink.violation.isEmpty() && sink.completedPromises == 0,
                    "Over-budget write retained data or recorded successful completion");
        } finally {
            channel.finishAndReleaseAll();
            if (buffer.refCnt() > 0) ReferenceCountUtil.safeRelease(buffer);
        }
    }

    private static final class Fixture {
        final TestContext context;
        final BlockPos anchor;
        final ChunkPos chunk;
        final Path directory, trace;
        final int originalRule, originalView, originalSimulation;
        final boolean originalForced;
        final long started = System.nanoTime();
        final long heapBudget = Math.min(HEAP_LIMIT, Runtime.getRuntime().maxMemory());
        final OutboundSink sink = new OutboundSink();
        ObserverPlayer observer;
        ClientConnection connection;
        EmbeddedChannel channel;
        boolean done, cleaned, ownershipProbe, limitRefusalProbe, observerAdded, observerRemoved, channelClosed, queuesReleased;
        int phase, phaseTicks, ticks, absentBefore, readySamples, absentAfter, traceBytes, maximumOutboundQueue;
        long lastPump, minimumInterval = Long.MAX_VALUE, previousWorldTime = Long.MIN_VALUE, firstWorldTime;
        long observerStarted, connectedNanos, heapFirst, maximumHeap;

        Fixture(TestContext context) throws IOException {
            this.context = context; var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            anchor = context.getAbsolutePos(new BlockPos(1, 2, 1)); chunk = new ChunkPos(anchor);
            originalRule = world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED);
            originalView = manager.getViewDistance(); originalSimulation = manager.getSimulationDistance();
            originalForced = world.getForcedChunks().contains(chunk.toLong());
            directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-owned-observer-lifecycle").resolve(UUID.randomUUID().toString());
            Files.createDirectories(directory); trace = directory.resolve("owned-observer.ndjson");
            try {
                require(Runtime.getRuntime().maxMemory() <= HEAP_LIMIT && Runtime.getRuntime().availableProcessors() <= 2,
                        "Bound lifecycle JVM to 1 GiB heap and 2 active processors");
                require(manager.getPlayerList().isEmpty() && world.getPlayers().isEmpty(), "Disposable world must start without players");
                require(world.getServer().getNetworkIo().getConnections().isEmpty(), "No real server connections allowed in this fixture");
                verifyReferenceOwnership(); ownershipProbe = true;
                verifyLimitRefusal(); limitRefusalProbe = true;
                manager.setViewDistance(2); manager.setSimulationDistance(2);
                world.getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(3, world.getServer());
                world.setChunkForced(chunk.x, chunk.z, true);
                heapFirst = heap(); maximumHeap = heapFirst;
                var header = new JsonObject(); header.addProperty("type", "scope"); header.addProperty("contract", "owned-observer-lifecycle-v1");
                header.addProperty("scope", "owned-drained-connection-and-native-eligibility-only");
                header.addProperty("ordinaryGrowthObserved", false); header.addProperty("realNetworkListenerTicks", false);
                header.addProperty("maxFixtureWallSeconds", 60); header.addProperty("maxMeasuredTicks", MAX_TICKS);
                header.addProperty("targetEligibleSamples", TARGET_READY_SAMPLES); header.addProperty("minimumCallbackIntervalNanos", INTERVAL_NS);
                header.addProperty("heapMaximumBytes", heapBudget); header.addProperty("heapStopAtBytes", heapBudget * 9 / 10);
                header.addProperty("explicitHarnessBlockOrInventoryWrites", 0); header.addProperty("manualGrowthCalls", 0);
                write(header); check();
            } catch (IOException | RuntimeException | Error failure) { fail(failure); throw failure; }
        }

        void pump() throws Exception {
            check(); pace(); var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            long now = world.getTime();
            if (previousWorldTime == Long.MIN_VALUE) firstWorldTime = now;
            else require(now == previousWorldTime + 1, "Exactly one native world tick per callback required");
            previousWorldTime = now; require(++ticks <= MAX_TICKS, "Lifecycle measured-tick budget exceeded"); phaseTicks++;
            require(world.getForcedChunks().contains(chunk.toLong()), "Fixture chunk lost its force-load ticket");
            require(world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED) == 3, "Random tick setting changed");
            require(world.getServer().getNetworkIo().getConnections().isEmpty(), "Unexpected real network/listener registration");
            var nativePlayers = world.getChunkManager().chunkLoadingManager.getPlayersWatchingChunk(chunk);
            boolean eligible = world.getTickManager().shouldTick() && world.shouldTick(chunk)
                    && world.shouldTickBlocksInChunk(chunk.toLong()) && !nativePlayers.isEmpty();
            if (channel != null) {
                int queued = channel.outboundMessages().size(); maximumOutboundQueue = Math.max(maximumOutboundQueue, queued);
                require(queued == 0 && channel.inboundMessages().isEmpty(), "Owned channel retained unconsumed messages");
            }
            if (ticks % 20 == 0 || phaseTicks == 1 || (phase != 1 && phaseTicks == 5)) {
                var row = new JsonObject(); row.addProperty("type", "sample"); row.addProperty("tick", ticks); row.addProperty("worldTime", now);
                row.addProperty("phase", phase); row.addProperty("eligible", eligible); row.addProperty("eligibleSamplesBeforeCurrent", readySamples);
                row.addProperty("wallMillis", (System.nanoTime() - started) / 1_000_000L); row.addProperty("nativeIoConnections", 0);
                row.addProperty("outboundQueue", channel == null ? 0 : channel.outboundMessages().size()); row.addProperty("sinkMessages", sink.messages);
                row.addProperty("heapUsedBytes", heap()); write(row);
            }
            if (phase == 0) {
                require(manager.getPlayerList().isEmpty() && world.getPlayers().isEmpty() && !eligible && nativePlayers.isEmpty(),
                        "Forced chunk alone was falsely eligible"); absentBefore++;
                if (phaseTicks == 5) { addObserver(); phase = 1; phaseTicks = 0; }
            } else if (phase == 1) {
                require(manager.getPlayerList().size() == 1 && manager.getPlayerList().contains(observer)
                        && world.getPlayers().size() == 1 && world.getPlayers().contains(observer), "Owned observer registration changed");
                require(!observer.isRemoved() && !observer.isSpectator() && observer.isCreative() && connection.isOpen() && channel.isActive(),
                        "Owned observer or connection closed before the bounded observation ended");
                if (eligible) { require(nativePlayers.contains(observer), "Different observer activated eligibility"); readySamples++; }
                else require(readySamples == 0 && phaseTicks <= 100, "Observer never became eligible or lost established eligibility");
                if (readySamples == TARGET_READY_SAMPLES) {
                    connectedNanos = System.nanoTime() - observerStarted;
                    require(connectedNanos >= 49_900_000_000L, "Lifecycle did not cover the declared connected wall interval");
                    removeObserver(); phase = 2; phaseTicks = 0;
                }
            } else {
                require(manager.getPlayerList().isEmpty() && world.getPlayers().isEmpty() && nativePlayers.isEmpty() && !eligible,
                        "Owned observer removal left a registration or native eligibility"); absentAfter++;
                if (phaseTicks == 5) { complete(); return; }
            }
            check();
        }

        void addObserver() throws Exception {
            check(); var world = context.getWorld(); var server = world.getServer();
            var profile = new GameProfile(UUID.randomUUID(), "genesis-observer");
            var data = ConnectedClientData.createDefault(profile, false);
            observer = new ObserverPlayer(server, world, profile, data.syncedOptions());
            connection = new ClientConnection(NetworkSide.SERVERBOUND);
            // Store ownership before registration invokes any handler callbacks.
            channel = new EmbeddedChannel(false, false, sink, connection); channel.register();
            server.getPlayerManager().onPlayerConnect(connection, observer, data);
            observerAdded = true; observer.setNoGravity(true);
            observer.setPosition(anchor.getX() + 0.5, anchor.getY(), anchor.getZ() + 0.5);
            world.getChunkManager().updatePosition(observer); observerStarted = System.nanoTime(); check();
        }

        void removeObserver() {
            var world = context.getWorld(); var manager = world.getServer().getPlayerManager(); Throwable failure = null;
            try { if (observer != null && observer.networkHandler != null && connection != null && connection.isOpen())
                observer.networkHandler.disconnect(Text.literal("Genesis owned observer lifecycle complete")); }
            catch (Throwable error) { failure = error; }
            try { if (connection != null) { if (connection.isOpen()) connection.disconnect(Text.literal("Genesis owned observer cleanup")); connection.handleDisconnection(); } }
            catch (Throwable error) { failure = append(failure, error); }
            try { if (observer != null) {
                if (manager.getPlayerList().contains(observer)) manager.remove(observer);
                if (world.getPlayers().contains(observer)) world.removePlayer(observer, Entity.RemovalReason.UNLOADED_WITH_PLAYER);
                if (!observer.isRemoved() && !manager.getPlayerList().contains(observer) && !world.getPlayers().contains(observer)) observer.discard();
                observerRemoved = !manager.getPlayerList().contains(observer) && !world.getPlayers().contains(observer) && observer.isRemoved();
            } } catch (Throwable error) { failure = append(failure, error); }
            try { if (channel != null) {
                boolean unread = channel.finishAndReleaseAll(); queuesReleased = channel.inboundMessages().isEmpty() && channel.outboundMessages().isEmpty();
                channelClosed = !channel.isOpen() && !channel.isActive() && (connection == null || !connection.isOpen());
                require(!unread, "Cleanup found unread messages despite the sink");
            } } catch (Throwable error) { failure = append(failure, error); }
            if (observer != null && !observerRemoved) failure = append(failure, new IllegalStateException("Observer cleanup incomplete"));
            if (channel != null && (!queuesReleased || !channelClosed)) failure = append(failure, new IllegalStateException("Owned channel cleanup incomplete"));
            if (failure != null) throw new IllegalStateException("Owned observer cleanup failed", failure);
        }

        void pace() {
            if (lastPump != 0) for (long remaining; (remaining = INTERVAL_NS - (System.nanoTime() - lastPump)) > 0;) {
                check(); require(!Thread.currentThread().isInterrupted(), "Lifecycle interrupted"); LockSupport.parkNanos(Math.min(remaining, 5_000_000L));
            }
            long now = System.nanoTime(); if (lastPump != 0) minimumInterval = Math.min(minimumInterval, now - lastPump); lastPump = now;
        }
        void check() {
            require(System.nanoTime() - started <= WALL_NS, "Lifecycle exceeded 60 fixture wall seconds"); sink.check();
            maximumHeap = Math.max(maximumHeap, heap()); require(maximumHeap <= heapBudget * 9 / 10, "Lifecycle heap use exceeded 90 percent of its actual bounded heap");
        }
        long heap() { return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory(); }

        void complete() throws IOException {
            require(absentBefore == 5 && readySamples == TARGET_READY_SAMPLES && absentAfter == 5, "Incomplete lifecycle phases");
            require(minimumInterval >= INTERVAL_NS && previousWorldTime - firstWorldTime == ticks - 1, "Pacing/time accounting differs");
            require(sink.messages > 0 && sink.messages == sink.completedPromises + sink.voidPromises, "No successful outbound ownership/promise evidence");
            Throwable failure = cleanup(); if (failure != null) throw new IllegalStateException("Lifecycle restoration failed", failure); check();
            var tail = summary("CHECKS_COMPLETED", null); tail.addProperty("type", "contract-complete"); write(tail);
            var result = summary("CHECKS_COMPLETED", null); result.addProperty("traceFile", trace.getFileName().toString());
            result.addProperty("traceBytes", Files.size(trace)); result.addProperty("traceSha256", sha256(Files.readAllBytes(trace)));
            byte[] bytes = result.toString().getBytes(StandardCharsets.UTF_8); require(bytes.length <= 8192, "Lifecycle verification exceeded 8 KiB");
            Files.write(directory.resolve("verification.json"), bytes, StandardOpenOption.CREATE_NEW); done = true; context.complete();
        }
        Throwable cleanup() {
            if (cleaned) return null; cleaned = true; Throwable failure = null;
            try { removeObserver(); } catch (Throwable error) { failure = error; }
            var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            try { world.getGameRules().get(GameRules.RANDOM_TICK_SPEED).set(originalRule, world.getServer()); } catch (Throwable error) { failure = append(failure, error); }
            try { world.setChunkForced(chunk.x, chunk.z, originalForced); } catch (Throwable error) { failure = append(failure, error); }
            try { manager.setViewDistance(originalView); manager.setSimulationDistance(originalSimulation); } catch (Throwable error) { failure = append(failure, error); }
            try { require(restored(), "Owned fixture settings not restored"); } catch (Throwable error) { failure = append(failure, error); }
            return failure;
        }
        boolean restored() {
            var world = context.getWorld(); var manager = world.getServer().getPlayerManager();
            return world.getGameRules().getInt(GameRules.RANDOM_TICK_SPEED) == originalRule && world.getForcedChunks().contains(chunk.toLong()) == originalForced
                    && manager.getViewDistance() == originalView && manager.getSimulationDistance() == originalSimulation;
        }
        JsonObject summary(String status, Throwable failure) {
            var result = new JsonObject(); result.addProperty("format", "owned-observer-lifecycle-v1"); result.addProperty("status", status);
            result.addProperty("wallMillis", (System.nanoTime() - started) / 1_000_000L); result.addProperty("measuredTicks", ticks);
            result.addProperty("minimumIntervalNanos", minimumInterval == Long.MAX_VALUE ? 0 : minimumInterval); result.addProperty("connectedWallMillis", connectedNanos / 1_000_000L);
            result.addProperty("forcedOnlyIneligibleSamples", absentBefore); result.addProperty("eligibleObserverSamples", readySamples); result.addProperty("removedIneligibleSamples", absentAfter);
            result.addProperty("referenceOwnershipProbePassed", ownershipProbe); result.addProperty("observerAdded", observerAdded); result.addProperty("observerRemoved", observerRemoved);
            result.addProperty("referenceLimitRefusalProbePassed", limitRefusalProbe);
            result.addProperty("channelClosed", channelClosed); result.addProperty("finishAndReleaseAllCompleted", queuesReleased); result.addProperty("maximumObservedOutboundQueue", maximumOutboundQueue);
            result.addProperty("settingsRestored", restored()); result.addProperty("originalRandomTickSpeed", originalRule);
            result.addProperty("randomTickSpeedAfter", context.getWorld().getGameRules().getInt(GameRules.RANDOM_TICK_SPEED));
            result.addProperty("heapUsedAtStart", heapFirst); result.addProperty("maximumObservedHeapUsed", maximumHeap); result.add("outboundSink", sink.metrics());
            result.addProperty("heapMaximumBytes", heapBudget); result.addProperty("heapStopAtBytes", heapBudget * 9 / 10);
            result.addProperty("realNetworkListenerTicks", false); result.addProperty("keepAliveProtocolTested", false);
            result.addProperty("ordinaryGrowthObserved", false); result.addProperty("realClientExperienceTested", false); result.addProperty("longSoakAuthorized", false);
            result.addProperty("manualGrowthCalls", 0); result.addProperty("explicitHarnessBlockOrInventoryWrites", 0);
            if (failure != null) result.addProperty("error", failure.toString()); return result;
        }
        void fail(Throwable failure) {
            done = true; Throwable cleanupFailure = cleanup(); if (cleanupFailure != null && cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            try { var result = summary("FAILED", failure); result.addProperty("type", "failure"); write(result);
                Files.writeString(directory.resolve("failure.json"), result.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            } catch (IOException | RuntimeException error) { failure.addSuppressed(error); }
        }
        void write(JsonObject value) throws IOException {
            byte[] bytes = (value + "\n").getBytes(StandardCharsets.UTF_8); require(traceBytes + bytes.length <= 131072, "Lifecycle trace exceeded 128 KiB");
            Files.write(trace, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND); traceBytes += bytes.length;
        }
    }
    private static Throwable append(Throwable first, Throwable next) { if (first == null) return next; first.addSuppressed(next); return first; }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
    private static String sha256(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
