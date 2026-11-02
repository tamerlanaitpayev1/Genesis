package dev.genesis.ai;

import dev.genesis.core.agent.WorldAgentProtocol.Needs;
import java.util.Objects;

/** Semi-Markov body-only return. No task, food-origin, harvest, planting or survival-time bonus. */
final class ElapsedBodyRewardV1 {
    static final String CONTRACT = "body-delta-discount-v1-half-life48000-ticks-no-action-tax-no-living-tax";
    static final double HALF_LIFE_TICKS = 48_000;
    private Needs last;
    private int elapsed;
    private double reward;
    ElapsedBodyRewardV1(Needs initial) { last = Objects.requireNonNull(initial); }
    static double discount(long ticks) {
        if (ticks < 0 || ticks > BerryGrowthClockV1.MAX_WORLD_TICKS) throw new IllegalArgumentException("Unbounded duration");
        return Math.pow(2, -ticks / HALF_LIFE_TICKS);
    }
    static double utility(Needs body) {
        Objects.requireNonNull(body);
        return -4 * sq(body.hunger() / 100) - 5 * sq(body.thirst() / 100) - 3 * sq(body.fatigue() / 100) + .08 * body.health();
    }
    void tick(Needs after) {
        if (elapsed >= BerryGrowthClockV1.MAX_WORLD_TICKS) throw new IllegalStateException("Reward duration bound");
        reward += discount(elapsed) * (utility(after) - utility(last)); last = after; elapsed++;
    }
    /** A work effect at the end of the just-recorded physics tick, not a fictitious extra tick. */
    void effectAtCurrentTick(Needs after) {
        if (elapsed == 0) throw new IllegalStateException("A body effect requires a paid work tick");
        reward += discount(elapsed - 1) * (utility(after) - utility(last)); last = Objects.requireNonNull(after);
    }
    int elapsed() { return elapsed; }
    double reward() { return reward; }
    private static double sq(double x) { return x * x; }
}
