package dev.genesis.core.biology;

import java.util.Objects;
import java.util.OptionalInt;

/**
 * Fictional game physiology driven by an observed local factory pollution value.
 * Units and thresholds are balancing coefficients, not medical concentrations, diagnoses or dose limits.
 * This pure helper owns no clock, health, death, inventory, thread or random source.
 */
public final class EnvironmentalBurden {
    public static final int VERSION = 1;
    public static final int MAX_STEP_TICKS = 20;
    public static final int MAX_LOAD = 24_000;
    public static final int POLLUTED_AIR = 80;
    public static final int SYMPTOM_LOAD = 1_200;
    public static final int HARM_LOAD = 3_600;
    private static final int EFFECT_SCALE = 10_000;

    private EnvironmentalBurden() { }

    /** Persist this state with the owning body; it is deliberately independent of a temporary native entity. */
    public record State(int version, int load) {
        public State {
            if (version != VERSION || load < 0 || load > MAX_LOAD)
                throw new IllegalArgumentException("Invalid environmental burden");
        }
        public static State clear() { return new State(VERSION, 0); }
        public boolean symptomatic() { return load >= SYMPTOM_LOAD; }
    }

    /** Positive losses/gains in percentage points on the body's 0..100 health/fatigue scales. */
    public record Effect(State state, int healthLossTenThousandths, int fatigueGainTenThousandths, boolean observed) {
        public Effect {
            Objects.requireNonNull(state);
            if (healthLossTenThousandths < 0 || healthLossTenThousandths > 4_000
                    || fatigueGainTenThousandths < 0 || fatigueGainTenThousandths > 8_000
                    || !observed && (healthLossTenThousandths != 0 || fatigueGainTenThousandths != 0))
                throw new IllegalArgumentException("Invalid environmental effect");
        }
        public double healthLoss() { return healthLossTenThousandths / (double) EFFECT_SCALE; }
        public double fatigueGain() { return fatigueGainTenThousandths / (double) EFFECT_SCALE; }
    }

    /**
     * Integrate only observed active body time, never elapsed wall time or an unloaded interval.
     * The owner passes bodyActive=false when paused, dead or otherwise suspended, and applies each returned effect once.
     * Unknown air freezes both burden and its effects; it is not interpreted as clean air.
     * Known clean air decays load by one unit per tick, with lingering fatigue but no new air-caused health loss.
     * Polluted air adds 1..8 units per tick. Effects are capped at 0.4 health and 0.8 fatigue per 20 ticks.
     */
    public static Effect step(State before, OptionalInt concentration, int durationTicks, boolean bodyActive) {
        Objects.requireNonNull(before); Objects.requireNonNull(concentration);
        if (durationTicks < 0 || durationTicks > MAX_STEP_TICKS)
            throw new IllegalArgumentException("Environmental step must be 0..20 observed ticks; catch-up is prohibited");
        if (concentration.isPresent() && concentration.getAsInt() < 0)
            throw new IllegalArgumentException("Negative pollution observation");
        if (!bodyActive || concentration.isEmpty() || durationTicks == 0) return new Effect(before, 0, 0, false);
        int air = concentration.getAsInt();
        boolean polluted = air >= POLLUTED_AIR;
        int rate = polluted ? 1 + Math.min(7, (air - POLLUTED_AIR) / 160) : -1;
        int load = before.load(), damage = 0, fatigue = 0;
        // At most 20 integer iterations: equivalent work is invariant to splitting a step into smaller durations.
        for (int tick = 0; tick < durationTicks; tick++) {
            load = Math.max(0, Math.min(MAX_LOAD, load + rate));
            if (load >= SYMPTOM_LOAD) fatigue += 50 * Math.min(8, 1 + (load - SYMPTOM_LOAD) / 2_400);
            if (polluted && load >= HARM_LOAD) damage += 25 * Math.min(8, 1 + (load - HARM_LOAD) / 2_400);
        }
        return new Effect(new State(VERSION, load), damage, fatigue, true);
    }
}
