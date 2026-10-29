package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.FamilyFormation;
import dev.genesis.core.biology.GeneticsEngine;
import dev.genesis.core.biology.Genotype;
import dev.genesis.core.biology.ReproductiveHealth;
import dev.genesis.core.social.PersonalMemory;
import dev.genesis.core.social.RelationshipGraph;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Bounded resident lives driven by observations of the physical settlement. This owns no
 * inventory or world: a birth or a caregiving meal is committed by LiveSettlement in the
 * same journal transaction as its real food debit. Its clock stops with the settlement.
 * Biological descriptors and inheritance reuse the core's illustrative, nonclinical model.
 */
public final class LiveSociety {
    public static final int MAX_PEOPLE = 32;
    public static final int MAX_BONDS = MAX_PEOPLE * (MAX_PEOPLE - 1) / 2;
    public static final int MAX_EXPERIENCES = 16;
    public static final int MAX_PENDING = 4;
    public static final int BIRTH_FOOD_COST = 2;
    private static final long MAX_TICK = 1_000_000_000_000L;
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final FamilyFormation.Consent AGREEMENT =
            new FamilyFormation.Consent(true, true, true, false, true);

    private LiveSociety() { }

    public record Config(int ticksPerMonth, int gestationMonths, int cooldownMonths, int ageLimitMonths) {
        public Config {
            if (ticksPerMonth < 20 || ticksPerMonth > 1_000_000 || gestationMonths < 1 || gestationMonths > 24
                    || cooldownMonths < 1 || cooldownMonths > 240 || ageLimitMonths < BiologicalProfile.ADULT_AGE_MONTHS
                    || ageLimitMonths > BiologicalProfile.MAX_AGE_MONTHS)
                throw new IllegalArgumentException("Invalid live society calendar");
        }
        public static Config normal() { return new Config(1200, 9, 36, 1200); }
    }

    public enum Readiness {
        NOT_ASSESSED, READY, DEAD, CHILD, AGE_LIMIT, NEEDS, HEALTH, DISTRESS, FOOD_RESERVE,
        WATER, SHELTER, CAPACITY, COOLDOWN, DEPENDENT_CHILD, PLANNING
    }
    public enum ExperienceKind { THREAT, DEATH, BIRTH, ADOPTION }
    /** AGENT advances bodies, not inferred acquaintance, grief, readiness or willingness. */
    public enum SocialMode { BASELINE, AGENT }

    public record Experience(long tick, ExperienceKind kind, String subjectId) {
        public Experience { time(tick); Objects.requireNonNull(kind); id(subjectId); }
    }

    public record Person(String id, BiologicalProfile biology, List<String> parents, List<String> caregivers,
                         long bornAtTick, long lastFamilyTick, boolean alive, long deathTick,
                         double stress, Readiness readiness, PersonalMemory memory,
                         RelationshipGraph relationships, List<Experience> experiences) {
        public Person {
            LiveSociety.id(id); Objects.requireNonNull(biology); Objects.requireNonNull(readiness);
            if (!biology.ageKnown()) throw new IllegalArgumentException("Live resident age must be known");
            parents = List.copyOf(parents); caregivers = List.copyOf(caregivers);
            experiences = List.copyOf(experiences);
            peopleReferences(parents, 2); peopleReferences(caregivers, 2);
            if (parents.contains(id) || caregivers.contains(id) || bornAtTick < -1 || bornAtTick > MAX_TICK
                    || lastFamilyTick < -1 || lastFamilyTick > MAX_TICK || deathTick < -1 || deathTick > MAX_TICK
                    || alive != (deathTick == -1) || experiences.size() > MAX_EXPERIENCES
                    || bornAtTick < 0 && !parents.isEmpty() || bornAtTick >= 0 && parents.size() != 2)
                throw new IllegalArgumentException("Invalid live biography");
            unit(stress); Objects.requireNonNull(memory); Objects.requireNonNull(relationships);
            if (memory.ownerId() != numericId(id)) throw new IllegalArgumentException("Memory belongs to another resident");
            long previous = -1;
            for (Experience experience : experiences) {
                if (experience.tick() < previous) throw new IllegalArgumentException("Unordered live memory");
                previous = experience.tick();
            }
        }
        public boolean child() { return !biology.isAdult(); }
    }

    public record Bond(String firstId, String secondId, int meetings, long lastTick) {
        public Bond {
            id(firstId); id(secondId); time(lastTick);
            if (numericId(firstId) >= numericId(secondId) || meetings < 1 || meetings > 1_000_000)
                throw new IllegalArgumentException("Invalid direct acquaintance");
        }
    }

    /** Both participants independently chose READY before this plan was made. */
    public record Plan(long id, String ovaId, String spermId, long createdTick, long dueTick) {
        public Plan {
            if (id < 1 || id > MAX_TICK) throw new IllegalArgumentException("Invalid family plan identity");
            LiveSociety.id(ovaId); LiveSociety.id(spermId); time(createdTick); time(dueTick);
            if (ovaId.equals(spermId) || dueTick <= createdTick)
                throw new IllegalArgumentException("Invalid family plan roles or duration");
        }
    }

