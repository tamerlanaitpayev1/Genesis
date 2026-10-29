package dev.genesis.ai;

import dev.genesis.core.agent.*;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Recorder and interface tests on separate fixture seed17. No experiment/training or policy-quality claim. */
class PhysicalAgentGeometryProbeV3Test {
    @Test void fixedSeenSeedsAndActionBoundCannotExpandIntoNewFinalEvaluation() {
        assertEquals(List.of(3_900_001L, 3_900_002L, 3_900_003L, 3_900_004L, 4_100_001L, 4_100_002L, 4_100_003L, 4_100_004L), PhysicalAgentGeometryProbeV3.SEEDS);
        assertEquals(PhysicalAgentGeometryProbeV3.MAX_TOTAL_ACTIONS, PhysicalAgentGeometryProbeV3.SEEDS.size() * 3 * 2 * PhysicalAgentGeometryProbeV3.ACTIONS_PER_EPISODE);
        assertDoesNotThrow(() -> PhysicalAgentGeometryProbeV3.requireExpectedSensor(Map.of("--expected-sensor-contract", AgentSensorV3.CONTRACT)));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentGeometryProbeV3.requireExpectedSensor(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentGeometryProbeV3.requireExpectedSensor(Map.of("--expected-sensor-contract", "another-geometry")));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentGeometryProbeV3.requireExpectedSensor(Map.of("--expected-sensor-hash", "0".repeat(64))));
    }

    @Test void warmModelIsAnExactPrefixCopyAndHasNoInventedExplorationWeights() {
        double[] values = new double[243]; for (int i = 0; i < values.length; i++) values[i] = i / 243.0;
        var old = CandidatePolicyV2.fromWeights(values); var warm = PhysicalAgentGeometryProbeV3.warm(old);
        assertArrayEquals(old.weights(), Arrays.copyOf(warm.weights(), 243)); assertArrayEquals(new double[13], Arrays.copyOfRange(warm.weights(), 243, 256));
        assertEquals(old.encode(), CandidatePolicyV2.fromWeights(values).encode());
    }

    @Test void explicitOldRevisionPreservesTheOriginalWorldAndUnknownRevisionFailsClosed() {
        var direct = new SyntheticResidualWorld(17, 0); var adapted = PhysicalAgentGeometryProbeV3.world("old-diagnostic", 17, 0);
        assertEquals(direct.observe(false), adapted.observe(false)); assertEquals(direct.metrics(), adapted.metrics());
        var view = direct.observe(false); var action = new Intent(view.token(), view.nextSequence(), Kind.WAIT, null);
        assertEquals(direct.execute(view, action, "adapter-fixture"), adapted.execute(adapted.observe(false), action, "adapter-fixture"));
        assertEquals(direct.lastOutcome(), adapted.lastOutcome()); assertEquals(direct.lastResourceDeltas(), adapted.lastResourceDeltas());
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentGeometryProbeV3.world("implicit-latest", 17, 0));
    }

    @Test void correctedStepsIsExplicitAndDoesNotRetroactivelyChangeTheFlatGrassRevision() {
        var historical = new SyntheticGrassWorld(17, 0); var oldMode = PhysicalAgentGeometryProbeV3.world("corrected-grass", 17, 0);
        assertEquals(historical.observe(false), oldMode.observe(false)); assertEquals(historical.metrics(), oldMode.metrics());
        var stepMode = PhysicalAgentGeometryProbeV3.world("corrected-steps", 17, 0); var before = stepMode.observe(false);
        var barrel = before.blocks().stream().filter(cell -> cell.blockId().equals("minecraft:barrel")).findFirst().orElseThrow().position();
        Position top = new Position(barrel.x(), barrel.y() + 1, barrel.z());
        var action = new Intent(before.token(), before.nextSequence(), Kind.MOVE, top);
        var oldBefore = oldMode.observe(false);
        oldMode.execute(oldBefore, new Intent(oldBefore.token(), oldBefore.nextSequence(), Kind.MOVE, top), "explicit-world-unit");
        stepMode.execute(before, action, "explicit-world-unit");
        assertEquals("NO_ROUTE", oldMode.lastReason()); assertEquals("CANCELLED", oldMode.lastOutcome().result());
        assertEquals("COMPLETED", stepMode.lastOutcome().result()); assertEquals(top, stepMode.lastOutcome().after().position());
        assertTrue(PhysicalAgentGeometryProbeV3.worldDescription("corrected-grass").contains("flat-only"));
        assertTrue(PhysicalAgentGeometryProbeV3.worldDescription("corrected-steps").contains("vertical"));
    }

    @Test void tracePreservesActualCandidateOrderScoresTargetsAndSelectedObservedFacts() {
        var world = new SyntheticResidualWorld(17, 0); var view = world.observe(false);
        // Fixed unit fixture picks an observed DRINK; this is not an evaluated/trained artifact.
        double[] weights = new double[256]; weights[CandidatePolicyV3.FEATURES.indexOf("drink.bias")] = 1;
        var model = CandidatePolicyV3.fromWeights(weights); var capture = new SelectionDiagnostic.Capture();
        var decision = model.decide(view, capture); var snapshot = capture.snapshot();
        var trace = PhysicalAgentGeometryProbeV3.decisionTrace(view, decision, snapshot);
        assertEquals(decision.candidateCount(), trace.get("candidateCount")); assertEquals(snapshot.selected().candidateIndex(), trace.get("selectedIndex"));
        assertEquals(true, trace.get("firstMaxConsistent")); assertEquals(decision.score(), trace.get("selectedScore"));
        List<?> encoded = (List<?>) trace.get("candidateRows"), blockIds = (List<?>) trace.get("observedBlockIds");
        for (int i = 0; i < encoded.size(); i++) {
            List<?> row = (List<?>) encoded.get(i); var actual = snapshot.candidates().get(i);
            assertEquals(actual.action().kind().name(), row.get(0));
            assertEquals(Double.doubleToLongBits(actual.totalScore()), Double.doubleToLongBits(((Number) row.get(4)).doubleValue()));
            Position target = actual.action().target();
            if (target == null) { assertNull(row.get(1)); assertNull(row.get(5)); }
            else {
                assertEquals(List.of(target.x() - view.position().x(), target.y() - view.position().y(), target.z() - view.position().z()), row.get(1));
                String id = view.blocks().stream().filter(block -> block.position().equals(target)).findFirst().orElseThrow().blockId();
                assertEquals(id, blockIds.get(((Number) row.get(5)).intValue()));
            }
        }
        assertEquals(Kind.DRINK, decision.intent().kind());
        assertEquals("minecraft:water", ((Map<?, ?>) trace.get("observedSelectedTarget")).get("blockId"));
        world.execute(view, decision.intent(), "probe-recorder-fixture");
        assertEquals("minecraft:water", ((Map<?, ?>) trace.get("observedSelectedTarget")).get("blockId"));
    }

    @Test void incompleteOrForeignCaptureCannotBecomeACompleteTrace() {
        var view = new SyntheticResidualWorld(17, 0).observe(true); var model = CandidatePolicyV2.fromWeights(new double[243]);
        var capture = new SelectionDiagnostic.Capture(); var decision = model.decide(view, capture);
        assertThrows(IllegalStateException.class, () -> PhysicalAgentGeometryProbeV3.decisionTrace(view, decision, new SelectionDiagnostic.Capture().snapshot()));
        var wrong = new CandidatePolicy.Decision(new Intent("foreign", decision.intent().sequence(), Kind.WAIT, null), decision.score(), decision.candidateCount(), decision.modelHash());
        assertThrows(IllegalStateException.class, () -> PhysicalAgentGeometryProbeV3.decisionTrace(view, wrong, capture.snapshot()));
    }

    @Test void aNullTargetIsLoggedAsNoObservedBlockAndHelpDoesNotExecuteWorlds() throws Exception {
        var view = new SyntheticResidualWorld(17, 0).observe(true); var model = CandidatePolicyV2.fromWeights(new double[243]);
        var capture = new SelectionDiagnostic.Capture(); var decision = model.decide(view, capture);
        assertEquals(Kind.WAIT, decision.intent().kind());
        assertNull(PhysicalAgentGeometryProbeV3.decisionTrace(view, decision, capture.snapshot()).get("observedSelectedTarget"));
        var output = new ByteArrayOutputStream();
        assertEquals(0, PhysicalAgentGeometryProbeV3.run(new String[]{"--help"}, new PrintStream(output)));
        assertTrue(output.toString().contains("no training or promotion"));
    }
}
