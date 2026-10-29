package dev.genesis.core.hazard;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Rule-based natural hazards on a {@link TerrainGrid}: flood, landslide and earthquake. Each call is
 * pure and deterministic: it takes the current structures and people and returns the consequences,
 * including persistent structure damage, so effects survive when the camera leaves. Parameters are
 * explicit game values; this is not a geophysical or engineering model. Outcomes reflect terrain,
 * building resilience, warning time and preparation. There is no scripted catastrophe, and nothing here
 * targets people: "exposed" and "evacuated" are headcounts of an abstract natural event.
 */
public final class HazardModel {
    private static final int[][] AROUND = { { 1, 0 }, { -1, 0 }, { 0, 1 }, { 0, -1 } };

    private HazardModel() { }

    public record Structure(int id, int x, int y, double resilience, double integrity) {
        public Structure {
            if (id < 0 || x < 0 || y < 0) throw new IllegalArgumentException("Invalid structure placement");
            if (!(resilience >= 0 && resilience <= 1) || !(integrity >= 0 && integrity <= 1))
                throw new IllegalArgumentException("Resilience and integrity must be 0..1");
        }

        public boolean standing() { return integrity > 0; }

        Structure damaged(double damage) {
            return new Structure(id, x, y, resilience, Math.max(0, integrity - Math.max(0, damage)));
        }
    }

    public record Person(int id, int x, int y) {
        public Person {
            if (id < 0 || x < 0 || y < 0) throw new IllegalArgumentException("Invalid person placement");
        }
    }

    /** @param affectedCells row-major cell indices that the event changed (flooded, slipped or shaken hard) */
    public record Outcome(List<Structure> structures, List<Integer> affectedCells, int structuresDamaged,
                          int structuresDestroyed, int peopleExposed, int peopleEvacuated) {
        public Outcome {
            structures = List.copyOf(structures);
            affectedCells = List.copyOf(affectedCells);
        }
    }

