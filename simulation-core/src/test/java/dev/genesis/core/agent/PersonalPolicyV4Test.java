package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Integration of an explicitly hand-weighted test policy, not evidence of trained behaviour. */
class PersonalPolicyV4Test {
    private static Observation view() {
        var origin = new Position(0, 64, 0);
        return new Observation("private-test-authority", "resident-1", 10, 1, origin,
                new Needs(70, 20, 15, 100), Map.of("minecraft:sweet_berries", 2),
                AgentSensorV3.targets(origin).stream().map(p -> new SeenBlock(p,
                        p.y() == 63 ? "minecraft:dirt" : "minecraft:air")).toList(), "IDLE",
                new Feedback("AGENT", 0, "NONE", ""), AgentExperience.empty("resident-1"),
                AgentEquipment.observed(Map.of()), List.of(), List.of(), AgentSpatialMemory.empty("resident-1"));
    }
    private static CandidatePolicyV4 eatingPolicy() {
        double[] weights = new double[CandidatePolicyV4.FEATURES.size()];
        weights[CandidatePolicyV4.FEATURES.indexOf("v4.eat_carried.bias")] = 1;
        return CandidatePolicyV4.fromWeights(weights);
    }

    @Test void newOwnFoodSelectionUsesExact320FeatureContractAndPassiveCapture() {
        var model = eatingPolicy(); var adapter = new PersonalPolicyAdapter(model);
        var state = adapter.fresh("resident-1", 0); var capture = new SelectionDiagnostic.Capture();
        var selection = adapter.select(view(), state, capture);
        assertEquals(Kind.EAT_CARRIED, selection.decision().intent().kind());
        assertEquals("minecraft:sweet_berries", selection.decision().intent().resourceId());
        assertNull(selection.decision().intent().target());
        assertEquals(1, selection.decision().intent().count());
        assertEquals(320, selection.receipt().features().size());
        assertEquals(4, adapter.contract().modelVersion());
        assertTrue(PersonalLearning.compatible(adapter.contract()));
        assertEquals(model.encode(), AgentPolicy.decode(model.encode()).encode());
        assertEquals(adapter.select(view(), state), selection);
        assertTrue(capture.snapshot().complete());
        assertEquals(selection.receipt(), capture.snapshot().selected().receipt());
        assertFalse(capture.snapshot().toString().contains("private-test-authority"));
        for (var row : capture.snapshot().candidates())
            assertEquals(row.baseScore() + row.personalAdjustment(), row.totalScore(), 0);
    }

    @Test void oldPrivateVectorsAndDeadLivesCannotBeSilentlyReused() {
        var old = new PersonalPolicyAdapter(CandidatePolicyV3.fromWeights(new double[256])).fresh("resident-1", 0);
        String before = old.sha256();
        var adapter = new PersonalPolicyAdapter(eatingPolicy());
        assertThrows(IllegalArgumentException.class, () -> adapter.select(view(), old));
        assertEquals(before, old.sha256()); assertEquals(256, old.residual().size());
        assertEquals("b82aa92a01e8a3f8dee6c5d5d8ad535af49bae745759d3e0700a2f93522bb3c5", PersonalLearning.RULE_HASH);
        var own = adapter.fresh("resident-1", 0);
        var dead = PersonalLearning.terminate(own);
        assertThrows(IllegalArgumentException.class, () -> adapter.select(view(), dead));
        assertThrows(IllegalArgumentException.class, () -> adapter.select(view(), adapter.fresh("resident-2", 0)));
    }
}
