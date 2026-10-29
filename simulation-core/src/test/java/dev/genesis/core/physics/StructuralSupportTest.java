package dev.genesis.core.physics;

import dev.genesis.core.production.Blueprint;
import dev.genesis.core.production.ProductionCatalog;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static dev.genesis.core.physics.StructuralSupport.Material.*;
import static org.junit.jupiter.api.Assertions.*;

class StructuralSupportTest {
    @Test
    void floatingCycleAndDiagonalContactHaveNoSupport() {
        Map<StructuralSupport.Cell, StructuralSupport.Material> cells = Map.of(
                cell(0, 0, 0), TIMBER, cell(0, 2, 0), TIMBER, cell(1, 2, 0), TIMBER,
                cell(1, 3, 0), TIMBER, cell(0, 3, 0), TIMBER, cell(1, 1, 1), TIMBER);
        var report = StructuralSupport.assess(cells, Set.of(cell(0, 0, 0)));
        assertEquals(Set.of(cell(0, 0, 0)), report.supported());
        assertEquals(5, report.unsupported().size());
    }

    @Test
    void finiteCantileverCannotRefreshBudgetByEnteringAnotherTimber() {
        Map<StructuralSupport.Cell, StructuralSupport.Material> cells = new HashMap<>();
        for (int x = 0; x <= 5; x++) cells.put(cell(x, 0, 0), TIMBER);
        var report = StructuralSupport.assess(cells, Set.of(cell(0, 0, 0)));
        assertEquals(Set.of(cell(4, 0, 0), cell(5, 0, 0)), report.unsupported());
        assertEquals(0, report.remainingBudget().get(cell(3, 0, 0)));
        assertTrue(StructuralSupport.assess(cells, Set.of(cell(0, 0, 0), cell(5, 0, 0))).stable());
    }

    @Test
    void planksAndFixturesLimitTransmittedSupport() {
        Map<StructuralSupport.Cell, StructuralSupport.Material> cells = new HashMap<>();
        for (int x = 0; x <= 3; x++) cells.put(cell(x, 0, 0), PLANK);
        assertEquals(Set.of(cell(3, 0, 0)), StructuralSupport.assess(cells, Set.of(cell(0, 0, 0))).unsupported());
        cells = Map.of(cell(0, 0, 0), TIMBER, cell(0, 1, 0), FIXTURE, cell(0, 2, 0), TIMBER);
        var report = StructuralSupport.assess(cells, Set.of(cell(0, 0, 0)));
        assertTrue(report.supported().contains(cell(0, 1, 0)));
        assertEquals(Set.of(cell(0, 2, 0)), report.unsupported());
    }

    @Test
    void verticalChainsAreFiniteAndBrokenConnectionsDoNotJumpMissingCells() {
        Map<StructuralSupport.Cell, StructuralSupport.Material> cells = new HashMap<>();
        for (int y = 0; y <= 13; y++) cells.put(cell(0, y, 0), TIMBER);
        assertEquals(Set.of(cell(0, 13, 0)), StructuralSupport.assess(cells, Set.of(cell(0, 0, 0))).unsupported());
        cells.remove(cell(0, 2, 0));
        var report = StructuralSupport.assess(cells, Set.of(cell(0, 0, 0)));
        assertEquals(Set.of(cell(0, 0, 0), cell(0, 1, 0)), report.supported());
        assertEquals(11, report.unsupported().size());
    }

    @Test
    void currentWorkshopAndGranaryBlueprintsHaveSupportedRoofs() {
        for (Blueprint.Type type : Blueprint.Type.values()) {
            Map<StructuralSupport.Cell, StructuralSupport.Material> cells = new HashMap<>();
            Set<StructuralSupport.Cell> ground = new TreeSet<>();
            for (var block : Blueprint.of(type).placements()) {
                var position = cell(block.x(), block.y(), block.z());
                var material = block.blockId().equals(ProductionCatalog.OAK_LOG) ? TIMBER
                        : block.blockId().equals(ProductionCatalog.OAK_PLANKS) ? PLANK : FIXTURE;
                cells.put(position, material);
                if (block.y() == 0) ground.add(position);
            }
            assertTrue(StructuralSupport.assess(cells, ground).stable(), type.toString());
            assertTrue(StructuralSupport.assess(cells, Set.of()).supported().isEmpty(), type.toString());
        }
    }

    @Test
    void strongestGroundedRouteWinsIndependentlyOfIterationOrder() {
        Map<StructuralSupport.Cell, StructuralSupport.Material> forward = new LinkedHashMap<>();
        for (int x = 0; x <= 5; x++) forward.put(cell(x, 0, 0), TIMBER);
        forward.put(cell(2, 1, 0), PLANK);
        forward.put(cell(2, 2, 0), PLANK);
        var keys = new ArrayList<>(forward.keySet());
        Collections.reverse(keys);
        Map<StructuralSupport.Cell, StructuralSupport.Material> reverse = new LinkedHashMap<>();
        keys.forEach(key -> reverse.put(key, forward.get(key)));
        Set<StructuralSupport.Cell> anchors = Set.of(cell(0, 0, 0), cell(5, 0, 0));
        var a = StructuralSupport.assess(forward, anchors);
        var b = StructuralSupport.assess(reverse, anchors);
        assertEquals(a, b);
        assertEquals(new ArrayList<>(a.supported()), new ArrayList<>(b.supported()));
        assertEquals(8, a.remainingBudget().get(cell(4, 0, 0)));
    }

    @Test
    void resultsAreIndependentImmutableSnapshotsAndEmptyStructuresAreAccepted() {
        Map<StructuralSupport.Cell, StructuralSupport.Material> cells = new HashMap<>();
        cells.put(cell(0, 0, 0), TIMBER);
        var report = StructuralSupport.assess(cells, Set.of(cell(0, 0, 0)));
        cells.clear();
        assertEquals(Set.of(cell(0, 0, 0)), report.supported());
        assertThrows(UnsupportedOperationException.class, () -> report.supported().clear());
        assertThrows(UnsupportedOperationException.class, () -> report.unsupported().add(cell(1, 0, 0)));
        assertThrows(UnsupportedOperationException.class, () -> report.remainingBudget().put(cell(0, 0, 0), 99));
        assertTrue(StructuralSupport.assess(Map.of(), Set.of()).stable());
    }

    @Test
    void boundedInputRejectsUnknownAnchorsAndDoesNotWrapIntegerCoordinates() {
        assertThrows(IllegalArgumentException.class, () -> StructuralSupport.assess(Map.of(), Set.of(cell(0, 0, 0))));
        Map<StructuralSupport.Cell, StructuralSupport.Material> oversized = new HashMap<>();
        for (int x = 0; x <= StructuralSupport.MAX_CELLS; x++) oversized.put(cell(x, 0, 0), TIMBER);
        assertThrows(IllegalArgumentException.class, () -> StructuralSupport.assess(oversized, Set.of(cell(0, 0, 0))));
        var minimum = cell(Integer.MIN_VALUE, 0, 0);
        var maximum = cell(Integer.MAX_VALUE, 0, 0);
        assertEquals(Set.of(maximum), StructuralSupport.assess(Map.of(minimum, TIMBER, maximum, TIMBER), Set.of(minimum)).unsupported());
    }

    private static StructuralSupport.Cell cell(int x, int y, int z) {
        return new StructuralSupport.Cell(x, y, z);
    }
}
