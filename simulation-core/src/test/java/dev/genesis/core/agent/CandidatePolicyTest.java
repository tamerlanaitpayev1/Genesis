package dev.genesis.core.agent;

import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.production.SmeltingCatalog;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class CandidatePolicyTest {
    private static final Position HOME = new Position(0, 64, 0);
    private static Observation view(Needs needs, Map<String, Integer> cargo, List<SeenBlock> blocks) {
        return new Observation("current-token", "r", 20, 1, HOME, needs, cargo, blocks, "IDLE");
    }
    private static CandidatePolicy zero() { return CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]); }

    @Test void learnedWeightsAloneSelectAnAvailableActionAndNeedsCanChangeItsPreference() {
        Position barrel = new Position(2, 64, 0);
        List<SeenBlock> blocks = List.of(new SeenBlock(barrel, "minecraft:barrel"));
        double[] weights = new double[CandidatePolicy.FEATURES.size()];
        weights[CandidatePolicy.FEATURES.indexOf("rest.bias")] = 0.4;
        weights[CandidatePolicy.FEATURES.indexOf("eat.hunger")] = 1;
        CandidatePolicy model = CandidatePolicy.fromWeights(weights);
        assertEquals(Kind.REST, model.decide(view(new Needs(10, 0, 0, 100), Map.of(), blocks)).intent().kind());
        var decision = model.decide(view(new Needs(90, 0, 0, 100), Map.of(), blocks));
        assertEquals(Kind.EAT, decision.intent().kind()); assertEquals(barrel, decision.intent().target());
        assertEquals("current-token", decision.intent().token()); assertEquals(1, decision.intent().sequence());
        assertEquals(model.sha256(), decision.modelHash());
        weights[CandidatePolicy.FEATURES.indexOf("eat.hunger")] = -100;
        assertEquals(Kind.EAT, model.decide(view(new Needs(90, 0, 0, 100), Map.of(), blocks)).intent().kind());
        assertEquals(Kind.WAIT, zero().decide(view(new Needs(100, 100, 100, 100), Map.of(), blocks)).intent().kind());
    }

    @Test void masksUseObservedAffordancesAndIngredientsWithoutNeedGoals() {
        List<SeenBlock> blocks = List.of(new SeenBlock(new Position(1, 64, 0), "minecraft:air"),
                new SeenBlock(new Position(1, 65, 0), "minecraft:air"), new SeenBlock(new Position(1, 63, 0), "minecraft:dirt"),
                new SeenBlock(new Position(2, 64, 0), "minecraft:sweet_berry_bush", Map.of("age", "1")),
                new SeenBlock(new Position(3, 64, 0), "minecraft:sweet_berry_bush", Map.of("age", "3")),
                new SeenBlock(new Position(4, 64, 0), "minecraft:crafting_table"));
        var low = view(new Needs(0, 0, 0, 100), Map.of("minecraft:oak_log", 1), blocks);
        var high = view(new Needs(100, 100, 100, 1), Map.of("minecraft:oak_log", 1), blocks);
        List<Intent> candidates = CandidatePolicy.candidates(low);
        assertEquals(candidates, CandidatePolicy.candidates(high));
        assertTrue(candidates.stream().anyMatch(a -> a.kind() == Kind.MOVE));
        assertTrue(candidates.stream().anyMatch(a -> a.kind() == Kind.CRAFT && a.resourceId().equals("minecraft:oak_planks") && a.target() == null));
        assertTrue(candidates.stream().anyMatch(a -> a.kind() == Kind.PLACE && a.resourceId().equals("minecraft:oak_log")));
        assertTrue(candidates.stream().anyMatch(a -> a.kind() == Kind.HARVEST && a.target().x() == 3));
        assertFalse(candidates.stream().anyMatch(a -> a.kind() == Kind.HARVEST && a.target().x() == 2));
        assertFalse(candidates.stream().anyMatch(a -> a.kind() == Kind.CRAFT && a.resourceId().equals("minecraft:wooden_axe")));
        for (Intent candidate : candidates) if (candidate.target() != null)
            assertTrue(blocks.stream().anyMatch(block -> block.position().equals(candidate.target())));
    }

    @Test void observationOrderAndMapOrderCannotChangeCandidatesAndAllFeaturesStayBounded() {
        var blocks = new ArrayList<SeenBlock>();
        for (int i = 0; i < 64; i++) blocks.add(new SeenBlock(new Position(i, 64, 1), i % 2 == 0 ? "minecraft:barrel" : "minecraft:oak_log"));
        var view = view(new Needs(50, 50, 50, 50), Map.of("minecraft:oak_planks", Integer.MAX_VALUE, "minecraft:oak_log", Integer.MAX_VALUE), blocks);
        var choices = CandidatePolicy.candidates(view);
        Collections.reverse(blocks);
        assertEquals(choices, CandidatePolicy.candidates(view(view.needs(), view.cargo(), blocks)));
        assertTrue(choices.size() <= CandidatePolicy.MAX_CANDIDATES);
        for (Intent choice : choices) for (double feature : CandidatePolicy.features(view, choice))
            assertTrue(Double.isFinite(feature) && Math.abs(feature) <= 1);
    }

    @Test void paidMachineRecipesAreNotOfferedAsHandCraftsEvenWhenAllIngredientsAreCarried() {
        var observation = view(new Needs(20, 20, 20, 100),
                Map.of("minecraft:oak_log", 4, "minecraft:coal", 4, "minecraft:raw_iron", 8,
                        "minecraft:raw_copper", 8, "minecraft:raw_gold", 8, "minecraft:cobblestone", 8),
                List.of(new SeenBlock(new Position(1, 64, 0), "minecraft:crafting_table"),
                        new SeenBlock(new Position(2, 64, 0), "minecraft:furnace"),
                        new SeenBlock(new Position(3, 64, 0), "minecraft:stonecutter")));
        assertTrue(ProductionCatalog.require(ProductionCatalog.SAWN_PLANKS).canCraft(observation.cargo(), true));
        assertTrue(SmeltingCatalog.require("genesis:smelt_iron_8").recipe().canCraft(observation.cargo(), true));
        var choices = CandidatePolicy.candidates(observation);
        assertTrue(choices.stream().anyMatch(a -> a.kind() == Kind.CRAFT && a.resourceId().equals("minecraft:oak_planks")));
        assertTrue(choices.stream().anyMatch(a -> a.kind() == Kind.CRAFT && a.resourceId().equals("minecraft:furnace")));
        assertFalse(choices.stream().anyMatch(a -> a.resourceId().equals(ProductionCatalog.SAWN_PLANKS)
                || SmeltingCatalog.find(a.resourceId()).isPresent()));
    }

    @Test void personalFailedTargetCanChangeRankingWithoutChangingNeedsOrSeeingHiddenState() {
        Position first = new Position(-2, 64, 0), second = new Position(2, 64, 0);
        List<SeenBlock> blocks = List.of(new SeenBlock(first, "minecraft:oak_log"), new SeenBlock(second, "minecraft:oak_log"));
        Observation before = view(new Needs(10, 10, 10, 100), Map.of(), blocks);
        Intent attempt = new Intent(before.token(), 1, Kind.HARVEST, first);
        var body = new AgentExperience.Body(20, HOME, before.needs(), Map.of());
        var memory = AgentExperience.begin(before.memory(), before, attempt, "local-test", body);
        memory = AgentExperience.finish(memory, 1, new AgentExperience.Body(21, HOME, before.needs(), Map.of()), "CANCELLED");
        Observation after = new Observation("next-token", "r", 22, 2, HOME, before.needs(), Map.of(), blocks, "IDLE",
                new Feedback("AGENT", 1, "CANCELLED", "unreachable"), memory);
        double[] weights = new double[CandidatePolicy.FEATURES.size()];
        weights[CandidatePolicy.FEATURES.indexOf("harvest.bias")] = 1;
        weights[CandidatePolicy.FEATURES.indexOf("memory.exact.cancelled")] = -2;
        CandidatePolicy model = CandidatePolicy.fromWeights(weights);
        assertEquals(first, model.decide(before).intent().target());
        assertEquals(second, model.decide(after).intent().target());
        Intent retried = new Intent(after.token(), 2, Kind.HARVEST, first);
        assertEquals(0.125, CandidatePolicy.features(after, retried)[CandidatePolicy.FEATURES.indexOf("memory.exact.cancelled")]);
    }

    @Test void strictCanonicalArtifactPreservesHashAndRejectsWrongSchemasOrUnsafeNumbers() {
        CandidatePolicy model = zero();
        assertEquals(model.encode(), CandidatePolicy.decode(model.encode()).encode());
        assertEquals(model.sha256(), CandidatePolicy.decode(model.encode()).sha256());
        assertEquals(64, model.sha256().length());
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.decode(model.encode().replace("schema=1", "schema=2")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.decode(model.encode().replace(CandidatePolicy.SEMANTICS, "earlier-ungated-memory")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.decode(model.encode().replace(CandidatePolicy.SENSOR_CONTRACT, "hidden-world-scan")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.decode(model.encode().replace("semantics=" + CandidatePolicy.SEMANTICS + "\n", "")));
        assertTrue(model.encode().contains("semantics=" + CandidatePolicy.SEMANTICS + "\n"));
        assertTrue(model.encode().contains("sensor=" + CandidatePolicy.SENSOR_CONTRACT + "\n"));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.decode(model.encode().replaceFirst("0x0.0p0", "NaN")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.decode(model.encode() + "extra\n"));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.decode("x".repeat(CandidatePolicy.MAX_MODEL_BYTES + 1)));
        double[] values = model.weights(); values[0] = Double.POSITIVE_INFINITY;
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.fromWeights(values));
        assertEquals(0, model.weights()[0]);
    }

    @Test void eightRememberedMealsDoNotRemainABenefitWhenCurrentlySatiated() {
        Position barrel = new Position(2, 64, 0);
        List<SeenBlock> blocks = List.of(new SeenBlock(barrel, "minecraft:barrel"));
        var memory = AgentExperience.empty("r");
        for (int i = 0; i < AgentExperience.MAX_EPISODES; i++) {
            long sequence = i + 1, tick = 20 + i * 3;
            Needs hungry = new Needs(100, 0, 0, 100);
            Observation past = new Observation("past-" + sequence, "r", tick, sequence, HOME, hungry, Map.of(), blocks, "IDLE",
                    new Feedback("AGENT", sequence - 1, "NONE", ""), memory);
            Intent eat = new Intent(past.token(), sequence, Kind.EAT, barrel);
            memory = AgentExperience.begin(memory, past, eat, "eight-meals-fixture", new AgentExperience.Body(tick + 1, HOME, hungry, Map.of()));
            memory = AgentExperience.finish(memory, sequence,
                    new AgentExperience.Body(tick + 2, HOME, new Needs(65, 0, 0, 100), Map.of()), "COMPLETED");
        }
        Observation hungryNow = new Observation("current", "r", 100, 9, HOME, new Needs(100, 0, 0, 100), Map.of(), blocks, "IDLE",
                new Feedback("AGENT", 8, "COMPLETED", ""), memory);
        Observation satiatedNow = new Observation("current", "r", 100, 9, HOME, new Needs(0, 0, 0, 100), Map.of(), blocks, "IDLE",
                hungryNow.feedback(), memory);
        Intent eat = new Intent("current", 9, Kind.EAT, barrel);
        int relief = CandidatePolicy.FEATURES.indexOf("memory.exact.hunger_gain");
        assertEquals(0.35, CandidatePolicy.features(hungryNow, eat)[relief], 1e-12);
        assertEquals(0, CandidatePolicy.features(satiatedNow, eat)[relief]);
        assertEquals(CandidatePolicy.candidates(hungryNow), CandidatePolicy.candidates(satiatedNow), "Satiation must not hard-mask actions");
        double[] weights = new double[CandidatePolicy.FEATURES.size()];
        weights[relief] = 10;
        weights[CandidatePolicy.FEATURES.indexOf("eat.bias")] = -0.1;
        weights[CandidatePolicy.FEATURES.indexOf("wait.bias")] = 0.05;
        CandidatePolicy learnedPreferenceFixture = CandidatePolicy.fromWeights(weights);
        assertEquals(Kind.EAT, learnedPreferenceFixture.decide(hungryNow).intent().kind());
        assertEquals(Kind.WAIT, learnedPreferenceFixture.decide(satiatedNow).intent().kind());
    }

    @Test void currentHealthDoesNotEraseRememberedDamage() {
        Observation before = view(new Needs(0, 0, 0, 100), Map.of(), List.of());
        Intent rest = new Intent(before.token(), 1, Kind.REST, null);
        var memory = AgentExperience.begin(before.memory(), before, rest, "harm-fixture",
                new AgentExperience.Body(20, HOME, before.needs(), Map.of()));
        memory = AgentExperience.finish(memory, 1, new AgentExperience.Body(21, HOME, new Needs(0, 0, 0, 80), Map.of()), "COMPLETED");
        Observation now = new Observation("current", "r", 100, 2, HOME, before.needs(), Map.of(), List.of(), "IDLE",
                new Feedback("AGENT", 1, "COMPLETED", ""), memory);
        double[] features = CandidatePolicy.features(now, new Intent("current", 2, Kind.REST, null));
        assertEquals(-0.025, features[CandidatePolicy.FEATURES.indexOf("memory.exact.health_gain")], 1e-12);
    }

    @Test void inferenceHonorsCancellationAndDeadBodiesCannotStartWork() {
        Observation view = view(new Needs(0, 0, 0, 100), Map.of(), List.of());
        try {
            Thread.currentThread().interrupt();
            assertThrows(CancellationException.class, () -> zero().decide(view));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
        assertThrows(IllegalArgumentException.class, () -> zero().decide(view(new Needs(0, 0, 0, 0), Map.of(), List.of())));
    }
}
