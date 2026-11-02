package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.stream.Collectors;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic observations and artificial unit weights only; no training or native gameplay claim. */
class CandidatePolicyV4Test {
    private static final Position HOME = new Position(0, 64, 0), SOIL = new Position(1, 63, 0), PLANT = new Position(1, 64, 0);
    private static final String SEEDS = "minecraft:wheat_seeds", BERRIES = "minecraft:sweet_berries", SAPLING = "minecraft:oak_sapling";

    private static Observation view(List<SeenBlock> cells, Map<String, Integer> cargo, AgentEquipment.Snapshot tools) {
        return new Observation("lease", "r", 1000, 21, HOME, new Needs(60, 30, 20, 100), cargo, cells, "IDLE",
                new Feedback("AGENT", 20, "COMPLETED", "synthetic"), AgentExperience.empty("r"), tools,
                List.of(), List.of(), AgentSpatialMemory.empty("r", 20));
    }
    private static Observation view(List<SeenBlock> cells, Map<String, Integer> cargo) { return view(cells, cargo, AgentEquipment.observed(Map.of())); }
    private static List<SeenBlock> pair(String soil, String above) { return List.of(new SeenBlock(SOIL, soil), new SeenBlock(PLANT, above)); }
    private static List<SeenBlock> ground() { return AgentSensorV3.targets(HOME).stream().map(p -> new SeenBlock(p, p.y() < 64 ? "minecraft:dirt" : "minecraft:air")).toList(); }
    private static boolean offers(Observation view, Kind kind, Position pos, String item) {
        return CandidatePolicyV4.candidates(view).stream().anyMatch(a -> a.kind() == kind && java.util.Objects.equals(pos, a.target()) && item.equals(a.resourceId()));
    }
    private static double feature(double[] values, String name) { int index = CandidatePolicyV4.FEATURES.indexOf(name); assertTrue(index >= 0, name); return values[index]; }

    @Test void carriedEatingNeedsOnlyItsOwnSupportedItemAndDoesNotRequireAVisibleBarrel() {
        var observation = view(List.of(), Map.of(BERRIES, 2, "minecraft:bread", 1, "minecraft:apple", 1, SEEDS, 6, "minecraft:wheat", 2));
        var choices = CandidatePolicyV4.candidates(observation).stream().filter(a -> a.kind() == Kind.EAT_CARRIED).toList();
        assertEquals(List.of("minecraft:apple", "minecraft:bread", BERRIES), choices.stream().map(Intent::resourceId).toList());
        assertTrue(choices.stream().allMatch(a -> a.target() == null && a.count() == 1));
        assertTrue(CandidatePolicyV4.candidates(view(List.of(), Map.of(SEEDS, 5, "minecraft:wheat", 2))).stream().noneMatch(a -> a.kind() == Kind.EAT_CARRIED));
        assertTrue(CandidatePolicyV3.candidates(observation).stream().noneMatch(a -> a.kind() == Kind.EAT_CARRIED));
    }

    @Test void affordanceDoesNotForceEatingOrAPlantingPlanWhenWeightsDoNotPreferIt() {
        var observation = view(pair("minecraft:farmland", "minecraft:air"), Map.of(BERRIES, 2, SEEDS, 2));
        var zeroFixture = CandidatePolicyV4.fromWeights(new double[320]);
        assertEquals(Kind.WAIT, zeroFixture.decide(observation).intent().kind());
        var artificial = new double[320]; artificial[CandidatePolicyV4.FEATURES.indexOf("v4.eat_carried.bias")] = 1;
        var decision = CandidatePolicyV4.fromWeights(artificial).decide(observation);
        assertEquals(Kind.EAT_CARRIED, decision.intent().kind()); assertEquals(BERRIES, decision.intent().resourceId());
        assertEquals(Map.of(BERRIES, 2, SEEDS, 2), observation.cargo());
    }

    @Test void tillRequiresKnownEquippedHoeAndTheActuallyObservedAirSoilPair() {
        var hoe = AgentEquipment.observed(Map.of("minecraft:wooden_hoe", 1));
        for (String soil : List.of("minecraft:dirt", "minecraft:grass_block", "minecraft:dirt_path", "minecraft:coarse_dirt"))
            assertTrue(offers(view(pair(soil, "minecraft:air"), Map.of(), hoe), Kind.TILL, SOIL, ""), soil);
        assertFalse(offers(view(pair("minecraft:dirt", "minecraft:air"), Map.of("minecraft:wooden_hoe", 1)), Kind.TILL, SOIL, ""));
        assertFalse(offers(view(pair("minecraft:dirt", "minecraft:air"), Map.of(), AgentEquipment.unknown()), Kind.TILL, SOIL, ""));
        assertFalse(offers(view(pair("minecraft:dirt", "minecraft:air"), Map.of(), AgentEquipment.observed(Map.of("minecraft:wooden_axe", 59))), Kind.TILL, SOIL, ""));
        for (String soil : List.of("minecraft:rooted_dirt", "minecraft:farmland", "minecraft:stone", "example:soil"))
            assertFalse(offers(view(pair(soil, "minecraft:air"), Map.of(), hoe), Kind.TILL, SOIL, ""), soil);
        assertFalse(offers(view(List.of(new SeenBlock(SOIL, "minecraft:dirt")), Map.of(), hoe), Kind.TILL, SOIL, ""));
        assertFalse(offers(view(pair("minecraft:dirt", "minecraft:short_grass"), Map.of(), hoe), Kind.TILL, SOIL, ""));
    }

