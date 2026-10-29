package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicy;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

class PhysicalAgentTrainingTest {
    @Test void deterministicTrainingUsesDistinctSeedSplitsAndReportsItsConstantBaseline() {
        long deadline = System.nanoTime() + 30_000_000_000L;
        var training = PhysicalAgentTraining.curriculum(1_001, 2, deadline);
        var heldout = PhysicalAgentTraining.curriculum(9_001, 1, deadline);
        var config = new PhysicalAgentTraining.Config(8, 2, 1, 30);
        var first = PhysicalAgentTraining.train(training, heldout, config, deadline);
        var repeated = PhysicalAgentTraining.train(training, heldout, config, deadline);
        assertEquals(first.model().encode(), repeated.model().encode());
        assertEquals(first.model().sha256(), CandidatePolicy.decode(first.model().encode()).sha256());
        assertEquals(48, first.training().observations()); assertEquals(24, first.heldout().observations());
        assertEquals(training.stream().mapToInt(e -> e.rows().size()).sum() * 8, first.sampleUpdates());
        assertTrue(first.sampleUpdates() <= PhysicalAgentTraining.MAX_UPDATES);
        assertTrue(first.heldout().agreement() > first.heldout().constantWaitAgreement());
        assertTrue(first.heldout().supportedBestKinds() > 1);
        assertEquals(16, first.heldout().memoryObservations());
        assertEquals(9, first.heldout().fullMemoryObservations());
        assertEquals(4, first.heldout().satiationPairs());
        assertTrue(first.heldout().bestConstantKindAgreement() >= first.heldout().constantWaitAgreement());
        assertTrue(Double.isFinite(first.heldout().withoutMemoryUtilityRegret()));
        for (var example : heldout) assertTrue(CandidatePolicy.candidates(example.observation()).contains(first.model().decide(example.observation()).intent()));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentTraining.train(training, training, config, deadline));
    }

    @Test void curriculumAndFitCannotIgnoreDeadlineOrInterruption() {
        assertThrows(IllegalStateException.class, () -> PhysicalAgentTraining.curriculum(1, 1, System.nanoTime() - 1));
        try {
            Thread.currentThread().interrupt();
            assertThrows(CancellationException.class, () -> PhysicalAgentTraining.curriculum(1, 1, Long.MAX_VALUE));
        } finally { Thread.interrupted(); }
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentTraining.Config(65, 1, 1, 10));
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentTraining.Config(1, 65, 1, 10));
    }

    @Test void trainingRowsDefensivelyOwnTheirFeatures() {
        var example = PhysicalAgentTraining.curriculum(42, 1, System.nanoTime() + 10_000_000_000L).getFirst();
        var row = example.rows().getFirst();
        double original = row.features()[0];
        double[] escaped = row.features(); escaped[0] = 999;
        assertEquals(original, row.features()[0]);
    }

    @Test void fullHistoryCounterfactualsHoldExperienceAndSceneFixedWhileChangingOnlyCurrentNeed() {
        var examples = PhysicalAgentTraining.curriculum(42, 1, System.nanoTime() + 10_000_000_000L);
        for (int scenario = 16; scenario < 24; scenario += 2) {
            var hungry = examples.get(scenario).observation();
            var satiated = examples.get(scenario + 1).observation();
            assertEquals(8, hungry.memory().episodes().size());
            assertEquals(hungry.memory(), satiated.memory());
            assertEquals(hungry.blocks(), satiated.blocks());
            assertEquals(hungry.position(), satiated.position());
            assertEquals(hungry.cargo(), satiated.cargo());
            assertEquals(CandidatePolicy.candidates(hungry), CandidatePolicy.candidates(satiated));
            var remembered = hungry.memory().episodes().getLast().action().kind();
            var candidate = CandidatePolicy.candidates(hungry).stream().filter(action -> action.kind() == remembered).findFirst().orElseThrow();
            assertTrue(PhysicalAgentTraining.syntheticUtility(hungry, candidate) > PhysicalAgentTraining.syntheticUtility(satiated, candidate));
        }
    }
}
