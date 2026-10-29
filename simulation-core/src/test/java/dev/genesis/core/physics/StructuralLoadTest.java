package dev.genesis.core.physics;

import dev.genesis.core.physics.StructuralSupport.Cell;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static dev.genesis.core.physics.StructuralLoad.Material.*;
import static org.junit.jupiter.api.Assertions.*;

class StructuralLoadTest {
    @Test
    void ungroundedCycleCannotGenerateSupportOrLoseItsOwnWeight() {
        var cells = Map.of(c(0, 0), TIMBER, c(1, 0), TIMBER, c(1, 1), TIMBER, c(0, 1), TIMBER);
        var report = StructuralLoad.assess(cells, Set.of());
        assertEquals(cells.keySet(), report.unsupported());
        assertEquals(cells.keySet(), report.unstable());
        assertTrue(report.grounded().isEmpty());
        assertTrue(report.parents().isEmpty());
        assertTrue(report.loads().values().stream().allMatch(weight -> weight == 2));
    }

    @Test
    void timberCantileverFailsUnderWeightButMetalSupportCarriesTheSameStone() {
        Map<Cell, StructuralLoad.Material> beam = new HashMap<>();
        beam.put(c(0, 0), TIMBER);
        for (int x = 1; x <= 3; x++) beam.put(c(x, 0), STONE);
        var weak = StructuralLoad.assess(beam, Set.of(c(0, 0)));
        assertEquals(14, weak.loads().get(c(0, 0)));
        assertEquals(Set.of(c(0, 0)), weak.overloaded());
        assertEquals(beam.keySet(), weak.unstable());
        beam.put(c(0, 0), METAL);
        var strong = StructuralLoad.assess(beam, Set.of(c(0, 0)));
        assertEquals(20, strong.loads().get(c(0, 0)));
        assertTrue(strong.stable());
    }

    @Test
    void overloadedIntermediateSupportDestabilizesOnlyItsDependentBranch() {
        var cells = Map.of(c(0, 0), METAL, c(1, 0), PLANK, c(2, 0), STONE, c(3, 0), STONE,
                c(0, 1), TIMBER);
        var report = StructuralLoad.assess(cells, Set.of(c(0, 0)));
        assertEquals(Set.of(c(1, 0)), report.overloaded());
        assertEquals(Set.of(c(1, 0), c(2, 0), c(3, 0)), report.unstable());
        assertEquals(19, report.loads().get(c(0, 0)));
        assertFalse(report.unstable().contains(c(0, 1)));
    }

    @Test
    void deterministicGroundForestDoesNotCountACycleOrSharedLoadTwice() {
        Map<Cell, StructuralLoad.Material> forward = new LinkedHashMap<>();
        forward.put(c(0, 0), METAL); forward.put(c(1, 0), TIMBER);
        forward.put(c(1, 1), TIMBER); forward.put(c(0, 1), TIMBER);
        var reverse = new LinkedHashMap<Cell, StructuralLoad.Material>();
        forward.entrySet().stream().sorted(Map.Entry.<Cell, StructuralLoad.Material>comparingByKey().reversed())
                .forEach(entry -> reverse.put(entry.getKey(), entry.getValue()));
        var report = StructuralLoad.assess(forward, Set.of(c(0, 0)));
        assertEquals(report, StructuralLoad.assess(reverse, Set.of(c(0, 0))));
        assertEquals(14, report.loads().get(c(0, 0)));
        assertEquals(3, report.parents().size());
        assertTrue(report.stable());
        forward.clear();
        assertEquals(4, report.grounded().size());
        assertThrows(UnsupportedOperationException.class, () -> report.loads().clear());
        assertThrows(UnsupportedOperationException.class, () -> report.unstable().clear());
    }

    @Test
    void independentAnchorsShareTheirOwnBranchesAndCoordinateLimitsNeverWrap() {
        var cells = Map.of(c(0, 0), TIMBER, c(1, 0), STONE, c(2, 0), STONE, c(3, 0), TIMBER);
        var report = StructuralLoad.assess(cells, Set.of(c(0, 0), c(3, 0)));
        assertEquals(6, report.loads().get(c(0, 0)));
        assertEquals(6, report.loads().get(c(3, 0)));
        assertTrue(report.stable());
        Cell minimum = c(Integer.MIN_VALUE, 0), maximum = c(Integer.MAX_VALUE, 0);
        assertEquals(Set.of(maximum), StructuralLoad.assess(Map.of(minimum, METAL, maximum, TIMBER), Set.of(minimum)).unsupported());
    }

    @Test
    void oversizedGraphsAndForeignAnchorsAreRejected() {
        Map<Cell, StructuralLoad.Material> cells = new HashMap<>();
        for (int x = 0; x <= StructuralLoad.MAX_NODES; x++) cells.put(c(x, 0), TIMBER);
        assertThrows(IllegalArgumentException.class, () -> StructuralLoad.assess(cells, Set.of(c(0, 0))));
        assertThrows(IllegalArgumentException.class, () -> StructuralLoad.assess(Map.of(), Set.of(c(0, 0))));
        assertTrue(StructuralLoad.assess(Map.of(), Set.of()).stable());
    }

    private static Cell c(int x, int y) { return new Cell(x, y, 0); }
}
