package dev.genesis.core.runtime;

import org.junit.jupiter.api.Test;
import java.util.HashSet;
import java.util.Map;
import static dev.genesis.core.runtime.TickBudget.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class TransportBudgetPolicyTest {
    @Test void minimalBudgetsLetBothNativeTransportsAndLaterIndustryFactoryProgress() {
        for (int operations : new int[]{1, 2}) {
            var budget = new TickBudget(Map.of(SCAN_CELL, 64, PATH_PROBE, 1, MACHINE_OPERATION, operations, STRUCTURE_NODE, 16));
            int vehicles = 0, rails = 0, industry = 0, factory = 0;
            for (long tick = 0; tick < 80; tick++) {
                budget.reset();
                if (TransportBudgetPolicy.admitted(operations, tick, 1)) {
                    assertTrue(budget.tryAcquire(MACHINE_OPERATION, TransportBudgetPolicy.quota(operations))); vehicles++;
                }
                if (TransportBudgetPolicy.admitted(operations, tick, 3)) {
                    assertTrue(budget.tryAcquire(MACHINE_OPERATION, TransportBudgetPolicy.quota(operations))); rails++;
                }
                if (tick % 20 == 0) { assertEquals(operations, budget.remaining(MACHINE_OPERATION)); assertTrue(budget.tryAcquire(MACHINE_OPERATION)); industry++; }
                if (tick % 20 == 10) { assertEquals(operations, budget.remaining(MACHINE_OPERATION)); assertTrue(budget.tryAcquire(MACHINE_OPERATION)); factory++; }
            }
            assertEquals(20, vehicles); assertEquals(20, rails); assertEquals(4, industry); assertEquals(4, factory);
        }
    }

    @Test void eligibleNativePhasesVisitEveryDimensionInsteadOfAliasingOneWorld() {
        for (int worlds : new int[]{2, 3, 4}) for (int operations : new int[]{1, 2}) for (int phase : new int[]{1, 3}) {
            var visited = new HashSet<Integer>();
            for (long tick = 0; tick < worlds * 4L; tick++) if (TransportBudgetPolicy.admitted(operations, tick, phase)) {
                int first = TransportBudgetPolicy.worldStart(tick, worlds);
                assertTrue(first >= 0 && first < worlds); visited.add(first);
            }
            assertEquals(worlds, visited.size(), "An eligible transport phase skipped a dimension");
        }
    }

    @Test void ordinaryProfilesRetainLaterCapacityAndQuotaIsBounded() {
        for (int operations : new int[]{3, 4, 8, 16, 128}) {
            int quota = TransportBudgetPolicy.quota(operations);
            assertTrue(quota >= 1 && quota <= 4); assertTrue(operations - 2 * quota >= 1);
            for (int tick = 0; tick < 4; tick++) {
                assertTrue(TransportBudgetPolicy.admitted(operations, tick, 1));
                assertTrue(TransportBudgetPolicy.admitted(operations, tick, 3));
            }
        }
        assertEquals(1, TransportBudgetPolicy.quota(4)); assertEquals(4, TransportBudgetPolicy.quota(16));
    }

    @Test void invalidInputsCannotCreateAnUnboundedOrUndefinedPolicy() {
        assertThrows(IllegalArgumentException.class, () -> TransportBudgetPolicy.quota(0));
        assertThrows(IllegalArgumentException.class, () -> TransportBudgetPolicy.admitted(0, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> TransportBudgetPolicy.admitted(4, 0, 4));
        assertThrows(IllegalArgumentException.class, () -> TransportBudgetPolicy.worldStart(0, 0));
        assertEquals(2, TransportBudgetPolicy.worldStart(-1, 3));
    }
}
