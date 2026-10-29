package dev.genesis.core.agent;

import dev.genesis.core.geology.MineralCatalog;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class CandidatePolicyV2Test {
    private static final Position HOME = new Position(0, 64, 0);
    private static final List<SeenBlock> ORES = List.of(new SeenBlock(new Position(1, 64, 0), "minecraft:stone"),
            new SeenBlock(new Position(2, 64, 0), "minecraft:iron_ore"), new SeenBlock(new Position(3, 64, 0), "genesis:uranium_ore"),
            new SeenBlock(new Position(4, 64, 0), "minecraft:copper_ore"));
    private static Observation view(Map<String, Integer> cargo, AgentEquipment.Snapshot equipment, List<SeenBlock> blocks) {
        return new Observation("lease", "r", 0, 1, HOME, new Needs(10, 20, 30, 100), cargo, blocks, "IDLE",
                new Feedback("AGENT", 0, "NONE", ""), AgentExperience.empty("r"), equipment);
    }
    private static List<Intent> mines(Observation view) { return CandidatePolicyV2.candidates(view).stream().filter(a -> a.kind() == Kind.HARVEST).toList(); }

    @Test void miningRequiresKnownEquippedSuitableDurableToolAndMinimumYieldCapacity() {
        assertTrue(mines(view(Map.of(), AgentEquipment.unknown(), ORES)).isEmpty());
        assertTrue(mines(view(Map.of("minecraft:iron_pickaxe", 1), AgentEquipment.observed(Map.of()), ORES)).isEmpty());
        var wood = view(Map.of(), AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 1)), ORES);
        assertEquals(List.of(new Position(1, 64, 0)), mines(wood).stream().map(Intent::target).toList());
        var stone = view(Map.of(), AgentEquipment.observed(Map.of("minecraft:stone_pickaxe", 131)), ORES);
        assertEquals(3, mines(stone).size());
        assertFalse(mines(stone).stream().anyMatch(action -> action.target().x() == 3));
        var iron = view(Map.of(), AgentEquipment.observed(Map.of("minecraft:iron_pickaxe", 250)), ORES);
        assertEquals(4, mines(iron).size());
        var nearlyFull = view(Map.of("minecraft:oak_log", 63), iron.equipment(), ORES);
        assertTrue(mines(nearlyFull).stream().anyMatch(action -> action.target().x() == 3));
        assertFalse(mines(nearlyFull).stream().anyMatch(action -> action.target().x() == 4));
    }

    @Test void equipRequiresOwnPristineCargoAndAKnownEmptyKindSlot() {
        var cargo = Map.of("minecraft:wooden_pickaxe", 1, "minecraft:iron_pickaxe", 1, "minecraft:stone_axe", 1);
        assertTrue(CandidatePolicyV2.candidates(view(cargo, AgentEquipment.unknown(), ORES)).stream().noneMatch(a -> a.kind() == Kind.EQUIP));
        var available = view(cargo, AgentEquipment.observed(Map.of()), ORES);
        assertEquals(3, CandidatePolicyV2.candidates(available).stream().filter(a -> a.kind() == Kind.EQUIP).count());
        var occupied = view(cargo, AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 1)), ORES);
        var equip = CandidatePolicyV2.candidates(occupied).stream().filter(a -> a.kind() == Kind.EQUIP).toList();
        assertEquals(1, equip.size()); assertEquals("minecraft:stone_axe", equip.getFirst().resourceId());
        assertEquals(cargo, occupied.cargo());
    }

    @Test void workFeaturesMatchTheCurrentNativeEquipCraftAndTierMiningDurations() {
        int work = CandidatePolicyV2.FEATURES.indexOf("capability.work");
        var empty = view(Map.of("minecraft:wooden_pickaxe", 1), AgentEquipment.observed(Map.of()), ORES);
        assertEquals(1.0 / 400, CandidatePolicyV2.features(empty, new Intent("lease", 1, Kind.EQUIP, null, "minecraft:wooden_pickaxe", 1))[work]);
        var bench = new SeenBlock(new Position(0, 64, 2), "minecraft:crafting_table");
        var crafting = view(Map.of("minecraft:oak_planks", 3, "minecraft:stick", 2), empty.equipment(), List.of(bench));
        assertEquals(24.0 / 400, CandidatePolicyV2.features(crafting, new Intent("lease", 1, Kind.CRAFT, bench.position(), "minecraft:wooden_pickaxe", 1))[work]);
        var wood = view(Map.of(), AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 59)), ORES);
        var stone = view(Map.of(), AgentEquipment.observed(Map.of("minecraft:stone_pickaxe", 131)), ORES);
        var iron = view(Map.of(), AgentEquipment.observed(Map.of("minecraft:iron_pickaxe", 250)), ORES);
        assertEquals(60.0 / 400, CandidatePolicyV2.features(wood, new Intent("lease", 1, Kind.HARVEST, ORES.get(0).position()))[work]);
        assertEquals(80.0 / 400, CandidatePolicyV2.features(stone, new Intent("lease", 1, Kind.HARVEST, ORES.get(1).position()))[work]);
        assertEquals(100.0 / 400, CandidatePolicyV2.features(iron, new Intent("lease", 1, Kind.HARVEST, ORES.get(2).position()))[work]);
    }

    @Test void oldFeatureMeaningAndV1ArtifactIdentityRemainSeparateFromV2Weights() {
        var observation = view(Map.of("minecraft:wooden_pickaxe", 1), AgentEquipment.observed(Map.of()), ORES);
        Intent wait = new Intent("lease", 1, Kind.WAIT, null);
        assertArrayEquals(CandidatePolicy.features(observation, wait), Arrays.copyOf(CandidatePolicyV2.features(observation, wait), CandidatePolicy.FEATURES.size()));
        Intent equip = new Intent("lease", 1, Kind.EQUIP, null, "minecraft:wooden_pickaxe", 1);
        assertArrayEquals(new double[CandidatePolicy.FEATURES.size()], Arrays.copyOf(CandidatePolicyV2.features(observation, equip), CandidatePolicy.FEATURES.size()));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.features(observation, equip));
        var v1 = CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]);
        var v2 = CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]);
        assertEquals(1, AgentPolicy.decode(v1.encode()).version()); assertEquals(2, AgentPolicy.decode(v2.encode()).version());
        assertEquals(v1.encode(), AgentPolicy.decode(v1.encode()).encode()); assertEquals(v1.sha256(), AgentPolicy.decode(v1.encode()).sha256());
        assertEquals(v2.sha256(), AgentPolicy.decode(v2.encode()).sha256()); assertNotEquals(v1.sha256(), v2.sha256());
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV2.decode(v1.encode()));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicy.decode(v2.encode()));
        assertTrue(CandidatePolicyV2.FEATURES.size() <= 256);
    }

    @Test void modelCannotSilentlyChangeItsCatalogSensorOrAlgorithmMeaning() {
        var model = CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]);
        assertTrue(CandidatePolicyV2.catalogDefinition().contains("genesis:uranium_ore"));
        assertEquals(64, CandidatePolicyV2.CATALOG_SHA256.length());
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV2.decode(model.encode().replace(CandidatePolicyV2.CATALOG_SHA256, "0".repeat(64))));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV2.decode(model.encode().replace(CandidatePolicyV2.SEMANTICS, "different-objective")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV2.decode(model.encode().replace(CandidatePolicyV2.SENSOR_CONTRACT, "global-ore-map")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV2.decode(model.encode().replaceFirst("0x0.0p0", "NaN")));
        assertThrows(IllegalArgumentException.class, () -> AgentPolicy.decode("unknown\n"));
    }

    @Test void densePlantsDoNotStarveMineralsAndEveryTargetIsFromTheIssuedObservation() {
        var blocks = new ArrayList<SeenBlock>();
        for (int i = 0; i < 32; i++) blocks.add(new SeenBlock(new Position(i, 64, 1), i < 16 ? "minecraft:oak_log" : "minecraft:coal_ore"));
        var observation = view(Map.of(), AgentEquipment.observed(Map.of("minecraft:iron_pickaxe", 250)), blocks);
        var choices = CandidatePolicyV2.candidates(observation);
        var harvest = choices.stream().filter(a -> a.kind() == Kind.HARVEST).toList();
        assertEquals(16, harvest.size());
        assertEquals(8, harvest.stream().filter(a -> a.target().x() < 16).count());
        assertEquals(8, harvest.stream().filter(a -> a.target().x() >= 16).count());
        assertTrue(choices.size() <= CandidatePolicyV2.MAX_CANDIDATES);
        Collections.reverse(blocks);
        assertEquals(choices, CandidatePolicyV2.candidates(view(Map.of(), observation.equipment(), blocks)));
        for (Intent choice : choices) {
            if (choice.target() != null) assertTrue(observation.blocks().stream().anyMatch(block -> block.position().equals(choice.target())));
            for (double feature : CandidatePolicyV2.features(observation, choice)) assertTrue(Double.isFinite(feature) && Math.abs(feature) <= 1);
        }
    }

    @Test void learnedPreferencesAreNotReplacedByNeedsOrCapabilityFallbacks() {
        var observation = view(Map.of("minecraft:wooden_pickaxe", 1), AgentEquipment.observed(Map.of()), ORES);
        var zero = CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]);
        assertEquals(Kind.WAIT, zero.decide(observation).intent().kind());
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()];
        weights[CandidatePolicyV2.FEATURES.indexOf("equip.bias")] = 2;
        var preference = CandidatePolicyV2.fromWeights(weights);
        assertEquals(Kind.EQUIP, preference.decide(observation).intent().kind());
        try { Thread.currentThread().interrupt(); assertThrows(CancellationException.class, () -> preference.decide(observation)); }
        finally { Thread.interrupted(); }
    }

    @Test void deliveryFeaturesExposeOwnSmallMineralLoadsAndToolOpportunityWithoutForcingAnyAction() {
        var barrel = new SeenBlock(new Position(1, 64, 0), "minecraft:barrel");
        var ore = new SeenBlock(new Position(2, 64, 0), "minecraft:coal_ore");
        var own = view(Map.of("minecraft:coal", 1, "minecraft:wooden_pickaxe", 1), AgentEquipment.observed(Map.of()), List.of(barrel, ore));
        var deposit = new Intent("lease", 1, Kind.DEPOSIT, barrel.position());
        var features = CandidatePolicyV2.features(own, deposit);
        assertEquals(1, features[CandidatePolicyV2.FEATURES.indexOf("delivery.mineral_present")]);
        assertEquals(1, features[CandidatePolicyV2.FEATURES.indexOf("delivery.ready_tool_cost")]);
        assertEquals(0, features[CandidatePolicyV2.FEATURES.indexOf("delivery.completed")]);
        var equipped = view(own.cargo(), AgentEquipment.observed(Map.of("minecraft:wooden_pickaxe", 58)), own.blocks());
        assertEquals(0, CandidatePolicyV2.features(equipped, deposit)[CandidatePolicyV2.FEATURES.indexOf("delivery.ready_tool_cost")]);
        var onlyTool = view(Map.of("minecraft:wooden_pickaxe", 1), own.equipment(), own.blocks());
        assertEquals(0, CandidatePolicyV2.features(onlyTool, deposit)[CandidatePolicyV2.FEATURES.indexOf("delivery.mineral_present")]);
        var unseenContainer = view(Map.of("minecraft:coal", 1), own.equipment(), List.of(ore));
        assertTrue(CandidatePolicyV2.candidates(unseenContainer).stream().noneMatch(a -> a.kind() == Kind.DEPOSIT));
        assertEquals(Kind.WAIT, CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]).decide(own).intent().kind());
        assertTrue(CandidatePolicyV2.FEATURES.size() <= 256);
    }
}