    public record State(long seed, Config config, long startedAtTick, long lastTick, long nextPlanId,
                        long nextEventId, List<Person> people, List<Bond> bonds, List<Plan> plans) {
        public State {
            Objects.requireNonNull(config); time(startedAtTick); time(lastTick);
            people = List.copyOf(people); bonds = List.copyOf(bonds); plans = List.copyOf(plans);
            if (lastTick < startedAtTick || nextPlanId < 1 || nextPlanId > MAX_TICK
                    || nextEventId < 1 || nextEventId > MAX_TICK || people.isEmpty() || people.size() > MAX_PEOPLE
                    || bonds.size() > MAX_BONDS || plans.size() > MAX_PENDING || people.size() + plans.size() > MAX_PEOPLE)
                throw new IllegalArgumentException("Invalid bounded live society");
            Set<String> ids = new HashSet<>();
            for (Person person : people) if (!ids.add(person.id())) throw new IllegalArgumentException("Duplicate biography");
            for (Person person : people) {
                if (!ids.containsAll(person.parents()) || !ids.containsAll(person.caregivers()))
                    throw new IllegalArgumentException("Unknown family member");
                for (String parent : person.parents()) if (numericId(parent) >= numericId(person.id()))
                    throw new IllegalArgumentException("Genetic ancestry must precede the child's identity");
                for (String caregiver : person.caregivers()) if (!find(people, caregiver).biology().isAdult())
                    throw new IllegalArgumentException("Caregiver must be an adult");
                for (int other : person.relationships().relationships().keySet())
                    if (!ids.contains("resident-" + (other + 1)) || other == numericId(person.id()))
                        throw new IllegalArgumentException("Unknown or self relationship");
                for (Experience experience : person.experiences())
                    if (!ids.contains(experience.subjectId())) throw new IllegalArgumentException("Unknown experience subject");
            }
            Set<String> seenBonds = new HashSet<>();
            for (Bond bond : bonds)
                if (!ids.contains(bond.firstId()) || !ids.contains(bond.secondId())
                        || !seenBonds.add(bond.firstId() + "/" + bond.secondId()))
                    throw new IllegalArgumentException("Invalid live acquaintance references");
            Set<String> committed = new HashSet<>(); Set<Long> planIds = new HashSet<>();
            for (Plan plan : plans) {
                if (!ids.contains(plan.ovaId()) || !ids.contains(plan.spermId()) || plan.id() >= nextPlanId
                        || !planIds.add(plan.id()) || !committed.add(plan.ovaId()) || !committed.add(plan.spermId())
                        || plan.dueTick() - plan.createdTick() != (long) config.ticksPerMonth() * config.gestationMonths())
                    throw new IllegalArgumentException("Invalid pending live family");
                Person ova = find(people, plan.ovaId()), sperm = find(people, plan.spermId());
                if (!ova.alive() || !sperm.alive() || !compatible(ova, sperm) || closeKin(people, ova, sperm))
                    throw new IllegalArgumentException("Ineligible pending family participants");
            }
        }
        public Person person(String id) { return find(people, id); }
    }

    /** Values are measured from the corresponding real entity and current physical needs. */
    public record Observation(String id, double x, double y, double z, double health, double hunger,
                              double thirst, double fatigue, double environmentStress) {
        public Observation {
            LiveSociety.id(id);
            for (double value : new double[]{x, y, z}) if (!Double.isFinite(value))
                throw new IllegalArgumentException("Invalid observed position");
            for (double value : new double[]{health, hunger, thirst, fatigue})
                if (!Double.isFinite(value) || value < 0 || value > 100)
                    throw new IllegalArgumentException("Invalid physical needs");
            unit(environmentStress);
        }
        double distanceSquared(Observation other) {
            double dx = x - other.x, dy = y - other.y, dz = z - other.z;
            return dx * dx + dy * dy + dz * dz;
        }
    }

    /** Actual edible items in the barrel, intact housing capacity, and observed loaded water. */
    public record Habitat(int foodItems, int shelterCapacity, boolean waterAvailable) {
        public Habitat {
            if (foodItems < 0 || shelterCapacity < 0 || shelterCapacity > 1_000_000)
                throw new IllegalArgumentException("Invalid physical settlement resources");
        }
    }

    public record Birth(long planId, String ovaId, String spermId, int foodCost) {
        public Birth {
            if (planId < 1 || planId > MAX_TICK || foodCost != BIRTH_FOOD_COST)
                throw new IllegalArgumentException("Invalid birth transaction request");
            id(ovaId); id(spermId);
            if (ovaId.equals(spermId)) throw new IllegalArgumentException("Duplicate contributor");
        }
    }

