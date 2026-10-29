package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.core.agent.WorldAgentProtocol.Intent;
import dev.genesis.core.agent.WorldAgentProtocol.Kind;
import dev.genesis.core.agent.WorldAgentProtocol.Observation;
import dev.genesis.core.agent.WorldAgentProtocol.Position;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Physical executor tests with explicit external intentions; these fixtures are not an autonomous AI policy. */
public final class LiveAgentControlGameTests implements FabricGameTest {
    private static final String RESIDENT = "resident-1", BERRY = "minecraft:sweet_berries";
    private static final String CONTROLLER = "gametest";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 180)
    public void absentControllerLeavesHungryResidentIdleInsteadOfEatingBuildingOrHarvesting(TestContext context) throws Exception {
        var fixture = new Fixture(context, "no-hidden-policy", 8, 8);
        try {
            fixture.colony.close();
            var journal = WorldTransactionStore.open(fixture.file);
            var prepared = journal.state();
            // Explicit initial physiology fixture; no ticks, damage or food consumption are skipped.
            person(prepared).addProperty("hunger", 96.0);
            person(prepared).addProperty("fatigue", 80.0);
            journal.updateState(prepared);
            fixture.colony = LiveSettlement.open(context.getWorld().getServer(), fixture.file);
            fixture.colony.setPaused(false);
        } catch (Exception | Error failure) { fixture.failed(failure); throw failure; }
        long start = fixture.colony.snapshot().get("tick").getAsLong();
        run(context, fixture, 170, () -> {
            fixture.colony.tick();
            var state = fixture.colony.snapshot();
            context.assertTrue(person(state).get("task").getAsString().equals("IDLE"),
                    "Agent mode invoked a hidden work/needs policy without an external intent");
            context.assertTrue(stock(context, fixture.barrel, Items.SWEET_BERRIES) == 8
                            && stock(context, fixture.barrel, Items.OAK_LOG) == 8
                            && count(state, "consumed", BERRY) == 0 && count(state, "produced", BERRY) == 0
                            && state.getAsJsonArray("built").isEmpty() && state.getAsJsonArray("developmentBuilt").isEmpty(),
                    "Waiting for an agent spent resources, built a project or acquired food");
            if (state.get("tick").getAsLong() - start < 120) return false;
            context.assertTrue(person(state).get("hunger").getAsDouble() > 96
                            && person(state).get("fatigue").getAsDouble() > 80
                            && person(state).get("health").getAsDouble() < 95,
                    "Agent mode disabled physiology instead of requiring the controller to meet needs");
            context.assertTrue(context.getWorld().getBlockState(fixture.berry).get(SweetBerryBushBlock.AGE) == 3,
                    "An unrequested harvest changed the real berry bush");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 400)
    public void explicitHarvestKeepsCargoUntilDepositAndCancelAndReopenDoNotDuplicateIt(TestContext context) throws Exception {
        var fixture = new Fixture(context, "paid-agent-harvest", 0, 0);
        int[] phase = {0}, harvested = {0};
        long[] retainUntil = {0}, sequence = {0};
        run(context, fixture, 390, () -> {
            fixture.colony.tick();
            var state = fixture.colony.snapshot();
            if (phase[0] == 0) {
                var view = fixture.observe(fixture.berry, fixture.barrel);
                context.assertTrue(sees(view, fixture.berry, "minecraft:sweet_berry_bush"),
                        "Prepared nearby berry bush was not visibly observed");
                accept(context, fixture, view, Kind.HARVEST, fixture.berry);
                sequence[0] = view.nextSequence() + 1;
                phase[0] = 1;
            } else if (phase[0] == 1) {
                int cargo = count(person(state), "cargo", BERRY);
                if (cargo == 0) return false;
                harvested[0] = count(state, "produced", BERRY);
                context.assertTrue(harvested[0] > 0 && cargo == harvested[0]
                                && stock(context, fixture.barrel, Items.SWEET_BERRIES) == 0
                                && context.getWorld().getBlockState(fixture.berry).get(SweetBerryBushBlock.AGE) == 1,
                        "Accepted harvest did not produce exactly the real bush yield into carried cargo");
                context.assertTrue(person(state).get("task").getAsString().equals("IDLE"),
                        "Harvest secretly chained a deposit or another task");
                retainUntil[0] = state.get("tick").getAsLong() + 30;
                phase[0] = 2;
            } else if (phase[0] == 2) {
                assertBerryBalance(context, fixture, harvested[0], harvested[0], 0);
                context.assertTrue(person(state).get("task").getAsString().equals("IDLE"),
                        "Waiting with paid cargo started an unsolicited task");
                if (state.get("tick").getAsLong() < retainUntil[0]) return false;
                var destination = fixture.start.west(2);
                var move = fixture.observe(destination);
                accept(context, fixture, move, Kind.MOVE, destination);
                var cancel = fixture.observe(destination);
                accept(context, fixture, cancel, Kind.CANCEL, null);
                assertBerryBalance(context, fixture, harvested[0], harvested[0], 0);
                context.assertTrue(person(fixture.colony.snapshot()).get("task").getAsString().equals("IDLE"),
                        "Explicit cancellation left navigation work active");
                sequence[0] += 2;
                fixture.reopen();
                context.assertTrue(fixture.colony.controller().equals("AGENT")
                                && fixture.colony.controllerId().equals(CONTROLLER),
                        "Disk reopen replaced the chosen external controller with baseline autonomy");
                assertBerryBalance(context, fixture, harvested[0], harvested[0], 0);
                fixture.colony.setPaused(false);
                phase[0] = 3;
            } else if (phase[0] == 3) {
                var deposit = fixture.observe(fixture.barrel);
                context.assertTrue(deposit.nextSequence() == sequence[0], "Accepted/cancelled sequence did not survive disk reopen");
                accept(context, fixture, deposit, Kind.DEPOSIT, fixture.barrel);
                sequence[0]++;
                phase[0] = 4;
            } else if (phase[0] == 4) {
                if (stock(context, fixture.barrel, Items.SWEET_BERRIES) == 0) return false;
                assertBerryBalance(context, fixture, harvested[0], 0, harvested[0]);
                context.assertTrue(person(fixture.colony.snapshot()).get("task").getAsString().equals("IDLE"),
                        "Explicit deposit left an automatically chosen follow-up task");
                for (int opening = 0; opening < 2; opening++) {
                    fixture.reopen();
                    fixture.colony.tick(); // Paused physical projection refresh, not accelerated work.
                    var view = fixture.observe(fixture.barrel);
                    context.assertTrue(view.nextSequence() == sequence[0] && fixture.colony.controller().equals("AGENT"),
                            "Repeated reopen changed controller mode or accepted-action sequence");
                    assertBerryBalance(context, fixture, harvested[0], 0, harvested[0]);
                }
                return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 100)
    public void occludedRemoteSupersededExpiredAndReplayedObservationsCannotSpendOrSchedule(TestContext context) throws Exception {
        var fixture = new Fixture(context, "rejected-agent-intents", 0, 0);
        int[] phase = {0};
        Observation[] expiring = {null};
        run(context, fixture, 90, () -> {
            fixture.colony.tick();
            if (phase[0] == 0) {
                // Nearby resource remains physically present, but a solid wall blocks every eye ray.
                for (int y = 1; y <= 3; y++) for (int z = -1; z <= 1; z++)
                    context.getWorld().setBlockState(fixture.start.east().add(0, y - 1, z), Blocks.STONE.getDefaultState());
                var occluded = fixture.observe(fixture.berry);
                context.assertTrue(occluded.blocks().stream().noneMatch(block -> block.position().equals(position(fixture.berry))),
                        "Agent observation revealed a resource behind a solid wall");
                rejectUnchanged(context, fixture, new Intent(occluded.token(), occluded.nextSequence(), Kind.HARVEST, position(fixture.berry)));
                BlockPos remote = new BlockPos(29_000_000, fixture.start.getY(), 29_000_000);
                context.assertTrue(!context.getWorld().isChunkLoaded(remote), "Remote observation fixture is already loaded");
                var distant = fixture.observe(remote);
                context.assertTrue(distant.blocks().isEmpty(), "Observation exposed an out-of-range, unloaded resource");
                rejectUnchanged(context, fixture, new Intent(distant.token(), distant.nextSequence(), Kind.HARVEST, position(remote)));
                context.assertTrue(!context.getWorld().isChunkLoaded(remote), "Observing or rejecting a remote intent loaded its chunk");
                phase[0] = 1;
            } else if (phase[0] == 1) {
                var first = fixture.observe(fixture.barrel);
                fixture.observe(fixture.barrel);
                rejectUnchanged(context, fixture, new Intent(first.token(), first.nextSequence(), Kind.WAIT, null));
                var wrongSequence = fixture.observe(fixture.barrel);
                rejectUnchanged(context, fixture, new Intent(wrongSequence.token(), wrongSequence.nextSequence() + 1, Kind.WAIT, null));
                phase[0] = 2;
            } else if (phase[0] == 2) {
                var valid = fixture.observe(fixture.barrel);
                accept(context, fixture, valid, Kind.WAIT, null);
                rejectUnchanged(context, fixture, new Intent(valid.token(), valid.nextSequence(), Kind.WAIT, null));
                var fresh = fixture.observe(fixture.barrel);
                context.assertTrue(fresh.nextSequence() == valid.nextSequence() + 1, "Rejected/replayed requests advanced accepted sequence");
                var automatic = fixture.colony.observeAgent(RESIDENT);
                context.assertTrue(automatic.blocks().size() <= WorldAgentProtocol.MAX_BLOCKS,
                        "Default observation exceeded the local block cap");
                context.assertTrue(automatic.blocks().stream().allMatch(block -> horizontalRange(automatic.position(), block.position()) <= 4),
                        "Default observation exposed distant map cells");
                expiring[0] = fixture.observe(fixture.barrel);
                phase[0] = 3;
            } else if (fixture.colony.snapshot().get("tick").getAsLong() - expiring[0].tick() > 20) {
                rejectUnchanged(context, fixture, new Intent(expiring[0].token(), expiring[0].nextSequence(), Kind.WAIT, null));
                context.assertTrue(fixture.observe(fixture.barrel).nextSequence() == expiring[0].nextSequence(),
                        "An expired observation advanced the durable sequence");
                return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 100)
    public void pauseModeChangeAndDiskReopenInvalidateTokensWithoutEnablingFallback(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-mode-guards", 4, 4);
        long[] finish = {-1};
        run(context, fixture, 90, () -> {
            fixture.colony.tick();
            if (finish[0] < 0) {
                var before = fixture.colony.snapshot();
                boolean refused = false;
                try { fixture.colony.configureController("BASELINE", "baseline"); }
                catch (IllegalArgumentException | IllegalStateException expected) { refused = true; }
                context.assertTrue(refused && fixture.colony.controller().equals("AGENT"),
                        "Running colony accepted an implicit policy change");
                assertNoExecution(context, before, fixture.colony.snapshot());
                fixture.colony.setPaused(true);
                var paused = fixture.observe(fixture.barrel);
                rejectUnchanged(context, fixture, new Intent(paused.token(), paused.nextSequence(), Kind.EAT, position(fixture.barrel)));
                fixture.colony.configureController("BASELINE", "baseline");
                context.assertTrue(fixture.colony.controller().equals("BASELINE"), "Explicit paused baseline selection did not apply");
                fixture.colony.configureController("AGENT", "gametest-restored");
                fixture.colony.setPaused(false);
                rejectUnchanged(context, fixture, new Intent(paused.token(), paused.nextSequence(), Kind.WAIT, null));
                var selected = fixture.observe(fixture.barrel);
                accept(context, fixture, selected, Kind.WAIT, null);
                var preOpen = fixture.observe(fixture.barrel);
                fixture.reopen();
                fixture.colony.tick();
                context.assertTrue(fixture.colony.controller().equals("AGENT")
                                && fixture.colony.controllerId().equals("gametest-restored")
                                && fixture.colony.snapshot().get("paused").getAsBoolean(),
                        "Reopened colony lost its chosen controller or started running without explicit resume");
                fixture.colony.setPaused(false);
                rejectUnchanged(context, fixture, new Intent(preOpen.token(), preOpen.nextSequence(), Kind.WAIT, null));
                context.assertTrue(fixture.observe(fixture.barrel).nextSequence() == preOpen.nextSequence(),
                        "Disk-rejected token changed the accepted sequence");
                finish[0] = fixture.colony.snapshot().get("tick").getAsLong() + 25;
            }
            var state = fixture.colony.snapshot();
            context.assertTrue(person(state).get("task").getAsString().equals("IDLE")
                            && stock(context, fixture.barrel, Items.SWEET_BERRIES) == 4
                            && stock(context, fixture.barrel, Items.OAK_LOG) == 4
                            && state.getAsJsonArray("built").isEmpty(),
                    "Reopened agent mode fell back to baseline work");
            return state.get("tick").getAsLong() >= finish[0];
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 60)
    public void residentInUnloadedChunkCannotUseAnEarlierLoadedObservation(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-unloaded-resident", 4, 0);
        run(context, fixture, 50, () -> {
            fixture.colony.tick();
            var view = fixture.observe(fixture.barrel);
            var entity = fixture.colony.residents().getFirst();
            var original = entity.getPos();
            var remote = new BlockPos(28_900_000, fixture.start.getY(), 28_900_000);
            context.assertTrue(!context.getWorld().isChunkLoaded(remote), "Unavailable resident fixture is loaded");
            try {
                // Move only the real entity for this guard; do not request tickets or generate remote terrain.
                entity.refreshPositionAndAngles(remote.getX() + 0.5, remote.getY(), remote.getZ() + 0.5, 0, 0);
                rejectUnchanged(context, fixture, new Intent(view.token(), view.nextSequence(), Kind.WAIT, null));
                context.assertTrue(!context.getWorld().isChunkLoaded(remote), "Rejected resident action force-loaded remote terrain");
            } finally {
                entity.refreshPositionAndAngles(original.x, original.y, original.z, 0, 0);
            }
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 60)
    public void zeroNativeHealthRejectsObservationAndEarlierIntentBeforeColonyReconciliation(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-zero-native-health", 2, 0);
        run(context, fixture, 50, () -> {
            fixture.colony.tick();
            var view = fixture.observe(fixture.barrel);
            var entity = fixture.colony.residents().getFirst();
            float nativeHealth = entity.getHealth();
            var before = fixture.colony.snapshot();
            try {
                // Direct native health edit models an external change without the onDeath callback.
                // No world/colony tick runs before the guards; ordinary damage already has a synchronous listener.
                entity.setHealth(0);
                context.assertTrue(!entity.isAlive() && !entity.isRemoved()
                                && person(fixture.colony.snapshot()).get("health").getAsDouble() > 0,
                        "Fixture did not isolate zero native health before colony reconciliation");
                boolean targetedDenied = false, defaultDenied = false;
                try { fixture.observe(fixture.barrel); }
                catch (IllegalStateException expected) { targetedDenied = true; }
                try { fixture.colony.observeAgent(RESIDENT); }
                catch (IllegalStateException expected) { defaultDenied = true; }
                var result = fixture.colony.submitAgent(RESIDENT,
                        new Intent(view.token(), view.nextSequence(), Kind.WAIT, null));
                context.assertTrue(targetedDenied && defaultDenied
                                && !result.accepted() && result.reason().equals("RESIDENT_DEAD"),
                        "Native-dead resident retained observation/action authority: targetedDenied="
                                + targetedDenied + ", defaultDenied=" + defaultDenied + ", result=" + result);
                context.assertTrue(before.equals(fixture.colony.snapshot()) && entity.getHealth() == 0
                                && stock(context, fixture.barrel, Items.SWEET_BERRIES) == 2,
                        "Refusing a native-dead resident mutated the ledger, resources or native health");
            } finally {
                // Restore this artificial boundary before save/cleanup; no native death tick was permitted.
                entity.setHealth(nativeHealth);
            }
            context.assertTrue(entity.isAlive(), "Isolated native-health fixture failed to restore its living entity");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 400)
    public void explicitMoveWalksToItsObservedTargetReportsCompletionAndThenWaits(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-completed-move", 0, 0);
        var target = fixture.start.west(4);
        int[] phase = {0};
        long[] sequence = {0}, waitUntil = {0};
        net.minecraft.util.math.Vec3d[] arrived = {null};
        run(context, fixture, 390, () -> {
            fixture.colony.tick();
            var state = fixture.colony.snapshot();
            var entity = fixture.colony.residents().getFirst();
            if (phase[0] == 0) {
                context.assertTrue(entity.squaredDistanceTo(net.minecraft.util.math.Vec3d.ofCenter(target)) > 9,
                        "Prepared MOVE target is already within work reach");
                var view = fixture.observe(target);
                context.assertTrue(sees(view, target, "minecraft:air"), "Prepared walking target is not observed air");
                sequence[0] = view.nextSequence();
                accept(context, fixture, view, Kind.MOVE, target);
                var accepted = fixture.observe(target);
                assertFeedback(context, accepted, sequence[0], "ACCEPTED");
                context.assertTrue(accepted.activeTask().equals("AGENT_MOVE"), "MOVE acknowledgement incorrectly claimed completion");
                phase[0] = 1;
            } else if (phase[0] == 1) {
                if (!person(state).get("task").getAsString().equals("IDLE")) return false;
                var completed = fixture.observe(target);
                assertFeedback(context, completed, sequence[0], "COMPLETED");
                context.assertTrue(entity.near(target, 0.9)
                                && entity.squaredDistanceTo(net.minecraft.util.math.Vec3d.ofBottomCenter(fixture.start)) > 9,
                        "MOVE completed without the real entity walking to the selected destination");
                arrived[0] = entity.getPos();
                waitUntil[0] = state.get("tick").getAsLong() + 25;
                phase[0] = 2;
            } else {
                context.assertTrue(person(state).get("task").getAsString().equals("IDLE")
                                && entity.squaredDistanceTo(arrived[0]) < 0.01,
                        "Completed MOVE started unsolicited navigation or work");
                if (state.get("tick").getAsLong() < waitUntil[0]) return false;
                var completed = fixture.observe(target);
                assertFeedback(context, completed, sequence[0], "COMPLETED");
                context.assertTrue(completed.nextSequence() == sequence[0] + 1
                                && state.getAsJsonObject("produced").size() == 0
                                && state.getAsJsonObject("consumed").size() == 0,
                        "Waiting after MOVE generated resources or additional accepted actions");
                return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 400)
    public void explicitEatingDrinkingAndRestCompleteAgainstRealFoodWaterAndPhysiology(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-explicit-needs", 3, 0);
        var water = fixture.barrel.south(2).west().down();
        context.getWorld().setBlockState(water, Blocks.WATER.getDefaultState());
        try {
            fixture.colony.close();
            var journal = WorldTransactionStore.open(fixture.file);
            var prepared = journal.state();
            // Explicit initial needs only. Every action below advances through native world ticks.
            person(prepared).addProperty("hunger", 70.0);
            person(prepared).addProperty("thirst", 70.0);
            person(prepared).addProperty("fatigue", 32.0);
            journal.updateState(prepared);
            fixture.colony = LiveSettlement.open(context.getWorld().getServer(), fixture.file);
            fixture.colony.setPaused(false);
        } catch (Exception | Error failure) { fixture.failed(failure); throw failure; }
        int[] phase = {0};
        long[] sequence = {0}, waitUntil = {0};
        double[] restedFatigue = {0};
        run(context, fixture, 390, () -> {
            fixture.colony.tick();
            var state = fixture.colony.snapshot();
            var resident = person(state);
            if (phase[0] == 0) {
                var view = fixture.observe(fixture.barrel);
                sequence[0] = view.nextSequence();
                accept(context, fixture, view, Kind.EAT, fixture.barrel);
                assertFeedback(context, fixture.observe(fixture.barrel), sequence[0], "ACCEPTED");
                phase[0] = 1;
            } else if (phase[0] == 1) {
                if (!resident.get("task").getAsString().equals("IDLE")) return false;
                assertFeedback(context, fixture.observe(fixture.barrel), sequence[0], "COMPLETED");
                context.assertTrue(resident.get("hunger").getAsDouble() < 40
                                && count(state, "consumed", BERRY) == 1
                                && stock(context, fixture.barrel, Items.SWEET_BERRIES) == 2,
                        "Explicit EAT did not reduce hunger by spending exactly one real berry");
                waitUntil[0] = state.get("tick").getAsLong() + 20;
                phase[0] = 2;
            } else if (phase[0] == 2) {
                context.assertTrue(resident.get("task").getAsString().equals("IDLE")
                                && resident.get("thirst").getAsDouble() > 70
                                && resident.get("fatigue").getAsDouble() > 32,
                        "Completed EAT silently started drinking or resting");
                if (state.get("tick").getAsLong() < waitUntil[0]) return false;
                var view = fixture.observe(water);
                context.assertTrue(sees(view, water, "minecraft:water"), "Prepared water source is not locally visible");
                sequence[0] = view.nextSequence();
                accept(context, fixture, view, Kind.DRINK, water);
                assertFeedback(context, fixture.observe(water), sequence[0], "ACCEPTED");
                phase[0] = 3;
            } else if (phase[0] == 3) {
                if (!resident.get("task").getAsString().equals("IDLE")) return false;
                assertFeedback(context, fixture.observe(water), sequence[0], "COMPLETED");
                context.assertTrue(resident.get("thirst").getAsDouble() < 25
                                && context.getWorld().getBlockState(water).isOf(Blocks.WATER)
                                && resident.get("fatigue").getAsDouble() > 32,
                        "Explicit DRINK did not use accessible world water or also performed an unrequested rest");
                var view = fixture.observe();
                sequence[0] = view.nextSequence();
                accept(context, fixture, view, Kind.REST, null);
                assertFeedback(context, fixture.observe(), sequence[0], "ACCEPTED");
                phase[0] = 4;
            } else if (phase[0] == 4) {
                if (!resident.get("task").getAsString().equals("IDLE")) return false;
                assertFeedback(context, fixture.observe(), sequence[0], "COMPLETED");
                restedFatigue[0] = resident.get("fatigue").getAsDouble();
                context.assertTrue(restedFatigue[0] <= 10, "REST reported completion without recovering fatigue");
                waitUntil[0] = state.get("tick").getAsLong() + 25;
                phase[0] = 5;
            } else {
                context.assertTrue(resident.get("task").getAsString().equals("IDLE")
                                && count(state, "consumed", BERRY) == 1
                                && count(state, "produced", BERRY) == 0
                                && count(resident, "cargo", BERRY) == 0
                                && stock(context, fixture.barrel, Items.SWEET_BERRIES) == 2
                                && state.getAsJsonArray("built").isEmpty(),
                        "Completed needs actions triggered extra eating, harvest or construction");
                if (state.get("tick").getAsLong() < waitUntil[0]) return false;
                var finished = fixture.observe();
                assertFeedback(context, finished, sequence[0], "COMPLETED");
                context.assertTrue(finished.nextSequence() == 4
                                && resident.get("fatigue").getAsDouble() > restedFatigue[0],
                        "Waiting after the three explicit actions disabled physiology or issued another action");
                return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 80)
    public void agentRelocationFailsBeforeMutationAndDoesNotLockControllerSelection(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-relocation-guard", 2, 2);
        run(context, fixture, 70, () -> {
            fixture.colony.tick();
            var before = fixture.colony.snapshot();
            byte[] durable = Files.readAllBytes(fixture.file);
            var candidate = fixture.barrel.west(8);
            var nativeBefore = context.getWorld().getBlockState(candidate);
            boolean rejected = false;
            try { fixture.colony.relocate(candidate); }
            catch (IllegalArgumentException | IllegalStateException expected) { rejected = true; }
            context.assertTrue(rejected && before.equals(fixture.colony.snapshot())
                            && java.util.Arrays.equals(durable, Files.readAllBytes(fixture.file))
                            && nativeBefore.equals(context.getWorld().getBlockState(candidate)),
                    "AGENT relocation mutated memory, disk or world before refusing a hidden relocation policy");
            fixture.colony.setPaused(true);
            fixture.colony.configureController("BASELINE", "baseline");
            context.assertTrue(fixture.colony.controller().equals("BASELINE"), "Rejected relocation locked baseline selection");
            fixture.colony.configureController("AGENT", CONTROLLER);
            fixture.reopen();
            context.assertTrue(fixture.colony.controller().equals("AGENT")
                            && fixture.colony.snapshot().get("relocation").isJsonNull()
                            && stock(context, fixture.barrel, Items.SWEET_BERRIES) == 2
                            && stock(context, fixture.barrel, Items.OAK_LOG) == 2,
                    "Rejected relocation left a durable plan or spent stockpile resources");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 80)
    public void fullCargoOfAnotherItemRejectsHarvestBeforeChangingTheBerryBush(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-cargo-full", 0, 0);
        prepare(fixture, state -> {
            // Explicit carried starting supplies, balanced by initialItems; these logs were not harvested.
            state.getAsJsonObject("initialItems").addProperty("minecraft:oak_log", 64);
            person(state).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 64);
        });
        run(context, fixture, 70, () -> {
            fixture.colony.tick();
            var view = fixture.observe(fixture.berry);
            var before = fixture.colony.snapshot();
            var response = fixture.colony.submitAgent(RESIDENT,
                    new Intent(view.token(), view.nextSequence(), Kind.HARVEST, position(fixture.berry)));
            context.assertTrue(!response.accepted() && response.reason().equals("CARGO_FULL")
                            && before.equals(fixture.colony.snapshot()),
                    "64 carried non-berry items did not block harvest without mutation: " + response);
            assertStartingCargo(context, fixture, 64);
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 120)
    public void harvestThatWouldOverflowCargoCancelsBeforeWorldOrLedgerChanges(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-cargo-overflow", 0, 0);
        prepare(fixture, state -> {
            state.getAsJsonObject("initialItems").addProperty("minecraft:oak_log", 63);
            person(state).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 63);
        });
        long[] sequence = {0};
        run(context, fixture, 110, () -> {
            fixture.colony.tick();
            if (sequence[0] == 0) {
                var view = fixture.observe(fixture.berry);
                sequence[0] = view.nextSequence();
                accept(context, fixture, view, Kind.HARVEST, fixture.berry);
                assertFeedback(context, fixture.observe(fixture.berry), sequence[0], "ACCEPTED");
                return false;
            }
            if (!person(fixture.colony.snapshot()).get("task").getAsString().equals("IDLE")) return false;
            assertFeedback(context, fixture.observe(fixture.berry), sequence[0], "CANCELLED");
            assertStartingCargo(context, fixture, 63);
            fixture.reopen();
            assertStartingCargo(context, fixture, 63);
            context.assertTrue(person(fixture.colony.snapshot()).get("agentSequence").getAsLong() == sequence[0],
                    "Cancelled overflow lost its accepted action sequence on disk");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 100)
    public void acceptedIntentQuotaRejectsFifthRequestUntilTwentyWorldTicksPass(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-intent-quota", 0, 0);
        int[] phase = {0};
        long[] firstWorldTick = {0}, nextSequence = {0};
        run(context, fixture, 90, () -> {
            fixture.colony.tick();
            if (phase[0] == 0) {
                firstWorldTick[0] = context.getWorld().getTime();
                for (int intent = 0; intent < 4; intent++) {
                    var view = fixture.observe();
                    accept(context, fixture, view, Kind.WAIT, null);
                    nextSequence[0] = view.nextSequence() + 1;
                }
                phase[0] = 1;
            } else if (phase[0] == 1) {
                context.assertTrue(context.getWorld().getTime() - firstWorldTick[0] < 20,
                        "Fifth-request fixture missed the active native quota window");
                var view = fixture.observe();
                var before = fixture.colony.snapshot();
                var response = fixture.colony.submitAgent(RESIDENT,
                        new Intent(view.token(), view.nextSequence(), Kind.WAIT, null));
                context.assertTrue(!response.accepted() && response.reason().equals("RATE_LIMITED")
                                && before.equals(fixture.colony.snapshot()) && view.nextSequence() == nextSequence[0],
                        "Fifth accepted-intent request bypassed the quota or mutated state: " + response);
                phase[0] = 2;
            } else if (context.getWorld().getTime() - firstWorldTick[0] > 20) {
                var view = fixture.observe();
                context.assertTrue(view.nextSequence() == nextSequence[0], "Rate-limited request advanced durable sequence");
                accept(context, fixture, view, Kind.WAIT, null);
                assertFeedback(context, fixture.observe(), view.nextSequence(), "COMPLETED");
                return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 80)
    public void unbuiltShelterPlanDoesNotGiveOpenSkyRestTheRoofBonus(TestContext context) throws Exception {
        assertOpenSkyRest(context, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 80)
    public void emptyShelterPlanDoesNotGiveOpenSkyRestTheRoofBonus(TestContext context) throws Exception {
        assertOpenSkyRest(context, true);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_control", tickLimit = 80)
    public void nativeRoofOnlyImprovesRestWhileItActuallyCoversTheResident(TestContext context) throws Exception {
        var fixture = new Fixture(context, "agent-real-roof-rest", 0, 0);
        prepare(fixture, state -> person(state).addProperty("fatigue", 40.0));
        int[] phase = {0};
        double[] fatigue = {0};
        BlockPos[] roof = {null};
        run(context, fixture, 70, () -> {
            fixture.colony.tick();
            var state = fixture.colony.snapshot();
            double actual = person(state).get("fatigue").getAsDouble();
            if (phase[0] == 0) {
                roof[0] = fixture.colony.residents().getFirst().getBlockPos().up(3);
                context.assertTrue(context.getWorld().getBlockState(roof[0]).isAir(), "Prepared roof cell is occupied");
                // Explicit world fixture, not a block placed for free by the controller.
                context.getWorld().setBlockState(roof[0], Blocks.STONE.getDefaultState());
                accept(context, fixture, fixture.observe(fixture.barrel), Kind.REST, null);
            } else {
                double expected = fatigue[0] + 0.008 - (phase[0] == 1 ? 1.0 : 0.5);
                context.assertTrue(Math.abs(actual - expected) < 1.0e-8
                                && person(state).get("task").getAsString().equals("REST"),
                        "Rest did not reflect the real local roof: expected " + expected + ", got " + actual);
                if (phase[0] == 2) return true;
                context.getWorld().setBlockState(roof[0], Blocks.AIR.getDefaultState());
            }
            fatigue[0] = actual; phase[0]++;
            return false;
        });
    }

    private static void assertOpenSkyRest(TestContext context, boolean emptyPlan) throws Exception {
        var fixture = new Fixture(context, "agent-open-rest-" + emptyPlan, 0, 0);
        prepare(fixture, state -> {
            person(state).addProperty("fatigue", 40.0);
            if (emptyPlan) state.add("shelterBlocks", new com.google.gson.JsonArray());
        });
        long[] sequence = {0};
        double[] beforeRest = {0};
        run(context, fixture, 70, () -> {
            fixture.colony.tick();
            var state = fixture.colony.snapshot();
            if (sequence[0] == 0) {
                var feet = fixture.colony.residents().getFirst().getBlockPos();
                for (int height = 1; height <= 3; height++)
                    context.assertTrue(context.getWorld().getBlockState(feet.up(height)).isAir(), "Open-rest fixture contains a roof");
                var view = fixture.observe();
                sequence[0] = view.nextSequence();
                beforeRest[0] = person(state).get("fatigue").getAsDouble();
                accept(context, fixture, view, Kind.REST, null);
                return false;
            }
            double expected = beforeRest[0] + 0.008 - 0.5;
            context.assertTrue(person(state).get("task").getAsString().equals("REST")
                            && Math.abs(person(state).get("fatigue").getAsDouble() - expected) < 1e-8,
                    "Open-sky LEGACY rest used a shelter bonus: expected " + expected + ", got "
                            + person(state).get("fatigue") + ", emptyPlan=" + emptyPlan);
            assertFeedback(context, fixture.observe(), sequence[0], "ACCEPTED");
            return true;
        });
    }

    private static void assertStartingCargo(TestContext context, Fixture fixture, int logs) {
        var state = fixture.colony.snapshot();
        context.assertTrue(count(state, "initialItems", "minecraft:oak_log") == logs
                        && count(person(state), "cargo", "minecraft:oak_log") == logs
                        && count(person(state), "cargo", BERRY) == 0
                        && state.getAsJsonObject("produced").size() == 0 && state.getAsJsonObject("consumed").size() == 0
                        && stock(context, fixture.barrel, Items.OAK_LOG) == 0 && stock(context, fixture.barrel, Items.SWEET_BERRIES) == 0
                        && context.getWorld().getBlockState(fixture.berry).get(SweetBerryBushBlock.AGE) == 3,
                "Rejected/overflow harvest changed the real bush or the explicitly balanced starting cargo");
    }

    private static void prepare(Fixture fixture, java.util.function.Consumer<JsonObject> edit) throws IOException {
        try {
            fixture.colony.close();
            var journal = WorldTransactionStore.open(fixture.file);
            var state = journal.state(); edit.accept(state); journal.updateState(state);
            fixture.colony = LiveSettlement.open(fixture.context.getWorld().getServer(), fixture.file);
            fixture.colony.setPaused(false);
        } catch (IOException | RuntimeException | Error failure) { fixture.failed(failure); throw failure; }
    }

    private static void assertFeedback(TestContext context, Observation view, long sequence, String status) {
        context.assertTrue(view.feedback().source().equals("AGENT") && view.feedback().sequence() == sequence
                        && view.feedback().status().equals(status),
                "Agent feedback does not report " + status + " for action #" + sequence + ": " + view.feedback());
        if (status.equals("COMPLETED")) context.assertTrue(view.activeTask().equals("IDLE"),
                "Completed action feedback was coupled to an unsolicited follow-up task");
    }

    private static void accept(TestContext context, Fixture fixture, Observation view, Kind kind, BlockPos target) throws IOException {
        var result = fixture.colony.submitAgent(RESIDENT, new Intent(view.token(), view.nextSequence(), kind,
                target == null ? null : position(target)));
        context.assertTrue(result.accepted() && result.sequence() == view.nextSequence(),
                "Prepared " + kind + " intent rejected: " + result.reason());
    }

    private static void rejectUnchanged(TestContext context, Fixture fixture, Intent intent) throws IOException {
        var before = fixture.colony.snapshot();
        int berries = stock(context, fixture.barrel, Items.SWEET_BERRIES);
        var result = fixture.colony.submitAgent(RESIDENT, intent);
        context.assertTrue(!result.accepted(), "Invalid " + intent.kind() + " intent was accepted");
        assertNoExecution(context, before, fixture.colony.snapshot());
        context.assertTrue(stock(context, fixture.barrel, Items.SWEET_BERRIES) == berries,
                "Rejected intent changed the native barrel inventory");
    }

    private static void assertNoExecution(TestContext context, JsonObject before, JsonObject after) {
        for (String key : List.of("tick", "initialItems", "produced", "consumed", "crafted", "built", "developmentBuilt"))
            context.assertTrue(Objects.equals(before.get(key), after.get(key)), "Rejected intent changed settlement " + key);
        for (String key : List.of("agentSequence", "cargo", "task", "target", "work", "hunger", "thirst", "fatigue", "health"))
            context.assertTrue(Objects.equals(person(before).get(key), person(after).get(key)), "Rejected intent changed resident " + key);
    }

    private static void assertBerryBalance(TestContext context, Fixture fixture, int produced, int cargo, int stored) {
        var state = fixture.colony.snapshot();
        context.assertTrue(count(state, "produced", BERRY) == produced && count(person(state), "cargo", BERRY) == cargo
                        && stock(context, fixture.barrel, Items.SWEET_BERRIES) == stored
                        && count(state, "consumed", BERRY) == 0 && produced == cargo + stored,
                "Explicit agent actions or disk replay lost, consumed or duplicated paid berries");
    }

    private static boolean sees(Observation view, BlockPos block, String id) {
        return view.blocks().stream().anyMatch(seen -> seen.position().equals(position(block)) && seen.blockId().equals(id));
    }
    private static int horizontalRange(Position first, Position second) {
        return Math.max(Math.abs(first.x() - second.x()), Math.abs(first.z() - second.z()));
    }
    private static Position position(BlockPos pos) { return new Position(pos.getX(), pos.getY(), pos.getZ()); }
    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static int count(JsonObject state, String category, String item) {
        var values = state.getAsJsonObject(category);
        return values == null || !values.has(item) ? 0 : values.get(item).getAsInt();
    }
    private static int stock(TestContext context, BlockPos barrel, Item item) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel);
        int result = 0;
        for (int slot = 0; slot < inventory.size(); slot++) if (inventory.getStack(slot).isOf(item)) result += inventory.getStack(slot).getCount();
        return result;
    }

    @FunctionalInterface private interface Step { boolean tick() throws Exception; }
    private static void run(TestContext context, Fixture fixture, int timeout, Step step) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                if (step.tick()) {
                    done[0] = true; fixture.close(); context.complete();
                }
            } catch (Exception failure) {
                done[0] = true; fixture.failed(failure); throw new RuntimeException(failure);
            } catch (Error failure) {
                done[0] = true; fixture.failed(failure); throw failure;
            }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return;
            done[0] = true;
            var failure = new IllegalStateException("Agent executor fixture timed out: " + fixture.colony.status()
                    + " | " + person(fixture.colony.snapshot()));
            fixture.failed(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context;
        final BlockPos barrel, start, berry;
        final Path file;
        LiveSettlement colony;
        boolean closed;

        Fixture(TestContext context, String name, int food, int wood) throws IOException {
            this.context = context;
            barrel = SettlementFixture.prepare(context);
            start = barrel.south(3); berry = start.east(2);
            var world = context.getWorld();
            world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
            var stock = (BarrelBlockEntity) world.getBlockEntity(barrel);
            if (food > 0) stock.setStack(0, new ItemStack(Items.SWEET_BERRIES, food));
            if (wood > 0) stock.setStack(1, new ItemStack(Items.OAK_LOG, wood));
            world.setBlockState(berry, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
            Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory);
            file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(world, barrel, 1, file);
            try {
                colony.setPaused(true);
                colony.configureController("AGENT", CONTROLLER);
                colony.residents().getFirst().refreshPositionAndAngles(start.getX() + 0.5, start.getY(), start.getZ() + 0.5, 0, 0);
                colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }

        Observation observe(BlockPos... targets) throws IOException {
            return colony.observeAgent(RESIDENT, java.util.Arrays.stream(targets).map(LiveAgentControlGameTests::position).toList());
        }
        void reopen() throws IOException {
            colony.close();
            colony = LiveSettlement.open(context.getWorld().getServer(), file);
        }
        void failed(Throwable failure) {
            try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
        }
        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            colony.close();
        }
    }
}
