package dev.genesis.fabric.live;

import java.util.function.BiPredicate;

/** Bounded loaded-chunk guard before native raycasts, including adjacent collision-shape cells. */
public final class LiveSightline {
    private LiveSightline() { }

    public static boolean loaded(double fromX, double fromZ, double toX, double toZ,
                                 BiPredicate<Integer, Integer> loaded) {
        if (!coordinate(fromX) || !coordinate(fromZ) || !coordinate(toX) || !coordinate(toZ)
                || Math.abs(fromX - toX) > 64 || Math.abs(fromZ - toZ) > 64) return false;
        int minX = ((int) Math.floor(Math.min(fromX, toX)) - 1) >> 4;
        int maxX = ((int) Math.floor(Math.max(fromX, toX)) + 1) >> 4;
        int minZ = ((int) Math.floor(Math.min(fromZ, toZ)) - 1) >> 4;
        int maxZ = ((int) Math.floor(Math.max(fromZ, toZ)) + 1) >> 4;
        for (int x = minX; x <= maxX; x++) for (int z = minZ; z <= maxZ; z++)
            if (!loaded.test(x, z)) return false;
        return true;
    }

    private static boolean coordinate(double value) {
        return Double.isFinite(value) && value >= -30_000_000 && value < 30_000_000;
    }
}
