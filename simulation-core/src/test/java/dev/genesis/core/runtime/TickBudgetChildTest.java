package dev.genesis.core.runtime;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static dev.genesis.core.runtime.TickBudget.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class TickBudgetChildTest {
    private static TickBudget budget() { return new TickBudget(Map.of(SCAN_CELL, 64, PATH_PROBE, 4, MACHINE_OPERATION, 4, STRUCTURE_NODE, 64)); }
    @Test void earlySubsystemCannotConsumeReservedRemainderAndDoesNotReserveUnusedCapacity() {
        var parent = budget(); var vehicle = parent.child(Map.of(PATH_PROBE, 1, MACHINE_OPERATION, 1));
        assertEquals(4, parent.remaining(PATH_PROBE));
        assertTrue(vehicle.tryAcquire(PATH_PROBE)); assertFalse(vehicle.tryAcquire(PATH_PROBE));
        assertEquals(3, parent.remaining(PATH_PROBE)); assertEquals(0, vehicle.remaining(PATH_PROBE));
        assertTrue(parent.tryAcquire(PATH_PROBE, 3)); assertEquals(0, parent.remaining(PATH_PROBE));
        assertTrue(vehicle.tryAcquire(SCAN_CELL, 64)); assertEquals(0, parent.remaining(SCAN_CELL));
        assertEquals(1L, parent.denied().get(PATH_PROBE)); assertEquals(1L, vehicle.denied().get(PATH_PROBE));
    }
    @Test void competingChildrenAndDirectConsumerShareHardCapWithoutPartialDebits() {
        var parent = budget(); var rail = parent.child(Map.of(MACHINE_OPERATION, 3)); var vehicles = parent.child(Map.of(MACHINE_OPERATION, 3));
        assertTrue(rail.tryAcquire(MACHINE_OPERATION, 3)); assertEquals(1, vehicles.remaining(MACHINE_OPERATION));
        assertFalse(vehicles.tryAcquire(MACHINE_OPERATION, 2));
        assertEquals(0, vehicles.used().get(MACHINE_OPERATION)); assertEquals(3, parent.used().get(MACHINE_OPERATION));
        assertEquals(2L, parent.denied().get(MACHINE_OPERATION)); assertEquals(2L, vehicles.denied().get(MACHINE_OPERATION));
        assertTrue(vehicles.tryAcquire(MACHINE_OPERATION)); assertFalse(parent.tryAcquire(MACHINE_OPERATION));
        assertEquals(4, parent.used().get(MACHINE_OPERATION));
    }
    @Test void nestedChildrenRenewOnlyWhenRootTickResetsAndCannotResetParentMidTick() {
        var parent = budget(); var transport = parent.child(Map.of(STRUCTURE_NODE, 16)); var rail = transport.child(Map.of(STRUCTURE_NODE, 8));
        assertTrue(rail.tryAcquire(STRUCTURE_NODE, 8)); assertFalse(rail.tryAcquire(STRUCTURE_NODE));
        assertEquals(8, transport.used().get(STRUCTURE_NODE)); assertEquals(8, parent.used().get(STRUCTURE_NODE));
        assertEquals(1L, parent.denied().get(STRUCTURE_NODE)); assertEquals(1L, transport.denied().get(STRUCTURE_NODE));
        assertThrows(IllegalStateException.class, rail::reset); assertThrows(IllegalStateException.class, transport::reset);
        assertEquals(56, parent.remaining(STRUCTURE_NODE));
        parent.reset(); assertEquals(8, rail.remaining(STRUCTURE_NODE)); assertEquals(0L, rail.denied().get(STRUCTURE_NODE));
        assertTrue(rail.tryAcquire(STRUCTURE_NODE, 8)); assertEquals(8, parent.used().get(STRUCTURE_NODE));
        assertEquals(8, transport.remaining(STRUCTURE_NODE));
    }
    @Test void zeroCapSupportsExplicitYieldAndInvalidCapsCannotExpandParent() {
        var parent = budget(); var paused = parent.child(Map.of(PATH_PROBE, 0));
        assertFalse(paused.tryAcquire(PATH_PROBE)); assertEquals(4, parent.remaining(PATH_PROBE));
        assertThrows(IllegalArgumentException.class, () -> parent.child(Map.of(PATH_PROBE, -1)));
        assertThrows(IllegalArgumentException.class, () -> parent.child(Map.of(PATH_PROBE, 5)));
        assertThrows(IllegalArgumentException.class, () -> paused.tryAcquire(PATH_PROBE, 0));
    }
}