    public static State founders(long seed, long tick, List<String> residentIds) {
        return founders(seed, tick, residentIds, Config.normal());
    }

    public static State founders(long seed, long tick, List<String> residentIds, Config config) {
        List<Person> people = new ArrayList<>();
        for (String id : residentIds) people.add(new Person(id,
                BiologicalProfile.seededAdult(seed, numericId(id)), List.of(), List.of(), -1, -1,
                true, -1, 0, Readiness.NOT_ASSESSED, PersonalMemory.empty(numericId(id)),
                RelationshipGraph.empty(), List.of()));
        return new State(seed, config, tick, tick, 1, 1, people, List.of(), List.of());
    }

    /** Cross-check the live snapshot rather than trusting Gson's field defaults. */
    public static void validate(State state, List<String> residentIds, long tick) {
        Objects.requireNonNull(state); time(tick);
        if (state.lastTick() > tick || !new HashSet<>(residentIds).equals(
                new HashSet<>(state.people().stream().map(Person::id).toList()))
                || residentIds.size() != state.people().size())
            throw new IllegalArgumentException("Physical and social resident identities or clocks disagree");
        for (Person person : state.people()) {
            if (person.bornAtTick() > tick || person.lastFamilyTick() > tick || person.deathTick() > tick)
                throw new IllegalArgumentException("Biography contains a future event");
            for (Experience event : person.experiences()) if (event.tick() > tick)
                throw new IllegalArgumentException("Future experience");
            for (var entry : person.memory().entries()) {
                PersonalMemory.Event event = entry.event();
                if (event.id() >= state.nextEventId() || entry.observedAt() > tick || event.tick() > tick
                        || !residentIds.contains("resident-" + (event.actor() + 1))
                        || event.target() >= 0 && !residentIds.contains("resident-" + (event.target() + 1)))
                    throw new IllegalArgumentException("Invalid physical care memory");
            }
            for (var relationship : person.relationships().relationships().values())
                if (relationship.updatedAt() > tick) throw new IllegalArgumentException("Future relationship");
        }
        for (Bond bond : state.bonds()) if (bond.lastTick() > tick)
            throw new IllegalArgumentException("Future acquaintance");
        for (Plan plan : state.plans()) if (plan.createdTick() > tick)
            throw new IllegalArgumentException("Future family plan");
    }

    /** Record constructors check invariants; canonical equality rejects missing, unknown or coerced JSON fields. */
    public static void validateJson(JsonObject json, Set<String> residentIds, long tick) {
        Objects.requireNonNull(json);
        if (!json.has("people") || !json.get("people").isJsonArray()
                || json.getAsJsonArray("people").size() > MAX_PEOPLE
                || !json.has("bonds") || !json.get("bonds").isJsonArray()
                || json.getAsJsonArray("bonds").size() > MAX_BONDS
                || !json.has("plans") || !json.get("plans").isJsonArray()
                || json.getAsJsonArray("plans").size() > MAX_PENDING)
            throw new IllegalArgumentException("Invalid bounded society JSON");
        State state = JSON.fromJson(json, State.class);
        if (!JSON.toJsonTree(state).equals(json))
            throw new IllegalArgumentException("Unknown, missing or coerced live society JSON field");
        validate(state, List.copyOf(residentIds), tick);
    }

    /** Call on a bounded cadence (normally once per second), only while all required chunks are loaded. */
    public static State advance(State state, long tick, List<Observation> observations, Habitat habitat) {
        return advance(state, tick, observations, habitat, true);
    }

    /** Agent control keeps physical history and existing consequences, but starts no scripted family decisions. */
    public static State advance(State state, long tick, List<Observation> observations, Habitat habitat, boolean allowInitiatives) {
        // Preserve the old boolean overload: suppressing new plans did not suppress social inference.
        return advanceInternal(state, tick, observations, habitat, allowInitiatives, true);
    }

    public static State advance(State state, long tick, List<Observation> observations, Habitat habitat, SocialMode mode) {
        Objects.requireNonNull(mode);
        return advanceInternal(state, tick, observations, habitat, mode == SocialMode.BASELINE, mode == SocialMode.BASELINE);
    }

