package dev.genesis.core.health;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic abstract outbreak model for ONE infectious agent in groups of residents (households,
 * camps, settlements). All rates are explicit game values: it is not a calibrated epidemiological
 * model, gives no real-pathogen parameters, and offers no way to increase danger or design spread.
 * Its purpose is to test how prevention (water safety, vector control, immunization) and access
 * to care change community outcomes.
 *
 * <p>Routes differ: CONTACT needs an infectious person in the same group; WATERBORNE needs one and
 * is cut by water safety; VECTOR needs no direct contact and scales with vector density.
 * A person with exactly one sickle-like allele has game-level protection against the VECTOR agent
 * (heterozygote advantage); that is the only genetic link and it depends on the individual's genome,
 * never on ancestry. Non-infectious conditions are not handled here and cannot spread through it.
 */
public final class InfectionModel {
    public static final int MAX_PEOPLE = 4096, MAX_GROUPS = 256;

    public enum Route { CONTACT, WATERBORNE, VECTOR }

    public enum Status { SUSCEPTIBLE, EXPOSED, INFECTIOUS, DEAD }

    public enum CareQuality {
        NONE(1.0, 1.0), BASIC(.8, .6), ORGANIZED(.6, .35);

        private final double durationFactor, mortalityFactor;

        CareQuality(double durationFactor, double mortalityFactor) {
            this.durationFactor = durationFactor;
            this.mortalityFactor = mortalityFactor;
        }
    }

    /** Illustrative archetypes, deliberately unnamed; named historical entries need a source check first. */
    public record Agent(String id, Route route, double transmission, int incubationSteps, int infectiousSteps,
                        double mortality, int immunitySteps) {
        public static final Agent CONTACT_FEVER = new Agent("contact_fever_archetype", Route.CONTACT,
                .08, 2, 6, .02, 40);
        public static final Agent WATERBORNE_ILLNESS = new Agent("waterborne_illness_archetype", Route.WATERBORNE,
                .35, 1, 5, .04, 25);
        public static final Agent VECTOR_FEVER = new Agent("vector_fever_archetype", Route.VECTOR,
                .20, 3, 8, .03, 20);

        public Agent {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(route, "route");
            if (!(transmission > 0 && transmission <= 1) || !(mortality >= 0 && mortality < 1))
                throw new IllegalArgumentException("Rates out of range");
            if (incubationSteps < 1 || infectiousSteps < 1 || immunitySteps < 0)
                throw new IllegalArgumentException("Durations must be positive");
        }
    }

    /** @param careSlots patients who can receive care this step; staff and materials must be paid for elsewhere */
    public record Environment(double waterSafety, double vectorDensity, int careSlots, CareQuality careQuality) {
        public Environment {
            if (!(waterSafety >= 0 && waterSafety <= 1) || !(vectorDensity >= 0 && vectorDensity <= 1))
                throw new IllegalArgumentException("Environment values must be within 0..1");
            if (careSlots < 0) throw new IllegalArgumentException("Negative care slots");
            Objects.requireNonNull(careQuality, "careQuality");
        }
    }

    public record Person(int id, int group, Status status, int stepsInState, int immunitySteps,
                         boolean sickleTrait) {
        public Person {
            if (id < 0 || group < 0 || group >= MAX_GROUPS || stepsInState < 0 || immunitySteps < 0)
                throw new IllegalArgumentException("Invalid person state");
            Objects.requireNonNull(status, "status");
            if (status == Status.DEAD && immunitySteps != 0) throw new IllegalArgumentException("Dead person");
        }

        public boolean immune() { return status == Status.SUSCEPTIBLE && immunitySteps > 0; }
    }

    public record Counters(long infections, long recoveries, long deaths, long careSteps, long immunizations) { }

    public record State(long tick, long randomState, List<Person> people, Counters counters) {
        public State {
            people = List.copyOf(people);
        }
    }

    private final Agent agent;
    private long tick, randomState;
    private final List<Person> people;
    private long infections, recoveries, deaths, careSteps, immunizations;

    private InfectionModel(Agent agent, State state) {
        this.agent = Objects.requireNonNull(agent, "agent");
        if (state.people().size() > MAX_PEOPLE) throw new IllegalArgumentException("Too many people");
        tick = state.tick();
        randomState = state.randomState();
        people = new ArrayList<>(state.people());
        for (int i = 0; i < people.size(); i++)
            if (people.get(i).id() != i) throw new IllegalArgumentException("Person IDs must be 0..n-1");
        Counters c = state.counters();
        infections = c.infections(); recoveries = c.recoveries(); deaths = c.deaths();
        careSteps = c.careSteps(); immunizations = c.immunizations();
    }

    public static InfectionModel create(Agent agent, long seed, List<Person> people) {
        return new InfectionModel(agent, new State(0, seed, people, new Counters(0, 0, 0, 0, 0)));
    }

    public static InfectionModel restore(Agent agent, State state) { return new InfectionModel(agent, state); }

