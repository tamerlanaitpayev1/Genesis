package dev.genesis.core.health;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;

import dev.genesis.core.health.InfectionModel.*;
import org.junit.jupiter.api.Test;

class InfectionModelTest {
    private static List<Person> people(int groups, int perGroup, boolean sickleEvery2) {
        List<Person> list = new ArrayList<>();
        for (int g = 0; g < groups; g++)
            for (int i = 0; i < perGroup; i++) {
                int id = list.size();
                list.add(new Person(id, g, Status.SUSCEPTIBLE, 0, 0, sickleEvery2 && id % 2 == 0));
            }
        return list;
    }

    private static final Environment CLEAN = new Environment(1, 0, 0, CareQuality.NONE);

    private static void assertConserved(InfectionModel model, int total) {
        int sum = 0;
        for (Status s : Status.values()) sum += model.count(s);
        assertEquals(total, sum);
    }

    @Test
    void noInfectiousPersonMeansNoInfection() {
        InfectionModel model = InfectionModel.create(Agent.CONTACT_FEVER, 1, people(2, 20, false));
        for (int i = 0; i < 100; i++) model.step(new Environment(0, 1, 0, CareQuality.NONE));
        assertEquals(0, model.state().counters().infections());
        assertConserved(model, 40);
    }

    @Test
    void contactSpreadStaysInsideTheSeededGroup() {
        InfectionModel model = InfectionModel.create(Agent.CONTACT_FEVER, 4, people(2, 30, false));
        model.seedInfection(0);
        for (int i = 0; i < 120; i++) model.step(CLEAN);
        assertTrue(model.state().counters().infections() > 1, "outbreak should spread within group 0");
        for (Person p : model.state().people())
            if (p.group() == 1) assertEquals(Status.SUSCEPTIBLE, p.status());
        assertConserved(model, 60);
    }

    @Test
    void waterSafetyCutsWaterborneSpread() {
        long unsafe = infections(Agent.WATERBORNE_ILLNESS, new Environment(0, 0, 0, CareQuality.NONE));
        long safe = infections(Agent.WATERBORNE_ILLNESS, new Environment(1, 0, 0, CareQuality.NONE));
        assertEquals(1, safe, "perfect water safety leaves only the seeded case");
        assertTrue(unsafe > 10, "unsafe water should let the outbreak spread, got " + unsafe);
    }

    @Test
    void organizedCareLowersDeathsComparedWithNoCare() {
        Agent deadly = new Agent("test_contact", Route.CONTACT, .08, 2, 6, .3, 40);
        long without = deaths(deadly, new Environment(1, 0, 0, CareQuality.NONE));
        long with = deaths(deadly, new Environment(1, 0, 500, CareQuality.ORGANIZED));
        assertTrue(with < without, "care " + with + " vs none " + without);
    }

    @Test
    void careIsLimitedByCapacityNotMagic() {
        Agent deadly = new Agent("test_contact", Route.CONTACT, .08, 2, 6, .3, 40);
        long none = deaths(deadly, new Environment(1, 0, 0, CareQuality.NONE));
        long qualityWithoutSlots = deaths(deadly, new Environment(1, 0, 0, CareQuality.ORGANIZED));
        assertEquals(none, qualityWithoutSlots, "quality without slots must change nothing");
    }

    @Test
    void immunizedPeopleAreNotInfectedWhileProtected() {
        InfectionModel model = InfectionModel.create(Agent.CONTACT_FEVER, 5, people(1, 30, false));
        model.seedInfection(0);
        assertThrows(IllegalStateException.class, () -> model.immunize(0, 5), "an exposed person cannot be immunized");
        for (int id = 1; id < 30; id++) model.immunize(id, 15);
        for (int i = 0; i < 12; i++) model.step(CLEAN);
        assertEquals(1, model.state().counters().infections());
        assertEquals(29, model.state().counters().immunizations());
    }

    @Test
    void sickleTraitHolderIsLessLikelyToCatchVectorFeverRegardlessOfAnythingElse() {
        InfectionModel model = InfectionModel.create(Agent.VECTOR_FEVER, 6, people(1, 2000, true));
        model.seedInfection(1);
        Environment vector = new Environment(1, .8, 0, CareQuality.NONE);
        for (int i = 0; i < 6; i++) model.step(vector);
        int trait = 0, other = 0;
        for (Person p : model.state().people()) {
            if (p.status() == Status.SUSCEPTIBLE && p.immunitySteps() == 0) continue;
            if (p.sickleTrait()) trait++; else other++;
        }
        assertTrue(other > 50, "vector fever must actually spread, got " + other);
        assertTrue(trait < .6 * other, "trait " + trait + " other " + other);
    }

    @Test
    void snapshotRestoreContinuesExactlyLikeAnUninterruptedRun() {
        InfectionModel continuous = InfectionModel.create(Agent.CONTACT_FEVER, 9, people(3, 25, true));
        continuous.seedInfection(0);
        InfectionModel first = InfectionModel.create(Agent.CONTACT_FEVER, 9, people(3, 25, true));
        first.seedInfection(0);
        Environment env = new Environment(.5, .5, 3, CareQuality.BASIC);
        for (int i = 0; i < 20; i++) { continuous.step(env); first.step(env); }
        InfectionModel resumed = InfectionModel.restore(Agent.CONTACT_FEVER, first.state());
        for (int i = 0; i < 25; i++) { continuous.step(env); resumed.step(env); }
        assertEquals(continuous.state(), resumed.state());
        assertConserved(resumed, 75);
    }

    @Test
    void invalidOperationsAreRejected() {
        InfectionModel model = InfectionModel.create(Agent.CONTACT_FEVER, 2, people(1, 3, false));
        model.seedInfection(0);
        assertThrows(IllegalStateException.class, () -> model.seedInfection(0));
        assertThrows(IllegalArgumentException.class, () -> new Environment(1.5, 0, 0, CareQuality.NONE));
        assertThrows(IllegalArgumentException.class, () -> new Agent("x", Route.CONTACT, 0, 1, 1, .1, 1));
        assertThrows(IllegalArgumentException.class, () -> InfectionModel.create(Agent.CONTACT_FEVER, 1,
                List.of(new Person(5, 0, Status.SUSCEPTIBLE, 0, 0, false))));
    }

    private static long infections(Agent agent, Environment env) {
        InfectionModel model = InfectionModel.create(agent, 13, people(1, 60, false));
        model.seedInfection(0);
        for (int i = 0; i < 60; i++) model.step(env);
        return model.state().counters().infections();
    }

    private static long deaths(Agent agent, Environment env) {
        long total = 0;
        for (long seed = 1; seed <= 12; seed++) {
            InfectionModel model = InfectionModel.create(agent, seed, people(1, 80, false));
            model.seedInfection(0);
            for (int i = 0; i < 80; i++) model.step(env);
            total += model.state().counters().deaths();
        }
        return total;
    }
}