    private static State advanceInternal(State state, long tick, List<Observation> observations, Habitat habitat,
                                         boolean allowInitiatives, boolean inferSocialState) {
        time(tick); Objects.requireNonNull(habitat);
        if (tick < state.lastTick()) throw new IllegalArgumentException("Live society clock reversal");
        if (tick == state.lastTick()) return state;
        Map<String, Observation> observed = observations(state, observations);
        long months = (tick - state.startedAtTick()) / state.config().ticksPerMonth()
                - (state.lastTick() - state.startedAtTick()) / state.config().ticksPerMonth();
        double recovery = Math.min(1, (tick - state.lastTick()) / 24000.0);
        List<Person> people = new ArrayList<>();
        Set<String> newlyDead = new HashSet<>();
        for (Person before : state.people()) {
            // A dead biography is archival data: no ageing, stress recovery or new personal experience.
            if (!before.alive()) { people.add(before); continue; }
            Observation observation = observed.get(before.id());
            BiologicalProfile biology = before.biology();
            long ageDelta = before.bornAtTick() < 0 ? months
                    : (tick - before.bornAtTick()) / state.config().ticksPerMonth()
                    - Math.max(0, (state.lastTick() - before.bornAtTick()) / state.config().ticksPerMonth());
            if (before.alive() && ageDelta > 0) {
                biology = biology.advanceMonths((int) Math.min(ageDelta,
                        BiologicalProfile.MAX_AGE_MONTHS - biology.ageMonths()));
            }
            boolean alive = before.alive() && observation.health() > 0 && biology.ageMonths() < state.config().ageLimitMonths();
            if (before.alive() && !alive) newlyDead.add(before.id());
            double stress = Math.max(observation.environmentStress() * 0.5, before.stress() - recovery);
            people.add(copy(before, biology, alive, alive ? -1 : before.alive() ? tick : before.deathTick(), stress,
                    alive ? before.readiness() : Readiness.DEAD, before.lastFamilyTick(), before.caregivers(),
                    before.memory(), before.relationships(), before.experiences()));
        }
        for (String dead : inferSocialState ? newlyDead : Set.<String>of()) {
            List<Person> affected = new ArrayList<>();
            for (Person person : people) {
                if (person.alive() && (related(person, find(people, dead))
                        || observed.get(person.id()).distanceSquared(observed.get(dead)) <= 64))
                    person = experience(person, tick, ExperienceKind.DEATH, dead, Math.max(person.stress(), 0.6));
                affected.add(person);
            }
            people = affected;
        }
        List<Plan> plans = new ArrayList<>(state.plans());
        final List<Person> assessedPeople = people;
        plans.removeIf(plan -> inferSocialState
                ? !canContinue(find(assessedPeople, plan.ovaId()), observed.get(plan.ovaId()))
                        || !canContinue(find(assessedPeople, plan.spermId()), observed.get(plan.spermId()))
                : !find(assessedPeople, plan.ovaId()).alive() || !find(assessedPeople, plan.spermId()).alive()
                        || !compatible(find(assessedPeople, plan.ovaId()), find(assessedPeople, plan.spermId())));
        // No orphan gets a new inventory: a nearby willing adult becomes its caregiver.
        if (allowInitiatives) people = adoptOrphans(people, observed, habitat, tick);
        List<Bond> bonds = inferSocialState ? meet(state.bonds(), people, observed, tick) : state.bonds();
        int living = (int) people.stream().filter(Person::alive).count();
        List<Person> ready = new ArrayList<>();
        for (Person person : people) ready.add(inferSocialState && person.alive() ? withReadiness(person,
                readiness(state.config(), person, observed.get(person.id()), people, plans, habitat, living, tick)) : person);
        people = ready;
        long nextPlan = state.nextPlanId();
        Set<String> committed = new HashSet<>();
        plans.forEach(plan -> { committed.add(plan.ovaId()); committed.add(plan.spermId()); });
        int slots = Math.min(MAX_PENDING - plans.size(), Math.min(MAX_PEOPLE - people.size() - plans.size(),
                habitat.shelterCapacity() - living - plans.size()));
        int spareFood = habitat.foodItems() - living * 2 - plans.size() * BIRTH_FOOD_COST;
        for (Person ova : people) {
            if (!allowInitiatives) break;
            if (slots <= 0 || spareFood < BIRTH_FOOD_COST || committed.contains(ova.id())
                    || ova.readiness() != Readiness.READY) continue;
            for (Person sperm : people) {
                if (sperm.readiness() != Readiness.READY || committed.contains(sperm.id())
                        || !compatible(ova, sperm) || closeKin(people, ova, sperm)
                        || acquaintance(bonds, ova.id(), sperm.id()) < 3
                        || observed.get(ova.id()).distanceSquared(observed.get(sperm.id())) > 36) continue;
                long due = tick + (long) state.config().gestationMonths() * state.config().ticksPerMonth();
                plans.add(new Plan(nextPlan++, ova.id(), sperm.id(), tick, due));
                committed.add(ova.id()); committed.add(sperm.id()); slots--; spareFood -= BIRTH_FOOD_COST;
                break;
            }
        }
        people = people.stream().map(person -> inferSocialState && committed.contains(person.id())
                ? withReadiness(person, Readiness.PLANNING) : person).toList();
        return new State(state.seed(), state.config(), state.startedAtTick(), tick, nextPlan,
                state.nextEventId(), people, bonds, plans);
    }

