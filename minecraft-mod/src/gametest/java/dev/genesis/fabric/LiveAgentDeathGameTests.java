package dev.genesis.fabric;

import com.google.gson.JsonObject;
import com.google.gson.GsonBuilder;
import dev.genesis.core.agent.AgentWorkRegistry;
import dev.genesis.core.agent.WorldAgentProtocol.Intent;
import dev.genesis.core.agent.WorldAgentProtocol.Kind;
import dev.genesis.core.agent.WorldAgentProtocol.Position;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.live.LiveSociety;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Real native mortality and terminal agent ownership; supplied cargo/near-death ages are explicit fixtures. */
public final class LiveAgentDeathGameTests implements FabricGameTest {
    private static final String ID = "resident-1", OTHER = "resident-2";
    private static final String LOG = "minecraft:oak_log", PLANKS = "minecraft:oak_planks";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void nativeLethalHitImmediatelyRevokesAcceptedWorkAndRemainsDeadAcrossDiskReopens(TestContext context) throws Exception {
        nativeDeath(context, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void pausedNativeDeathCannotReviveOrCancelAlreadyStoppedWorkTwice(TestContext context) throws Exception {
        nativeDeath(context, true);
    }

    private static void nativeDeath(TestContext context, boolean paused) throws Exception {
        var f = new Fixture(context, "agent-native-death-" + paused, state -> { });
        var stopped = new AtomicInteger();
        AgentWorkRegistry.Ticket[] ticket = {null};
        Intent[] stale = {null};
        int[] phase = {0};
        run(context, f, () -> {
            f.colony.tick();
            if (phase[0]++ == 0) {
                f.colony.setPaused(false);
                stale[0] = beginCraft(context, f);
                ticket[0] = f.colony.trackAgentWork(ID, stopped::incrementAndGet);
                context.assertTrue(ticket[0].active(), "Prepared agent work ticket was already inactive");
                if (paused) {
                    f.colony.setPaused(true);
                    context.assertTrue(stopped.get() == 1 && !ticket[0].active(),
                            "Pause did not revoke pending work before the paused native hit");
                }
                context.assertTrue(f.entity(ID).damage(context.getWorld().getDamageSources().generic(), 1000),
                        "Native lethal damage was rejected");
                // No colony/native tick, close or save occurs between damage and these assertions.
                assertTerminal(context, f, stopped, ticket[0], stale[0]);
                assertDeadState(context, WorldTransactionStore.open(f.file).state());
                context.assertTrue(person(f.state(), OTHER).get("health").getAsDouble() > 0 && f.entity(OTHER).isAlive(),
                        "Death revoked or killed an unrelated resident");
                return false;
            }
            assertTerminal(context, f, stopped, ticket[0], stale[0]);
            context.assertTrue(f.colony.residents().size() == 1 && f.entity(OTHER).isAlive(),
                    "Later reconciliation retained or recreated the dead projection");
            if (phase[0] <= 3) { f.reopen(); return false; }
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void unmetNeedsImmediatelyRevokeWorkAndPersistExactlyOneDeathBeforeAutosave(TestContext context) throws Exception {
        physiologicalDeath(context, false, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void ageLimitDeathIsDurableAtTickTwentyWithoutWaitingForTickOneHundred(TestContext context) throws Exception {
        physiologicalDeath(context, true, false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void failedAgeDeathWriteRetainsTerminalIdentityUntilRetryAndDiskRecovery(TestContext context) throws Exception {
        physiologicalDeath(context, true, true);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void failedCloseRetainsUnsavedNativeDeathUntilTheSameObjectCanRetry(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-native-death-failed-close", state -> state.addProperty("tick", 7));
        var stopped = new AtomicInteger();
        AgentWorkRegistry.Ticket[] ticket = {null};
        Intent[] stale = {null};
        int[] phase = {0};
        run(context, f, () -> {
            f.colony.tick();
            if (phase[0]++ == 0) {
                f.colony.setPaused(false);
                stale[0] = beginCraft(context, f);
                ticket[0] = f.colony.trackAgentWork(ID, stopped::incrementAndGet);
                try (var ignored = new JournalWriteFailure(f)) {
                    context.assertTrue(f.entity(ID).damage(context.getWorld().getDamageSources().generic(), 1000),
                            "Prepared native lethal damage was rejected");
                    assertTerminal(context, f, stopped, ticket[0], stale[0]);
                    assertDeathTick(context, f.state(), 7);
                    context.assertTrue(person(WorldTransactionStore.open(f.file).state(), ID).get("health").getAsDouble() > 0,
                            "Native callback did not encounter the intended write failure");
                    boolean failed = false;
                    try { f.colony.close(); } catch (IOException expected) { failed = true; }
                    context.assertTrue(failed, "Close silently discarded an unsaved death after the write failure");
                    // The same object still owns its only death record and the survivor's frozen projection.
                    assertTerminal(context, f, stopped, ticket[0], stale[0], true);
                    assertDeathTick(context, f.state(), 7);
                    context.assertTrue(f.entity(OTHER).isAlive() && !f.entity(OTHER).isRemoved(),
                            "Failed close released the only retryable settlement instance");
                }
                // Restore the path before retrying exactly the same object, not a fresh pre-death disk load.
                f.colony.close();
                assertDeadState(context, WorldTransactionStore.open(f.file).state());
                assertDeathTick(context, WorldTransactionStore.open(f.file).state(), 7);
                f.reopen();
                return false;
            }
            assertTerminal(context, f, stopped, ticket[0], stale[0]);
            assertDeathTick(context, f.state(), 7);
            context.assertTrue(f.colony.residents().size() == 1 && f.entity(OTHER).isAlive(),
                    "Retrying failed close lost the survivor or respawned the deceased");
            if (phase[0] == 2) { f.reopen(); return false; }
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void savedDeadBiographyOverridesPositiveHealthBeforeAnyProjectionCanSpawn(TestContext context) throws Exception {
        mismatchedMortality(context, true);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void savedZeroHealthOverridesLivingBiographyBeforeAnyProjectionCanSpawn(TestContext context) throws Exception {
        mismatchedMortality(context, false);
    }

    private static void mismatchedMortality(TestContext context, boolean deadBiography) throws Exception {
        var f = new Fixture(context, "agent-mismatched-death-" + deadBiography, state -> {
            state.addProperty("tick", 7);
            if (deadBiography) {
                // Genuine society transition with its normal typed invariants; only health is intentionally stale.
                var json = new GsonBuilder().serializeNulls().create();
                var society = json.fromJson(state.getAsJsonObject("society"), LiveSociety.State.class);
                state.add("society", json.toJsonTree(LiveSociety.observeThreat(society, ID, List.of(), 7, true)));
                person(state, ID).addProperty("health", 100);
            } else person(state, ID).addProperty("health", 0);
        });
        int[] phase = {0};
        run(context, f, () -> {
            // On the first callback nothing has ticked or saved since open: normalization must precede spawn.
            var state = f.state();
            context.assertTrue(person(state, ID).get("health").getAsDouble() == 0,
                    "Opening mismatched mortality chose the living side of the conflict");
            assertDeathTick(context, state, 7);
            assertCargo(context, f);
            context.assertTrue(f.colony.residents().stream().noneMatch(entity -> entity.residentId().equals(ID)),
                    "Opening mismatched mortality created a dead projection before reconciliation");
            var durable = WorldTransactionStore.open(f.file).state();
            context.assertTrue(person(durable, ID).get("health").getAsDouble() == 0,
                    "Open normalized mortality only in memory, leaving resurrection possible on disk");
            assertDeathTick(context, durable, 7);
            assertRejectedWork(context, f, "Mismatched saved death allowed new pending work");
            expectUnavailable(context, () -> f.colony.observeAgent(ID, List.of()),
                    "Mismatched saved death returned an agent observation");
            f.colony.tick();
            context.assertTrue(f.colony.residents().size() == 1 && f.entity(OTHER).isAlive()
                            && person(f.state(), OTHER).get("health").getAsDouble() > 0,
                    "Mortality normalization respawned the victim or killed the unrelated identity");
            if (phase[0]++ < 2) { f.reopen(); return false; }
            return true;
        });
    }

    private static void physiologicalDeath(TestContext context, boolean age, boolean failWrite) throws Exception {
        var f = new Fixture(context, "agent-physiological-death-" + age + "-" + failWrite, state -> {
            if (age) {
                // A supplied older founder and an explicit 20-tick calendar, not an elapsed-lifetime claim.
                state.addProperty("tick", 19);
                var society = state.getAsJsonObject("society");
                var config = society.getAsJsonObject("config");
                config.addProperty("ticksPerMonth", 20);
                society.getAsJsonArray("people").get(0).getAsJsonObject().getAsJsonObject("biology")
                        .addProperty("ageMonths", config.get("ageLimitMonths").getAsInt() - 1);
            } else {
                // LEGACY naturally removes 0.1 health per active tick at this unmet need.
                state.getAsJsonObject("needs").addProperty("profile", "LEGACY");
                person(state, ID).addProperty("health", 0.05);
                person(state, ID).addProperty("hunger", 100);
            }
        });
        var stopped = new AtomicInteger();
        AgentWorkRegistry.Ticket[] ticket = {null};
        Intent[] stale = {null};
        int[] phase = {0};
        run(context, f, () -> {
            if (phase[0]++ == 0) {
                f.colony.tick(); // Paused projection reconstruction only; active time is unchanged.
                f.colony.setPaused(false);
                stale[0] = beginCraft(context, f);
                ticket[0] = f.colony.trackAgentWork(ID, stopped::incrementAndGet);
                return false;
            }
            if (phase[0] == 2 && failWrite) {
                // Real journal I/O failure, confined to this fixture; the original file remains readable.
                try (var ignored = new JournalWriteFailure(f)) {
                    boolean failed = false;
                    try { f.colony.tick(); } catch (IOException expected) { failed = true; }
                    context.assertTrue(failed, "Prepared invalid journal path did not fail the death write");
                    context.assertTrue(person(WorldTransactionStore.open(f.file).state(), ID).get("health").getAsDouble() > 0,
                            "Injection did not leave the genuine pre-death on-disk state");
                    assertTerminal(context, f, stopped, ticket[0], stale[0]);
                }
                return false;
            }
            f.colony.tick();
            // Read immediately after the native callback's tick: no close/save/reopen has repaired it yet.
            var durable = WorldTransactionStore.open(f.file).state();
            assertDeadState(context, durable);
            context.assertTrue(durable.get("tick").getAsLong() < 100,
                    "Mortality test accidentally relied on the ordinary hundred-tick autosave");
            if (!failWrite && phase[0] == 2)
                context.assertTrue(durable.get("tick").getAsLong() == (age ? 20 : 1),
                        "Death did not occur at the next explicitly prepared physical step");
            assertTerminal(context, f, stopped, ticket[0], stale[0]);
            if (phase[0] <= (failWrite ? 4 : 3)) { f.reopen(); return false; }
            context.assertTrue(f.colony.residents().size() == 1 && f.entity(OTHER).isAlive(),
                    "Natural death or disk recovery recreated the deceased or lost the survivor");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void discardedProjectionAndPausePreserveIdentityButPauseRevokesOutstandingWork(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-discard-pause", state -> { });
        LiveResident[] discarded = {null};
        var stopped = new AtomicInteger();
        int[] phase = {0};
        run(context, f, () -> {
            f.colony.tick();
            if (phase[0]++ == 0) {
                f.colony.setPaused(false);
                discarded[0] = f.entity(ID);
                discarded[0].discard(); // Same harmless projection removal used on chunk unload/close.
                context.assertTrue(!discarded[0].physicallyDead(), "A plain projection discard became native death");
                return false;
            }
            if (phase[0] == 2) {
                var returned = f.entity(ID);
                context.assertTrue(returned != discarded[0] && returned.getUuid().equals(discarded[0].getUuid())
                                && returned.isAlive() && deathEvents(f.state()) == 0,
                        "Projection recreation changed a living identity or reported biological death");
                var pending = f.colony.trackAgentWork(ID, stopped::incrementAndGet);
                f.colony.setPaused(true);
                context.assertTrue(stopped.get() == 1 && !pending.active() && !pending.complete(),
                        "Paused work stayed active or accepted a late completion");
                assertRejectedWork(context, f, "Paused colony admitted new agent work");
                context.assertTrue(person(f.state(), ID).get("health").getAsDouble() > 0 && deathEvents(f.state()) == 0,
                        "Pause killed the living identity");
                f.colony.setPaused(false);
                var completed = f.colony.trackAgentWork(ID, stopped::incrementAndGet);
                context.assertTrue(completed.active() && completed.complete() && !completed.active() && !completed.complete(),
                        "Surviving identity could not acquire and normally complete fresh work exactly once");
                f.colony.setPaused(true);
                context.assertTrue(stopped.get() == 1, "A normally completed ticket was cancelled again");
                f.reopen();
                return false;
            }
            context.assertTrue(f.colony.residents().size() == 2 && f.entity(ID).isAlive() && deathEvents(f.state()) == 0,
                    "Discard/pause became a persistent tombstone on disk reopen");
            assertCargo(context, f);
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void reentrantCloseWaitsForEveryStopCallbackBeforeReleasingResidentsAndInventory(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-close-reentry", state -> { });
        var stopped = new AtomicInteger();
        boolean[] secondSawOwnedLiveState = {false};
        boolean[] secondSawBlockedExecution = {false};
        AgentWorkRegistry.Ticket[] jobs = new AgentWorkRegistry.Ticket[2];
        int[] phase = {0};
        run(context, f, () -> {
            f.colony.tick();
            if (phase[0]++ == 0) {
                f.colony.setPaused(false);
                var view = f.colony.observeAgent(ID, List.of());
                var pendingIntent = new Intent(view.token(), view.nextSequence(), Kind.WAIT, null);
                AgentWorkRegistry.StopAction callback = () -> {
                    if (stopped.incrementAndGet() == 1) {
                        try { f.colony.close(); }
                        catch (IOException failure) { throw new IllegalStateException("Nested close failed", failure); }
                    } else {
                        // Record without throwing: a regression must still release its fixture cleanly.
                        secondSawOwnedLiveState[0] = f.colony.residents().size() == 2
                                && f.colony.residents().stream().allMatch(entity -> entity.isAlive() && !entity.isRemoved())
                                && dev.genesis.fabric.live.LiveInventoryProtection.isBound(context.getWorld(), f.barrel)
                                && deathEvents(f.state()) == 0;
                        boolean observationBlocked = false, submissionBlocked = false;
                        try { f.colony.observeAgent(ID, List.of()); }
                        catch (IllegalStateException expected) { observationBlocked = true; }
                        try { f.colony.submitAgent(ID, pendingIntent); }
                        catch (IllegalStateException expected) { submissionBlocked = true; }
                        catch (IOException unexpected) { /* A different failure does not prove the closing guard. */ }
                        secondSawBlockedExecution[0] = observationBlocked && submissionBlocked
                                && !jobs[0].active() && !jobs[1].active()
                                && !jobs[0].complete() && !jobs[1].complete();
                    }
                };
                jobs[0] = f.colony.trackAgentWork(ID, callback);
                jobs[1] = f.colony.trackAgentWork(OTHER, callback);
                // No native tick occurs between callbacks; physical freeze must be complete when outer close returns.
                var actors = f.colony.residents();
                actors.forEach(entity -> { entity.setMovementSpeed(0.2f); entity.setVelocity(0.1, 0, 0); });
                f.colony.close();
                context.assertTrue(stopped.get() == 2 && secondSawOwnedLiveState[0] && secondSawBlockedExecution[0],
                        "Nested close released residents/inventory early or permitted actions/results during callbacks");
                context.assertTrue(!jobs[0].active() && !jobs[1].active() && !jobs[0].complete() && !jobs[1].complete(),
                        "Reentrant shutdown retained a job or accepted a late completion");
                context.assertTrue(f.colony.residents().isEmpty()
                                && !dev.genesis.fabric.live.LiveInventoryProtection.isBound(context.getWorld(), f.barrel),
                        "Successful outer close did not finish teardown after all callbacks returned");
                context.assertTrue(actors.stream().allMatch(entity -> entity.getNavigation().isIdle()
                                && entity.getVelocity().lengthSquared() == 0 && entity.getMovementSpeed() == 0),
                        "Outer close returned without freezing both actor projections");
                context.assertTrue(!f.state().get("paused").getAsBoolean()
                                && !WorldTransactionStore.open(f.file).state().get("paused").getAsBoolean(),
                        "Normal close changed the saved pause flag even though no callback requested a pause");
                assertCargo(context, f);
                f.reopen();
                return false;
            }
            context.assertTrue(f.colony.residents().size() == 2
                            && f.colony.residents().stream().allMatch(LiveResident::isAlive)
                            && deathEvents(f.state()) == 0 && stopped.get() == 2,
                    "Reentrant shutdown killed a living identity or invoked a stop callback again on reopen");
            assertCargo(context, f);
            return true;
        });
    }

    private static Intent beginCraft(TestContext context, Fixture f) throws IOException {
        var view = f.colony.observeAgent(ID, List.of());
        var result = f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.CRAFT, null, PLANKS, 1));
        context.assertTrue(result.accepted() && person(f.state(), ID).get("task").getAsString().equals("AGENT_CRAFT"),
                "Prepared paid crafting task rejected: " + result.reason());
        var pending = f.colony.observeAgent(ID, List.of());
        return new Intent(pending.token(), pending.nextSequence(), Kind.WAIT, null);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_death", tickLimit = 100)
    public void deathDuringRealDepositDefersSaveAndPauseCallbacksUntilPaidAfterStateIsAdopted(TestContext context) throws Exception {
        var f = new Fixture(context, "agent-death-inside-deposit", state -> { });
        var stopped = new AtomicInteger();
        AgentWorkRegistry.Ticket[] ticket = {null};
        Intent[] stale = {null};
        long[] sequence = {0}, deathTick = {-1};
        boolean[] insideWrite = {false}, callbackSawAfterState = {false};
        int[] phase = {0};
        run(context, f, () -> {
            if (phase[0] == 0) {
                f.colony.tick(); f.colony.setPaused(false);
                var target = new Position(f.barrel.getX(), f.barrel.getY(), f.barrel.getZ());
                var view = f.colony.observeAgent(ID, List.of(target));
                var accepted = f.colony.submitAgent(ID, new Intent(view.token(), view.nextSequence(), Kind.DEPOSIT, target));
                context.assertTrue(accepted.accepted(), "Prepared real deposit rejected: " + accepted.reason());
                sequence[0] = accepted.sequence();
                var later = f.colony.observeAgent(ID, List.of());
                stale[0] = new Intent(later.token(), later.nextSequence(), Kind.WAIT, null);
                ticket[0] = f.colony.trackAgentWork(ID, () -> {
                    stopped.incrementAndGet();
                    var state = f.state();
                    callbackSawAfterState[0] = !insideWrite[0]
                            && person(state, ID).get("health").getAsDouble() == 0
                            && person(state, ID).getAsJsonObject("cargo").isEmpty()
                            && barrelLogs(f) == 1 && deathEvents(state) == 1;
                    try { f.colony.save(); f.colony.setPaused(true); }
                    catch (IOException failure) { throw new IllegalStateException("Deferred stop callback could not save/pause", failure); }
                });
                phase[0] = 1;
                return false;
            }
            if (phase[0] == 1) {
                if (person(f.state(), ID).get("work").getAsInt() != 11) { f.colony.tick(); return false; }
                try (var access = new DeathDuringWorldWrite(f, insideWrite, () -> {
                    // A real barrel after-image is already applied while the in-memory worker still owns the old cargo.
                    context.assertTrue(barrelLogs(f) == 1 && person(f.state(), ID).getAsJsonObject("cargo").get(LOG).getAsInt() == 1,
                            "Failure boundary was not between the native write and authoritative after-state adoption");
                    deathTick[0] = f.state().get("tick").getAsLong();
                    context.assertTrue(f.entity(ID).damage(context.getWorld().getDamageSources().generic(), 1000),
                            "Native death was not delivered from inside the real WAL world write");
                    context.assertTrue(!ticket[0].active() && stopped.get() == 0,
                            "Death did not revoke publication immediately or executed external code inside the world write");
                })) {
                    f.colony.tick();
                    context.assertTrue(access.triggered, "Deposit did not execute the wrapped native inventory write");
                }
                context.assertTrue(stopped.get() == 1 && callbackSawAfterState[0] && !ticket[0].complete(),
                        "Deferred death callback did not see the committed after-state exactly once");
                context.assertTrue(f.state().get("paused").getAsBoolean(), "Deferred pause was overwritten by the action's after-state");
                phase[0] = 2;
            } else f.colony.tick();
            assertDepositedDeath(context, f, sequence[0], deathTick[0]);
            var before = f.state();
            var rejected = f.colony.submitAgent(ID, stale[0]);
            context.assertTrue(!rejected.accepted() && rejected.reason().equals("RESIDENT_DEAD") && before.equals(f.state()),
                    "Post-commit death accepted an old result or changed committed resources");
            context.assertTrue(stopped.get() == 1 && !ticket[0].active(), "Disk reopen repeated a completed stop callback");
            if (phase[0]++ < 4) { f.reopen(); return false; }
            context.assertTrue(f.colony.residents().size() == 1 && f.entity(OTHER).isAlive(),
                    "World commit/death recovery resurrected its depositor or lost the unrelated resident");
            return true;
        });
    }

    private static void assertDepositedDeath(TestContext context, Fixture f, long sequence, long deathTick) throws IOException {
        var journal = WorldTransactionStore.open(f.file);
        context.assertTrue(journal.pending().isEmpty() && barrelLogs(f) == 1,
                "Real deposit was not durably checkpointed as one exact native log");
        for (var state : List.of(f.state(), journal.state())) {
            assertDeadState(context, state); assertDeathTick(context, state, deathTick);
            var experiences = person(state, ID).getAsJsonObject("agentExperience").getAsJsonArray("episodes");
            var experience = experiences.get(experiences.size() - 1).getAsJsonObject();
            context.assertTrue(experience.get("sequence").getAsLong() == sequence
                            && experience.getAsJsonObject("action").get("kind").getAsString().equals("DEPOSIT")
                            && experience.get("result").getAsString().equals("COMPLETED")
                            && experience.getAsJsonObject("before").getAsJsonObject("body").getAsJsonObject("cargo").get(LOG).getAsInt() == 1
                            && experience.getAsJsonObject("after").getAsJsonObject("cargo").isEmpty(),
                    "Death inside world commit restored stale cargo in personal experience or lost the paid outcome");
            context.assertTrue(person(state, ID).getAsJsonObject("cargo").isEmpty()
                            && person(state, OTHER).getAsJsonObject("cargo").isEmpty()
                            && state.getAsJsonObject("initialItems").get(LOG).getAsInt() == 1
                            && state.getAsJsonObject("initialItems").size() == 1
                            && state.getAsJsonObject("produced").isEmpty() && state.getAsJsonObject("crafted").isEmpty()
                            && state.getAsJsonObject("consumed").isEmpty()
                            && person(state, ID).get("agentSequence").getAsLong() == sequence,
                    "A reentrant save/pause restored pre-deposit cargo, spent resources or changed the accepted sequence");
        }
    }

    private static int barrelLogs(Fixture f) {
        var barrel = (BarrelBlockEntity) f.context.getWorld().getBlockEntity(f.barrel);
        int count = 0;
        for (int slot = 0; slot < barrel.size(); slot++) {
            var stack = barrel.getStack(slot);
            if (!stack.isEmpty() && !stack.isOf(Items.OAK_LOG)) throw new IllegalStateException("Unexpected fixture barrel item");
            count += stack.getCount();
        }
        return count;
    }

    private static void assertTerminal(TestContext context, Fixture f, AtomicInteger stopped,
                                       AgentWorkRegistry.Ticket ticket, Intent stale) throws IOException {
        assertTerminal(context, f, stopped, ticket, stale, false);
    }

    private static void assertTerminal(TestContext context, Fixture f, AtomicInteger stopped,
                                       AgentWorkRegistry.Ticket ticket, Intent stale, boolean closing) throws IOException {
        context.assertTrue(stopped.get() == 1 && !ticket.active() && !ticket.complete(),
                "Death did not stop pending work exactly once or accepted a late completed result");
        assertDeadState(context, f.state());
        expectUnavailable(context, () -> f.colony.observeAgent(ID), "Dead resident returned a default observation");
        expectUnavailable(context, () -> f.colony.observeAgent(ID, List.of()), "Dead resident returned a targeted observation");
        assertRejectedWork(context, f, "Dead resident accepted new asynchronous work");
        var before = f.state();
        if (closing) expectUnavailable(context, () -> f.colony.submitAgent(ID, stale),
                "Closing colony admitted a previously valid intention");
        else {
            var result = f.colony.submitAgent(ID, stale);
            context.assertTrue(!result.accepted() && result.reason().equals("RESIDENT_DEAD"),
                    "Dead resident did not reject a previously valid intention as RESIDENT_DEAD: " + result.reason());
        }
        context.assertTrue(before.equals(f.state()), "Rejected post-mortem intention mutated the snapshot");
        assertCargo(context, f);
    }

    private static void assertDeadState(TestContext context, JsonObject state) {
        var dead = person(state, ID);
        context.assertTrue(dead.get("health").getAsDouble() == 0 && dead.get("task").getAsString().equals("IDLE")
                        && dead.get("agentCount").getAsInt() == 0 && deathEvents(state) == 1,
                "Terminal identity, cancelled action or exactly-one durable death event is missing: " + dead);
        var biography = state.getAsJsonObject("society").getAsJsonArray("people").get(0).getAsJsonObject();
        context.assertTrue(!biography.get("alive").getAsBoolean(), "Dead physical identity remained socially alive");
    }

    private static void assertRejectedWork(TestContext context, Fixture f, String failure) {
        // Incoming rejected work has its own stop callback; it must not alter the old ticket's count.
        var rejectedStops = new AtomicInteger();
        expectUnavailable(context, () -> f.colony.trackAgentWork(ID, rejectedStops::incrementAndGet), failure);
        context.assertTrue(rejectedStops.get() == 1, "Rejected incoming work was left running or stopped more than once");
    }

    private static void assertDeathTick(TestContext context, JsonObject state, long expected) {
        var biography = state.getAsJsonObject("society").getAsJsonArray("people").get(0).getAsJsonObject();
        context.assertTrue(!biography.get("alive").getAsBoolean() && biography.get("deathTick").getAsLong() == expected,
                "Death identity or its original physical tick was lost/replaced during persistence");
    }

    private static void assertCargo(TestContext context, Fixture f) {
        var state = f.state();
        context.assertTrue(person(state, ID).getAsJsonObject("cargo").get(LOG).getAsInt() == 1
                        && person(state, ID).getAsJsonObject("cargo").size() == 1
                        && state.getAsJsonObject("initialItems").get(LOG).getAsInt() == 1
                        && state.getAsJsonObject("produced").isEmpty() && state.getAsJsonObject("crafted").isEmpty()
                        && state.getAsJsonObject("consumed").isEmpty()
                        && ((BarrelBlockEntity) context.getWorld().getBlockEntity(f.barrel)).isEmpty(),
                "Death, pause or replay spent, dropped or duplicated the explicitly supplied estate cargo");
    }

    private static long deathEvents(JsonObject state) {
        return java.util.stream.StreamSupport.stream(state.getAsJsonArray("history").spliterator(), false)
                .filter(event -> event.getAsString().contains(ID + " died")).count();
    }
    private static JsonObject person(JsonObject state, String id) {
        for (var entry : state.getAsJsonArray("residents")) {
            var resident = entry.getAsJsonObject();
            if (resident.get("id").getAsString().equals(id)) return resident;
        }
        throw new IllegalStateException("Missing fixture identity " + id);
    }
    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void expectUnavailable(TestContext context, Checked action, String failure) {
        boolean rejected = false;
        try { action.run(); }
        catch (IllegalStateException expected) { rejected = true; }
        catch (Exception unexpected) { throw new RuntimeException(unexpected); }
        context.assertTrue(rejected, failure);
    }
    @FunctionalInterface private interface Tick { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, Tick action) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { done[0] = true; f.close(); context.complete(); } }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(90, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Agent mortality timed out: " + f.colony.status());
            f.failed(failure); throw failure;
        });
    }

    /** Delegates real native writes, injecting mortality only at their synchronous callback boundary. */
    private static final class DeathDuringWorldWrite implements AutoCloseable {
        final Fixture fixture; final Field accessField; final WorldTransactionStore.WorldAccess original;
        boolean triggered;
        DeathDuringWorldWrite(Fixture fixture, boolean[] insideWrite, Checked death) throws Exception {
            this.fixture = fixture;
            accessField = LiveSettlement.class.getDeclaredField("access"); accessField.setAccessible(true);
            original = (WorldTransactionStore.WorldAccess) accessField.get(fixture.colony);
            accessField.set(fixture.colony, new WorldTransactionStore.WorldAccess() {
                @Override public String read(String key) throws IOException { return original.read(key); }
                @Override public void write(String key, String value) throws IOException {
                    insideWrite[0] = true;
                    try {
                        original.write(key, value);
                        if (!triggered && (key.equals("inventory") || key.startsWith("inventory/"))) {
                            triggered = true; death.run();
                        }
                    } catch (IOException | RuntimeException failure) { throw failure; }
                    catch (Exception failure) { throw new IOException("Injected native-death boundary failed", failure); }
                    finally { insideWrite[0] = false; }
                }
                @Override public void flush() throws IOException { original.flush(); }
            });
        }
        @Override public void close() throws IllegalAccessException { accessField.set(fixture.colony, original); }
    }

    /** No settings/permissions are changed: a regular file cannot serve as a journal's parent directory. */
    private static final class JournalWriteFailure implements AutoCloseable {
        final Object store; final Field pathField; final Object original;
        JournalWriteFailure(Fixture f) throws Exception {
            var storeField = LiveSettlement.class.getDeclaredField("store"); storeField.setAccessible(true);
            store = storeField.get(f.colony);
            pathField = WorldTransactionStore.class.getDeclaredField("path"); pathField.setAccessible(true);
            original = pathField.get(store);
            var blocker = f.file.resolveSibling(f.file.getFileName() + ".write-failure-fixture");
            Files.writeString(blocker, "Explicit test-only regular-file parent; retained as failure evidence.\n");
            pathField.set(store, blocker.resolve("unwritable-journal.json"));
        }
        @Override public void close() throws IllegalAccessException { pathField.set(store, original); }
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel; final Path file;
        LiveSettlement colony; boolean closed;
        Fixture(TestContext context, String name, Consumer<JsonObject> edit) throws IOException {
            this.context = context; barrel = SettlementFixture.prepare(context);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, 2, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", "gametest-death"); colony.close();
                var journal = WorldTransactionStore.open(file); var state = journal.state();
                // Explicit initial resources, never counterfeit harvested/crafted output.
                state.getAsJsonObject("initialItems").addProperty(LOG, 1);
                person(state, ID).getAsJsonObject("cargo").addProperty(LOG, 1);
                for (int i = 0; i < 2; i++) {
                    var resident = state.getAsJsonArray("residents").get(i).getAsJsonObject();
                    var start = barrel.south(3).east(i * 3);
                    resident.addProperty("x", start.getX() + 0.5); resident.addProperty("y", start.getY());
                    resident.addProperty("z", start.getZ() + 0.5);
                }
                edit.accept(state); journal.updateState(state);
                colony = LiveSettlement.open(context.getWorld().getServer(), file);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        JsonObject state() { return colony.snapshot(); }
        LiveResident entity(String id) {
            return colony.residents().stream().filter(entity -> entity.residentId().equals(id)).findFirst().orElseThrow();
        }
        void reopen() throws IOException {
            colony.close(); colony = LiveSettlement.open(context.getWorld().getServer(), file);
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (!closed) { closed = true; colony.close(); } }
    }
}