    public State state() {
        return new State(tick, randomState, people,
                new Counters(infections, recoveries, deaths, careSteps, immunizations));
    }

    /** Explicit intervention; counted as an infection so that the ledger stays honest. */
    public void seedInfection(int personId) {
        Person p = people.get(personId);
        if (p.status() != Status.SUSCEPTIBLE) throw new IllegalStateException("Only susceptible people can be seeded");
        people.set(personId, new Person(p.id(), p.group(), Status.EXPOSED, 0, 0, p.sickleTrait()));
        infections++;
    }

    /** Prophylaxis: caller pays the real cost; this only records protection for a living susceptible person. */
    public void immunize(int personId, int protectedSteps) {
        Person p = people.get(personId);
        if (p.status() != Status.SUSCEPTIBLE || protectedSteps < 1)
            throw new IllegalStateException("Immunization applies to living susceptible people");
        people.set(personId, new Person(p.id(), p.group(), Status.SUSCEPTIBLE, 0,
                Math.max(p.immunitySteps(), protectedSteps), p.sickleTrait()));
        immunizations++;
    }

    public void step(Environment env) {
        Objects.requireNonNull(env, "env");
        tick++;
        int[] infectious = new int[MAX_GROUPS], alive = new int[MAX_GROUPS];
        List<Person> sick = new ArrayList<>();
        for (Person p : people) {
            if (p.status() == Status.DEAD) continue;
            alive[p.group()]++;
            if (p.status() == Status.INFECTIOUS) { infectious[p.group()]++; sick.add(p); }
        }
        sick.sort(Comparator.comparingInt(Person::id));
        boolean[] cared = new boolean[people.size()];
        for (int i = 0; i < sick.size() && i < env.careSlots(); i++) cared[sick.get(i).id()] = true;

        for (int i = 0; i < people.size(); i++) {
            Person p = people.get(i);
            switch (p.status()) {
                case DEAD -> { }
                case SUSCEPTIBLE -> {
                    double draw = uniform(); // always drawn: stream position does not depend on immunity
                    if (p.immunitySteps() > 0) {
                        people.set(i, new Person(p.id(), p.group(), Status.SUSCEPTIBLE, 0,
                                p.immunitySteps() - 1, p.sickleTrait()));
                    } else if (draw < risk(p, infectious[p.group()], alive[p.group()], env)) {
                        people.set(i, new Person(p.id(), p.group(), Status.EXPOSED, 0, 0, p.sickleTrait()));
                        infections++;
                    }
                }
                case EXPOSED -> people.set(i, p.stepsInState() + 1 >= agent.incubationSteps()
                        ? new Person(p.id(), p.group(), Status.INFECTIOUS, 0, 0, p.sickleTrait())
                        : new Person(p.id(), p.group(), Status.EXPOSED, p.stepsInState() + 1, 0, p.sickleTrait()));
                case INFECTIOUS -> {
                    CareQuality quality = cared[i] ? env.careQuality() : CareQuality.NONE;
                    if (cared[i]) careSteps++;
                    int duration = (int) Math.ceil(agent.infectiousSteps() * quality.durationFactor);
                    int elapsed = p.stepsInState() + 1;
                    if (elapsed < duration) {
                        people.set(i, new Person(p.id(), p.group(), Status.INFECTIOUS, elapsed, 0, p.sickleTrait()));
                    } else {
                        double mortality = agent.mortality() * quality.mortalityFactor
                                * (agent.route() == Route.VECTOR && p.sickleTrait() ? .5 : 1);
                        if (uniform() < mortality) {
                            people.set(i, new Person(p.id(), p.group(), Status.DEAD, 0, 0, p.sickleTrait()));
                            deaths++;
                        } else {
                            people.set(i, new Person(p.id(), p.group(), Status.SUSCEPTIBLE, 0,
                                    agent.immunitySteps(), p.sickleTrait()));
                            recoveries++;
                        }
                    }
                }
            }
        }
    }

    public int count(Status status) {
        int result = 0;
        for (Person p : people) if (p.status() == status) result++;
        return result;
    }

    private double risk(Person p, int infectiousInGroup, int aliveInGroup, Environment env) {
        double crowd = aliveInGroup == 0 ? 0 : (double) infectiousInGroup / aliveInGroup;
        return switch (agent.route()) {
            case CONTACT -> 1 - Math.pow(1 - agent.transmission(), infectiousInGroup);
            case WATERBORNE -> infectiousInGroup == 0 ? 0
                    : agent.transmission() * (1 - env.waterSafety()) * Math.min(1, crowd * 4);
            case VECTOR -> agent.transmission() * env.vectorDensity()
                    * (.25 + .75 * Math.min(1, crowd * 4)) * (p.sickleTrait() ? .4 : 1);
        };
    }

    private double uniform() {
        long value = (randomState += 0x9e3779b97f4a7c15L);
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return ((value ^ (value >>> 31)) >>> 11) * 0x1.0p-53;
    }
}
