package dev.genesis.core.factory.rail;

import dev.genesis.core.runtime.TickBudget;
import org.junit.jupiter.api.Test;
import java.util.*;
import static dev.genesis.core.factory.rail.RailTopology.*;
import static org.junit.jupiter.api.Assertions.*;

class RailPolicyTest {
    private static TickBudget budget(int probes) {
        var limits = new EnumMap<TickBudget.Kind, Integer>(TickBudget.Kind.class);
        for (var kind : TickBudget.Kind.values()) limits.put(kind, probes);
        return new TickBudget(limits);
    }
    @Test void everyShapeIsReciprocalAndSlopesRequireMatchingHeight() {
        Cell origin = new Cell(0, 10, 0);
        for (Shape shape : Shape.values()) for (Port port : shape.ports()) {
            Shape flat = port.heading() % 2 == 0 ? Shape.NORTH_SOUTH : Shape.EAST_WEST;
            Cell neighbor = origin.offset(port.heading(), port.rise());
            assertTrue(connected(origin, shape, neighbor, flat), shape.name());
            assertTrue(connected(neighbor, flat, origin, shape), shape.name());
            assertFalse(connected(origin, shape, new Cell(neighbor.x(), neighbor.y() + 1, neighbor.z()), flat));
        }
        assertFalse(connected(origin, Shape.NORTH_SOUTH, origin.offset(1, 0), Shape.EAST_WEST));
    }
    @Test void routeSearchResumesUnderOneProbeBudgetAndKeepsPathImmutable() {
        var search = new RailRouteSearch(new Cell(0, 0, 0), new Cell(20, 0, 0));
        var budget = budget(1); int cycles = 0;
        while (search.status() == RailRouteSearch.Status.SEARCHING && cycles++ < 200) {
            budget.reset(); search.advance(cell -> cell.y() == 0 && cell.z() == 0 && cell.x() >= 0 && cell.x() <= 20
                    ? new RailRouteSearch.Probe(true, Shape.EAST_WEST) : RailRouteSearch.Probe.empty(), budget);
            assertTrue(budget.used().get(TickBudget.Kind.PATH_PROBE) <= 1);
        }
        assertEquals(RailRouteSearch.Status.FOUND, search.status()); assertEquals(21, search.path().size());
        assertThrows(UnsupportedOperationException.class, () -> search.path().clear());
    }
    @Test void missingChunkNeverBecomesAPath() {
        var search = new RailRouteSearch(new Cell(0, 0, 0), new Cell(2, 0, 0));
        assertEquals(RailRouteSearch.Status.UNLOADED, search.advance(cell -> cell.x() == 1 ? RailRouteSearch.Probe.unloaded()
                : cell.y() == 0 && cell.z() == 0 && cell.x() >= 0 && cell.x() <= 2 ? new RailRouteSearch.Probe(true, Shape.EAST_WEST) : RailRouteSearch.Probe.empty(), budget(100)));
        assertTrue(search.path().isEmpty());
    }
    @Test void railGraphCapFailsClosedAndCyclesTerminate() {
        var search = new RailRouteSearch(new Cell(0, 0, 0), new Cell(256, 0, 0));
        while (search.status() == RailRouteSearch.Status.SEARCHING) search.advance(cell -> cell.y() == 0 && cell.z() == 0
                ? new RailRouteSearch.Probe(true, Shape.EAST_WEST) : RailRouteSearch.Probe.empty(), budget(1000));
        assertEquals(RailRouteSearch.Status.TOO_LARGE, search.status()); assertEquals(256, search.visited());
        var square = Map.of(new Cell(0, 0, 0), Shape.SOUTH_EAST, new Cell(1, 0, 0), Shape.SOUTH_WEST,
                new Cell(0, 0, 1), Shape.NORTH_EAST, new Cell(1, 0, 1), Shape.NORTH_WEST);
        search = new RailRouteSearch(new Cell(0, 0, 0), new Cell(10, 0, 0));
        assertEquals(RailRouteSearch.Status.NO_ROUTE, search.advance(cell -> new RailRouteSearch.Probe(true, square.get(cell)), budget(100)));
        assertEquals(4, search.visited());
    }
    @Test void reservationFailureIsAtomicAndOwnerCannotStealAnotherTrain() {
        var reservations = new RailReservations(); UUID first = UUID.randomUUID(), second = UUID.randomUUID();
        Cell a = new Cell(0, 0, 0), b = new Cell(1, 0, 0), c = new Cell(2, 0, 0);
        assertTrue(reservations.reserve(first, List.of(a, b)));
        assertFalse(reservations.reserve(second, List.of(c, b)));
        assertTrue(reservations.freeFor(second, c)); assertTrue(reservations.owns(first, b));
        assertTrue(reservations.reserve(first, List.of(b, c))); assertTrue(reservations.freeFor(second, a));
        reservations.release(first); assertEquals(0, reservations.cellCount());
    }
    @Test void reservationLimitAndDuplicateCellsAreRejected() {
        var reservations = new RailReservations();
        for (int i = 0; i < 32; i++) assertTrue(reservations.reserve(UUID.randomUUID(), List.of(new Cell(i, 0, 0))));
        assertFalse(reservations.reserve(UUID.randomUUID(), List.of(new Cell(32, 0, 0))));
        assertThrows(IllegalArgumentException.class, () -> reservations.reserve(UUID.randomUUID(), List.of(new Cell(0, 0, 0), new Cell(0, 0, 0))));
    }
    @Test void waitConditionsObserveCargoAndInactivityWithoutChangingIt() {
        var cargo = new RailWait.Cargo(64, 16, false, 90);
        assertTrue(new RailWait(RailWait.Kind.TIME, 50, "").ready(100, 50, cargo));
        assertFalse(new RailWait(RailWait.Kind.EMPTY, 0, "").ready(100, 50, cargo));
        assertFalse(new RailWait(RailWait.Kind.FULL, 0, "").ready(100, 50, cargo));
        assertTrue(new RailWait(RailWait.Kind.ITEM_COUNT, 16, "minecraft:iron_ingot").ready(100, 50, cargo));
        assertFalse(new RailWait(RailWait.Kind.INACTIVITY, 20, "").ready(100, 50, cargo));
        assertTrue(new RailWait(RailWait.Kind.INACTIVITY, 20, "").ready(110, 50, cargo));
        assertFalse(new RailWait(RailWait.Kind.TIME, 0, "").ready(50, 90, cargo));
    }
    @Test void fuelIsCeilingPerLegAndNeverFree() {
        assertEquals(1, fuelForEdges(0)); assertEquals(1, fuelForEdges(64));
        assertEquals(2, fuelForEdges(65)); assertEquals(4, fuelForEdges(255));
        assertThrows(IllegalArgumentException.class, () -> fuelForEdges(256));
        assertThrows(IllegalArgumentException.class, () -> fuelForEdges(-1));
    }
}
