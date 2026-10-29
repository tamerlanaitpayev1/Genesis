package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentContainerAccess;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.fabric.live.LiveSettlement;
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
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Real sensing/executor regression, with explicit test intentions. Not a learned-policy success claim. */
public final class AgentContainerAccessGameTests implements FabricGameTest {
    private static final String ID = "resident-1", COAL = "minecraft:coal";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_container_access", tickLimit = 220)
    public void seenAccessMasksForeignBarrelWithoutRevealingStockAndRealDepositUsesOnlyManagedInventory(TestContext context) throws Exception {
        var fixture = new Fixture(context);
        boolean[] done = {false};
        int[] phase = {-1};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick();
                if (phase[0] == -1) {
                    // open() intentionally does not spawn entities in its constructor. Keep
                    // physiology paused while real loaded/entity-ticking chunks register the body.
                    fixture.materializationWaitTicks++;
                    var waitingState = fixture.colony.snapshot();
                    context.assertTrue(waitingState.get("paused").getAsBoolean()
                                    && waitingState.get("tick").getAsLong() == fixture.initialPausedTick,
                            "Fixture initialization advanced the paused resident before its body was ready");
                    var bodies = fixture.colony.residents();
                    if (bodies.isEmpty()) {
                        context.assertTrue(fixture.materializationWaitTicks < 40,
                                "Saved living resident did not materialize within 40 real world ticks");
                        return;
                    }
                    context.assertTrue(bodies.size() == 1 && bodies.getFirst().residentId().equals(ID)
                                    && bodies.getFirst().isAlive() && !bodies.getFirst().isRemoved(),
                            "Expected exactly the saved living resident, not an injected or duplicate fixture body");
                    bodies.getFirst().refreshPositionAndAngles(fixture.start.getX() + .5, fixture.start.getY(), fixture.start.getZ() + .5, 0, 0);
                    fixture.colony.setPaused(false);
                    phase[0] = 0;
                    return;
                }
                if (phase[0] == 0) {
                    checkObservationAndRejectForeign(context, fixture);
                    phase[0] = 1;
                    return;
                }
                if (phase[0] == 1) {
                    // The rejected request consumed its one-use lease. The prior probes also
                    // used four observations, so issue this fresh lease on the next world tick.
                    submitFreshManagedCandidate(context, fixture);
                    phase[0] = 2;
                    return;
                }
                var state = fixture.colony.snapshot();
                if (!person(state).get("task").getAsString().equals("IDLE")) return;
                context.assertTrue(fixture.managed().count(Items.COAL) == 1 && count(person(state), "cargo", COAL) == 0
                                && count(state, "initialItems", COAL) == 1 && count(state, "produced", COAL) == 0
                                && count(state, "consumed", COAL) == 0 && count(state, "crafted", COAL) == 0,
                        "Explicit managed deposit did not conserve the one fixture-supplied coal");
                context.assertTrue(fixture.foreignInventory().count(Items.COAL) == 0
                                && fixture.foreignInventory().count(Items.DIAMOND) == 23,
                        "Managed deposit touched the unavailable foreign inventory");
                context.assertTrue(person(state).get("agentSequence").getAsLong() == 1
                                && person(state).get("actionResult").getAsString().equals("COMPLETED"),
                        "Rejected foreign request consumed a sequence or managed transfer did not complete");
                context.assertTrue(!context.getWorld().isChunkLoaded(fixture.unloaded), "Observation or transfer loaded the remote chunk");
                var evidence = new JsonObject();
                evidence.addProperty("scope", "native-observe-candidate-mask-explicit-submit; no learned model trial");
                evidence.addProperty("suppliedCoal", 1);
                evidence.addProperty("materializationWaitTicks", fixture.materializationWaitTicks);
                evidence.addProperty("managedCoal", fixture.managed().count(Items.COAL));
                evidence.addProperty("foreignCoal", fixture.foreignInventory().count(Items.COAL));
                evidence.addProperty("remoteChunkLoaded", context.getWorld().isChunkLoaded(fixture.unloaded));
                evidence.add("finalSnapshot", state);
                Files.writeString(fixture.evidenceFile, evidence.toString());
                fixture.close(); done[0] = true; context.complete();
            } catch (Exception | Error failure) {
                done[0] = true; fixture.failed(failure);
                if (failure instanceof Error error) throw error;
                throw new RuntimeException(failure);
            }
        });
        context.runAtTick(210, () -> {
            if (done[0]) return;
            done[0] = true;
            var failure = new AssertionError("Native container-affordance transfer exceeded 210 ticks");
            fixture.failed(failure); throw failure;
        });
    }

    private static void checkObservationAndRejectForeign(TestContext context, Fixture fixture) throws IOException {
        context.assertTrue(!context.getWorld().isChunkLoaded(fixture.unloaded), "Remote fixture endpoint is already loaded");
        var first = fixture.observe(fixture.managed, fixture.foreign, fixture.hidden, fixture.unloaded);
        context.assertTrue(first.blocks().size() == 2, "Sensing exposed an occluded or unloaded barrel/cell: " + first.blocks());
        SeenBlock own = first.blocks().stream().filter(block -> block.position().equals(position(fixture.managed))).findFirst().orElseThrow();
        SeenBlock foreign = first.blocks().stream().filter(block -> block.position().equals(position(fixture.foreign))).findFirst().orElseThrow();
        context.assertTrue(AgentContainerAccess.AVAILABLE.equals(own.properties().get(AgentContainerAccess.PROPERTY))
                        && AgentContainerAccess.UNAVAILABLE.equals(foreign.properties().get(AgentContainerAccess.PROPERTY)),
                "LiveSettlement.observeAgent did not expose the actual managed-container access boundary");
        for (SeenBlock block : first.blocks()) {
            var nativeState = context.getWorld().getBlockState(new BlockPos(block.position().x(), block.position().y(), block.position().z()));
            context.assertTrue(block.properties().size() == nativeState.getEntries().size() + 1,
                    "Observation included fields beyond native properties and the access marker");
            nativeState.getEntries().forEach((property, value) -> context.assertTrue(value.toString().equals(block.properties().get(property.getName())),
                    "Access annotation changed native property " + property.getName()));
        }
        // Explicit foreign-fixture edit: the read-only view must not expose its item or count.
        fixture.foreignInventory().setStack(0, new ItemStack(Items.DIAMOND, 23));
        var second = fixture.observe(fixture.managed, fixture.foreign, fixture.hidden, fixture.unloaded);
        context.assertTrue(first.blocks().equals(second.blocks()), "A foreign inventory change leaked into sensed block properties");
        var noHome = fixture.observe(fixture.foreign);
        context.assertTrue(noHome.blocks().size() == 1 && noHome.blocks().getFirst().position().equals(position(fixture.foreign))
                        && CandidatePolicyV2.candidates(noHome).stream().noneMatch(AgentContainerAccessGameTests::inventoryUse),
                "Access decoration inserted an unobserved managed target or offered known unavailable inventory use");
        var issued = fixture.observe(fixture.foreign, fixture.managed);
        var choices = CandidatePolicyV2.candidates(issued);
        context.assertTrue(choices.stream().noneMatch(action -> inventoryUse(action) && position(fixture.foreign).equals(action.target())),
                "A known unavailable foreign barrel still has inventory candidates");
        for (Kind kind : List.of(Kind.EAT, Kind.WITHDRAW, Kind.DEPOSIT))
            context.assertTrue(choices.stream().anyMatch(action -> action.kind() == kind && position(fixture.managed).equals(action.target())),
                    "Access mask lost an eligible managed " + kind + " candidate");
        context.assertTrue(CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]).decide(issued).intent().kind() == Kind.WAIT,
                "The affordance mask injected a deposit priority into the all-zero policy");
        var before = fixture.colony.snapshot();
        var rejected = fixture.colony.submitAgent(ID, new Intent(issued.token(), issued.nextSequence(), Kind.DEPOSIT, position(fixture.foreign)));
        context.assertTrue(!rejected.accepted() && rejected.reason().equals("UNSUPPORTED_CONTAINER") && before.equals(fixture.colony.snapshot()),
                "Executor no longer rejects the unavailable container without mutation: " + rejected);
        fixture.rejectedLease = issued.token();
        context.assertTrue(!context.getWorld().isChunkLoaded(fixture.unloaded), "Read-only sensing loaded a remote chunk");
    }

    private static void submitFreshManagedCandidate(TestContext context, Fixture fixture) throws IOException {
        var managedView = fixture.observe(fixture.foreign, fixture.managed);
        context.assertTrue(!managedView.token().equals(fixture.rejectedLease) && managedView.nextSequence() == 1,
                "Managed submission needs a fresh lease with unchanged accepted sequence after foreign rejection");
        var deposit = CandidatePolicyV2.candidates(managedView).stream()
                .filter(action -> action.kind() == Kind.DEPOSIT && position(fixture.managed).equals(action.target())).findFirst().orElseThrow();
        // No subsequent observation may supersede managedView before this submission.
        var accepted = fixture.colony.submitAgent(ID, deposit);
        context.assertTrue(accepted.accepted() && accepted.sequence() == 1, "Managed candidate was rejected: " + accepted);
        context.assertTrue(!context.getWorld().isChunkLoaded(fixture.unloaded), "Read-only sensing loaded a remote chunk");
    }

    private static boolean inventoryUse(Intent intent) { return intent.kind() == Kind.EAT || intent.kind() == Kind.DEPOSIT || intent.kind() == Kind.WITHDRAW; }
    private static Position position(BlockPos value) { return new Position(value.getX(), value.getY(), value.getZ()); }
    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static int count(JsonObject state, String category, String item) {
        var values = state.getAsJsonObject(category);
        return values == null || !values.has(item) ? 0 : values.get(item).getAsInt();
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context;
        final BlockPos managed, foreign, hidden, unloaded, start;
        final Path file, evidenceFile;
        LiveSettlement colony;
        boolean closed;
        long initialPausedTick;
        int materializationWaitTicks;
        String rejectedLease;

        Fixture(TestContext context) throws IOException {
            this.context = context;
            managed = SettlementFixture.prepare(context); start = managed.south(3);
            foreign = start.west(); hidden = start.east(4); unloaded = start.add(1_000_000, 0, 0);
            var world = context.getWorld();
            for (BlockPos target : List.of(managed, foreign, hidden)) world.setBlockState(target, Blocks.BARREL.getDefaultState());
            world.setBlockState(start.east(2), Blocks.STONE.getDefaultState());
            world.setBlockState(start.east(2).up(), Blocks.STONE.getDefaultState());
            foreignInventory().setStack(0, new ItemStack(Items.DIAMOND, 17));
            Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory);
            String name = "agent-container-access-" + UUID.randomUUID();
            file = directory.resolve(name + ".json"); evidenceFile = directory.resolve(name + "-evidence.json");
            colony = LiveSettlement.create(world, managed, 1, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", "container-affordance-fixture");
                colony.close();
                var journal = WorldTransactionStore.open(file);
                var initial = journal.state();
                // One declared initial resource. This is not a harvested item or a trained mining claim.
                initial.getAsJsonObject("initialItems").addProperty(COAL, 1);
                person(initial).getAsJsonObject("cargo").addProperty(COAL, 1);
                journal.updateState(initial);
                colony = LiveSettlement.open(world.getServer(), file);
                initialPausedTick = colony.snapshot().get("tick").getAsLong();
                // Remain paused; the bounded native-tick initialization phase must discover
                // the actual loaded body before positioning it or requesting an observation.
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        Observation observe(BlockPos... positions) { return colony.observeAgent(ID, Arrays.stream(positions).map(AgentContainerAccessGameTests::position).toList()); }
        BarrelBlockEntity managed() { return (BarrelBlockEntity) context.getWorld().getBlockEntity(managed); }
        BarrelBlockEntity foreignInventory() { return (BarrelBlockEntity) context.getWorld().getBlockEntity(foreign); }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (!closed) { closed = true; colony.close(); } }
    }
}
