package dev.genesis.core.factory.fluid;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.genesis.core.factory.fluid.FluidNetwork.*;
import static dev.genesis.core.factory.fluid.FluidType.*;
import static org.junit.jupiter.api.Assertions.*;

class FluidNetworkTest {
    private static final Cell ORIGIN = new Cell(0, 0, 0);

    @Test
    void reciprocalPortsConnectVerticalAndHorizontalPipesButRejectOneWayContact() {
        var up = new Cell(0, 1, 0);
        var east = new Cell(1, 1, 0);
        var wrong = new Cell(-1, 0, 0);
        Map<Cell, Node> world = Map.of(ORIGIN, node(FluidTank.of(1_000, WATER, 1_000), Face.UP, Face.WEST),
                up, node(FluidTank.empty(1_000), Face.DOWN, Face.EAST),
                east, node(FluidTank.empty(1_000), Face.WEST),
                wrong, node(FluidTank.of(1_000, CRUDE_OIL, 500), Face.WEST));
        var report = inspect(ORIGIN, cell -> true, world::get);
        assertEquals(Set.of(ORIGIN, up, east), report.nodes().keySet());
        assertEquals(2, report.edges().size());
        assertTrue(report.usable());
        assertEquals(1_000, report.transfer(ORIGIN, east, 1_000).orElseThrow().moved());
        assertTrue(report.transfer(ORIGIN, wrong, 1_000).isEmpty());
    }

    @Test
    void cyclicPipesVisitEachCellOnceAndCannotTransferBackIntoTheSameTank() {
        var east = new Cell(1, 0, 0);
        var corner = new Cell(1, 0, 1);
        var south = new Cell(0, 0, 1);
        Map<Cell, Node> world = new HashMap<>();
        for (Cell cell : List.of(ORIGIN, east, corner, south)) world.put(cell, node(FluidTank.empty(16_000)));
        world.put(ORIGIN, node(FluidTank.of(16_000, LUBRICANT, 1_000)));
        Set<Cell> reads = new HashSet<>();
        var report = inspect(ORIGIN, cell -> true, cell -> {
            assertTrue(reads.add(cell), "A cycle read the same cell twice");
            return world.get(cell);
        });
        assertEquals(4, report.nodes().size());
        assertEquals(4, report.edges().size());
        assertTrue(report.transfer(ORIGIN, ORIGIN, 500).isEmpty());
        var plan = report.transfer(ORIGIN, corner, 500).orElseThrow();
        assertEquals(500, plan.sourceAfter().amount());
        assertEquals(500, plan.targetAfter().amount());
        assertEquals(1_000, plan.sourceAfter().amount() + plan.targetAfter().amount());
        assertEquals(1_000, report.nodes().get(ORIGIN).tank().amount(), "Planning rewrote its immutable snapshot");
    }

    @Test
    void unknownBoundaryPreventsPlanningAndNeverCallsTheWorldResolverThere() {
        var unknown = new Cell(1, 0, 0);
        var down = new Cell(0, -1, 0);
        Map<Cell, Node> world = Map.of(ORIGIN, node(FluidTank.of(1_000, WATER, 1_000)),
                down, node(FluidTank.empty(1_000)));
        var report = inspect(ORIGIN, cell -> !cell.equals(unknown), cell -> {
            assertNotEquals(unknown, cell, "Unavailable cells must not be read or loaded");
            return world.get(cell);
        });
        assertEquals(2, report.nodes().size());
        assertFalse(report.complete());
        assertFalse(report.usable());
        assertTrue(report.transfer(ORIGIN, down, 500).isEmpty());
        var absent = inspect(unknown, cell -> false, cell -> { fail("Unavailable origin was resolved"); return null; });
        assertTrue(absent.nodes().isEmpty());
        assertFalse(absent.complete());
        var air = inspect(ORIGIN, cell -> true, cell -> null);
        assertTrue(air.complete());
        assertFalse(air.usable());
    }

