package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit outcome fixtures and declared priors; these are neither Minecraft trials nor a claim of causal learning. */
class PersonalMovementRewardTest {
    private static final Position A = new Position(0, 64, 0), B = new Position(1, 64, 0);
    private static final Needs STABLE = new Needs(30, 30, 20, 100);
    private static final AgentEquipment.Snapshot GEAR = AgentEquipment.observed(Map.of());

    private static AgentExperience.Episode episode(Kind kind, Position from, Position target, Position after,
            long start, long duration, Needs beforeNeeds, Needs afterNeeds,
            Map<String, Integer> beforeCargo, Map<String, Integer> afterCargo) {
        var before = new AgentExperience.Body(start, from, beforeNeeds, beforeCargo, GEAR);
        var result = new AgentExperience.Body(start + duration, after, afterNeeds, afterCargo, GEAR);
        String block = switch (kind) {
            case HARVEST -> "minecraft:sweet_berry_bush";
            case EAT, DEPOSIT -> "minecraft:barrel";
            default -> "minecraft:air";
        };
        var scene = new AgentExperience.Scene(before, List.of(new SeenBlock(target, block)), 1);
        return new AgentExperience.Episode(1, "explicit-outcome-fixture", scene,
                new AgentExperience.Action(kind, target, "", 0), before, result, "COMPLETED");
    }

    @Test void neutralMoveHasNoCellChangeBonusAndRetainsBoundedActionAndTimeCosts() {
        for (long duration : new long[]{0, 1, 20, 120, 2000, 5000}) {
            double moved = PersonalLearning.completedReward(episode(Kind.MOVE, A, B, B, 0, duration, STABLE, STABLE, Map.of(), Map.of()));
            double stayed = PersonalLearning.completedReward(episode(Kind.MOVE, A, B, A, 0, duration, STABLE, STABLE, Map.of(), Map.of()));
            assertEquals(stayed, moved, 1e-12, "Location alone must not increase the reward");
            assertTrue(moved < 0, "Neutral movement must carry its declared cost even at zero duration");
            assertEquals(-.12 - .0005 * Math.min(2000, duration), moved, 1e-12);
            assertTrue(Double.isFinite(moved) && Math.abs(moved) <= 8);
        }
    }

    @Test void repeatingAClosedRouteWithNoPhysiologicalOrMaterialChangeCannotPay() {
        List<Position> loop = List.of(A, B, new Position(1, 64, 1), new Position(0, 64, 1), A);
        double sum = 0;
        for (int round = 0; round < 8; round++) for (int index = 1; index < loop.size(); index++) {
            var from = loop.get(index - 1); var to = loop.get(index);
            double reward = PersonalLearning.completedReward(episode(Kind.MOVE, from, to, to,
                    round * 40L + index * 4L, 4, STABLE, STABLE, Map.of("minecraft:coal", 1), Map.of("minecraft:coal", 1)));
            assertTrue(reward < 0); sum += reward;
        }
        assertTrue(sum < -3.84, "Returning to the original cell must not produce a positive loop return");
    }

    @Test void actualOwnPhysiologicalAndHarvestOutcomesStillCountWithoutAChosenRoute() {
        var hurt = new Needs(30, 30, 20, 50); var recovered = new Needs(30, 30, 20, 75);
        double walkingRecovery = PersonalLearning.completedReward(episode(Kind.MOVE, A, B, B, 0, 20, hurt, recovered, Map.of(), Map.of()));
        double stationaryRecovery = PersonalLearning.completedReward(episode(Kind.MOVE, A, B, A, 0, 20, hurt, recovered, Map.of(), Map.of()));
        assertTrue(walkingRecovery > 0, "Real own health improvement remains valued");
        assertEquals(stationaryRecovery, walkingRecovery, 1e-12, "Health improvement must not also earn a position bonus");
        double usefulHarvest = PersonalLearning.completedReward(episode(Kind.HARVEST, A, B, A, 0, 20,
                STABLE, STABLE, Map.of(), Map.of("minecraft:sweet_berries", 2)));
        double emptyHarvest = PersonalLearning.completedReward(episode(Kind.HARVEST, A, B, A, 0, 20,
                STABLE, STABLE, Map.of(), Map.of()));
        assertTrue(usefulHarvest > 0 && emptyHarvest < 0, "Real material changes lost their existing explicit prior");
        double eating = PersonalLearning.completedReward(episode(Kind.EAT, A, B, A, 0, 20,
                new Needs(80, 30, 20, 100), new Needs(45, 30, 20, 100), Map.of(), Map.of()));
        assertTrue(eating > 0, "Actual own hunger relief must remain positive");
    }

