package dev.genesis.core.mechanics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.genesis.core.mechanics.MechanicalNetwork.*;
import static org.junit.jupiter.api.Assertions.*;

class MechanicalNetworkTest {
    private static final Cell ROOT = cell(0, 0);

    @Test
    void straightAlignedShaftDeliversOneWaterSourceToTheRootMachine() {
        Cell first = cell(1, 0), last = cell(2, 0), water = cell(3, 0);
        var report = assess(Map.of(ROOT, node(Kind.SAWMILL), first, node(Kind.SHAFT_X),
                last, node(Kind.SHAFT_X, water)), ROOT, true);
        assertEquals(Set.of(ROOT, first, last), report.connected());
        assertEquals(Set.of(water), report.sourceCells());
        assertEquals(Set.of(ROOT), report.machines());
        assertEquals(8, report.capacity());
        assertEquals(4, report.load());
        assertTrue(report.assembled());
        assertTrue(report.complete());
        assertTrue(report.powered());
        assertFalse(report.overloaded());
    }

    @Test
    void rightAngleNeedsAReciprocalGearboxPort() {
        Map<Cell, Node> network = new HashMap<>(Map.of(ROOT, node(Kind.SAWMILL), cell(1, 0), node(Kind.SHAFT_X),
                cell(2, 0), node(Kind.GEARBOX), cell(2, 1), node(Kind.SHAFT_Z, cell(2, 2))));
        assertTrue(assess(network, ROOT, true).powered());
        network.put(cell(2, 0), node(Kind.SHAFT_X));
        var wrongAxis = assess(network, ROOT, true);
        assertEquals(Set.of(ROOT, cell(1, 0), cell(2, 0)), wrongAxis.connected());
        assertEquals(0, wrongAxis.capacity());
        assertFalse(wrongAxis.powered());
        network.put(cell(2, 0), node(Kind.SHAFT_Z));
        assertEquals(Set.of(ROOT, cell(1, 0)), assess(network, ROOT, true).connected(),
                "A shaft must accept the connection from the entering side too");
        network.put(cell(2, 0), node(Kind.GEARBOX));
        assertTrue(assess(network, ROOT, true).powered());
    }

    @Test
    void branchLoadStopsTheEntireRootComponentAtTwelveAndRecoversAtEight() {
        Map<Cell, Node> network = new HashMap<>(Map.of(ROOT, node(Kind.SAWMILL), cell(1, 0), node(Kind.GEARBOX),
                cell(2, 0), node(Kind.SHAFT_X, cell(3, 0)), cell(1, 1), node(Kind.SAWMILL)));
        var twoMachines = assess(network, ROOT, true);
        assertEquals(8, twoMachines.load());
        assertTrue(twoMachines.powered());
        network.put(cell(1, -1), node(Kind.SAWMILL));
        var threeMachines = assess(network, ROOT, true);
        assertEquals(3, threeMachines.machines().size());
        assertEquals(12, threeMachines.load());
        assertEquals(8, threeMachines.capacity());
        assertTrue(threeMachines.overloaded());
        assertFalse(threeMachines.powered());
        network.remove(cell(1, -1));
        assertTrue(assess(network, ROOT, true).powered());
        assertEquals(12, threeMachines.load(), "Later disconnection must not rewrite the previous observation");
    }

    @Test
    void cycleVisitsEachNodeAndSharedPhysicalWaterOnlyOnce() {
        Cell sharedWater = cell(-1, 0);
        var report = assess(Map.of(ROOT, node(Kind.SAWMILL, sharedWater),
                cell(1, 0), node(Kind.GEARBOX, sharedWater), cell(1, 1), node(Kind.GEARBOX, sharedWater),
                cell(0, 1), node(Kind.GEARBOX, sharedWater)), ROOT, true);
        assertEquals(4, report.connected().size());
        assertEquals(Set.of(sharedWater), report.sourceCells());
        assertEquals(8, report.capacity());
        assertEquals(4, report.load());
        assertTrue(report.powered());
    }