    /** Requests are advisory: root must re-check/debit the physical barrel and commit the child atomically. */
    public static List<Birth> dueBirths(State state, long tick, List<Observation> observations, Habitat habitat) {
        Map<String, Observation> observed = observations(state, observations);
        if (tick < state.lastTick()) throw new IllegalArgumentException("Birth clock reversal");
        int living = (int) state.people().stream().filter(Person::alive).count();
        int capacity = Math.min(MAX_PEOPLE - state.people().size(), habitat.shelterCapacity() - living);
        int food = habitat.foodItems() - living * 2;
        List<Birth> result = new ArrayList<>();
        for (Plan plan : state.plans()) {
            if (plan.dueTick() > tick || capacity <= 0 || food < BIRTH_FOOD_COST || !habitat.waterAvailable()) continue;
            Person ova = state.person(plan.ovaId()), sperm = state.person(plan.spermId());
            if (!canContinue(ova, observed.get(ova.id())) || !canContinue(sperm, observed.get(sperm.id()))
                    || observed.get(ova.id()).distanceSquared(observed.get(sperm.id())) > 36) continue;
            result.add(new Birth(plan.id(), plan.ovaId(), plan.spermId(), BIRTH_FOOD_COST));
            food -= BIRTH_FOOD_COST; capacity--;
        }
        return List.copyOf(result);
    }

    /** Must be included in the same durable state as the real food debit and empty physical newborn. */
    public static State completeBirth(State state, Birth birth, String childId, long tick) {
        id(childId); time(tick);
        Plan plan = state.plans().stream().filter(value -> value.id() == birth.planId()).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Birth already completed or cancelled"));
        if (tick != state.lastTick() || tick < plan.dueTick() || state.people().size() >= MAX_PEOPLE
                || state.people().stream().anyMatch(person -> person.id().equals(childId))
                || !birth.ovaId().equals(plan.ovaId()) || !birth.spermId().equals(plan.spermId()))
            throw new IllegalArgumentException("Invalid physical birth commit");
        Person ova = state.person(plan.ovaId()), sperm = state.person(plan.spermId());
        if (!ova.alive() || !sperm.alive() || ova.stress() > 0.4 || sperm.stress() > 0.4)
            throw new IllegalArgumentException("Family agreement withdrawn before birth");
        Genotype genotype = GeneticsEngine.inherit(ova.biology().genotype(), sperm.biology().genotype(),
                state.seed() ^ (plan.id() * 0x6a09e667f3bcc909L));
        boolean female = genotype.xLinkedMarker().chromosomes() == Genotype.Chromosomes.XX;
        BiologicalProfile biology = new BiologicalProfile(0, female ? BiologicalProfile.SexDevelopment.FEMALE
                : BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(female, !female, female),
                BiologicalProfile.SexualOrientation.UNSPECIFIED, ReproductiveHealth.unaffected(), genotype);
        List<String> parents = List.of(ova.id(), sperm.id());
        List<Person> people = new ArrayList<>();
        for (Person person : state.people()) {
            if (parents.contains(person.id())) {
                person = copy(person, person.biology(), true, -1, person.stress(), Readiness.DEPENDENT_CHILD,
                        tick, person.caregivers(), person.memory(), person.relationships(), person.experiences());
                person = experience(person, tick, ExperienceKind.BIRTH, childId, person.stress());
            }
            people.add(person);
        }
        people.add(new Person(childId, biology, parents, parents, tick, -1, true, -1, 0,
                Readiness.CHILD, PersonalMemory.empty(numericId(childId)), RelationshipGraph.empty(), List.of()));
        return new State(state.seed(), state.config(), state.startedAtTick(), state.lastTick(), state.nextPlanId(),
                state.nextEventId(), people, state.bonds(), state.plans().stream().filter(value -> value.id() != plan.id()).toList());
    }

    /** Local direct witnesses only. Damage does not make unrelated distant residents omniscient. */
    public static State observeThreat(State state, String victimId, List<String> witnessIds, long tick, boolean lethal) {
        return observeThreat(state, victimId, witnessIds, tick, lethal, SocialMode.BASELINE);
    }

    /** In AGENT, factual witness memories are recorded separately after native visibility checks. */
    public static State observeThreat(State state, String victimId, List<String> witnessIds, long tick, boolean lethal,
                                      SocialMode mode) {
        Objects.requireNonNull(mode);
        state.person(victimId); time(tick);
        if (tick < state.lastTick()) throw new IllegalArgumentException("Threat clock reversal");
        Set<String> witnesses = new HashSet<>(witnessIds);
        for (String witness : witnesses) state.person(witness);
        witnesses.add(victimId);
        List<Person> people = new ArrayList<>();
        for (Person person : state.people()) {
            if (!person.alive()) { people.add(person); continue; }
            if (person.id().equals(victimId) && lethal && person.alive())
                person = copy(person, person.biology(), false, tick, person.stress(), Readiness.DEAD,
                        person.lastFamilyTick(), person.caregivers(), person.memory(), person.relationships(), person.experiences());
            if (mode == SocialMode.BASELINE && witnesses.contains(person.id())) person = experience(person, tick,
                    lethal ? ExperienceKind.DEATH : ExperienceKind.THREAT, victimId, 1);
            people.add(person);
        }
        List<Plan> plans = state.plans().stream().filter(plan -> mode == SocialMode.BASELINE
                ? !witnesses.contains(plan.ovaId()) && !witnesses.contains(plan.spermId())
                : !lethal || !plan.ovaId().equals(victimId) && !plan.spermId().equals(victimId)).toList();
        return new State(state.seed(), state.config(), state.startedAtTick(), state.lastTick(), state.nextPlanId(),
                state.nextEventId(), people, state.bonds(), plans);
    }

