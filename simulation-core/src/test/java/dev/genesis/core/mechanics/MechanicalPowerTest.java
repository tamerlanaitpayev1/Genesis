package dev.genesis.core.mechanics;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MechanicalPowerTest {
    @Test
    void oneWaterDriveRunsASawmillWithoutTurningSpareCapacityIntoOutput() {
        var balance = MechanicalPower.evaluate(8, 4);
        assertTrue(balance.powered());
        assertFalse(balance.overloaded());
        assertEquals(4, balance.delivered());
        assertEquals(8, balance.capacity());
    }

    @Test
    void connectingTooManyMachinesStopsAllWorkAndDisconnectingOneRestoresIt() {
        assertEquals(8, MechanicalPower.evaluate(List.of(8L), List.of(4L, 4L)).delivered());
        var overloaded = MechanicalPower.evaluate(List.of(8L), List.of(4L, 4L, 4L));
        assertTrue(overloaded.overloaded());
        assertFalse(overloaded.powered());
        assertEquals(0, overloaded.delivered());
        assertEquals(8, MechanicalPower.evaluate(List.of(8L), List.of(4L, 4L)).delivered());
    }

    @Test
    void losingASourceStopsWorkWithoutBorrowingPowerFromEarlierTicks() {
        assertEquals(12, MechanicalPower.evaluate(List.of(8L, 8L), List.of(4L, 8L)).delivered());
        assertEquals(0, MechanicalPower.evaluate(List.of(8L), List.of(4L, 8L)).delivered());
        assertEquals(0, MechanicalPower.evaluate(List.of(), List.of(4L)).delivered());
        assertEquals(4, MechanicalPower.evaluate(List.of(8L), List.of(4L)).delivered());
    }

    @Test
    void idleOrUnpoweredNetworksCannotProduceWork() {
        for (var balance : List.of(MechanicalPower.evaluate(0, 0), MechanicalPower.evaluate(8, 0),
                MechanicalPower.evaluate(0, 4))) {
            assertFalse(balance.powered());
            assertEquals(0, balance.delivered());
        }
    }

    @Test
    void deliveredWorkNeverExceedsCapacityOrDemand() {
        for (long capacity = 0; capacity <= 32; capacity++) {
            for (long load = 0; load <= 32; load++) {
                var balance = MechanicalPower.evaluate(capacity, load);
                assertTrue(balance.delivered() <= capacity);
                assertTrue(balance.delivered() <= load);
                if (load > capacity) assertEquals(0, balance.delivered());
            }
        }
    }

    @Test
    void corruptOrOverflowingBudgetsCannotTurnIntoFreePower() {
        assertThrows(IllegalArgumentException.class, () -> MechanicalPower.evaluate(-1, 4));
        assertThrows(IllegalArgumentException.class, () -> MechanicalPower.evaluate(8, -1));
        assertThrows(IllegalArgumentException.class,
                () -> MechanicalPower.evaluate(List.of(8L, -1L), List.of(4L)));
        assertThrows(IllegalArgumentException.class,
                () -> MechanicalPower.evaluate(List.of(8L), List.of(-1L)));
        assertThrows(ArithmeticException.class,
                () -> MechanicalPower.evaluate(List.of(Long.MAX_VALUE, 1L), List.of(4L)));
        assertThrows(ArithmeticException.class,
                () -> MechanicalPower.evaluate(List.of(8L), List.of(Long.MAX_VALUE, 1L)));
        assertEquals(Long.MAX_VALUE,
                MechanicalPower.evaluate(Long.MAX_VALUE, Long.MAX_VALUE).delivered());
    }
}
