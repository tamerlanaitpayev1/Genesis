package dev.genesis.ai;

import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.WorldAgentProtocol.Kind;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.*;

class PhysicalAgentTrainingV2Test {
    @Test void fittingIsDeterministicSeparateAndReportsRealCoverageOfItsSyntheticTasks() {
        long deadline = System.nanoTime() + 60_000_000_000L;
        var train = PhysicalAgentTrainingV2.curriculum(12_001, 2, deadline);
        var heldout = PhysicalAgentTrainingV2.curriculum(82_001, 1, deadline);
        var config = new PhysicalAgentTrainingV2.Config(8, 2, 1, 60);
        var first = PhysicalAgentTrainingV2.train(train, heldout, config, deadline);
        var second = PhysicalAgentTrainingV2.train(train, heldout, config, deadline);
        assertEquals(first.model().encode(), second.model().encode());
        assertEquals(first.model().sha256(), AgentPolicy.decode(first.model().encode()).sha256());
        assertEquals(2, AgentPolicy.decode(first.model().encode()).version());
        assertEquals(160, first.training().observations()); assertEquals(80, first.heldout().observations());
        assertEquals(train.stream().mapToInt(example -> example.rows().size()).sum() * 8, first.sampleUpdates());
        assertTrue(first.sampleUpdates() <= PhysicalAgentTrainingV2.MAX_UPDATES);
        assertTrue(first.heldout().agreement() > first.heldout().bestConstantKindAgreement());
        assertTrue(first.heldout().mineralBest() > 0); assertTrue(first.heldout().equipBest() > 0);
        assertTrue(first.heldout().tierBestCounts().values().stream().allMatch(count -> count > 0));
        assertEquals(0, first.heldout().invalidMiningCandidates()); assertEquals(0, first.heldout().invalidEquipCandidates());
        assertEquals(1, first.heldout().urgencyPairs());
        assertEquals(8, first.heldout().deliveryPairs());
        assertTrue(first.heldout().deliveryBest() >= 8);
        assertEquals(4, first.heldout().noStoreObservations()); assertEquals(0, first.heldout().fabricatedStoreChoices());
        assertEquals(3, first.heldout().toolRetentionCases()); assertEquals(2, first.heldout().deliveryUrgencyPairs());
        assertEquals(1, first.heldout().repeatedDeliveryCases());
        assertTrue(Double.isFinite(first.heldout().withoutMemoryRegret()));
        assertThrows(IllegalArgumentException.class, () -> PhysicalAgentTrainingV2.train(train, train, config, deadline));
    }

    @Test void declaredDeliveryObjectiveCoversSmallLoadsToolsUrgencyRepeatedSuccessAndFailedContainers() {
        var examples = PhysicalAgentTrainingV2.curriculum(42, 1, System.nanoTime() + 15_000_000_000L);
        for (int scenario = 0; scenario < 8; scenario++) {
            var loaded = examples.get(48 + scenario); var empty = examples.get(56 + scenario);
            assertEquals(loaded.observation().blocks(), empty.observation().blocks());
            assertEquals(loaded.observation().needs(), empty.observation().needs());
            assertEquals(loaded.observation().equipment(), empty.observation().equipment());
            assertEquals(scenario + 1, loaded.observation().cargo().values().stream().mapToInt(Integer::intValue).sum());
            assertEquals(Kind.DEPOSIT, best(loaded)); assertNotEquals(Kind.DEPOSIT, best(empty));
        }
        for (int scenario = 64; scenario < 68; scenario++) assertTrue(examples.get(scenario).rows().stream().noneMatch(row -> row.candidate().kind() == Kind.DEPOSIT));
        assertEquals(Kind.EQUIP, best(examples.get(68))); assertEquals(Kind.EQUIP, best(examples.get(70)));
        assertEquals(Kind.CRAFT, best(examples.get(72))); assertEquals(Kind.DEPOSIT, best(examples.get(74)));
        for (int scenario : new int[]{73, 75}) assertTrue(best(examples.get(scenario)) == Kind.DRINK || best(examples.get(scenario)) == Kind.EAT);
        assertNotEquals(Kind.DEPOSIT, best(examples.get(76))); assertNotEquals(Kind.DEPOSIT, best(examples.get(78)));
        assertEquals(Kind.DEPOSIT, best(examples.get(77))); assertEquals(Kind.DEPOSIT, best(examples.get(79)));
        assertEquals(8, examples.get(77).observation().memory().episodes().size());
        assertEquals(2, examples.get(79).observation().memory().episodes().size());
    }

