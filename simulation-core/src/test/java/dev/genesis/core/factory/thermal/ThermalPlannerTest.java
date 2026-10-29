package dev.genesis.core.factory.thermal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ThermalPlannerTest {
    @Test
    void unequalCapacitiesEqualizeWithoutChangingTotalHeatOrOvershooting() {
        var reactor = new HeatBuffer(128_000, 64_000); var pipe = new HeatBuffer(16_000, 0);
        int total = reactor.stored() + pipe.stored();
        for (int i = 0; i < 100; i++) {
            var transfer = ThermalPlanner.transfer(reactor, pipe, ThermalPlanner.MAX_TRANSFER);
            if (transfer.isEmpty()) break;
            var plan = transfer.get(); assertTrue(plan.amount() <= 2_000);
            reactor = plan.sourceAfter(); pipe = plan.targetAfter();
            assertEquals(total, reactor.stored() + pipe.stored());
            assertTrue((long) reactor.stored() * pipe.capacity() >= (long) pipe.stored() * reactor.capacity());
        }
        assertTrue(ThermalPlanner.transfer(reactor, pipe, 2_000).isEmpty());
        assertTrue(ThermalPlanner.transfer(pipe, reactor, 2_000).isEmpty());
        assertEquals(64_000, total);
    }

    @Test
    void fuelHeatAndSpentCellAreAnAtomicPaidPlan() {
        var empty = new HeatBuffer(128_000, 0);
        var burn = ThermalPlanner.burn(empty, 2, 4, 8).orElseThrow();
        assertEquals(1, burn.fuelAfter()); assertEquals(5, burn.spentAfter()); assertEquals(64_000, burn.after().stored());
        assertEquals(0, empty.stored());
        assertTrue(ThermalPlanner.burn(empty, 0, 0, 8).isEmpty());
        assertTrue(ThermalPlanner.burn(empty, 2, 8, 8).isEmpty());
        assertTrue(ThermalPlanner.burn(new HeatBuffer(128_000, 64_001), 2, 0, 8).isEmpty());
    }

    @Test
    void exchangerAndTurbinePreserveTheHeatEquivalentAndWaterVolume() {
        var heat = new HeatBuffer(64_000, 64_000);
        var exchange = ThermalPlanner.exchange(heat, 1_000, 200, 16_000, 400).orElseThrow();
        assertEquals(400, exchange.converted()); assertEquals(600, exchange.waterAfter()); assertEquals(600, exchange.steamAfter());
        assertEquals(1_200, exchange.waterAfter() + exchange.steamAfter());
        assertEquals(heat.stored() + 200 * 6, exchange.after().stored() + exchange.steamAfter() * 6);
        var power = ThermalPlanner.generate(exchange.steamAfter(), 1_000, 128_000, 400).orElseThrow();
        assertEquals(3_400, power.energyAfter()); assertEquals(200, power.steamAfter());
        assertEquals(heat.stored() + 200 * 6 + 1_000, exchange.after().stored() + power.steamAfter() * 6 + power.energyAfter());
    }

    @Test
    void backpressureAndFractionalBatchesNeverConsumePartialInputs() {
        var heat = new HeatBuffer(64_000, 599);
        assertTrue(ThermalPlanner.exchange(heat, 1_000, 0, 16_000, 400).isEmpty());
        assertTrue(ThermalPlanner.exchange(new HeatBuffer(64_000, 2_400), 99, 0, 16_000, 400).isEmpty());
        assertTrue(ThermalPlanner.generate(400, 127_401, 128_000, 400).isEmpty());
        var partial = ThermalPlanner.generate(400, 126_800, 128_000, 400).orElseThrow();
        assertEquals(200, partial.consumed()); assertEquals(128_000, partial.energyAfter());
        assertEquals(599, heat.stored());
    }

    @Test
    void reconstructedSnapshotsProduceExactlyTheSameNextPlan() {
        HeatBuffer first = new HeatBuffer(128_000, 70_000), second = new HeatBuffer(16_000, 500);
        var beforeSave = ThermalPlanner.transfer(first, second, 2_000).orElseThrow();
        var afterSave = ThermalPlanner.transfer(new HeatBuffer(first.capacity(), first.stored()),
                new HeatBuffer(second.capacity(), second.stored()), 2_000).orElseThrow();
        assertEquals(beforeSave, afterSave);
        assertEquals(ThermalPlanner.transfer(beforeSave.sourceAfter(), beforeSave.targetAfter(), 2_000),
                ThermalPlanner.transfer(afterSave.sourceAfter(), afterSave.targetAfter(), 2_000));
    }

    @Test
    void invalidBoundsAndForgedConservationRecordsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new HeatBuffer(0, 0));
        assertThrows(IllegalArgumentException.class, () -> new HeatBuffer(128_000, 128_001));
        assertThrows(IllegalArgumentException.class, () -> new HeatBuffer(Integer.MAX_VALUE, 1));
        assertThrows(IllegalArgumentException.class, () -> ThermalPlanner.exchange(new HeatBuffer(1, 0), 16_000, 1, 16_000, 400));
        assertThrows(IllegalArgumentException.class, () -> ThermalPlanner.generate(100, Integer.MAX_VALUE, 128_000, 400));
        assertThrows(IllegalArgumentException.class, () -> new ThermalPlanner.Transfer(new HeatBuffer(10, 5), new HeatBuffer(10, 0),
                new HeatBuffer(10, 4), new HeatBuffer(10, 2), 1));
        assertThrows(IllegalArgumentException.class, () -> new ThermalPlanner.Generation(100, 0, 0, 601, 100));
        assertThrows(IllegalArgumentException.class, () -> new ThermalPlanner.Burn(new HeatBuffer(128_000, 0), new HeatBuffer(128_000, 64_000),
                1, 1, 0, 1));
    }
}
