package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class PersonalPolicyV3Test {
    private static Observation view(boolean sealed) {
        var origin = new Position(0, 64, 0);
        var memory = AgentSpatialMemory.empty("resident-1");
        return new Observation("test-authority-lease", "resident-1", 10, 1, origin, new Needs(30, 30, 20, 100),
                Map.of("minecraft:wooden_pickaxe", 1), AgentSensorV3.targets(origin).stream()
                .map(p -> new SeenBlock(p, p.y() == 63 ? "minecraft:dirt" : "minecraft:air")).toList(), "IDLE",
                new Feedback("AGENT", 0, "NONE", ""), AgentExperience.empty("resident-1"), AgentEquipment.observed(Map.of()),
                List.of(), List.of(), sealed ? AgentSpatialMemory.terminate(memory) : memory);
    }

    @Test void newFamilyHasItsOwnExactContractAndDoesNotReinterpretTheOldPrivateVector() {
        var old = CandidatePolicyV2.fromWeights(new double[243]);
        var model = CandidatePolicyV3.fromWeights(new double[256]);
        assertEquals(model.sha256(), AgentPolicy.decode(model.encode()).sha256());
        var adapter = new PersonalPolicyAdapter(model);
        assertEquals(3, adapter.contract().modelVersion()); assertEquals(256, adapter.contract().featureCount());
        assertTrue(PersonalLearning.compatible(adapter.contract()));
        assertEquals("b82aa92a01e8a3f8dee6c5d5d8ad535af49bae745759d3e0700a2f93522bb3c5", PersonalLearning.RULE_HASH);
        var oldOwn = new PersonalPolicyAdapter(old).fresh("resident-1", 0);
        assertThrows(IllegalArgumentException.class, () -> adapter.select(view(false), oldOwn));
        assertEquals(243, oldOwn.residual().size()); assertEquals(0, oldOwn.updates());
    }

    @Test void actualV3EquipSelectionRetainsAll256ReceiptFeaturesAndExactDiagnosticArithmetic() {
        double[] weights = new double[256]; weights[CandidatePolicy.FEATURES.size()] = 1;
        var model = CandidatePolicyV3.fromWeights(weights);
        var adapter = new PersonalPolicyAdapter(model); var own = adapter.fresh("resident-1", 0);
        var capture = new SelectionDiagnostic.Capture();
        var selected = adapter.select(view(false), own, capture);
        assertEquals(Kind.EQUIP, selected.decision().intent().kind());
        assertEquals(adapter.select(view(false), own), selected);
        assertEquals(256, selected.receipt().features().size());
        assertEquals(1, selected.receipt().baseScore()); assertTrue(capture.snapshot().complete());
        assertEquals(selected.receipt(), capture.snapshot().selected().receipt());
        var choices = CandidatePolicyV3.candidates(view(false));
        for (int i = 0; i < choices.size(); i++) {
            var row = capture.snapshot().candidates().get(i);
            assertEquals(model.score(CandidatePolicyV3.features(view(false), choices.get(i))), row.baseScore(), 0);
            assertEquals(row.baseScore() + row.personalAdjustment(), row.totalScore(), 0);
        }
        assertFalse(capture.snapshot().toString().contains("test-authority-lease"));
    }

    @Test void sealedSpatialLifeCannotBeReusedWithAnEarlierActivePersonalState() {
        var adapter = new PersonalPolicyAdapter(CandidatePolicyV3.fromWeights(new double[256]));
        assertThrows(IllegalArgumentException.class, () -> adapter.select(view(true), adapter.fresh("resident-1", 0)));
    }
}