    @Test void plantingNeedsAnOwnedItemKnownCompatibleSoilAndItsClearCell() {
        for (String item : List.of(SEEDS, BERRIES, SAPLING)) {
            assertTrue(offers(view(pair("minecraft:farmland", "minecraft:air"), Map.of(item, 1)), Kind.PLACE, PLANT, item), item);
            assertFalse(offers(view(pair("minecraft:farmland", "minecraft:air"), Map.of()), Kind.PLACE, PLANT, item));
            assertFalse(offers(view(List.of(new SeenBlock(PLANT, "minecraft:air")), Map.of(item, 1)), Kind.PLACE, PLANT, item));
            assertFalse(offers(view(pair("minecraft:farmland", "minecraft:stone"), Map.of(item, 1)), Kind.PLACE, PLANT, item));
            assertFalse(offers(view(pair("minecraft:stone", "minecraft:air"), Map.of(item, 1)), Kind.PLACE, PLANT, item));
        }
        assertFalse(offers(view(pair("minecraft:dirt", "minecraft:air"), Map.of(SEEDS, 1)), Kind.PLACE, PLANT, SEEDS));
        assertTrue(offers(view(pair("minecraft:dirt", "minecraft:air"), Map.of(BERRIES, 1)), Kind.PLACE, PLANT, BERRIES));
        assertTrue(offers(view(pair("minecraft:podzol", "minecraft:air"), Map.of(SAPLING, 1)), Kind.PLACE, PLANT, SAPLING));
        var occupied = List.of(new SeenBlock(new Position(0, 63, 0), "minecraft:dirt"), new SeenBlock(HOME, "minecraft:air"));
        assertFalse(offers(view(occupied, Map.of(BERRIES, 1)), Kind.PLACE, HOME, BERRIES));
    }

    @Test void seedlingCandidatesDoNotPretendToKnowUnobservedLightWaterOrStock() {
        var observation = view(pair("minecraft:farmland", "minecraft:air"), Map.of(SEEDS, 1));
        var action = new Intent("lease", 21, Kind.PLACE, PLANT, SEEDS, 1);
        assertTrue(CandidatePolicyV4.candidates(observation).contains(action));
        var values = CandidatePolicyV4.features(observation, action);
        assertEquals(0, feature(values, "v4.farm.water_observed"));
        assertEquals(0, feature(values, "v4.farm.moisture_known"));
        var known = view(List.of(new SeenBlock(SOIL, "minecraft:farmland", Map.of("moisture", "3")),
                new SeenBlock(PLANT, "minecraft:air"), new SeenBlock(new Position(2, 63, 0), "minecraft:water")), Map.of(SEEDS, 1));
        var actual = CandidatePolicyV4.features(known, action);
        assertEquals(1, feature(actual, "v4.farm.water_observed"));
        assertEquals(1, feature(actual, "v4.farm.moisture_known"));
        assertEquals(3.0 / 7, feature(actual, "v4.farm.moisture"));
    }

    @Test void allPlantKindsRetainAQuotaWhenManyFarmlandCellsAreVisible() {
        var cells = new ArrayList<SeenBlock>();
        for (int i = 0; i < 32; i++) {
            int x = i % 8 - 4, z = i / 8 - 2;
            cells.add(new SeenBlock(new Position(x, 63, z), "minecraft:farmland"));
            cells.add(new SeenBlock(new Position(x, 64, z), "minecraft:air"));
        }
        var observation = view(cells, Map.of(SEEDS, 20, BERRIES, 20, SAPLING, 20));
        var plants = CandidatePolicyV4.candidates(observation).stream().filter(a -> a.kind() == Kind.PLACE).toList();
        assertEquals(24, plants.size());
        for (String item : List.of(SEEDS, BERRIES, SAPLING)) assertEquals(8, plants.stream().filter(a -> a.resourceId().equals(item)).count());
        assertEquals(64, observation.blocks().size());
    }