    /** Call only after the real shared meal has been debited in the same transaction. */
    public static State recordCare(State state, String caregiverId, String childId, long tick, int foodItems) {
        Person caregiver = state.person(caregiverId), child = state.person(childId);
        if (!caregiver.alive() || !caregiver.biology().isAdult() || !child.alive() || !child.child()
                || !child.caregivers().contains(caregiverId) || foodItems < 1 || foodItems > 64 || tick < state.lastTick())
            throw new IllegalArgumentException("Invalid physical caregiving meal");
        PersonalMemory.Event event = new PersonalMemory.Event(state.nextEventId(), tick, PersonalMemory.Kind.GIFT,
                numericId(caregiverId), numericId(childId), foodItems, 0, List.of());
        List<Person> people = new ArrayList<>();
        for (Person person : state.people()) {
            if (person.id().equals(caregiverId) || person.id().equals(childId)) {
                RelationshipGraph relationships = person.id().equals(childId)
                        ? person.relationships().apply(numericId(caregiverId), 0.04, 0.08, tick) : person.relationships();
                person = copy(person, person.biology(), person.alive(), person.deathTick(), person.stress(), person.readiness(),
                        person.lastFamilyTick(), person.caregivers(), person.memory().observe(event), relationships, person.experiences());
            }
            people.add(person);
        }
        return new State(state.seed(), state.config(), state.startedAtTick(), state.lastTick(), state.nextPlanId(),
                state.nextEventId() + 1, people, state.bonds(), state.plans());
    }

    /**
     * Record only a locally heard request accepted for physical delivery. An atomic WAL
     * after-state may include this alongside task assignment; this grants no food or trust.
     */
    public static State recordAdultAidRequest(State state, String helperId, String requesterId, long tick) {
        return recordAdultAidEvent(state, helperId, requesterId, tick, PersonalMemory.Kind.REQUEST);
    }

    /**
     * The same WAL after-state must debit exactly one real carried meal and relieve the
     * recipient's hunger. GIFT records the voluntary delivery service from communal stock,
     * not private ownership transfer. Only the participants learn this event.
     */
    public static State recordAdultAid(State state, String helperId, String recipientId, long tick, int foodItems) {
        if (foodItems != 1) throw new IllegalArgumentException("Adult aid delivers exactly one real meal");
        return recordAdultAidEvent(state, helperId, recipientId, tick, PersonalMemory.Kind.GIFT);
    }

    private static State recordAdultAidEvent(State state, String helperId, String recipientId,
                                              long tick, PersonalMemory.Kind kind) {
        Objects.requireNonNull(state); time(tick);
        Person helper = state.person(helperId), recipient = state.person(recipientId);
        if (helperId.equals(recipientId) || !helper.alive() || helper.child() || !recipient.alive()
                || recipient.child() || tick < state.lastTick() || state.nextEventId() >= MAX_TICK)
            throw new IllegalArgumentException("Invalid physical adult aid participants or time");
        for (Person participant : List.of(helper, recipient)) {
            if (participant.memory().entries().stream().anyMatch(entry -> entry.event().tick() > tick))
                throw new IllegalArgumentException("Adult aid predates participant memory");
        }
        PersonalMemory.Event event = new PersonalMemory.Event(state.nextEventId(), tick, kind,
                numericId(kind == PersonalMemory.Kind.REQUEST ? recipientId : helperId),
                numericId(kind == PersonalMemory.Kind.REQUEST ? helperId : recipientId), 1, 0, List.of());
        List<Person> people = new ArrayList<>();
        for (Person person : state.people()) {
            if (person.id().equals(helperId) || person.id().equals(recipientId)) {
                RelationshipGraph relationships = kind == PersonalMemory.Kind.GIFT && person.id().equals(recipientId)
                        ? person.relationships().apply(numericId(helperId), 0.04, 0.08, tick) : person.relationships();
                person = copy(person, person.biology(), person.alive(), person.deathTick(), person.stress(), person.readiness(),
                        person.lastFamilyTick(), person.caregivers(), person.memory().observe(event), relationships, person.experiences());
            }
            people.add(person);
        }
        return new State(state.seed(), state.config(), state.startedAtTick(), state.lastTick(), state.nextPlanId(),
                state.nextEventId() + 1, people, state.bonds(), state.plans());
    }

