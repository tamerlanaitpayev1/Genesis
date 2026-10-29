package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class SelectionDiagnosticTest {
    private static final String TOKEN = "secret-issued-authority-lease-not-for-diagnostics";
    private static Observation view() {
        return new Observation(TOKEN, "resident-1", 20, 2, new Position(0,64,0), new Needs(20,30,40,100),
                Map.of("minecraft:oak_log",2), List.of(new SeenBlock(new Position(1,63,0),"minecraft:dirt"),
                new SeenBlock(new Position(1,64,0),"minecraft:air"), new SeenBlock(new Position(1,65,0),"minecraft:air"),
                new SeenBlock(new Position(-1,64,0),"minecraft:water")), "IDLE", new Feedback("AGENT",1,"COMPLETED",""),
                AgentExperience.empty("resident-1"), AgentEquipment.observed(Map.of()));
    }

    @Test void zeroWeightV1AndV2KeepFirstTieAndCanonicalBytesWithAllActualCandidateScores() {
        var first = CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]);
        var second = CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]);
        for (AgentPolicy policy : List.of(first,second)) {
            String encoded = policy.encode(), hash = policy.sha256(); var capture = new SelectionDiagnostic.Capture();
            var plain = policy.decide(view());
            var observed = policy instanceof CandidatePolicy p ? p.decide(view(),capture) : ((CandidatePolicyV2)policy).decide(view(),capture);
            assertEquals(plain,observed); assertEquals(Kind.WAIT,observed.intent().kind());
            var result = capture.snapshot(); assertTrue(result.complete()); assertEquals(0,result.selected().candidateIndex());
            assertEquals(observed.candidateCount(),result.candidates().size()); assertEquals(encoded,policy.encode()); assertEquals(hash,policy.sha256());
            assertTrue(result.candidates().stream().allMatch(row -> row.baseScore()==0 && row.personalAdjustment()==0 && row.totalScore()==0));
            assertFalse(result.toString().contains(TOKEN)); assertNull(result.selected().receipt());
            assertThrows(UnsupportedOperationException.class,()->result.candidates().clear());
        }
    }

    @Test void personalRowsContainTheActualArithmeticAndActualSelectedReceiptWithoutChangingSelection() {
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()];
        for(int i=0;i<weights.length;i++) weights[i]=(i%7-3)*.125;
        var base=CandidatePolicyV2.fromWeights(weights); var adapter=new PersonalPolicyAdapter(base);
        var residual=new ArrayList<Double>(java.util.Collections.nCopies(weights.length,0.0)); residual.set(0,.03);
        var own=new PersonalLearning.State("resident-1",adapter.contract(),1,1,1,PersonalLearning.Status.ACTIVE,residual,null,"a".repeat(64));
        var capture=new SelectionDiagnostic.Capture(); var plain=adapter.select(view(),own); var observed=adapter.select(view(),own,capture);
        assertEquals(plain,observed); var snapshot=capture.snapshot(); assertTrue(snapshot.complete());
        assertEquals(observed.receipt(),snapshot.selected().receipt());
        var candidates=CandidatePolicyV2.candidates(view()); assertEquals(candidates.size(),snapshot.candidates().size());
        for(int i=0;i<candidates.size();i++) {
            var raw=CandidatePolicyV2.features(view(),candidates.get(i)); var row=snapshot.candidates().get(i);
            assertEquals(base.score(raw),row.baseScore(),0); assertEquals(PersonalLearning.adjustment(own,raw),row.personalAdjustment(),0);
            assertEquals(row.baseScore()+row.personalAdjustment(),row.totalScore(),0);
            assertEquals(candidates.get(i).kind(),row.action().kind()); assertEquals(candidates.get(i).target(),row.action().target());
        }
        assertFalse(snapshot.toString().contains(TOKEN)); assertEquals(1,own.updates());
    }

    @Test void badOrOversizedCaptureIsMarkedIncompleteWithoutChangingTheModelDecision() {
        var base=CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]);
        var capture=new SelectionDiagnostic.Capture(); var intent=new Intent(TOKEN,2,Kind.WAIT,null);
        for(int i=0;i<=SelectionDiagnostic.MAX_CANDIDATES;i++) capture.candidate(intent,0,0,0);
        assertFalse(capture.snapshot().complete()); assertFalse(capture.snapshot().fault().isEmpty());
        assertEquals(base.decide(view()),base.decide(view(),capture));
        assertEquals(SelectionDiagnostic.MAX_CANDIDATES,capture.snapshot().candidates().size());
    }
}