    @Test void agriculturalWithdrawalIsLocalAccessAwareCapacityBoundedAndFairAcrossItems() {
        var cells = new ArrayList<SeenBlock>();
        for (int i = 0; i < 24; i++) cells.add(new SeenBlock(new Position(i % 6 - 3, 64, i / 6 - 2), "minecraft:barrel"));
        var observation = view(cells, Map.of());
        var withdrawals = CandidatePolicyV4.candidates(observation).stream().filter(a -> a.kind() == Kind.WITHDRAW).toList();
        assertEquals(24, withdrawals.size()); assertEquals(withdrawals.size(), withdrawals.stream().distinct().count());
        var ids = withdrawals.stream().map(Intent::resourceId).collect(Collectors.toSet());
        assertTrue(ids.containsAll(Set.of(SEEDS, BERRIES, SAPLING, "minecraft:wooden_hoe", "minecraft:stone_hoe", "minecraft:iron_hoe")));
        assertTrue(withdrawals.stream().allMatch(a -> a.count() == 1 && cells.stream().anyMatch(c -> c.position().equals(a.target()))));
        var unavailable = cells.stream().map(c -> new SeenBlock(c.position(), c.blockId(), Map.of(AgentContainerAccess.PROPERTY, AgentContainerAccess.UNAVAILABLE))).toList();
        assertTrue(CandidatePolicyV4.candidates(view(unavailable, Map.of())).stream().noneMatch(a -> a.kind() == Kind.WITHDRAW));
        assertTrue(CandidatePolicyV4.candidates(view(cells, Map.of("minecraft:stone", 64))).stream().noneMatch(a -> a.kind() == Kind.WITHDRAW));
        assertTrue(CandidatePolicyV4.candidates(view(List.of(), Map.of())).stream().noneMatch(a -> a.kind() == Kind.WITHDRAW));
    }