    public static boolean closeKin(State state, String first, String second) {
        return closeKin(state.people(), state.person(first), state.person(second));
    }

    private static Readiness readiness(Config config, Person person, Observation observed, List<Person> people,
                                       List<Plan> plans, Habitat habitat, int living, long tick) {
        if (!person.alive()) return Readiness.DEAD;
        if (person.child()) return Readiness.CHILD;
        if (person.biology().ageMonths() + config.gestationMonths() >= config.ageLimitMonths()) return Readiness.AGE_LIMIT;
        if (observed.health() < 75) return Readiness.HEALTH;
        // Individual reserves reflect current lived relationships, not sex, ancestry or appearance.
        double confidence = Math.min(10, person.relationships().relationships().values().stream()
                .mapToDouble(value -> Math.max(0, value.trust())).sum() * 5);
        if (observed.hunger() > 55 + confidence || observed.thirst() > 55 + confidence || observed.fatigue() > 70)
            return Readiness.NEEDS;
        if (person.stress() > 0.25) return Readiness.DISTRESS;
        if (people.size() + plans.size() >= MAX_PEOPLE) return Readiness.CAPACITY;
        if (habitat.foodItems() < living * 2 + BIRTH_FOOD_COST) return Readiness.FOOD_RESERVE;
        if (!habitat.waterAvailable()) return Readiness.WATER;
        if (habitat.shelterCapacity() <= living + plans.size()) return Readiness.SHELTER;
        if (plans.stream().anyMatch(plan -> plan.ovaId().equals(person.id()) || plan.spermId().equals(person.id())))
            return Readiness.PLANNING;
        if (people.stream().anyMatch(child -> child.alive() && child.child() && child.caregivers().contains(person.id())))
            return Readiness.DEPENDENT_CHILD;
        if (person.lastFamilyTick() >= 0 && tick - person.lastFamilyTick() < (long) config.cooldownMonths() * config.ticksPerMonth())
            return Readiness.COOLDOWN;
        return Readiness.READY;
    }

    private static boolean canContinue(Person person, Observation observed) {
        return person.alive() && person.biology().isAdult() && observed.health() >= 50
                && observed.hunger() < 85 && observed.thirst() < 85 && person.stress() <= 0.4;
    }

    private static List<Person> adoptOrphans(List<Person> people, Map<String, Observation> observations, Habitat habitat, long tick) {
        if (!habitat.waterAvailable() || habitat.foodItems() < people.stream().filter(Person::alive).count() * 2) return people;
        List<Person> result = new ArrayList<>(people);
        for (int i = 0; i < result.size(); i++) {
            Person child = result.get(i);
            if (!child.alive() || !child.child() || child.caregivers().stream().anyMatch(id -> find(people, id).alive())) continue;
            for (Person caregiver : result) {
                Observation observed = observations.get(caregiver.id());
                if (!canContinue(caregiver, observed) || caregiver.stress() > 0.25 || observed.hunger() > 55
                        || observed.thirst() > 55 || observed.fatigue() > 70
                        || observed.distanceSquared(observations.get(child.id())) > 36
                        || result.stream().anyMatch(other -> other.alive() && other.child()
                        && other.caregivers().contains(caregiver.id()))) continue;
                FamilyFormation.Participant participant = new FamilyFormation.Participant(numericId(caregiver.id()), caregiver.biology(), AGREEMENT);
                if (!FamilyFormation.adoption(List.of(participant)).eligible()) continue;
                child = copy(child, child.biology(), true, -1, child.stress(), Readiness.CHILD,
                        child.lastFamilyTick(), List.of(caregiver.id()), child.memory(), child.relationships(), child.experiences());
                result.set(i, experience(child, tick, ExperienceKind.ADOPTION, caregiver.id(), child.stress()));
                break;
            }
        }
        return result;
    }

    private static List<Bond> meet(List<Bond> previous, List<Person> people, Map<String, Observation> observations, long tick) {
        Map<String, Bond> bonds = new LinkedHashMap<>();
        for (Bond bond : previous) bonds.put(bond.firstId() + "/" + bond.secondId(), bond);
        for (Person first : people) for (Person second : people) {
            if (!first.alive() || !second.alive() || numericId(first.id()) >= numericId(second.id())
                    || observations.get(first.id()).distanceSquared(observations.get(second.id())) > 36) continue;
            String key = first.id() + "/" + second.id(); Bond before = bonds.get(key);
            if (before != null && tick - before.lastTick() < 200) continue;
            bonds.put(key, new Bond(first.id(), second.id(), before == null ? 1 : Math.min(1_000_000, before.meetings() + 1), tick));
        }
        return List.copyOf(bonds.values());
    }

