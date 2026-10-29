package dev.genesis.core.runtime;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class BoundedRuntimeTest {
    @Test void operationLimitsNeverBorrowCapacityAndResetForTheNextTick() {
        var budget = new TickBudget(Map.of(TickBudget.Kind.SCAN_CELL, 100, TickBudget.Kind.PATH_PROBE, 2,
                TickBudget.Kind.MACHINE_OPERATION, 4, TickBudget.Kind.STRUCTURE_NODE, 16));
        assertTrue(budget.tryAcquire(TickBudget.Kind.SCAN_CELL, 99));
        assertFalse(budget.tryAcquire(TickBudget.Kind.SCAN_CELL, Integer.MAX_VALUE));
        assertEquals(1, budget.remaining(TickBudget.Kind.SCAN_CELL));
        assertEquals((long) Integer.MAX_VALUE, budget.denied().get(TickBudget.Kind.SCAN_CELL));
        assertTrue(budget.tryAcquire(TickBudget.Kind.PATH_PROBE, 2));
        assertFalse(budget.tryAcquire(TickBudget.Kind.PATH_PROBE));
        budget.reset();
        assertEquals(100, budget.remaining(TickBudget.Kind.SCAN_CELL));
        assertEquals(0, budget.denied().get(TickBudget.Kind.SCAN_CELL));
        assertThrows(IllegalArgumentException.class, () -> budget.tryAcquire(TickBudget.Kind.SCAN_CELL, 0));
    }

    @Test void cursorEventuallyVisitsEveryCellExactlyOnceAcrossSmallBudgets() {
        var cursor = new CuboidScanCursor(-3, -2, -1, 4, 3, 2);
        var visited = new HashSet<String>();
        while (!cursor.complete()) assertTrue(cursor.advance(7, (x, y, z) ->
                assertTrue(visited.add(x + "," + y + "," + z))) <= 7);
        assertEquals(8 * 6 * 4, visited.size());
        assertEquals(0, cursor.advance(7, (x, y, z) -> fail("Complete cursor visited a cell")));
        cursor.reset();
        assertEquals(192, cursor.remaining());
    }

    @Test void interruptedCursorRetriesTheUnfinishedCell() {
        var cursor = new CuboidScanCursor(0, 0, 0, 2, 0, 0);
        assertThrows(IllegalStateException.class, () -> cursor.advance(3, (x, y, z) -> {
            if (x == 1) throw new IllegalStateException("Observation failed");
        }));
        var resumed = new ArrayList<Integer>();
        cursor.advance(3, (x, y, z) -> resumed.add(x));
        assertEquals(java.util.List.of(1, 2), resumed);
    }

    @Test void cursorRejectsOverflowAndUnboundedVolumes() {
        assertThrows(IllegalArgumentException.class, () -> new CuboidScanCursor(Integer.MIN_VALUE, 0, 0, Integer.MAX_VALUE, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> new CuboidScanCursor(0, 0, 0, 1000, 1000, 1000));
        assertThrows(IllegalArgumentException.class, () -> new CuboidScanCursor(2, 0, 0, 1, 0, 0));
    }

    @Test void queueDeduplicatesCapsAndRotatesWithoutStarvation() {
        var queue = new BoundedWorkQueue<String>(2);
        assertTrue(queue.offer("a")); assertTrue(queue.offer("a")); assertTrue(queue.offer("b")); assertFalse(queue.offer("c"));
        var calls = new ArrayList<String>();
        assertEquals(5, queue.drain(5, key -> { calls.add(key); return false; }));
        assertEquals(java.util.List.of("a", "b", "a", "b", "a"), calls);
        assertEquals(2, queue.size());
        assertEquals(2, queue.drain(5, key -> true));
        assertEquals(0, queue.size());
    }

    @Test void queuePreservesFailedJobWithoutLosingOtherJobs() {
        var queue = new BoundedWorkQueue<String>(2);
        queue.offer("a"); queue.offer("b");
        assertThrows(IllegalStateException.class, () -> queue.drain(1, key -> { throw new IllegalStateException(); }));
        var calls = new ArrayList<String>();
        queue.drain(2, key -> { calls.add(key); return true; });
        assertEquals(java.util.List.of("b", "a"), calls);
    }
}
