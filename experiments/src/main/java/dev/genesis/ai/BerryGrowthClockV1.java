package dev.genesis.ai;

import dev.genesis.core.agent.WorldAgentProtocol.Position;
import java.util.Random;

/** Targeted accelerated fixture, NOT Minecraft's ordinary section random-tick scheduler. */
public final class BerryGrowthClockV1 {
    public static final int INTERVAL_TICKS = 20, MAX_WORLD_TICKS = 48_000;
    public static final String CONTRACT = "berry-fixture-v1-keyed-java-random-nextInt5-every20-before-work-lightAbove9-age3-to1-yield2";
    private BerryGrowthClockV1() { }

    /** Each opportunity is independent of whether earlier cells were absent, mature or harvested. */
    public static long opportunitySeed(long seed, Position cell, long opportunity) {
        if (cell == null || opportunity < 1 || opportunity > MAX_WORLD_TICKS / INTERVAL_TICKS)
            throw new IllegalArgumentException("Bounded cell opportunity required");
        long value = seed ^ ((long) cell.x() * 0x9e3779b97f4a7c15L) ^ ((long) cell.y() * 0xbf58476d1ce4e5b9L)
                ^ ((long) cell.z() * 0x94d049bb133111ebL) ^ (opportunity * 0xd1342543de82ef95L);
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }
    public static int draw(long seed, Position cell, long opportunity) {
        // Explicit fixture RNG. Equivalence to a native injected RNG still requires a separate GameTest.
        return new Random(opportunitySeed(seed, cell, opportunity)).nextInt(5);
    }
    /** lightAbove means native getBaseLightLevel(cell.up(), 0), not a generic light/visual brightness query. */
    public static int nextAge(int age, int lightAbove, int draw) {
        if (age < -1 || age > 3 || lightAbove < 0 || lightAbove > 15 || draw < 0 || draw > 4)
            throw new IllegalArgumentException("Invalid berry growth input");
        return age >= 0 && age < 3 && lightAbove >= 9 && draw == 0 ? age + 1 : age;
    }
    public static int harvestAge(int age) {
        if (age != 3) throw new IllegalArgumentException("Genesis berry harvest requires age3");
        return 1;
    }
}