    @Test void prefixFeaturesAndFrozenFamilyArtifactsRemainExactlyUnchanged() {
        var observation = view(ground(), Map.of(SEEDS, 2, BERRIES, 2, "minecraft:oak_log", 2, "minecraft:wooden_hoe", 1));
        var v1 = CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]);
        var v2 = CandidatePolicyV2.fromWeights(new double[243]); var v3 = CandidatePolicyV3.fromWeights(new double[256]);
        var encoded = List.of(v1.encode(), v2.encode(), v3.encode()); var previous = CandidatePolicyV3.candidates(observation);
        for (Intent action : previous) assertArrayEquals(CandidatePolicyV3.features(observation, action), Arrays.copyOf(CandidatePolicyV4.features(observation, action), 256));
        assertEquals(previous, CandidatePolicyV3.candidates(observation)); assertEquals(encoded, List.of(v1.encode(), v2.encode(), v3.encode()));
        assertEquals(CandidatePolicyV3.FEATURES, CandidatePolicyV4.FEATURES.subList(0, 256));
        assertEquals(320, CandidatePolicyV4.FEATURES.size()); assertEquals(64, CandidatePolicyV4.EXTRA_FEATURES.size());
        assertEquals(320, CandidatePolicyV4.FEATURES.stream().distinct().count());
    }

    @Test void newActionFeaturesDoNotMasqueradeAsAnOldKindOrReadAnotherInventory() {
        var observation = view(pair("minecraft:dirt", "minecraft:air"), Map.of(BERRIES, 2), AgentEquipment.observed(Map.of("minecraft:wooden_hoe", 59)));
        var eat = new Intent("lease", 21, Kind.EAT_CARRIED, null, BERRIES, 1);
        var values = CandidatePolicyV4.features(observation, eat);
        assertArrayEquals(new double[256], Arrays.copyOf(values, 256));
        assertEquals(1, feature(values, "v4.eat_carried.bias")); assertEquals(0, feature(values, "v4.till.bias"));
        assertEquals(.6, feature(values, "v4.eat_carried.hunger"));
        assertEquals(2.0 / 16, feature(values, "v4.food.requested_count"));
        assertEquals(.35, feature(values, "v4.food.predicted_relief")); assertEquals(1, feature(values, "v4.food.plantable_cost"));
        var till = CandidatePolicyV4.features(observation, new Intent("lease", 21, Kind.TILL, SOIL));
        assertArrayEquals(new double[256], Arrays.copyOf(till, 256)); assertEquals(1, feature(till, "v4.till.bias"));
        assertEquals(1, feature(till, "v4.till.hoe_remaining"));
        for (Intent action : CandidatePolicyV4.candidates(observation)) for (double value : CandidatePolicyV4.features(observation, action))
            assertTrue(Double.isFinite(value) && Math.abs(value) <= 1);
    }

    @Test void completedOwnFoodMemoryGatesReliefByCurrentDeficitAndDistinguishesItem() {
        var before = view(List.of(), Map.of(BERRIES, 2));
        var eat = new Intent("lease", 21, Kind.EAT_CARRIED, null, BERRIES, 1);
        var accepted = new AgentExperience.Body(1000, HOME, before.needs(), before.cargo(), before.equipment());
        var memory = AgentExperience.begin(before.memory(), before, eat, "local-v4:unit-fixture", accepted);
        var after = new AgentExperience.Body(1012, HOME, new Needs(25, 30, 20, 100), Map.of(BERRIES, 1), before.equipment());
        memory = AgentExperience.finish(memory, 21, after, "COMPLETED");
        var next = new Observation("new-lease", "r", 1013, 22, HOME, after.needs(), after.cargo(), List.of(), "IDLE",
                new Feedback("AGENT", 21, "COMPLETED", "synthetic"), memory, before.equipment(), List.of(), List.of(), AgentSpatialMemory.empty("r", 21));
        var values = CandidatePolicyV4.features(next, new Intent("new-lease", 22, Kind.EAT_CARRIED, null, BERRIES, 1));
        assertEquals(1.0 / 8, feature(values, "v4.memory.exact.completed"));
        assertEquals(.35 * .25 / 8, feature(values, "v4.memory.exact.hunger_gain"), 1e-12);
        assertEquals(0, feature(values, "v4.memory.exact.cancelled"));
        var other = CandidatePolicyV4.features(next, new Intent("new-lease", 22, Kind.EAT_CARRIED, null, "minecraft:bread", 1));
        assertEquals(0, feature(other, "v4.memory.exact.completed"));
    }

    @Test void modelContractIsCanonicalBoundedAndRejectsOtherVersionsAndChangedDefinitions() {
        var model = CandidatePolicyV4.fromWeights(new double[320]);
        assertEquals(model.sha256(), CandidatePolicyV4.decode(model.encode()).sha256());
        assertEquals(model.encode(), CandidatePolicyV4.decode(model.encode()).encode());
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.decode(model.encode().replace(CandidatePolicyV4.SENSOR_CONTRACT, "global-stock")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.decode(model.encode().replace(CandidatePolicyV4.CATALOG_SHA256, "0".repeat(64))));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.decode(model.encode().replaceFirst("0x0.0p0", "NaN")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.decode(model.encode().replaceFirst("0x0.0p0", "0.0")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.decode(CandidatePolicyV3.fromWeights(new double[256]).encode()));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.decode(model.encode()));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.fromWeights(new double[256]));
        var copy = model.weights(); copy[0] = 12; assertEquals(0, model.weights()[0]);
        assertThrows(IllegalArgumentException.class, () -> model.score(new double[256]));
        var invalid = new double[320]; invalid[319] = 1.01; assertThrows(IllegalArgumentException.class, () -> model.score(invalid));
    }

    @Test void captureDoesNotChangeActualSelectionOrCreateUnboundedCandidates() {
        var observation = view(ground(), Map.of(BERRIES, 4, SEEDS, 4, SAPLING, 4, "minecraft:oak_planks", 4), AgentEquipment.observed(Map.of("minecraft:wooden_hoe", 59)));
        var model = CandidatePolicyV4.fromWeights(new double[320]);
        assertEquals(model.decide(observation), model.decide(observation, new SelectionDiagnostic.Capture()));
        var candidates = CandidatePolicyV4.candidates(observation);
        assertTrue(candidates.size() <= 128); assertEquals(candidates.size(), candidates.stream().distinct().count());
        assertEquals(candidates, CandidatePolicyV4.candidates(observation));
        assertThrows(UnsupportedOperationException.class, () -> candidates.clear());
    }

    @Test void deadForeignDuplicateAndInterruptedViewsCannotProduceValidWork() {
        var observation = view(List.of(), Map.of(BERRIES, 1));
        var dead = new Observation("lease", "r", 1000, 21, HOME, observation.needs(), observation.cargo(), List.of(), "IDLE",
                observation.feedback(), observation.memory(), observation.equipment(), List.of(), List.of(), AgentSpatialMemory.terminate(observation.spatialMemory()));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.candidates(dead));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.features(observation, new Intent("foreign", 21, Kind.EAT_CARRIED, null, BERRIES, 1)));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.features(observation, new Intent("lease", 20, Kind.EAT_CARRIED, null, BERRIES, 1)));
        var duplicate = view(List.of(new SeenBlock(SOIL, "minecraft:dirt"), new SeenBlock(SOIL, "minecraft:dirt")), Map.of());
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV4.candidates(duplicate));
        try { Thread.currentThread().interrupt(); assertThrows(CancellationException.class, () -> CandidatePolicyV4.candidates(observation)); }
        finally { Thread.interrupted(); }
    }
}
