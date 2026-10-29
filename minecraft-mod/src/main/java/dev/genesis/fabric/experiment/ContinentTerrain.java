package dev.genesis.fabric.experiment;

/** Bounded analytic geography. The fixed profile seed defines coastlines; Minecraft's world seed defines detail. */
public final class ContinentTerrain {
    public static final int DEFAULT_RADIUS = 768;
    public static final long PROFILE_SEED = 20261026L;
    public static final String PROFILE = "finite-continent-v1";
    public static final int SEA_LEVEL = 63;
    public static final int MIN_HEIGHT = 32;
    public static final int MAX_HEIGHT = 112;

    private ContinentTerrain() { }

    public static void validateRadius(int radius) {
        if (radius < 256 || radius > 1024) throw new IllegalArgumentException("Continent radius must be 256..1024");
    }

    /** Actual radius varies by at most 18%; outside 1.30 radii the ocean floor is always 32. */
    public static double normalizedDistance(int x, int z, int radius, long seed) {
        validateRadius(radius);
        double angle = StrictMath.atan2(z, x);
        double phase = phase(seed);
        double coast = 1 + 0.10 * StrictMath.sin(3 * angle + phase)
                + 0.05 * StrictMath.sin(5 * angle - phase * 0.7)
                + 0.03 * StrictMath.cos(7 * angle + phase * 1.3);
        return StrictMath.hypot(x, z) / (radius * coast);
    }

    public static double height(int x, int z, int radius, long seed) {
        double distance = normalizedDistance(x, z, radius, seed);
        if (distance >= 1.1) return MIN_HEIGHT;
        double coast = smooth((distance - 0.72) / 0.38);
        double phase = phase(seed);
        double hills = 9 * StrictMath.sin(x / 111.0 + phase) * StrictMath.sin(z / 137.0 - phase)
                + 6 * StrictMath.cos((x + z) / 73.0 + phase);
        double inland = 88 + hills + 9 * (1 - Math.min(1, distance));
        return inland * (1 - coast) + MIN_HEIGHT * coast;
    }

    /** Low-cost continuous patches; no global world state, object allocation or chunk lookup. */
    public static int landBiome(int x, int z, long seed) {
        if (StrictMath.hypot(x, z) < 24) return 0;
        double patch = StrictMath.sin(x / 91.0 + phase(seed)) + StrictMath.cos(z / 107.0 - phase(seed));
        return patch > 0.15 ? 1 : patch < -0.85 ? 2 : 0;
    }

    private static double phase(long seed) {
        long mixed = seed ^ (seed >>> 33);
        mixed *= 0xff51afd7ed558ccdL;
        mixed ^= mixed >>> 33;
        return (mixed >>> 11) * 0x1.0p-53 * (2 * StrictMath.PI);
    }

    private static double smooth(double value) {
        double bounded = Math.max(0, Math.min(1, value));
        return bounded * bounded * (3 - 2 * bounded);
    }
}