    @Test
    void exactly128NodesAreAcceptedAndThe129thRefusesTheEntireTransfer() {
        Map<Cell, Node> world = new HashMap<>();
        for (int x = 0; x < MAX_NODES; x++) world.put(new Cell(x, 0, 0),
                node(FluidTank.empty(1_000), Face.WEST, Face.EAST));
        world.put(ORIGIN, node(FluidTank.of(1_000, WATER, 1_000), Face.WEST, Face.EAST));
        assertTrue(inspect(ORIGIN, cell -> true, world::get).usable());
        world.put(new Cell(MAX_NODES, 0, 0), node(FluidTank.empty(1_000), Face.WEST, Face.EAST));
        Set<Cell> reads = new HashSet<>();
        var tooLarge = inspect(ORIGIN, cell -> true, cell -> {
            assertTrue(reads.add(cell)); return world.get(cell);
        });
        assertEquals(MAX_NODES, tooLarge.nodes().size());
        assertFalse(tooLarge.complete());
        assertTrue(tooLarge.transfer(ORIGIN, new Cell(1, 0, 0), 1_000).isEmpty());
        assertTrue(reads.size() <= MAX_OBSERVATIONS);

        Set<Cell> infiniteReads = new HashSet<>();
        var infinite = inspect(ORIGIN, cell -> true, cell -> {
            assertTrue(infiniteReads.add(cell)); return node(FluidTank.empty(1_000));
        });
        assertEquals(MAX_NODES, infinite.nodes().size());
        assertFalse(infinite.complete());
        assertTrue(infiniteReads.size() <= MAX_OBSERVATIONS, "Unbounded observer work exceeded the hard ceiling");
    }

    @Test
    void incompatibleFluidInABranchBlocksTransferUntilThatBranchIsIsolated() {
        var east = new Cell(1, 0, 0);
        var south = new Cell(0, 0, 1);
        Map<Cell, Node> world = new HashMap<>(Map.of(ORIGIN, node(FluidTank.of(1_000, WATER, 1_000)),
                east, node(FluidTank.empty(1_000)), south, node(FluidTank.of(1_000, STEAM, 100))));
        var blocked = inspect(ORIGIN, cell -> true, world::get);
        assertTrue(blocked.complete());
        assertFalse(blocked.compatible());
        assertTrue(blocked.transfer(ORIGIN, east, 1_000).isEmpty());
        world.remove(south);
        assertEquals(1_000, inspect(ORIGIN, cell -> true, world::get).transfer(ORIGIN, east, 1_000).orElseThrow().moved());
        assertFalse(blocked.compatible(), "Changing the world changed an earlier observation");
    }

    @Test
    void snapshotsAreSortedDefensiveCopiesAndCoordinatesDoNotWrap() {
        Set<Face> ports = EnumSet.of(Face.WEST, Face.EAST);
        Node first = new Node("genesis:pipe", ports, FluidTank.empty(1_000));
        ports.clear();
        var east = new Cell(1, 0, 0);
        Map<Cell, Node> world = new HashMap<>(Map.of(ORIGIN, first, east, first));
        var report = inspect(east, cell -> true, world::get);
        world.clear();
        assertEquals(List.of(ORIGIN, east), new ArrayList<>(report.nodes().keySet()));
        assertEquals(2, first.ports().size());
        assertThrows(UnsupportedOperationException.class, () -> first.ports().clear());
        assertThrows(UnsupportedOperationException.class, () -> report.nodes().clear());
        assertThrows(UnsupportedOperationException.class, () -> report.edges().clear());
        var maximum = new Cell(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
        var minimum = new Cell(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE);
        assertTrue(maximum.compareTo(minimum) > 0);
        for (Face face : List.of(Face.UP, Face.EAST, Face.SOUTH)) assertTrue(face.neighbor(maximum).isEmpty());
        for (Face face : List.of(Face.DOWN, Face.WEST, Face.NORTH)) assertTrue(face.neighbor(minimum).isEmpty());
        Map<Cell, Node> boundary = Map.of(maximum, node(FluidTank.empty(1_000)), minimum, node(FluidTank.empty(1_000)));
        assertEquals(Set.of(maximum), inspect(maximum, cell -> true, boundary::get).nodes().keySet());
    }

    private static Node node(FluidTank tank, Face... ports) {
        return new Node("genesis:pipe", ports.length == 0 ? EnumSet.allOf(Face.class) : Set.of(ports), tank);
    }
}
