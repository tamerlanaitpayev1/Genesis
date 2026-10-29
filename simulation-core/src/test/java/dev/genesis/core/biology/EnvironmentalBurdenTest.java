package dev.genesis.core.biology;

import org.junit.jupiter.api.Test;

import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.*;

class EnvironmentalBurdenTest {
    @Test void cleanAirCannotInventBurdenOrDamage() {
        var state = EnvironmentalBurden.State.clear();
        for (int step = 0; step < 1_000; step++) {
            var effect = EnvironmentalBurden.step(state, OptionalInt.of(0), 20, true);
            assertEquals(state, effect.state());
            assertEquals(0, effect.healthLoss());
            assertEquals(0, effect.fatigueGain());
            assertTrue(effect.observed());
        }
    }

    @Test void exposureMustAccumulateBeforeHealthConsequencesAndCleanAirLetsItDecay() {
        var before = EnvironmentalBurden.State.clear();
        var first = EnvironmentalBurden.step(before, OptionalInt.of(80), 20, true);
        assertEquals(20, first.state().load());
        assertEquals(0, first.healthLoss());
        assertEquals(0, first.fatigueGain());
        var exposed = EnvironmentalBurden.step(new EnvironmentalBurden.State(1, 3_590), OptionalInt.of(80), 20, true);
        assertEquals(3_610, exposed.state().load());
        assertTrue(exposed.healthLoss() > 0 && exposed.fatigueGain() > 0);
        var leaving = EnvironmentalBurden.step(exposed.state(), OptionalInt.of(0), 20, true);
        assertEquals(3_590, leaving.state().load());
        assertEquals(0, leaving.healthLoss());
        assertTrue(leaving.fatigueGain() > 0);
    }

    @Test void unknownAndSuspendedBodyTimeDoNotHealAdvanceOrDamage() {
        var state = new EnvironmentalBurden.State(1, 7_000);
        for (var concentration : new OptionalInt[] {OptionalInt.empty(), OptionalInt.of(0), OptionalInt.of(Integer.MAX_VALUE)}) {
            var pausedOrDead = EnvironmentalBurden.step(state, concentration, 20, false);
            assertSame(state, pausedOrDead.state());
            assertEquals(0, pausedOrDead.healthLoss());
            assertEquals(0, pausedOrDead.fatigueGain());
            assertFalse(pausedOrDead.observed());
        }
        var unknown = EnvironmentalBurden.step(state, OptionalInt.empty(), 20, true);
        assertSame(state, unknown.state());
        assertEquals(0, unknown.healthLoss());
        assertEquals(0, unknown.fatigueGain());
    }

    @Test void stepsAreBoundedAndCannotCatchUpAnUnloadedOrOfflineInterval() {
        var state = EnvironmentalBurden.State.clear();
        assertThrows(IllegalArgumentException.class, () -> EnvironmentalBurden.step(state, OptionalInt.of(80), 21, true));
        assertThrows(IllegalArgumentException.class, () -> EnvironmentalBurden.step(state, OptionalInt.empty(), 24_000, false));
        assertThrows(IllegalArgumentException.class, () -> EnvironmentalBurden.step(state, OptionalInt.of(0), -1, true));
        assertThrows(IllegalArgumentException.class, () -> EnvironmentalBurden.step(state, OptionalInt.of(-1), 20, true));
        var maximum = EnvironmentalBurden.step(new EnvironmentalBurden.State(1, EnvironmentalBurden.MAX_LOAD),
                OptionalInt.of(Integer.MAX_VALUE), 20, true);
        assertEquals(EnvironmentalBurden.MAX_LOAD, maximum.state().load());
        assertEquals(0.4, maximum.healthLoss());
        assertEquals(0.8, maximum.fatigueGain());
    }

    @Test void splittingKnownDurationAndRestoringSavedStatePreserveEveryEffectUnit() {
        for (int concentration : new int[] {0, 79, 80, 500, Integer.MAX_VALUE}) {
            var start = new EnvironmentalBurden.State(1, 3_590);
            var whole = EnvironmentalBurden.step(start, OptionalInt.of(concentration), 20, true);
            var first = EnvironmentalBurden.step(start, OptionalInt.of(concentration), 7, true);
            // A serialization-independent restoration of the exact persisted fields.
            var restored = new EnvironmentalBurden.State(first.state().version(), first.state().load());
            var second = EnvironmentalBurden.step(restored, OptionalInt.of(concentration), 13, true);
            assertEquals(whole.state(), second.state());
            assertEquals(whole.healthLossTenThousandths(), first.healthLossTenThousandths() + second.healthLossTenThousandths());
            assertEquals(whole.fatigueGainTenThousandths(), first.fatigueGainTenThousandths() + second.fatigueGainTenThousandths());
        }
    }

    @Test void malformedPersistedStateAndEffectsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new EnvironmentalBurden.State(0, 0));
        assertThrows(IllegalArgumentException.class, () -> new EnvironmentalBurden.State(1, -1));
        assertThrows(IllegalArgumentException.class, () -> new EnvironmentalBurden.State(1, EnvironmentalBurden.MAX_LOAD + 1));
        assertThrows(IllegalArgumentException.class, () -> new EnvironmentalBurden.Effect(EnvironmentalBurden.State.clear(), 1, 0, false));
        assertThrows(IllegalArgumentException.class, () -> new EnvironmentalBurden.Effect(EnvironmentalBurden.State.clear(), 4_001, 0, true));
    }
}