    private static int acquaintance(List<Bond> bonds, String first, String second) {
        return bonds.stream().filter(bond -> bond.firstId().equals(first) && bond.secondId().equals(second)
                || bond.firstId().equals(second) && bond.secondId().equals(first)).mapToInt(Bond::meetings).findFirst().orElse(0);
    }

    private static boolean compatible(Person ova, Person sperm) {
        if (ova.id().equals(sperm.id()) || !ova.alive() || !sperm.alive()
                || ova.biology().genotype().xLinkedMarker().chromosomes() != Genotype.Chromosomes.XX
                || sperm.biology().genotype().xLinkedMarker().chromosomes() != Genotype.Chromosomes.XY) return false;
        var first = new FamilyFormation.Participant(numericId(ova.id()), ova.biology(), AGREEMENT);
        var second = new FamilyFormation.Participant(numericId(sperm.id()), sperm.biology(), AGREEMENT);
        return FamilyFormation.biological(List.of(first, second), first, second, first).eligible();
    }

    private static boolean closeKin(List<Person> people, Person first, Person second) {
        if (first.id().equals(second.id())) return true;
        Set<String> firstFamily = ancestry(people, first), secondFamily = ancestry(people, second);
        return firstFamily.contains(second.id()) || secondFamily.contains(first.id())
                || firstFamily.stream().anyMatch(secondFamily::contains);
    }

    private static Set<String> ancestry(List<Person> people, Person person) {
        Set<String> ancestors = new HashSet<>(person.parents());
        // The family boundary also protects adoptive parent/child and sibling relationships.
        ancestors.addAll(person.caregivers());
        for (String parent : List.copyOf(ancestors)) {
            ancestors.addAll(find(people, parent).parents());
            ancestors.addAll(find(people, parent).caregivers());
        }
        return ancestors;
    }

    private static boolean related(Person first, Person second) {
        return first.parents().contains(second.id()) || second.parents().contains(first.id())
                || first.caregivers().contains(second.id()) || second.caregivers().contains(first.id())
                || first.parents().stream().anyMatch(second.parents()::contains);
    }

    private static Map<String, Observation> observations(State state, List<Observation> observations) {
        Map<String, Observation> result = new HashMap<>();
        for (Observation observation : observations)
            if (result.putIfAbsent(observation.id(), observation) != null)
                throw new IllegalArgumentException("Duplicate physical observation");
        if (!result.keySet().equals(new HashSet<>(state.people().stream().map(Person::id).toList())))
            throw new IllegalArgumentException("Each registered biography requires its physical observation");
        return result;
    }

    private static Person experience(Person person, long tick, ExperienceKind kind, String subject, double stress) {
        List<Experience> events = new ArrayList<>(person.experiences());
        events.add(new Experience(tick, kind, subject));
        if (events.size() > MAX_EXPERIENCES) events.removeFirst();
        return copy(person, person.biology(), person.alive(), person.deathTick(), stress,
                person.alive() && stress > 0.25 ? Readiness.DISTRESS : person.readiness(), person.lastFamilyTick(),
                person.caregivers(), person.memory(), person.relationships(), events);
    }

    private static Person withReadiness(Person person, Readiness readiness) {
        return copy(person, person.biology(), person.alive(), person.deathTick(), person.stress(), readiness,
                person.lastFamilyTick(), person.caregivers(), person.memory(), person.relationships(), person.experiences());
    }

    private static Person copy(Person before, BiologicalProfile biology, boolean alive, long deathTick,
                               double stress, Readiness readiness, long lastFamilyTick, List<String> caregivers,
                               PersonalMemory memory, RelationshipGraph relationships, List<Experience> experiences) {
        return new Person(before.id(), biology, before.parents(), caregivers, before.bornAtTick(), lastFamilyTick,
                alive, deathTick, stress, readiness, memory, relationships, experiences);
    }

    private static Person find(List<Person> people, String id) {
        return people.stream().filter(person -> person.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown resident " + id));
    }
    private static int numericId(String id) {
        LiveSociety.id(id); return Integer.parseInt(id.substring("resident-".length())) - 1;
    }
    private static void id(String id) {
        if (id == null || !id.startsWith("resident-") || id.length() < 10 || id.length() > 11
                || id.charAt(9) < '1' || id.charAt(9) > '9'
                || id.length() == 11 && (id.charAt(10) < '0' || id.charAt(10) > '9'
                || id.charAt(9) > '3' || id.charAt(9) == '3' && id.charAt(10) > '2'))
            throw new IllegalArgumentException("Invalid live resident identity");
    }
    private static void peopleReferences(List<String> people, int max) {
        if (people.size() > max || new HashSet<>(people).size() != people.size())
            throw new IllegalArgumentException("Invalid family references");
        people.forEach(LiveSociety::id);
    }
    private static void time(long tick) {
        if (tick < 0 || tick > MAX_TICK) throw new IllegalArgumentException("Invalid live time");
    }
    private static void unit(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1) throw new IllegalArgumentException("Invalid live normalized value");
    }
}
