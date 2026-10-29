package dev.genesis.core.factory.fluid;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Optional;
import java.util.Random;

import static dev.genesis.core.factory.fluid.FluidType.*;
import static org.junit.jupiter.api.Assertions.*;

class FluidTransferTest {
    @Test
    void capacityAndRequestedLimitBoundTheSameConservedTransfer() {
        var source = FluidTank.of(16_000, CRUDE_OIL, 12_500);
        var target = FluidTank.of(16_000, CRUDE_OIL, 15_700);
        var plan = FluidTransfer.plan(source, target, 1_000);
        assertEquals(300, plan.moved());
        assertEquals(12_200, plan.sourceAfter().amount());
        assertEquals(16_000, plan.targetAfter().amount());
        assertEquals(12_500, source.amount(), "Planning cannot mutate the original tank");
        assertEquals(15_700, target.amount());
        assertEquals(50, FluidTransfer.plan(source, target, 50).moved());
        assertFalse(FluidTransfer.plan(plan.sourceAfter(), plan.targetAfter(), 1_000).changed());
    }

    @Test
    void everyDifferentFluidPairRefusesMixingAndDrainingClearsTheOldType() {
        for (FluidType type : values()) {
            var source = FluidTank.of(1_000, type, 1_000);
            for (FluidType other : values()) {
                if (type == other) continue;
                var occupied = FluidTank.of(2_000, other, 1);
                var blocked = FluidTransfer.plan(source, occupied, 500);
                assertEquals(0, blocked.moved());
                assertEquals(source, blocked.sourceAfter());
                assertEquals(occupied, blocked.targetAfter());
            }
            var drained = FluidTransfer.plan(source, FluidTank.empty(1_000), 1_000);
            assertTrue(drained.sourceAfter().isEmpty());
            assertEquals(Optional.empty(), drained.sourceAfter().content());
            assertEquals(type, drained.targetAfter().content().orElseThrow().type());
            assertEquals(1_000, FluidTransfer.plan(FluidTank.of(1_000, STEAM, 1_000),
                    drained.sourceAfter(), 1_000).moved());
        }
    }

    @Test
    void emptyAndZeroRateAreIdleAndIntegerCapacityCannotOverflow() {
        var empty = FluidTank.empty(Integer.MAX_VALUE);
        var full = FluidTank.of(Integer.MAX_VALUE, WATER, Integer.MAX_VALUE);
        assertFalse(FluidTransfer.plan(empty, empty, Integer.MAX_VALUE).changed());
        assertFalse(FluidTransfer.plan(full, empty, 0).changed());
        var moved = FluidTransfer.plan(full, empty, Integer.MAX_VALUE);
        assertEquals(Integer.MAX_VALUE, moved.moved());
        assertEquals(full, moved.targetAfter());
        assertEquals(empty, moved.sourceAfter());
        var nearlyFull = FluidTank.of(Integer.MAX_VALUE, WATER, Integer.MAX_VALUE - 1);
        assertEquals(1, FluidTransfer.plan(full, nearlyFull, Integer.MAX_VALUE).moved());
    }

    @Test
    void invalidSavedTanksAndForgedNonconservingPlansAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> FluidTank.empty(0));
        assertThrows(IllegalArgumentException.class, () -> FluidTank.of(100, WATER, -1));
        assertThrows(IllegalArgumentException.class, () -> FluidTank.of(100, WATER, 101));
        assertThrows(IllegalArgumentException.class, () -> new FluidStack(WATER, 0));
        assertThrows(NullPointerException.class, () -> new FluidTank(100, null));
        assertThrows(NullPointerException.class, () -> new FluidStack(null, 1));
        var source = FluidTank.of(100, WATER, 100);
        var empty = FluidTank.empty(100);
        assertThrows(IllegalArgumentException.class, () -> FluidTransfer.plan(source, empty, -1));
        assertThrows(IllegalArgumentException.class, () -> new FluidTransfer.Plan(source, empty, source, source, 100));
        assertThrows(IllegalArgumentException.class, () -> new FluidTransfer.Plan(source, empty, empty,
                FluidTank.of(100, STEAM, 100), 100));
        assertThrows(IllegalArgumentException.class, () -> new FluidTransfer.Plan(source, empty,
                FluidTank.of(200, WATER, 50), FluidTank.of(100, WATER, 50), 50));
        assertThrows(IllegalArgumentException.class, () -> new FluidTransfer.Plan(source, empty,
                FluidTank.of(100, STEAM, 100), empty, 0));
    }

    @Test
    void repeatedRandomTransfersAcrossStoragePreserveEveryFluidSeparately() {
        Random random = new Random(0xF10D);
        FluidTank[] tanks = new FluidTank[24];
        for (int i = 0; i < tanks.length; i++) {
            tanks[i] = i < values().length ? FluidTank.of(16_000, values()[i], 10_000) : FluidTank.empty(16_000);
        }
        long[] initial = totals(tanks);
        for (int step = 0; step < 10_000; step++) {
            int source = random.nextInt(tanks.length), target = random.nextInt(tanks.length);
            if (source == target) continue;
            var plan = FluidTransfer.plan(tanks[source], tanks[target], random.nextInt(2_001));
            tanks[source] = plan.sourceAfter(); tanks[target] = plan.targetAfter();
            assertArrayEquals(initial, totals(tanks), "Per-type balance changed at transfer " + step);
        }
        assertTrue(Arrays.stream(tanks).allMatch(tank -> tank.amount() >= 0 && tank.remaining() >= 0));
    }

    @Test
    void fluidIdsAreStableNamespacedAndRejectUnknownAliases() {
        assertEquals(8, values().length);
        assertEquals(1_000, BUCKET);
        for (FluidType type : values()) assertEquals(Optional.of(type), fromId(type.id()));
        assertTrue(fromId("minecraft:water").isEmpty());
        assertTrue(fromId("genesis:lava").isEmpty());
        assertTrue(fromId("genesis:WATER").isEmpty());
    }

    private static long[] totals(FluidTank[] tanks) {
        long[] total = new long[values().length];
        for (FluidTank tank : tanks) tank.content().ifPresent(stack -> total[stack.type().ordinal()] += stack.amount());
        return total;
    }
}