    @Test
    void disconnectedSourcesAndConsumersCannotChangeTheRootBudget() {
        Map<Cell, Node> network = new HashMap<>(Map.of(ROOT, node(Kind.SAWMILL), cell(1, 0), node(Kind.SHAFT_X, cell(2, 0))));
        var before = assess(network, ROOT, true);
        network.put(cell(100, 0), node(Kind.SAWMILL));
        network.put(cell(101, 0), node(Kind.SHAFT_X, cell(102, 0)));
        network.put(cell(103, 0), node(Kind.SAWMILL));
        assertEquals(before, assess(network, ROOT, true));
        network.put(cell(1, 0), node(Kind.SHAFT_X));
        var dryRoot = assess(network, ROOT, true);
        assertEquals(0, dryRoot.capacity());
        assertFalse(dryRoot.powered(), "A separate wet component cannot power the dry machine");
    }

    @Test
    void misalignedAndVerticalNeighborsDoNotFormAHorizontalConnection() {
        var report = assess(Map.of(ROOT, node(Kind.SAWMILL), cell(1, 0), node(Kind.SHAFT_Z, cell(1, 1)),
                new Cell(0, 1, 0), node(Kind.GEARBOX, new Cell(0, 1, 1)),
                cell(0, -1), node(Kind.SHAFT_X, cell(1, -1))), ROOT, true);
        assertEquals(Set.of(ROOT), report.connected());
        assertEquals(0, report.capacity());
        assertFalse(report.assembled());
        assertFalse(report.powered());
    }

    @Test
    void assemblyNeedsARootSawmillAndTransmissionInsteadOfOnlyAnotherMachine() {
        var machinesOnly = assess(Map.of(ROOT, node(Kind.SAWMILL, cell(-1, 0)), cell(1, 0), node(Kind.SAWMILL)), ROOT, true);
        assertEquals(8, machinesOnly.capacity());
        assertEquals(8, machinesOnly.load());
        assertFalse(machinesOnly.assembled());
        assertFalse(machinesOnly.powered());
        var shaftRoot = assess(Map.of(ROOT, node(Kind.SHAFT_X, cell(-1, 0)), cell(1, 0), node(Kind.SAWMILL)), ROOT, true);
        assertFalse(shaftRoot.assembled());
        assertFalse(shaftRoot.powered());
        var absent = assess(Map.of(cell(1, 0), node(Kind.SHAFT_X, cell(2, 0))), ROOT, true);
        assertTrue(absent.connected().isEmpty());
        assertEquals(0, absent.load());
        assertFalse(absent.assembled());
        assertFalse(absent.powered());
    }

    @Test
    void incompleteObservationNeverProducesWorkDespiteSufficientKnownCapacity() {
        var network = Map.of(ROOT, node(Kind.SAWMILL), cell(1, 0), node(Kind.SHAFT_X, cell(2, 0)));
        var unknown = assess(network, ROOT, false);
        assertTrue(unknown.assembled());
        assertEquals(8, unknown.capacity());
        assertEquals(4, unknown.load());
        assertFalse(unknown.complete());
        assertFalse(unknown.powered());
        assertTrue(assess(network, ROOT, true).powered());
    }

    @Test
    void coordinateBoundariesNeverWrapAndOrderingDoesNotOverflow() {
        Cell east = new Cell(Integer.MAX_VALUE, 0, 0), west = new Cell(Integer.MIN_VALUE, 0, 0);
        assertTrue(west.compareTo(east) < 0);
        assertTrue(east.compareTo(west) > 0);
        var wrapX = assess(Map.of(east, node(Kind.SAWMILL), west, node(Kind.SHAFT_X, cell(-2, 0))), east, true);
        assertEquals(Set.of(east), wrapX.connected());
        assertFalse(wrapX.powered());
        var nearby = assess(Map.of(east, node(Kind.SAWMILL), new Cell(Integer.MAX_VALUE - 1, 0, 0),
                node(Kind.SHAFT_X, new Cell(Integer.MAX_VALUE - 2, 0, 0))), east, true);
        assertTrue(nearby.powered(), "A legal neighbor next to the integer boundary must remain usable");
        Cell south = new Cell(0, 0, Integer.MAX_VALUE), north = new Cell(0, 0, Integer.MIN_VALUE);
        var wrapZ = assess(Map.of(north, node(Kind.SAWMILL), south, node(Kind.SHAFT_Z, cell(1, 1))), north, true);
        assertEquals(Set.of(north), wrapZ.connected());
        assertFalse(wrapZ.powered());
    }

