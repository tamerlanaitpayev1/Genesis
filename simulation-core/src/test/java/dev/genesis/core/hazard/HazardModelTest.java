package dev.genesis.core.hazard;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;

import dev.genesis.core.hazard.HazardModel.Outcome;
import dev.genesis.core.hazard.HazardModel.Person;
import dev.genesis.core.hazard.HazardModel.Structure;
import org.junit.jupiter.api.Test;

class HazardModelTest {
    /** River on column 0 (elevation 0), a ridge on column 3 (60), a low basin behind it, a hill on the right. */
    private static TerrainGrid valley() {
        int w = 8, h = 4;
        int[] cells = new int[w * h];
        for (int y = 0; y < h; y++) {
            int[] row = { 0, 8, 14, 60, 12, 12, 30, 50 };
            System.arraycopy(row, 0, cells, y * w, w);
        }
        return new TerrainGrid(w, h, cells);
    }

    @Test
    void generatedTerrainIsReproducibleBoundedAndSeedDependent() {
        TerrainGrid a = TerrainGrid.generate(5, 32, 24), b = TerrainGrid.generate(5, 32, 24);
        assertArrayEquals(a.elevation(), b.elevation());
        assertFalse(java.util.Arrays.equals(a.elevation(), TerrainGrid.generate(6, 32, 24).elevation()));
        for (int v : a.elevation()) assertTrue(v >= 0 && v <= 100);
        assertThrows(IllegalArgumentException.class, () -> new TerrainGrid(1, 1, new int[1]));
        assertThrows(IllegalArgumentException.class, () -> new TerrainGrid(2, 2, new int[] { 0, 0, 0, 101 }));
    }

    @Test
    void floodFollowsConnectedLowGroundAndStopsAtTheRidge() {
        TerrainGrid terrain = valley();
        Outcome small = HazardModel.flood(terrain, List.of(), List.of(), 0, 10, 0, 0);
        Outcome large = HazardModel.flood(terrain, List.of(), List.of(), 0, 20, 0, 0);
        assertEquals(4, small.affectedCells().size(), "column 1 only at level 10");
        assertEquals(8, large.affectedCells().size(), "columns 1-2 at level 20");
        for (int cell : large.affectedCells()) assertTrue(cell % 8 <= 2, "the ridge must hold, basin behind it stays dry");
        assertTrue(HazardModel.flood(terrain, List.of(), List.of(), 0, 20, 0, 1).affectedCells().size()
                < large.affectedCells().size(), "preparedness lowers the water");
    }

    @Test
    void floodDamagesByDepthAndResilienceAndPersistsTheDamage() {
        TerrainGrid terrain = valley();
        List<Structure> structures = List.of(new Structure(1, 1, 0, 0, 1), new Structure(2, 1, 1, .8, 1),
                new Structure(3, 5, 0, 0, 1), new Structure(4, 1, 2, 0, .1));
        Outcome outcome = HazardModel.flood(terrain, structures, List.of(), 0, 12, 0, 0);
        Structure fragile = outcome.structures().get(0), sturdy = outcome.structures().get(1);
        assertTrue(fragile.integrity() < sturdy.integrity() && sturdy.integrity() < 1);
        assertEquals(1, outcome.structures().get(2).integrity(), "dry basin behind the ridge is untouched");
        assertEquals(0, outcome.structures().get(3).integrity(), "weakened structure is destroyed");
        assertEquals(1, outcome.structuresDestroyed());
        assertEquals(3, outcome.structuresDamaged());
        Outcome again = HazardModel.flood(terrain, outcome.structures(), List.of(), 0, 12, 0, 0);
        assertEquals(0, again.structuresDestroyed(), "already destroyed structures are not destroyed twice");
    }

    @Test
    void warningTimeDecidesWhoLeavesInTime() {
        TerrainGrid terrain = valley();
        List<Person> people = List.of(new Person(1, 1, 0), new Person(2, 2, 0), new Person(3, 5, 1));
        Outcome noWarning = HazardModel.flood(terrain, List.of(), people, 0, 20, 0, 0);
        Outcome warned = HazardModel.flood(terrain, List.of(), people, 0, 20, 3, 0);
        assertEquals(2, noWarning.peopleExposed());
        assertEquals(0, noWarning.peopleEvacuated());
        assertEquals(0, warned.peopleExposed());
        assertEquals(2, warned.peopleEvacuated());
    }

    @Test
    void landslideNeedsSteepGroundAndSaturationLowersTheThreshold() {
        TerrainGrid terrain = valley();
        Outcome dry = HazardModel.landslide(terrain, List.of(), List.of(), 40, 0);
        Outcome wet = HazardModel.landslide(terrain, List.of(), List.of(), 40, 1);
        assertTrue(wet.affectedCells().size() > dry.affectedCells().size());
        TerrainGrid flat = new TerrainGrid(4, 4, new int[16]);
        assertTrue(HazardModel.landslide(flat, List.of(), List.of(), 1, 1).affectedCells().isEmpty());
        List<Structure> structures = List.of(new Structure(1, 3, 1, 0, 1), new Structure(2, 0, 1, 0, 1));
        Outcome hit = HazardModel.landslide(terrain, structures, List.of(new Person(1, 3, 1)), 40, 1);
        assertTrue(hit.structures().get(0).integrity() < 1);
        assertEquals(1, hit.structures().get(1).integrity());
        assertEquals(1, hit.peopleExposed());
    }

    @Test
    void earthquakeDamageFallsWithDistanceAndResilienceAndWarnsNobody() {
        TerrainGrid terrain = TerrainGrid.generate(1, 64, 64);
        List<Structure> structures = List.of(new Structure(1, 10, 10, 0, 1), new Structure(2, 12, 10, 0, 1),
                new Structure(3, 10, 12, .9, 1), new Structure(4, 60, 60, 0, 1));
        Outcome quake = HazardModel.earthquake(terrain, structures, List.of(new Person(1, 10, 10), new Person(2, 60, 60)),
                10, 10, 7.5);
        double near = quake.structures().get(0).integrity(), mid = quake.structures().get(1).integrity();
        assertTrue(near < mid && mid < 1, near + " " + mid);
        assertTrue(quake.structures().get(2).integrity() > mid, "resilient building fares better");
        assertEquals(1, quake.structures().get(3).integrity(), "distant building is unaffected");
        assertEquals(1, quake.peopleExposed());
        assertEquals(0, quake.peopleEvacuated());
        assertThrows(IllegalArgumentException.class, () -> HazardModel.earthquake(terrain, structures, List.of(), 10, 10, 9.5));
    }

    @Test
    void pureFunctionsDoNotMutateTheirInputs() {
        TerrainGrid terrain = valley();
        List<Structure> structures = List.of(new Structure(1, 1, 0, 0, 1));
        HazardModel.flood(terrain, structures, List.of(), 0, 20, 0, 0);
        assertEquals(1, structures.get(0).integrity());
        assertThrows(IllegalArgumentException.class,
                () -> HazardModel.flood(terrain, List.of(new Structure(9, 50, 50, 0, 1)), List.of(), 0, 5, 0, 0));
    }
}
