package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit hand-weighted unit fixtures; these are not packaged-model or Minecraft trials. */
class PersonalLearningTest {
    private static final Position HOME = new Position(0, 64, 0), BARREL = new Position(1, 64, 0);
    private static final AgentEquipment.Snapshot EMPTY_EQUIPMENT = AgentEquipment.observed(Map.of());
    private static final List<SeenBlock> BLOCKS = List.of(new SeenBlock(BARREL, "minecraft:barrel"));

    private static AgentPolicy base(boolean second, double eatBias) {
        var names = second ? CandidatePolicyV2.FEATURES : CandidatePolicy.FEATURES;
        double[] values = new double[names.size()]; values[names.indexOf("eat.bias")] = eatBias;
        return second ? CandidatePolicyV2.fromWeights(values) : CandidatePolicy.fromWeights(values);
    }
    private static Observation view(String owner, long sequence, long tick, Needs needs, Map<String, Integer> cargo, AgentExperience.State memory) {
        return new Observation("lease-" + sequence, owner, tick, sequence, HOME, needs, cargo, BLOCKS, "IDLE",
                new Feedback("AGENT", sequence - 1, "NONE", "fixture"), memory, EMPTY_EQUIPMENT);
    }
    private static AgentExperience.Body body(long tick, Needs needs, Map<String, Integer> cargo) {
        return new AgentExperience.Body(tick, HOME, needs, cargo, EMPTY_EQUIPMENT);
    }
    private record Trial(AgentPolicy base, PersonalPolicyAdapter adapter, PersonalLearning.State initial,
                         PersonalLearning.State pending, PersonalPolicyAdapter.Selection selection,
                         Observation observation, AgentExperience.State accepted) {
        AgentExperience.State finish(Needs needs, String result) {
            return AgentExperience.finish(accepted, selection.decision().intent().sequence(), body(20, needs, observation.cargo()), result);
        }
    }
    private static Trial trial(boolean second, double bias, Needs needs) {
        AgentPolicy base = base(second, bias); var adapter = new PersonalPolicyAdapter(base);
        var state = adapter.fresh("alice", 0); var memory = AgentExperience.empty("alice");
        var observation = view("alice", 1, 0, needs, Map.of(), memory);
        var selection = adapter.select(observation, state);
        var accepted = AgentExperience.begin(memory, observation, selection.decision().intent(), adapter.contract().controllerId(), body(1, needs, Map.of()));
        var pending = PersonalLearning.accept(state, selection.receipt(), accepted);
        return new Trial(base, adapter, state, pending, selection, observation, accepted);
    }

    @Test void exactFeaturesAndAllCandidatesArePreservedWithoutChangingEitherBaseArtifact() {
        for (boolean second : List.of(false, true)) {
            var trial = trial(second, .2, new Needs(90, 20, 10, 100));
            String original = trial.base().encode();
            assertEquals(trial.base().decide(trial.observation()), trial.selection().decision());
            var expected = second ? CandidatePolicyV2.features(trial.observation(), trial.selection().decision().intent())
                    : CandidatePolicy.features(trial.observation(), trial.selection().decision().intent());
            assertArrayEquals(expected, trial.selection().receipt().features().stream().mapToDouble(Double::doubleValue).toArray());
            assertEquals(0, trial.selection().receipt().expectedRevision());
            assertEquals(1, trial.pending().revision());
            assertSame(trial.pending(), PersonalLearning.accept(trial.pending(), trial.selection().receipt(), trial.accepted()));
            var finished = trial.finish(new Needs(55, 20, 10, 100), "COMPLETED");
            var update = PersonalLearning.propose(trial.pending(), finished);
            var learned = PersonalLearning.apply(trial.pending(), update).state();
            assertEquals(1, learned.updates()); assertNull(learned.pending());
            assertEquals(original, trial.base().encode());
            assertEquals(trial.base().sha256(), AgentPolicy.decode(original).sha256());
            assertThrows(UnsupportedOperationException.class, () -> trial.selection().receipt().features().set(0, 1.0));
        }
    }

