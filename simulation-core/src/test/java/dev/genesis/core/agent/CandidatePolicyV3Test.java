package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Synthetic unit observations only; these are not native supply or trained-policy evidence. */
class CandidatePolicyV3Test {
    private static final Position HOME = new Position(0, 64, 0);
    private static Observation view(List<SeenBlock> blocks, Map<String, Integer> cargo, AgentSpatialMemory.State spatial) {
        return new Observation("lease", "r", 1000, 21, HOME, new Needs(60, 30, 20, 100), cargo, blocks, "IDLE",
                new Feedback("AGENT", 20, "COMPLETED", "synthetic"), AgentExperience.empty("r"), AgentEquipment.observed(Map.of()),
                List.of(), List.of(), spatial);
    }
    private static List<SeenBlock> ground() {
        return AgentSensorV3.targets(HOME).stream().map(p -> new SeenBlock(p, p.y() < 64 ? "minecraft:dirt" : "minecraft:air")).toList();
    }
    private static List<SeenBlock> replace(List<SeenBlock> cells, Position target, String id, Map<String, String> properties) {
        return cells.stream().map(b -> b.position().equals(target) ? new SeenBlock(target, id, properties) : b).toList();
    }
    private static AgentSpatialMemory.State memory(List<AgentSpatialMemory.Cell> cells) {
        return new AgentSpatialMemory.State("r", 20, false, cells.stream().sorted(Comparator.comparingInt((AgentSpatialMemory.Cell c) -> c.position().x())
                .thenComparingInt(c -> c.position().y()).thenComparingInt(c -> c.position().z())).toList());
    }
    private static boolean offers(Observation view, Position target) {
        return CandidatePolicyV3.candidates(view).stream().anyMatch(a -> a.kind() == Kind.MOVE && a.target().equals(target));
    }

