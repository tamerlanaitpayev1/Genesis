package dev.genesis.core.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static dev.genesis.core.agent.WorldAgentProtocol.Position;

/** Request geometry only: the native observer still enforces visibility, loading and build bounds. */
public final class AgentSensorV3 {
    public static final int MAX_TARGETS = 64;
    public static final String CONTRACT = "local-v3-near3x3x3-cardinal1-yminus2-plus2-cardinal2-and4-yminus1to1-cardinal3-feet-own-plus2-max64-loaded-visible-range6";
    private AgentSensorV3() { }

    public static List<Position> targets(Position origin) {
        Objects.requireNonNull(origin);
        var result = new ArrayList<Position>(MAX_TARGETS);
        // Preserve the frozen V2 near cube, then add support/head for cardinal one-block steps.
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++)
            for (int y = -1; y <= 1; y++) add(result, origin, x, y, z);
        for (int y = -2; y <= 2; y += 4) {
            add(result, origin, 1, y, 0); add(result, origin, -1, y, 0);
            add(result, origin, 0, y, 1); add(result, origin, 0, y, -1);
        }
        // Fixed cardinal reach keeps distant local resources queryable without a resource-aware scan.
        // At radius three preserve resource-height cells; floor/head are traded for local step columns.
        for (int radius = 2; radius <= 4; radius++) for (int y = -1; y <= 1; y++) {
            if (radius == 3 && y != 0) continue;
            add(result, origin, radius, y, 0); add(result, origin, -radius, y, 0);
            add(result, origin, 0, y, radius); add(result, origin, 0, y, -radius);
        }
        add(result, origin, 0, 2, 0);
        return List.copyOf(result);
    }

    private static void add(List<Position> output, Position origin, int dx, int dy, int dz) {
        long x = (long) origin.x() + dx, y = (long) origin.y() + dy, z = (long) origin.z() + dz;
        if (x >= -30_000_000 && x < 30_000_000 && z >= -30_000_000 && z < 30_000_000 && y >= -2048 && y <= 2047)
            output.add(new Position((int) x, (int) y, (int) z));
    }
}
