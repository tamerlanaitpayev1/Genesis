package dev.genesis.fabric.experiment;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ContinentTerrainTest {
    @Test void centerIsDryAndFarOutsideEveryCoastIsOceanFloor() {
        int radius = ContinentTerrain.DEFAULT_RADIUS;
        for (long seed : new long[] {0, 1, -1, 20261026, Long.MIN_VALUE, Long.MAX_VALUE}) {
            assertTrue(ContinentTerrain.height(0, 0, radius, seed) > ContinentTerrain.SEA_LEVEL + 8);
            for (int degrees = 0; degrees < 360; degrees += 3) {
                double angle = Math.toRadians(degrees);
                int x = (int) Math.round(radius * 1.31 * Math.cos(angle));
                int z = (int) Math.round(radius * 1.31 * Math.sin(angle));
                assertEquals(ContinentTerrain.MIN_HEIGHT, ContinentTerrain.height(x, z, radius, seed));
            }
        }
    }

    @Test void profileIsDeterministicBoundedAndShapeSeedMatters() {
        boolean differs = false;
        for (int x = -1100; x <= 1100; x += 47) for (int z = -1100; z <= 1100; z += 53) {
            double a = ContinentTerrain.height(x, z, 768, 3);
            assertEquals(a, ContinentTerrain.height(x, z, 768, 3));
            assertTrue(a >= ContinentTerrain.MIN_HEIGHT && a <= ContinentTerrain.MAX_HEIGHT);
            differs |= a != ContinentTerrain.height(x, z, 768, 4);
        }
        assertTrue(differs);
    }

    @Test void boundsRejectAccidentalHugeProfiles() {
        assertThrows(IllegalArgumentException.class, () -> ContinentTerrain.height(0, 0, 255, 0));
        assertThrows(IllegalArgumentException.class, () -> ContinentTerrain.height(0, 0, 1025, 0));
        assertTrue(Double.isFinite(ContinentTerrain.height(30_000_000, -30_000_000, 1024, 0)));
    }
}