    @Test void actualOwnCompletedOutcomeChangesRankingAndLeavesAnotherOwnerUntouched() {
        // Eating while already satiated has no need benefit. This explicit tiny model initially
        // prefers EAT; one completed own outcome should lower only Alice's personal estimate.
        var trial = trial(true, .001, new Needs(0, 0, 0, 100));
        assertEquals(Kind.EAT, trial.selection().decision().intent().kind());
        var finished = trial.finish(trial.observation().needs(), "COMPLETED");
        var learned = PersonalLearning.apply(trial.pending(), PersonalLearning.propose(trial.pending(), finished)).state();
        var next = view("alice", 2, 21, trial.observation().needs(), Map.of(), finished);
        assertEquals(Kind.WAIT, trial.adapter().select(next, learned).decision().intent().kind());
        var bob = trial.adapter().fresh("bob", 0); String unchanged = bob.sha256();
        var bobView = view("bob", 1, 0, trial.observation().needs(), Map.of(), AgentExperience.empty("bob"));
        assertEquals(Kind.EAT, trial.adapter().select(bobView, bob).decision().intent().kind());
        assertEquals(unchanged, bob.sha256()); assertEquals(0, bob.updates());
        assertThrows(IllegalArgumentException.class, () -> trial.adapter().select(next, bob));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(trial.pending(), new AgentExperience.State("bob", finished.episodes())));
    }

    @Test void proposalsAreDeterministicCompareAndSetAndReplayCannotLearnTwice() {
        var trial = trial(true, .2, new Needs(90, 20, 10, 100));
        var finished = trial.finish(new Needs(55, 20, 10, 100), "COMPLETED");
        var a = PersonalLearning.propose(trial.pending(), finished);
        var same = PersonalLearning.propose(trial.pending(), finished);
        assertEquals(a.sha256(), same.sha256()); assertEquals(a.residual(), same.residual());
        var alternate = PersonalLearning.propose(trial.pending(), trial.finish(new Needs(65, 20, 10, 100), "COMPLETED"));
        var result = PersonalLearning.apply(trial.pending(), a);
        assertEquals(PersonalLearning.ApplyStatus.APPLIED, result.status());
        assertEquals(1, result.state().updates()); assertEquals(1, result.state().lastResolvedSequence());
        var duplicate = PersonalLearning.apply(result.state(), same);
        assertEquals(PersonalLearning.ApplyStatus.ALREADY_APPLIED, duplicate.status()); assertSame(result.state(), duplicate.state());
        var stale = PersonalLearning.apply(result.state(), alternate);
        assertEquals(PersonalLearning.ApplyStatus.STALE, stale.status()); assertSame(result.state(), stale.state());
        var reconstructed = new PersonalLearning.State(result.state().ownerId(), result.state().contract(), result.state().revision(),
                result.state().lastResolvedSequence(), result.state().updates(), result.state().status(), result.state().residual(), null, result.state().lastUpdateHash());
        assertEquals(result.state().sha256(), reconstructed.sha256());
        assertEquals(PersonalLearning.ApplyStatus.ALREADY_APPLIED, PersonalLearning.apply(reconstructed, a).status());
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.apply(trial.adapter().fresh("bob", 0), a));
        var otherBase = new PersonalPolicyAdapter(base(true, .21));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.apply(otherBase.fresh("alice", 0), a));
    }

    @Test void pendingRejectedAndCancelledWorkCannotProduceAGradient() {
        var trial = trial(true, .2, new Needs(90, 20, 10, 100));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.accept(trial.initial(), trial.selection().receipt(), AgentExperience.empty("alice")));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(trial.pending(), trial.accepted()));
        assertThrows(IllegalArgumentException.class, () -> trial.adapter().select(trial.observation(), trial.pending()));
        var cancelled = trial.finish(new Needs(10, 10, 10, 100), "CANCELLED");
        var update = PersonalLearning.propose(trial.pending(), cancelled);
        assertEquals(PersonalLearning.Disposition.SKIPPED_CANCELLED, update.disposition()); assertEquals(0, update.reward());
        var resolved = PersonalLearning.apply(trial.pending(), update).state();
        assertEquals(0, resolved.updates()); assertEquals(trial.initial().residual(), resolved.residual()); assertNull(resolved.pending());
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.completedReward(cancelled.episodes().getLast()));
    }

    @Test void deathRevokesAlreadyComputedUpdatesAndNeverRunsATerminalGradient() {
        var trial = trial(true, .2, new Needs(90, 20, 10, 100));
        var update = PersonalLearning.propose(trial.pending(), trial.finish(new Needs(55, 20, 10, 100), "COMPLETED"));
        var dead = PersonalLearning.terminate(trial.pending());
        assertSame(dead, PersonalLearning.terminate(dead)); assertEquals(PersonalLearning.Status.DEAD, dead.status());
        var late = PersonalLearning.apply(dead, update);
        assertEquals(PersonalLearning.ApplyStatus.DEAD, late.status()); assertSame(dead, late.state());
        assertEquals(0, dead.updates()); assertEquals(trial.initial().residual(), dead.residual());
        assertThrows(IllegalArgumentException.class, () -> trial.adapter().select(trial.observation(), dead));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.accept(dead, trial.selection().receipt(), trial.accepted()));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(dead, trial.accepted()));
        var died = trial.finish(new Needs(90, 20, 10, 0), "DIED");
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(trial.pending(), died));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.completedReward(died.episodes().getLast()));
    }

    @Test void completedCancellationIntentAlsoSkipsLearningWithoutRewritingItsOutcome() {
        var ordinary = view("alice", 1, 0, new Needs(90, 20, 10, 100), Map.of(), AgentExperience.empty("alice"));
        var busy = new Observation(ordinary.token(), ordinary.residentId(), ordinary.tick(), ordinary.nextSequence(),
                ordinary.position(), ordinary.needs(), ordinary.cargo(), ordinary.blocks(), "AGENT_MOVE", ordinary.feedback(), ordinary.memory(), ordinary.equipment());
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()];
        weights[CandidatePolicyV2.FEATURES.indexOf("cancel.bias")] = 1;
        var adapter = new PersonalPolicyAdapter(CandidatePolicyV2.fromWeights(weights));
        var initial = adapter.fresh("alice", 0); var selected = adapter.select(busy, initial);
        assertEquals(Kind.CANCEL, selected.decision().intent().kind());
        var accepted = AgentExperience.begin(busy.memory(), busy, selected.decision().intent(), adapter.contract().controllerId(), body(1, busy.needs(), Map.of()));
        var pending = PersonalLearning.accept(initial, selected.receipt(), accepted);
        var completed = AgentExperience.finish(accepted, 1, body(2, busy.needs(), Map.of()), "COMPLETED");
        var update = PersonalLearning.propose(pending, completed);
        assertEquals(PersonalLearning.Disposition.SKIPPED_CANCELLED, update.disposition());
        assertEquals(0, PersonalLearning.apply(pending, update).state().updates());
        assertEquals("COMPLETED", completed.episodes().getLast().result());
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.completedReward(completed.episodes().getLast()));
    }

    @Test void budgetAndTotalScoreCapsRetainParametersWithoutInventingFallbackActions() {
        var adapter = new PersonalPolicyAdapter(base(true, .2)); var fresh = adapter.fresh("alice", 0);
        var values = new ArrayList<>(fresh.residual()); values.set(CandidatePolicyV2.FEATURES.indexOf("eat.bias"), .10);
        var capped = new PersonalLearning.State("alice", fresh.contract(), 20_000, PersonalLearning.MAX_UPDATES, PersonalLearning.MAX_UPDATES,
                PersonalLearning.Status.CAPPED, values, null, "");
        long sequence = PersonalLearning.MAX_UPDATES + 1L;
        var view = view("alice", sequence, 0, new Needs(90, 20, 10, 100), Map.of(), AgentExperience.empty("alice"));
        var selected = adapter.select(view, capped);
        assertEquals(.30, selected.decision().score(), 1e-12);
        var memory = AgentExperience.begin(view.memory(), view, selected.decision().intent(), fresh.contract().controllerId(), body(1, view.needs(), Map.of()));
        var pending = PersonalLearning.accept(capped, selected.receipt(), memory);
        var complete = AgentExperience.finish(memory, sequence, body(20, new Needs(55, 20, 10, 100), Map.of()), "COMPLETED");
        var update = PersonalLearning.propose(pending, complete);
        assertEquals(PersonalLearning.Disposition.SKIPPED_CAP, update.disposition());
        var finalState = PersonalLearning.apply(pending, update).state();
        assertEquals(capped.residual(), finalState.residual()); assertEquals(PersonalLearning.MAX_UPDATES, finalState.updates());
        assertEquals(PersonalLearning.Status.CAPPED, finalState.status());
        assertTrue(Math.abs(PersonalLearning.adjustment(finalState, Collections.nCopies(values.size(), 1.0))) <= PersonalLearning.MAX_SCORE_ADJUSTMENT);
    }

    @Test void projectionBoundsTheWholeVectorAndRejectsCorruptOrMutableInputs() {
        var trial = trial(true, .2, new Needs(90, 20, 10, 100)); var contract = trial.initial().contract();
        var values = new ArrayList<>(trial.initial().residual()); values.set(0, PersonalLearning.MAX_L1);
        var initial = new PersonalLearning.State("alice", contract, 0, 0, 0, PersonalLearning.Status.ACTIVE, values, null, "");
        values.set(0, 0.0); assertEquals(PersonalLearning.MAX_L1, initial.residual().getFirst(), 1e-12);
        var selection = trial.adapter().select(trial.observation(), initial);
        assertEquals(Kind.EAT, selection.decision().intent().kind());
        var accepted = AgentExperience.begin(trial.observation().memory(), trial.observation(), selection.decision().intent(), contract.controllerId(), body(1, trial.observation().needs(), Map.of()));
        var pending = PersonalLearning.accept(initial, selection.receipt(), accepted);
        var completed = AgentExperience.finish(accepted, 1, body(20, new Needs(0, 0, 0, 100), Map.of()), "COMPLETED");
        var projected = PersonalLearning.apply(pending, PersonalLearning.propose(pending, completed)).state();
        assertTrue(projected.residual().stream().mapToDouble(Math::abs).sum() <= PersonalLearning.MAX_L1 + 1e-12);
        var signs = projected.residual().stream().map(v -> v < 0 ? -1.0 : 1.0).toList();
        assertTrue(Math.abs(PersonalLearning.adjustment(projected, signs)) <= PersonalLearning.MAX_SCORE_ADJUSTMENT);
        assertThrows(IllegalArgumentException.class, () -> new PersonalLearning.State("alice", contract, 0, 0, 0, PersonalLearning.Status.ACTIVE,
                Collections.nCopies(contract.featureCount(), .15), null, ""));
        var invalid = new ArrayList<>(trial.initial().residual()); invalid.set(0, Double.NaN);
        assertThrows(IllegalArgumentException.class, () -> new PersonalLearning.State("alice", contract, 0, 0, 0, PersonalLearning.Status.ACTIVE, invalid, null, ""));
        assertThrows(IllegalArgumentException.class, () -> new PersonalLearning.Contract(2, contract.baseHash(), contract.featureHash(), PersonalLearning.MAX_FEATURES + 1, PersonalLearning.RULE_HASH));
        assertFalse(PersonalLearning.compatible(new PersonalLearning.Contract(2, contract.baseHash(), contract.featureHash(), contract.featureCount(), "0".repeat(64))));
    }

    @Test void retainedCancellationCanResolveAfterReplacementButMissingOrDeadHistoryCannotTrain() {
        var trial = trial(true, .2, new Needs(90, 20, 10, 100));
        var history = trial.finish(trial.observation().needs(), "CANCELLED");
        var next = view("alice", 2, 21, trial.observation().needs(), Map.of(), history);
        history = AgentExperience.begin(history, next, new Intent(next.token(), 2, Kind.WAIT, null), trial.adapter().contract().controllerId(), body(22, next.needs(), Map.of()));
        history = AgentExperience.finish(history, 2, body(23, next.needs(), Map.of()), "COMPLETED");
        var skipped = PersonalLearning.propose(trial.pending(), history);
        assertEquals(PersonalLearning.Disposition.SKIPPED_CANCELLED, skipped.disposition());
        var resolved = PersonalLearning.apply(trial.pending(), skipped).state();
        assertEquals(0, resolved.updates()); assertEquals(1, resolved.lastResolvedSequence());
        var replacementHistory = history;
        assertDoesNotThrow(() -> trial.adapter().select(view("alice", 3, 24, next.needs(), Map.of(), replacementHistory), resolved));

        var completed = trial.finish(new Needs(55, 20, 10, 100), "COMPLETED");
        var later = view("alice", 2, 21, new Needs(55, 20, 10, 100), Map.of(), completed);
        var laterAccepted = AgentExperience.begin(completed, later, new Intent(later.token(), 2, Kind.REST, null), trial.adapter().contract().controllerId(), body(22, later.needs(), Map.of()));
        var diedLater = AgentExperience.finish(laterAccepted, 2, body(23, new Needs(55, 20, 10, 0), Map.of()), "DIED");
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(trial.pending(), diedLater));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.skipForIntervention(trial.pending(), diedLater, PersonalLearning.Intervention.OPERATOR_COMMAND));
        var evicted = completed;
        for (int sequence = 2; sequence <= 9; sequence++) {
            long tick = 21 + (sequence - 2) * 3L;
            var current = view("alice", sequence, tick, later.needs(), Map.of(), evicted);
            evicted = AgentExperience.begin(evicted, current, new Intent(current.token(), sequence, Kind.WAIT, null), trial.adapter().contract().controllerId(), body(tick + 1, current.needs(), Map.of()));
            evicted = AgentExperience.finish(evicted, sequence, body(tick + 2, current.needs(), Map.of()), "COMPLETED");
        }
        var missing = evicted;
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(trial.pending(), missing));
    }

    @Test void interventionSkipsEligibilityWithoutRewritingActiveOrCompletedPhysicalEpisodes() {
        var trial = trial(true, .2, new Needs(90, 20, 10, 100));
        var unchanged = trial.accepted().episodes().getLast();
        var skip = PersonalLearning.skipForIntervention(trial.pending(), trial.accepted(), PersonalLearning.Intervention.OPERATOR_COMMAND);
        assertEquals(PersonalLearning.Disposition.SKIPPED_INTERVENTION, skip.disposition());
        assertEquals(PersonalLearning.Intervention.OPERATOR_COMMAND, skip.intervention()); assertEquals(0, skip.reward());
        assertNotEquals(skip.sha256(), PersonalLearning.skipForIntervention(trial.pending(), trial.accepted(), PersonalLearning.Intervention.LEARNING_DISABLED).sha256());
        var state = PersonalLearning.apply(trial.pending(), skip).state();
        assertEquals(0, state.updates()); assertNull(state.pending()); assertEquals(trial.initial().residual(), state.residual());
        assertEquals(unchanged, trial.accepted().episodes().getLast()); assertEquals("ACCEPTED", unchanged.result()); assertNull(unchanged.after());
        assertEquals(PersonalLearning.ApplyStatus.ALREADY_APPLIED, PersonalLearning.apply(state, skip).status());
        var completed = trial.finish(new Needs(55, 20, 10, 100), "COMPLETED");
        var lateGradient = PersonalLearning.propose(trial.pending(), completed);
        assertEquals(PersonalLearning.ApplyStatus.STALE, PersonalLearning.apply(state, lateGradient).status());
        var afterCompletion = PersonalLearning.skipForIntervention(trial.pending(), completed, PersonalLearning.Intervention.PROFILE_CHANGE);
        assertEquals(0, PersonalLearning.apply(trial.pending(), afterCompletion).state().updates());
        assertEquals("COMPLETED", completed.episodes().getLast().result());
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.skipForIntervention(trial.pending(), trial.accepted(), PersonalLearning.Intervention.NONE));
    }

    @Test void incompatibleSavedContractsRemainShapeValidFrozenAndSealable() {
        var trial = trial(true, .2, new Needs(90, 20, 10, 100)); var current = trial.initial().contract();
        var old = new PersonalLearning.Contract(2, current.baseHash(), current.featureHash(), current.featureCount(), "0".repeat(64));
        assertFalse(PersonalLearning.compatible(old));
        var selected = trial.selection().receipt();
        var oldReceipt = new PersonalLearning.Receipt("alice", old, 0, 1, selected.observedBody(), selected.action(), selected.features(), selected.baseScore());
        var frozen = new PersonalLearning.State("alice", old, 1, 0, 0, PersonalLearning.Status.ACTIVE,
                trial.initial().residual(), new PersonalLearning.Pending(oldReceipt, trial.accepted().episodes().getLast().accepted()), "");
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.fresh("alice", old, 0));
        assertThrows(IllegalArgumentException.class, () -> trial.adapter().select(trial.observation(), frozen));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(frozen, trial.finish(new Needs(55, 20, 10, 100), "COMPLETED")));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.adjustment(frozen, selected.features()));
        var skipped = PersonalLearning.skipForIntervention(frozen, trial.accepted(), PersonalLearning.Intervention.LEARNING_DISABLED);
        var preserved = PersonalLearning.apply(frozen, skipped).state();
        assertEquals(old, preserved.contract()); assertFalse(PersonalLearning.compatible(preserved.contract()));
        assertEquals(frozen.residual(), preserved.residual()); assertEquals(0, preserved.updates());
        var dead = PersonalLearning.terminate(frozen);
        assertEquals(PersonalLearning.Status.DEAD, dead.status()); assertEquals(old, dead.contract()); assertEquals(frozen.residual(), dead.residual());
        var future = new PersonalLearning.Contract(3, current.baseHash(), current.featureHash(), current.featureCount(), current.ruleHash());
        assertFalse(PersonalLearning.compatible(future));
    }

    @Test void actualTransferAccountingCannotRewardAWithdrawDepositLoop() {
        var memory = AgentExperience.empty("alice"); var needs = new Needs(20, 20, 10, 100);
        var empty = view("alice", 1, 0, needs, Map.of(), memory);
        var withdraw = new Intent(empty.token(), 1, Kind.WITHDRAW, BARREL, "minecraft:sweet_berries", 64);
        memory = AgentExperience.begin(memory, empty, withdraw, "fixture", body(1, needs, Map.of()));
        memory = AgentExperience.finish(memory, 1, body(10, needs, Map.of("minecraft:sweet_berries", 64)), "COMPLETED");
        double takeReward = PersonalLearning.completedReward(memory.episodes().getLast());
        var loaded = view("alice", 2, 11, needs, Map.of("minecraft:sweet_berries", 64), memory);
        memory = AgentExperience.begin(memory, loaded, new Intent(loaded.token(), 2, Kind.DEPOSIT, BARREL), "fixture", body(12, needs, loaded.cargo()));
        memory = AgentExperience.finish(memory, 2, body(20, needs, Map.of()), "COMPLETED");
        double putReward = PersonalLearning.completedReward(memory.episodes().getLast());
        assertTrue(takeReward < 0); assertTrue(putReward > 0); assertTrue(takeReward + putReward < 0);
    }

    @Test void cancellationIsCheckedAndTheDeathMetadataTransitionDoesNotNeedTraining() {
        var trial = trial(true, .2, new Needs(90, 20, 10, 100));
        var finished = trial.finish(new Needs(55, 20, 10, 100), "COMPLETED");
        try {
            Thread.currentThread().interrupt();
            assertThrows(CancellationException.class, () -> trial.adapter().select(trial.observation(), trial.initial()));
            assertThrows(CancellationException.class, () -> PersonalLearning.propose(trial.pending(), finished));
            assertEquals(PersonalLearning.Status.DEAD, PersonalLearning.terminate(trial.pending()).status());
        } finally { Thread.interrupted(); }
    }
}