    /**
     * Water enters from every cell at or below {@code baseWaterLevel} and spreads through connected
     * cells whose elevation is below the risen level. Drainage and dikes ({@code preparedness}, 0..1) lower it.
     * People can leave only if {@code warningSteps} covers their walk to the nearest dry cell.
     */
    public static Outcome flood(TerrainGrid terrain, List<Structure> structures, List<Person> people,
                                int baseWaterLevel, int rainfall, int warningSteps, double preparedness) {
        check(terrain, structures, people);
        if (baseWaterLevel < 0 || rainfall < 0 || warningSteps < 0 || !(preparedness >= 0 && preparedness <= 1))
            throw new IllegalArgumentException("Invalid flood parameters");
        double level = baseWaterLevel + rainfall - 10 * preparedness;
        int[] elev = terrain.elevation();
        boolean[] flooded = new boolean[elev.length];
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < flooded.length; i++)
            if (elev[i] <= baseWaterLevel) { flooded[i] = true; queue.add(i); }
        while (!queue.isEmpty()) {
            int cell = queue.poll(), x = cell % terrain.width(), y = cell / terrain.width();
            for (int[] d : AROUND) {
                int nx = x + d[0], ny = y + d[1];
                if (nx < 0 || ny < 0 || nx >= terrain.width() || ny >= terrain.height()) continue;
                int next = terrain.index(nx, ny);
                if (!flooded[next] && terrain.elevation(nx, ny) <= level) { flooded[next] = true; queue.add(next); }
            }
        }
        // Cells above the base water level that are wet only because of the event count as affected.
        boolean[] affected = new boolean[flooded.length];
        for (int i = 0; i < flooded.length; i++) affected[i] = flooded[i] && elev[i] > baseWaterLevel;
        int[] distanceToDry = distanceToDry(terrain, flooded);
        List<Structure> after = new ArrayList<>();
        for (Structure s : structures) {
            int cell = terrain.index(s.x(), s.y());
            double depth = affected[cell] ? level - terrain.elevation(s.x(), s.y()) : 0;
            after.add(depth > 0 ? s.damaged(Math.min(1, depth / 10.0) * (1 - s.resilience())) : s);
        }
        int exposed = 0, evacuated = 0;
        for (Person p : people) {
            int cell = terrain.index(p.x(), p.y());
            if (!affected[cell]) continue;
            if (warningSteps >= distanceToDry[cell]) evacuated++; else exposed++;
        }
        return summarise(terrain, structures, after, affected, exposed, evacuated);
    }

    /**
     * A cell slips when its slope exceeds a threshold that falls as the ground saturates
     * ({@code saturation} 0..1). Debris runs one cell downhill. Slopes are in elevation units per cell.
     */
    public static Outcome landslide(TerrainGrid terrain, List<Structure> structures, List<Person> people,
                                    int slopeThreshold, double saturation) {
        check(terrain, structures, people);
        if (slopeThreshold < 1 || !(saturation >= 0 && saturation <= 1))
            throw new IllegalArgumentException("Invalid landslide parameters");
        double limit = slopeThreshold * (1.5 - saturation);
        boolean[] affected = new boolean[terrain.width() * terrain.height()];
        for (int y = 0; y < terrain.height(); y++) {
            for (int x = 0; x < terrain.width(); x++) {
                if (terrain.slope(x, y) < limit) continue;
                affected[terrain.index(x, y)] = true;
                int run = terrain.downhill(x, y);
                if (run >= 0) affected[run] = true;
            }
        }
        List<Structure> after = new ArrayList<>();
        for (Structure s : structures) {
            boolean hit = affected[terrain.index(s.x(), s.y())];
            after.add(hit ? s.damaged(.6 * (1 - s.resilience())) : s);
        }
        int exposed = 0;
        for (Person p : people) if (affected[terrain.index(p.x(), p.y())]) exposed++;
        return summarise(terrain, structures, after, affected, exposed, 0);
    }

    /**
     * Intensity falls with distance from the epicentre; damage needs intensity above 4 and scales with
     * (1 - resilience). There is no warning, so nobody is counted as evacuated.
     */
    public static Outcome earthquake(TerrainGrid terrain, List<Structure> structures, List<Person> people,
                                     int epicentreX, int epicentreY, double magnitude) {
        check(terrain, structures, people);
        terrain.index(epicentreX, epicentreY);
        if (!(magnitude >= 3 && magnitude <= 9)) throw new IllegalArgumentException("Magnitude must be 3..9");
        boolean[] affected = new boolean[terrain.width() * terrain.height()];
        for (int y = 0; y < terrain.height(); y++)
            for (int x = 0; x < terrain.width(); x++)
                affected[terrain.index(x, y)] = intensity(magnitude, epicentreX, epicentreY, x, y) >= 6;
        List<Structure> after = new ArrayList<>();
        for (Structure s : structures) {
            double shaking = intensity(magnitude, epicentreX, epicentreY, s.x(), s.y());
            double damage = Math.max(0, Math.min(1, (shaking - 4) / 4)) * (1 - s.resilience());
            after.add(damage > 0 ? s.damaged(damage) : s);
        }
        int exposed = 0;
        for (Person p : people) if (affected[terrain.index(p.x(), p.y())]) exposed++;
        return summarise(terrain, structures, after, affected, exposed, 0);
    }

    static double intensity(double magnitude, int ex, int ey, int x, int y) {
        double distance = Math.hypot(x - ex, y - ey);
        return magnitude - 1.1 * Math.log(1 + distance) / Math.log(2);
    }

    private static int[] distanceToDry(TerrainGrid terrain, boolean[] wet) {
        int[] distance = new int[wet.length];
        Arrays.fill(distance, Integer.MAX_VALUE);
        ArrayDeque<Integer> queue = new ArrayDeque<>();
        for (int i = 0; i < wet.length; i++) if (!wet[i]) { distance[i] = 0; queue.add(i); }
        while (!queue.isEmpty()) {
            int cell = queue.poll(), x = cell % terrain.width(), y = cell / terrain.width();
            for (int[] d : AROUND) {
                int nx = x + d[0], ny = y + d[1];
                if (nx < 0 || ny < 0 || nx >= terrain.width() || ny >= terrain.height()) continue;
                int next = terrain.index(nx, ny);
                if (distance[next] == Integer.MAX_VALUE) { distance[next] = distance[cell] + 1; queue.add(next); }
            }
        }
        return distance;
    }

    private static Outcome summarise(TerrainGrid terrain, List<Structure> before, List<Structure> after,
                                     boolean[] affected, int exposed, int evacuated) {
        int damaged = 0, destroyed = 0;
        for (int i = 0; i < before.size(); i++) {
            if (after.get(i).integrity() < before.get(i).integrity()) damaged++;
            if (before.get(i).standing() && !after.get(i).standing()) destroyed++;
        }
        List<Integer> cells = new ArrayList<>();
        for (int i = 0; i < affected.length; i++) if (affected[i]) cells.add(i);
        return new Outcome(after, cells, damaged, destroyed, exposed, evacuated);
    }

    private static void check(TerrainGrid terrain, List<Structure> structures, List<Person> people) {
        Objects.requireNonNull(terrain, "terrain");
        Objects.requireNonNull(structures, "structures");
        Objects.requireNonNull(people, "people");
        for (Structure s : structures) terrain.index(s.x(), s.y());
        for (Person p : people) terrain.index(p.x(), p.y());
    }
}
