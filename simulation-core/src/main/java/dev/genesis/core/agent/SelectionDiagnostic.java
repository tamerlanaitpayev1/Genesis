package dev.genesis.core.agent;

import java.util.ArrayList;
import java.util.List;

/** Passive capture of values from the actual scoring loop. Never runs a policy or retains authority tokens. */
public final class SelectionDiagnostic {
    public static final int MAX_CANDIDATES = 128;
    private SelectionDiagnostic() { }

    public record Candidate(int index, AgentExperience.Action action, double baseScore,
                            double personalAdjustment, double totalScore) { }
    public record Selected(long sequence, AgentExperience.Action action, double score, String modelHash,
                           int declaredCandidateCount, int candidateIndex, PersonalLearning.Receipt receipt) { }
    public record Snapshot(List<Candidate> candidates, Selected selected, boolean complete, String fault) {
        public Snapshot { candidates = List.copyOf(candidates); }
    }

    /** One worker owns this object; read snapshot only after that worker's actual EXITED barrier. */
    public static final class Capture {
        private final ArrayList<Candidate> rows = new ArrayList<>();
        private Selected selected;
        private String fault = "";

        void candidate(WorldAgentProtocol.Intent intent, double base, double adjustment, double total) {
            if (!fault.isEmpty()) return;
            try {
                if (selected != null || rows.size() >= MAX_CANDIDATES || intent == null
                        || !Double.isFinite(base) || !Double.isFinite(adjustment) || !Double.isFinite(total)) {
                    fail("INVALID_CANDIDATE_CAPTURE"); return;
                }
                rows.add(new Candidate(rows.size(), action(intent), base, adjustment, total));
            } catch (RuntimeException invalid) { fail("INVALID_CANDIDATE_CAPTURE"); }
        }

        void selected(CandidatePolicy.Decision decision, PersonalLearning.Receipt receipt) {
            if (!fault.isEmpty()) return;
            try {
                if (selected != null || decision == null || decision.intent() == null || rows.isEmpty()
                        || decision.candidateCount() != rows.size() || !Double.isFinite(decision.score())) {
                    fail("INVALID_SELECTED_CAPTURE"); return;
                }
                AgentExperience.Action action = action(decision.intent());
                int index = -1;
                for (Candidate row : rows) if (row.action().equals(action)
                        && Double.doubleToLongBits(row.totalScore()) == Double.doubleToLongBits(decision.score())) {
                    index = row.index(); break;
                }
                if (index < 0) { fail("SELECTED_CANDIDATE_NOT_CAPTURED"); return; }
                selected = new Selected(decision.intent().sequence(), action, decision.score(), decision.modelHash(),
                        decision.candidateCount(), index, receipt);
            } catch (RuntimeException invalid) { fail("INVALID_SELECTED_CAPTURE"); }
        }

        private void fail(String reason) { if (fault.isEmpty()) fault = reason; }
        public Snapshot snapshot() { return new Snapshot(rows, selected, selected != null && fault.isEmpty(), fault); }
    }

    private static AgentExperience.Action action(WorldAgentProtocol.Intent intent) {
        return new AgentExperience.Action(intent.kind(), intent.target(), intent.resourceId(), intent.count());
    }
}