    @Test
    void fullBoundedNetworkIsAcceptedButOversizeAndMalformedInputsAreRejected() {
        Map<Cell, Node> network = new HashMap<>();
        network.put(ROOT, node(Kind.SAWMILL));
        for (int x = 1; x < MAX_NODES; x++) network.put(cell(x, 0), node(Kind.SHAFT_X));
        network.put(cell(MAX_NODES - 1, 0), node(Kind.SHAFT_X, cell(MAX_NODES, 0)));
        var report = assess(network, ROOT, true);
        assertEquals(MAX_NODES, report.connected().size());
        assertTrue(report.powered());
        network.put(cell(1000, 1000), node(Kind.GEARBOX));
        assertThrows(IllegalArgumentException.class, () -> assess(network, ROOT, true));
        assertThrows(NullPointerException.class, () -> assess(null, ROOT, true));
        assertThrows(NullPointerException.class, () -> assess(Map.of(), null, true));
        assertThrows(NullPointerException.class, () -> new Node(null, Set.of()));
        assertThrows(NullPointerException.class, () -> new Node(Kind.SHAFT_X, null));
        var badSources = new HashSet<Cell>();
        badSources.add(null);
        assertThrows(NullPointerException.class, () -> new Node(Kind.SHAFT_X, badSources));
        Map<Cell, Node> malformed = new HashMap<>();
        malformed.put(ROOT, null);
        assertThrows(NullPointerException.class, () -> assess(malformed, ROOT, true));
        malformed.clear();
        malformed.put(null, node(Kind.SAWMILL));
        assertThrows(NullPointerException.class, () -> assess(malformed, ROOT, true));
    }

    @Test
    void observationsAreSortedImmutableAndIndependentOfInputOrderAndLaterEdits() {
        Set<Cell> water = new HashSet<>(Set.of(cell(2, 0), cell(-2, 0)));
        var shaft = new Node(Kind.SHAFT_X, water);
        Map<Cell, Node> firstOrder = new LinkedHashMap<>();
        firstOrder.put(cell(1, 0), shaft);
        firstOrder.put(ROOT, node(Kind.SAWMILL));
        Map<Cell, Node> reverseOrder = new LinkedHashMap<>();
        reverseOrder.put(ROOT, node(Kind.SAWMILL));
        reverseOrder.put(cell(1, 0), shaft);
        var report = assess(firstOrder, ROOT, true);
        assertEquals(report, assess(reverseOrder, ROOT, true));
        assertEquals(List.of(ROOT, cell(1, 0)), new ArrayList<>(report.connected()));
        assertEquals(List.of(cell(-2, 0), cell(2, 0)), new ArrayList<>(report.sourceCells()));
        assertEquals(16, report.capacity());
        water.clear();
        firstOrder.clear();
        assertEquals(2, shaft.waterSources().size());
        assertEquals(2, report.connected().size());
        assertEquals(16, report.capacity());
        assertThrows(UnsupportedOperationException.class, () -> shaft.waterSources().clear());
        assertThrows(UnsupportedOperationException.class, () -> report.connected().clear());
        assertThrows(UnsupportedOperationException.class, () -> report.sourceCells().clear());
        assertThrows(UnsupportedOperationException.class, () -> report.machines().clear());
    }

    private static Cell cell(int x, int z) { return new Cell(x, 0, z); }
    private static Node node(Kind kind, Cell... sources) { return new Node(kind, Set.of(sources)); }
}
