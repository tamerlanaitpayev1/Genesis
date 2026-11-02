package dev.genesis.core.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Pure immutable adapter. Existing v1/v2 models, canonical bytes and candidate sets are unchanged. */
public final class PersonalPolicyAdapter {
    public record Selection(CandidatePolicy.Decision decision, PersonalLearning.Receipt receipt) {
        public Selection { Objects.requireNonNull(decision); Objects.requireNonNull(receipt); }
    }
    private final AgentPolicy base;
    private final PersonalLearning.Contract contract;
    public PersonalPolicyAdapter(AgentPolicy base) { this.base = Objects.requireNonNull(base); contract = PersonalLearning.contractFor(base); }
    public PersonalLearning.Contract contract() { return contract; }
    public PersonalLearning.State fresh(String ownerId, long currentSequence) { return PersonalLearning.fresh(ownerId, contract, currentSequence); }

    public Selection select(Observation view, PersonalLearning.State own) { return select(view, own, null); }

    public Selection select(Observation view, PersonalLearning.State own, SelectionDiagnostic.Capture capture) {
        Objects.requireNonNull(view); Objects.requireNonNull(own); interrupted();
        if (!view.residentId().equals(own.ownerId()) || !contract.equals(own.contract())) throw new IllegalArgumentException("Personal owner/base contract differs");
        if (own.status() == PersonalLearning.Status.DEAD || view.needs().health() <= 0 || view.spatialMemory().dead()
                || !view.memory().episodes().isEmpty() && view.memory().episodes().getLast().result().equals("DIED"))
            throw new IllegalArgumentException("Dead lives cannot select actions");
        if (own.pending() != null || view.nextSequence() <= own.lastResolvedSequence()) throw new IllegalArgumentException("Resolve accepted personal sample before another selection");
        List<Intent> choices = base instanceof CandidatePolicy ? CandidatePolicy.candidates(view)
                : base instanceof CandidatePolicyV2 ? CandidatePolicyV2.candidates(view)
                : base instanceof CandidatePolicyV3 ? CandidatePolicyV3.candidates(view) : CandidatePolicyV4.candidates(view);
        Intent best = null; double[] selectedRaw = null; double bestScore = Double.NEGATIVE_INFINITY, selectedBase = 0;
        for (Intent candidate : choices) {
            interrupted();
            double[] raw = base instanceof CandidatePolicy ? CandidatePolicy.features(view, candidate)
                    : base instanceof CandidatePolicyV2 ? CandidatePolicyV2.features(view, candidate)
                    : base instanceof CandidatePolicyV3 ? CandidatePolicyV3.features(view, candidate) : CandidatePolicyV4.features(view, candidate);
            double predicted = base instanceof CandidatePolicy first ? first.score(raw)
                    : base instanceof CandidatePolicyV2 second ? second.score(raw)
                    : base instanceof CandidatePolicyV3 third ? third.score(raw) : ((CandidatePolicyV4) base).score(raw);
            double adjustment = PersonalLearning.adjustment(own, raw);
            double score = predicted + adjustment;
            if (capture != null) capture.candidate(candidate, predicted, adjustment, score);
            if (best == null || score > bestScore) { best = candidate; bestScore = score; selectedBase = predicted; selectedRaw = raw; }
        }
        if (best == null) throw new IllegalStateException("Base policy produced no candidates");
        var selectedFeatures = new ArrayList<Double>(selectedRaw.length);
        for (double value : selectedRaw) selectedFeatures.add(value);
        var receipt = new PersonalLearning.Receipt(own.ownerId(), contract, own.revision(), best.sequence(),
                new AgentExperience.Body(view.tick(), view.position(), view.needs(), view.cargo(), view.equipment()),
                new AgentExperience.Action(best.kind(), best.target(), best.resourceId(), best.count()), selectedFeatures, selectedBase);
        var selection = new Selection(new CandidatePolicy.Decision(best, bestScore, choices.size(), base.sha256()), receipt);
        if (capture != null) capture.selected(selection.decision(), receipt);
        return selection;
    }
    private static void interrupted() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("Personal selection interrupted"); }
}