    @Test void geometryTradesOnlyEightFrozenV2FarSupportHeadCellsForEightLocalStepCells() {
        var frozen = new java.util.HashSet<Position>();
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) for (int y = -1; y <= 1; y++)
            frozen.add(new Position(x, 64 + y, z));
        for (int radius = 2; radius <= 4; radius++) for (int y = -1; y <= 1; y++) {
            frozen.add(new Position(radius, 64 + y, 0)); frozen.add(new Position(-radius, 64 + y, 0));
            frozen.add(new Position(0, 64 + y, radius)); frozen.add(new Position(0, 64 + y, -radius));
        }
        frozen.add(new Position(0, 66, 0));
        var current = new java.util.HashSet<>(AgentSensorV3.targets(HOME));
        var removed = new java.util.HashSet<>(frozen); removed.removeAll(current);
        var added = new java.util.HashSet<>(current); added.removeAll(frozen);
        var expectedRemoved = new java.util.HashSet<Position>(); var expectedAdded = new java.util.HashSet<Position>();
        for (int sign : new int[]{-1, 1}) for (int y : new int[]{-1, 1}) {
            expectedRemoved.add(new Position(sign * 3, 64 + y, 0)); expectedRemoved.add(new Position(0, 64 + y, sign * 3));
            expectedAdded.add(new Position(sign, 64 + y * 2, 0)); expectedAdded.add(new Position(0, 64 + y * 2, sign));
        }
        assertEquals(64, frozen.size()); assertEquals(8, removed.size()); assertEquals(8, added.size());
        assertEquals(expectedRemoved, removed); assertEquals(expectedAdded, added);
    }

    @Test void sharedSensorHasSixtyFourUniqueCellsWithStepColumnsAndAllCardinalResourceHeightsThroughFour() {
        var targets = AgentSensorV3.targets(HOME);
        assertEquals(64, targets.size()); assertEquals(64, targets.stream().distinct().count());
        for (int y = 63; y <= 65; y++) {
            for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++)
                assertTrue(targets.contains(new Position(x, y, z)));
            for (int radius : new int[]{2, 4}) for (int[] column : List.of(new int[]{radius, 0}, new int[]{-radius, 0}, new int[]{0, radius}, new int[]{0, -radius}))
                assertTrue(targets.contains(new Position(column[0], y, column[1])));
            for (int x : new int[]{-2, 2}) for (int z : new int[]{-2, 2})
                assertFalse(targets.contains(new Position(x, y, z)));
        }
        for (int[] column : List.of(new int[]{1, 0}, new int[]{-1, 0}, new int[]{0, 1}, new int[]{0, -1}))
            for (int y = 62; y <= 66; y++) assertTrue(targets.contains(new Position(column[0], y, column[1])));
        for (int[] column : List.of(new int[]{3, 0}, new int[]{-3, 0}, new int[]{0, 3}, new int[]{0, -3})) {
            assertTrue(targets.contains(new Position(column[0], 64, column[1])));
            assertFalse(targets.contains(new Position(column[0], 63, column[1])));
            assertFalse(targets.contains(new Position(column[0], 65, column[1])));
        }
        assertTrue(targets.contains(new Position(0, 66, 0)));
        for (int y : new int[]{61, 62, 67, 68}) assertFalse(targets.contains(new Position(0, y, 0)));
        assertFalse(targets.contains(new Position(1, 66, 1)));
        assertFalse(targets.contains(new Position(3, 64, 2)));
        for (Position point : targets) {
            double dx = point.x() - HOME.x(), dy = point.y() - HOME.y() + .5, dz = point.z() - HOME.z();
            assertTrue(dx * dx + dy * dy + dz * dz <= 36, "Request exceeds native six-block body range");
        }
        assertEquals(targets, AgentSensorV3.targets(HOME));
        assertThrows(UnsupportedOperationException.class, () -> targets.add(HOME));
        for (Position edge : List.of(new Position(-30_000_000, -2048, -30_000_000), new Position(29_999_999, 2047, 29_999_999))) {
            var clipped = AgentSensorV3.targets(edge); assertTrue(clipped.size() < 64);
            assertEquals(clipped.size(), clipped.stream().distinct().count());
        }
    }

    @Test void cardinalDistanceThreeRetainsObservedBarrelAccessWithoutInventingMissingNavigationSupport() {
        var spatial = AgentSpatialMemory.empty("r", 20);
        for (Position target : List.of(new Position(3, 64, 0), new Position(-3, 64, 0), new Position(0, 64, 3), new Position(0, 64, -3))) {
            var observation = view(replace(ground(), target, "minecraft:barrel", Map.of()), Map.of("minecraft:sweet_berries", 1), spatial);
            var choices = CandidatePolicyV3.candidates(observation);
            assertTrue(choices.stream().anyMatch(a -> a.kind() == Kind.DEPOSIT && target.equals(a.target())));
            assertTrue(choices.stream().anyMatch(a -> a.kind() == Kind.EAT && target.equals(a.target())));
            assertFalse(offers(view(ground(), Map.of(), spatial), target), "Feet-only distance-three cell cannot imply support/head");
            var hidden = observation.blocks().stream().filter(cell -> !cell.position().equals(target)).toList();
            assertFalse(CandidatePolicyV3.candidates(view(hidden, observation.cargo(), spatial)).stream()
                    .anyMatch(a -> a.kind() == Kind.DEPOSIT || a.kind() == Kind.EAT));
        }
    }

    @Test void farCardinalResourceCanBeOfferedOnlyWhenItIsActuallyInTheObservedCells() {
        var spatial = AgentSpatialMemory.empty("r", 20);
        for (Position target : List.of(new Position(4, 64, 0), new Position(-4, 64, 0), new Position(0, 64, 4), new Position(0, 64, -4))) {
            var cells = replace(ground(), target, "minecraft:sweet_berry_bush", Map.of("age", "3"));
            assertEquals(List.of(target), CandidatePolicyV3.candidates(view(cells, Map.of(), spatial)).stream()
                    .filter(a -> a.kind() == Kind.HARVEST).map(Intent::target).toList());
            var hidden = cells.stream().filter(cell -> !cell.position().equals(target)).toList();
            assertTrue(CandidatePolicyV3.candidates(view(hidden, Map.of(), spatial)).stream().noneMatch(a -> a.kind() == Kind.HARVEST));
            // A target may be in the request geometry while native visibility/loading removes its actual cell.
            assertTrue(AgentSensorV3.targets(HOME).contains(target));
        }
        var absentDiagonal = new Position(2, 64, 2);
        var unchanged = replace(ground(), absentDiagonal, "minecraft:sweet_berry_bush", Map.of("age", "3"));
        assertEquals(ground(), unchanged);
        assertTrue(CandidatePolicyV3.candidates(view(unchanged, Map.of(), spatial)).stream().noneMatch(a -> a.kind() == Kind.HARVEST));
    }

    @Test void observedSafeMoveFourIsNotCappedAtTwoAndStillRequiresItsOwnCompleteSafeColumn() {
        var spatial = AgentSpatialMemory.empty("r", 20);
        var clear = view(ground(), Map.of(), spatial);
        assertEquals(16, CandidatePolicyV3.candidates(clear).stream().filter(a -> a.kind() == Kind.MOVE).count());
        for (Position target : List.of(new Position(4, 64, 0), new Position(-4, 64, 0), new Position(0, 64, 4), new Position(0, 64, -4))) {
            assertTrue(AgentMovementV3.destinations(clear).contains(target)); assertTrue(offers(clear, target));
            assertTrue(CandidatePolicyV2.candidates(clear).stream().anyMatch(a -> a.kind() == Kind.MOVE && target.equals(a.target())),
                    "Same R2 air observation must still offer the old safe MOVE4 in V2");
            var floor = new Position(target.x(), 63, target.z()); var head = new Position(target.x(), 65, target.z());
            for (Position required : List.of(floor, target, head)) {
                var missing = ground().stream().filter(cell -> !cell.position().equals(required)).toList();
                assertFalse(offers(view(missing, Map.of(), spatial), target), "Distant MOVE invented a missing column cell");
            }
            assertFalse(offers(view(replace(ground(), head, "minecraft:stone", Map.of()), Map.of(), spatial), target));
            assertFalse(offers(view(replace(ground(), floor, "minecraft:farmland", Map.of()), Map.of(), spatial), target));
            assertFalse(offers(view(replace(ground(), target, "minecraft:water", Map.of()), Map.of(), spatial), target));
            assertTrue(offers(view(replace(ground(), target, "minecraft:short_grass", Map.of()), Map.of(), spatial), target));
        }
    }

    @Test void oneBlockUpstepRequiresActuallyObservedFullSupportAndUpperHeadCell() {
        var target = new Position(1, 65, 0); var floor = new Position(1, 64, 0); var head = new Position(1, 66, 0);
        var cells = replace(ground(), floor, "minecraft:stone", Map.of());
        var spatial = AgentSpatialMemory.empty("r", 20);
        assertTrue(offers(view(cells, Map.of(), spatial), target));
        assertFalse(offers(view(cells.stream().filter(cell -> !cell.position().equals(head)).toList(), Map.of(), spatial), target));
        assertFalse(offers(view(cells.stream().filter(cell -> !cell.position().equals(floor)).toList(), Map.of(), spatial), target));
        assertFalse(offers(view(replace(cells, head, "minecraft:stone", Map.of()), Map.of(), spatial), target));
    }

    @Test void oneBlockDownstepRequiresActuallyObservedLowerSupportAndCannotInferLargerDrops() {
        var target = new Position(0, 63, 1); var floor = new Position(0, 62, 1); var head = new Position(0, 64, 1);
        var cells = replace(ground(), target, "minecraft:air", Map.of());
        var spatial = AgentSpatialMemory.empty("r", 20);
        assertTrue(offers(view(cells, Map.of(), spatial), target));
        assertFalse(offers(view(cells.stream().filter(cell -> !cell.position().equals(floor)).toList(), Map.of(), spatial), target));
        assertFalse(offers(view(cells.stream().filter(cell -> !cell.position().equals(head)).toList(), Map.of(), spatial), target));
        var deeper = new Position(0, 62, 1);
        assertFalse(offers(view(replace(cells, deeper, "minecraft:air", Map.of()), Map.of(), spatial), deeper));
        var higher = new Position(1, 66, 0);
        assertFalse(offers(view(replace(ground(), new Position(1, 65, 0), "minecraft:stone", Map.of()), Map.of(), spatial), higher));
    }

    @Test void onlyRipeBerriesAreHarvestableInV3WhileV2RetainsItsFrozenMask() {
        var target = new Position(1, 64, 0);
        for (String age : List.of("0", "1", "2", "3", "bad")) {
            var observation = view(replace(ground(), target, "minecraft:sweet_berry_bush", Map.of("age", age)),
                    Map.of(), AgentSpatialMemory.empty("r", 20));
            assertEquals(age.equals("3"), CandidatePolicyV3.candidates(observation).stream()
                    .anyMatch(a -> a.kind() == Kind.HARVEST && target.equals(a.target())), age);
            assertEquals(age.equals("2") || age.equals("3"), CandidatePolicyV2.candidates(observation).stream()
                    .anyMatch(a -> a.kind() == Kind.HARVEST && target.equals(a.target())), age);
            var action = new Intent("lease", 21, Kind.HARVEST, target);
            assertArrayEquals(CandidatePolicyV2.features(observation, action), Arrays.copyOf(CandidatePolicyV3.features(observation, action), 243));
        }
    }

    @Test void denseUnripeBushesCannotHideARipeTargetBehindTheInheritedHarvestCap() {
        var cells = new ArrayList<SeenBlock>();
        for (int index = 0; index < 24; index++) cells.add(new SeenBlock(new Position(-3 + index / 5, 64, -2 + index % 5),
                "minecraft:sweet_berry_bush", Map.of("age", "2")));
        var ripe = new Position(2, 64, 2);
        cells.add(new SeenBlock(ripe, "minecraft:sweet_berry_bush", Map.of("age", "3")));
        cells.add(new SeenBlock(new Position(0, 64, -4), "minecraft:barrel"));
        var observation = view(cells, Map.of("minecraft:oak_log", 1), AgentSpatialMemory.empty("r", 20));
        var old = CandidatePolicyV2.candidates(observation); var fresh = CandidatePolicyV3.candidates(observation);
        // V2 inherits the earlier V1 plant cap of sixteen, before its own twenty-four budget.
        assertEquals(16, old.stream().filter(a -> a.kind() == Kind.HARVEST).count());
        assertFalse(old.stream().anyMatch(a -> a.kind() == Kind.HARVEST && ripe.equals(a.target())));
        assertEquals(List.of(ripe), fresh.stream().filter(a -> a.kind() == Kind.HARVEST).map(Intent::target).toList());
        assertEquals(old.stream().filter(a -> a.kind() != Kind.HARVEST && a.kind() != Kind.MOVE).toList(),
                fresh.stream().filter(a -> a.kind() != Kind.HARVEST && a.kind() != Kind.MOVE).toList());
        assertEquals(26, observation.blocks().size());
    }

    @Test void safeNativeVegetationAddsMovesButDoesNotChangeFrozenV2Mask() {
        Position target = new Position(1, 64, 0);
        for (String plant : AgentMovementV3.SAFE_VEGETATION) {
            var cells = replace(ground(), target, plant, Map.of());
            var observation = view(cells, Map.of(), AgentSpatialMemory.empty("r", 20));
            assertTrue(offers(observation, target), plant);
            assertFalse(CandidatePolicyV2.candidates(observation).stream().anyMatch(a -> a.kind() == Kind.MOVE && target.equals(a.target())), plant);
            assertEquals(1, CandidatePolicyV3.features(observation, new Intent("lease", 21, Kind.MOVE, target))[255]);
        }
    }

    @Test void dangerousUnknownWetMissingAndPartialSupportCellsRemainUnavailable() {
        Position target = new Position(1, 64, 0);
        for (String id : List.of("minecraft:fire", "minecraft:wither_rose", "minecraft:sweet_berry_bush", "minecraft:cactus", "minecraft:water", "minecraft:powder_snow", "example:unknown_plant"))
            assertFalse(offers(view(replace(ground(), target, id, Map.of()), Map.of(), AgentSpatialMemory.empty("r", 20)), target), id);
        assertFalse(offers(view(replace(ground(), target, "minecraft:poppy", Map.of("waterlogged", "true")), Map.of(), AgentSpatialMemory.empty("r", 20)), target));
        for (String support : List.of("minecraft:farmland", "minecraft:dirt_path", "minecraft:oak_slab", "minecraft:magma_block"))
            assertFalse(offers(view(replace(ground(), new Position(1, 63, 0), support, Map.of()), Map.of(), AgentSpatialMemory.empty("r", 20)), target));
        var missing = ground().stream().filter(b -> !b.position().equals(new Position(1, 65, 0))).toList();
        assertFalse(offers(view(missing, Map.of(), AgentSpatialMemory.empty("r", 20)), target));
    }

    @Test void separateSpatialMemoryRemembersAnOlderVisitWithoutInventingAnEpisodeOrChangingOldFeaturePrefix() {
        Position target = new Position(1, 64, 0);
        var cells = new ArrayList<AgentSpatialMemory.Cell>();
        for (int i = 1; i <= 9; i++) cells.add(new AgentSpatialMemory.Cell(new Position(i, 64, 0), 100 + i, 1));
        var observation = view(ground(), Map.of(), memory(cells));
        var action = new Intent("lease", 21, Kind.MOVE, target);
        double[] old = CandidatePolicyV2.features(observation, action), current = CandidatePolicyV3.features(observation, action);
        assertEquals(0, old[CandidatePolicyV2.FEATURES.indexOf("memory.move.visited")]);
        assertEquals(1, current[243]); assertEquals(1.0 / 8, current[244]); assertTrue(current[245] > 0);
        assertArrayEquals(old, Arrays.copyOf(current, 243)); assertTrue(observation.memory().episodes().isEmpty());
        assertEquals(9, observation.spatialMemory().cells().size());
    }

    @Test void revisitingIsNotProhibitedAndObservedUsefulReturnCanCompeteWithItsCost() {
        var target = new Position(1, 64, 0); var barrel = new Position(2, 64, 0);
        var observation = view(replace(ground(), barrel, "minecraft:barrel", Map.of()), Map.of("minecraft:sweet_berries", 2),
                memory(List.of(new AgentSpatialMemory.Cell(target, 800, 3))));
        assertTrue(offers(observation, target));
        var toward = CandidatePolicyV3.features(observation, new Intent("lease", 21, Kind.MOVE, target));
        var away = CandidatePolicyV3.features(observation, new Intent("lease", 21, Kind.MOVE, new Position(-1, 64, 0)));
        assertEquals(1, toward[243]); assertTrue(toward[251] > 0); assertTrue(away[251] < 0);
        assertEquals(toward[251] * .6, toward[252], 1e-12);
        var unknown = view(ground(), Map.of("minecraft:sweet_berries", 2), observation.spatialMemory());
        assertEquals(0, CandidatePolicyV3.features(unknown, new Intent("lease", 21, Kind.MOVE, target))[251]);
    }

    @Test void exactNewCanonicalContractRoundTripsAndRejectsChangedSemanticsOrForeignModels() {
        var model = CandidatePolicyV3.fromWeights(new double[256]);
        assertEquals(256, CandidatePolicyV3.FEATURES.size()); assertEquals(243, CandidatePolicyV2.FEATURES.size());
        assertEquals(model.encode(), CandidatePolicyV3.decode(model.encode()).encode());
        assertEquals(model.sha256(), CandidatePolicyV3.decode(model.encode()).sha256());
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.decode(model.encode().replace(AgentSensorV3.CONTRACT, "all-world-ore-index")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.decode(model.encode().replace(AgentSensorV3.CONTRACT,
                "local-v3-near3x3x3-eight-rays2-cardinal4-three-heights-upper2-max64-loaded-visible-range6")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.decode(model.encode().replace(AgentSensorV3.CONTRACT,
                "local-v3-own-cardinal1-yminus2to2-diagonal1-yminus1to1-eight-rays2-yminus1to1-own-yminus3-plus3-plus4-max64-loaded-visible-range6")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.decode(model.encode().replace(AgentSensorV3.CONTRACT,
                "local-v3-own-cardinal1-yminus2to2-diagonal1-yminus1to1-cardinal2-and4-yminus1to1-own-yminus3-plus3-plus4-max64-loaded-visible-range6")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.decode(model.encode().replace(CandidatePolicyV3.CATALOG_SHA256, "0".repeat(64))));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.decode(model.encode().replaceFirst("0x0.0p0", "NaN")));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV2.decode(model.encode()));
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.decode(CandidatePolicyV2.fromWeights(new double[243]).encode()));
    }

    @Test void privateSpatialInputAndDiagnosticRecordingDoNotMutateFrozenBasesOrForceActions() {
        var observation = view(ground(), Map.of(), AgentSpatialMemory.empty("r", 20));
        var v1 = CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]);
        var v2 = CandidatePolicyV2.fromWeights(new double[243]);
        String first = v1.encode(), second = v2.encode(); var oldChoices = CandidatePolicyV2.candidates(observation);
        var v3 = CandidatePolicyV3.fromWeights(new double[256]);
        var expected = v3.decide(observation); var captured = v3.decide(observation, new SelectionDiagnostic.Capture());
        assertEquals(expected, captured); assertEquals(Kind.WAIT, expected.intent().kind()); // Zero-weight unit fixture, not a trained model.
        assertTrue(CandidatePolicyV3.candidates(observation).size() <= 128);
        assertEquals(oldChoices, CandidatePolicyV2.candidates(observation)); assertEquals(first, v1.encode()); assertEquals(second, v2.encode());
        assertTrue(CandidatePolicyV3.candidates(observation).stream().noneMatch(a -> a.kind() == Kind.TILL));
    }

    @Test void cancellationAndTerminalSpatialStateCannotProduceLatePolicyWork() {
        var observation = view(ground(), Map.of(), AgentSpatialMemory.empty("r", 20));
        try { Thread.currentThread().interrupt(); assertThrows(CancellationException.class, () -> CandidatePolicyV3.candidates(observation)); }
        finally { Thread.interrupted(); }
        assertThrows(IllegalArgumentException.class, () -> CandidatePolicyV3.candidates(view(ground(), Map.of(), AgentSpatialMemory.terminate(observation.spatialMemory()))));
    }
}
