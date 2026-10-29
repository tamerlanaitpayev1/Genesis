package dev.genesis.core.hazard;

import java.util.Objects;

/**
 * Heightmap used by hazard rules. Elevation is in abstract game units 0..100, not metres.
 * Generation is deterministic for a seed and size, so a region reproduces from the same inputs.
 */
public record TerrainGrid(int width, int height, int[] elevation) {
    public static final int MAX_SIDE = 256, MAX_ELEVATION = 100;

    public TerrainGrid {
        if (width < 2 || height < 2 || width > MAX_SIDE || height > MAX_SIDE)
            throw new IllegalArgumentException("Terrain side must be 2.." + MAX_SIDE);
        Objects.requireNonNull(elevation, "elevation");
        if (elevation.length != width * height) throw new IllegalArgumentException("Elevation size mismatch");
        elevation = elevation.clone();
        for (int value : elevation)
            if (value < 0 || value > MAX_ELEVATION) throw new IllegalArgumentException("Elevation outside 0..100");
    }

    public int elevation(int x, int y) { return elevation[index(x, y)]; }

    @Override public int[] elevation() { return elevation.clone(); }

    public int index(int x, int y) {
        if (x < 0 || y < 0 || x >= width || y >= height) throw new IllegalArgumentException("Cell outside terrain");
        return y * width + x;
    }

    /** Largest drop to an orthogonal neighbour; 0 on flat or uphill-only cells. */
    public int slope(int x, int y) {
        int here = elevation(x, y), steepest = 0;
        int[][] around = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
        for (int[] d : around) {
            int nx = x + d[0], ny = y + d[1];
            if (nx < 0 || ny < 0 || nx >= width || ny >= height) continue;
            steepest = Math.max(steepest, here - elevation(nx, ny));
        }
        return steepest;
    }

    /** Lowest orthogonal neighbour strictly below this cell, or -1 when none (a basin or flat). */
    public int downhill(int x, int y) {
        int best = -1, bestElevation = elevation(x, y);
        int[][] around = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };
        for (int[] d : around) {
            int nx = x + d[0], ny = y + d[1];
            if (nx < 0 || ny < 0 || nx >= width || ny >= height) continue;
            if (elevation(nx, ny) < bestElevation) { bestElevation = elevation(nx, ny); best = index(nx, ny); }
        }
        return best;
    }

    /** Smooth hills from three seeded waves plus bounded local roughness. Illustrative, not geology. */
    public static TerrainGrid generate(long seed, int width, int height) {
        long state = seed;
        double[] phase = new double[6];
        for (int i = 0; i < phase.length; i++) {
            state = mix(state + i + 1);
            phase[i] = (state >>> 11) * 0x1.0p-53 * Math.PI * 2;
        }
        int[] cells = new int[width * height];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                double wave = Math.sin(x * .21 + phase[0]) * Math.cos(y * .17 + phase[1])
                        + .6 * Math.sin((x + y) * .11 + phase[2]) + .4 * Math.cos((x - y) * .29 + phase[3]);
                long noise = mix(seed ^ (x * 73856093L) ^ (y * 19349663L));
                double rough = ((noise >>> 11) * 0x1.0p-53 - .5) * .35;
                double normalised = (wave + 2.0) / 4.0 + rough;
                cells[y * width + x] = (int) Math.max(0, Math.min(MAX_ELEVATION, Math.round(normalised * MAX_ELEVATION)));
            }
        }
        return new TerrainGrid(width, height, cells);
    }

    private static long mix(long value) {
        value += 0x9e3779b97f4a7c15L;
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }
}