    @Test void actualNeutralMoveLowersOnlyItsOwnersBoundedResidualEstimate() {
        double[] weights = new double[CandidatePolicy.FEATURES.size()]; weights[CandidatePolicy.FEATURES.indexOf("move.bias")] = .06;
        var model = CandidatePolicy.fromWeights(weights); String original = model.encode();
        var adapter = new PersonalPolicyAdapter(model); var initial = adapter.fresh("alice", 0);
        var otherOwner = adapter.fresh("bob", 0); String otherBefore = otherOwner.sha256();
        var observation = new Observation("fixture", "alice", 0, 1, A, STABLE, Map.of(),
                List.of(new SeenBlock(B, "minecraft:air"), new SeenBlock(new Position(1, 63, 0), "minecraft:stone"),
                        new SeenBlock(new Position(1, 65, 0), "minecraft:air")), "IDLE",
                new Feedback("AGENT", 0, "NONE", "fixture"), AgentExperience.empty("alice"), GEAR);
        var choice = adapter.select(observation, initial); assertEquals(Kind.MOVE, choice.decision().intent().kind());
        var accepted = AgentExperience.begin(observation.memory(), observation, choice.decision().intent(),
                adapter.contract().controllerId(), new AgentExperience.Body(1, A, STABLE, Map.of(), GEAR));
        var pending = PersonalLearning.accept(initial, choice.receipt(), accepted);
        var complete = AgentExperience.finish(accepted, 1, new AgentExperience.Body(3, B, STABLE, Map.of(), GEAR), "COMPLETED");
        var update = PersonalLearning.propose(pending, complete); var learned = PersonalLearning.apply(pending, update).state();
        assertTrue(update.reward() < 0 && PersonalLearning.adjustment(learned, choice.receipt().features()) < 0);
        assertTrue(learned.residual().stream().mapToDouble(Math::abs).sum() <= PersonalLearning.MAX_L1 + 1e-12);
        assertEquals(otherBefore, otherOwner.sha256()); assertEquals(0, otherOwner.updates());
        assertEquals(original, model.encode());
        // This proves a local numerical update, not improved survival or that exploration remains adequate.
    }

    @Test void changedRewardContractFreezesOldShapeValidStateInsteadOfReinterpretingIt() throws Exception {
        assertTrue(PersonalLearning.RULE_DEFINITION.contains("move=0_position_bonus"));
        String oldDefinition = PersonalLearning.RULE_DEFINITION.replace("move=0_position_bonus", "move=.18_if_moved");
        String oldHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(oldDefinition.getBytes(StandardCharsets.UTF_8)));
        assertNotEquals(oldHash, PersonalLearning.RULE_HASH);
        var adapter = new PersonalPolicyAdapter(CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]));
        var current = adapter.contract();
        var old = new PersonalLearning.Contract(current.modelVersion(), current.baseHash(), current.featureHash(), current.featureCount(), oldHash);
        assertFalse(PersonalLearning.compatible(old));
        var residual = new java.util.ArrayList<>(java.util.Collections.nCopies(old.featureCount(), 0.0));
        residual.set(0, .04);
        var preserved = new PersonalLearning.State("alice", old, 2, 1, 1, PersonalLearning.Status.ACTIVE,
                residual, null, "a".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.fresh("alice", old, 0));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.adjustment(preserved, preserved.residual()));
        var terminated = PersonalLearning.terminate(preserved);
        assertEquals(old, terminated.contract()); assertEquals(preserved.residual(), terminated.residual());
        assertEquals(preserved.updates(), terminated.updates());
        assertEquals(preserved.lastUpdateHash(), terminated.lastUpdateHash());
    }
}