    private static Kind best(PhysicalAgentTrainingV2.Example example) {
        return example.rows().stream().max(java.util.Comparator.comparingDouble(PhysicalAgentTrainingV2.Row::utility)).orElseThrow().candidate().kind();
    }

    @Test void memoryAblationErasesDerivedDeliveryHistoryAndActuallyChangesTheMeasuredRanking() {
        long deadline = System.nanoTime() + 15_000_000_000L;
        var example = PhysicalAgentTrainingV2.curriculum(42, 1, deadline).get(77);
        var view = example.observation(); var erased = PhysicalAgentTrainingV2.withoutEpisodeMemory(view);
        assertEquals(8, view.memory().episodes().size()); assertTrue(erased.memory().episodes().isEmpty());
        assertEquals(view.token(), erased.token()); assertEquals(view.nextSequence(), erased.nextSequence());
        assertEquals(view.needs(), erased.needs()); assertEquals(view.cargo(), erased.cargo());
        assertEquals(view.position(), erased.position()); assertEquals(view.blocks(), erased.blocks());
        assertEquals(view.equipment(), erased.equipment()); assertEquals(view.localPeople(), erased.localPeople());
        assertEquals(view.localEvents(), erased.localEvents());
        assertEquals(CandidatePolicyV2.candidates(view), CandidatePolicyV2.candidates(erased));
        var deposit = example.rows().stream().filter(row -> row.candidate().kind() == Kind.DEPOSIT).findFirst().orElseThrow();
        int derived = CandidatePolicyV2.FEATURES.indexOf("delivery.completed");
        assertEquals(1, deposit.features()[derived]);
        for (var row : example.rows()) {
            double[] empty = CandidatePolicyV2.features(erased, row.candidate());
            double[] original = row.features();
            for (int feature = 0; feature < empty.length; feature++) {
                String name = CandidatePolicyV2.FEATURES.get(feature);
                if (name.contains("memory.") || name.equals("delivery.completed")) assertEquals(0, empty[feature], name);
                else assertEquals(original[feature], empty[feature], name);
            }
        }
        // A model whose only useful information is the derived history must lose that advantage
        // in the actual evaluator. The former name-based ablation incorrectly kept it.
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()]; weights[derived] = 2;
        var measured = PhysicalAgentTrainingV2.evaluate(CandidatePolicyV2.fromWeights(weights), java.util.List.of(example), deadline);
        assertEquals(0, measured.utilityRegret(), 1e-12);
        assertTrue(measured.withoutMemoryRegret() > measured.utilityRegret());
    }

    @Test void counterfactualsExposeTierWearKnowledgeSlotAndUrgencyChangesWithoutGlobalState() {
        var examples = PhysicalAgentTrainingV2.curriculum(42, 1, System.nanoTime() + 15_000_000_000L);
        for (int index = 36; index < 48; index += 2) {
            var a = examples.get(index).observation(); var b = examples.get(index + 1).observation();
            assertEquals(a.blocks(), b.blocks()); assertEquals(a.position(), b.position()); assertEquals(a.cargo(), b.cargo());
        }
        assertTrue(CandidatePolicyV2.candidates(examples.get(36).observation()).stream().noneMatch(a -> a.kind() == Kind.HARVEST));
        assertTrue(CandidatePolicyV2.candidates(examples.get(37).observation()).stream().anyMatch(a -> a.kind() == Kind.HARVEST));
        assertTrue(CandidatePolicyV2.candidates(examples.get(40).observation()).stream().anyMatch(a -> a.kind() == Kind.EQUIP));
        assertTrue(CandidatePolicyV2.candidates(examples.get(41).observation()).stream().noneMatch(a -> a.kind() == Kind.EQUIP));
        assertEquals(8, examples.get(47).observation().memory().episodes().size());
        var ownFailure = examples.get(47).rows().stream().filter(row -> row.candidate().kind() == Kind.EQUIP).findFirst().orElseThrow();
        assertEquals(1, ownFailure.features()[CandidatePolicyV2.FEATURES.indexOf("equip.memory.cancelled")]);
    }

    @Test void trainingCannotIgnoreHardWorkBoundsOrCancellation() {
        assertThrows(IllegalArgumentException.class, () -> new PhysicalAgentTrainingV2.Config(65, 1, 1, 10));
        assertThrows(IllegalStateException.class, () -> PhysicalAgentTrainingV2.curriculum(1, 1, System.nanoTime() - 1));
        try { Thread.currentThread().interrupt(); assertThrows(CancellationException.class, () -> PhysicalAgentTrainingV2.curriculum(1, 1, Long.MAX_VALUE)); }
        finally { Thread.interrupted(); }
    }
}
