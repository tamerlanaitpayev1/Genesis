package dev.genesis.core.social;

import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.power.AutonomySystem;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Complete immutable state of the small social laboratory, separate from the Minecraft world. */
public record SocialState(
        int schemaVersion, long seed, long tick, long randomState,
        long nextEventId, long nextInteractionId, Condition condition, boolean memoryEnabled,
        List<Resident> residents, List<Patch> patches, Ledger ledger, Metrics metrics,
        List<PersonalMemory.Event> events, LifecycleState lifecycle, SettlementDynamics dynamics,
        ForagingPolicy foragingPolicy) {

    public static final int SCHEMA_VERSION = 7;
    public static final int WIDTH = 16;
    public static final int HEIGHT = 16;
    public static final int MAX_RESIDENTS = 32;
    public static final int MAX_PATCHES = 32;
    public static final int MAX_EVENTS = 256;
    public static final int CARRY_LIMIT = 16;

    /** Existing callers retain the historical, non-aging laboratory until explicitly enabled. */
    public SocialState(int schemaVersion, long seed, long tick, long randomState,
                       long nextEventId, long nextInteractionId, Condition condition, boolean memoryEnabled,
                       List<Resident> residents, List<Patch> patches, Ledger ledger, Metrics metrics,
                       List<PersonalMemory.Event> events) {
        this(schemaVersion, seed, tick, randomState, nextEventId, nextInteractionId, condition, memoryEnabled,
                residents, patches, ledger, metrics, events, LifecycleState.disabled(), SettlementDynamics.disabled());
    }

    /** Legacy lifecycle callers keep finite-resource behavior until renewal is explicitly configured. */
    public SocialState(int schemaVersion, long seed, long tick, long randomState,
                       long nextEventId, long nextInteractionId, Condition condition, boolean memoryEnabled,
                       List<Resident> residents, List<Patch> patches, Ledger ledger, Metrics metrics,
                       List<PersonalMemory.Event> events, LifecycleState lifecycle) {
        this(schemaVersion, seed, tick, randomState, nextEventId, nextInteractionId, condition, memoryEnabled,
                residents, patches, ledger, metrics, events, lifecycle, SettlementDynamics.disabled());
    }

    /** Existing construction sites retain the historical resource-selection policy. */
    public SocialState(int schemaVersion, long seed, long tick, long randomState,
                       long nextEventId, long nextInteractionId, Condition condition, boolean memoryEnabled,
                       List<Resident> residents, List<Patch> patches, Ledger ledger, Metrics metrics,
                       List<PersonalMemory.Event> events, LifecycleState lifecycle, SettlementDynamics dynamics) {
        this(schemaVersion, seed, tick, randomState, nextEventId, nextInteractionId, condition, memoryEnabled,
                residents, patches, ledger, metrics, events, lifecycle, dynamics, ForagingPolicy.LEGACY_WANTED_ONLY);
    }

    public SocialState {
        if (schemaVersion != SCHEMA_VERSION || tick < 0 || tick > 1_000_000_000_000L
                || nextEventId < 1 || nextEventId > 1_000_000_000_000L
                || nextInteractionId < 1 || nextInteractionId > 1_000_000_000_000L)
            throw new IllegalArgumentException("Invalid social state header");
        Objects.requireNonNull(condition, "condition");
        residents = List.copyOf(residents);
        patches = List.copyOf(patches);
        events = List.copyOf(events);
        Objects.requireNonNull(ledger, "ledger");
        Objects.requireNonNull(metrics, "metrics");
        Objects.requireNonNull(lifecycle, "lifecycle");
        Objects.requireNonNull(dynamics, "dynamics");
        Objects.requireNonNull(foragingPolicy, "foragingPolicy");
        if (residents.isEmpty() || residents.size() > MAX_RESIDENTS
                || patches.isEmpty() || patches.size() > MAX_PATCHES || events.size() > MAX_EVENTS)
            throw new IllegalArgumentException("Social state exceeds bounded population/history");
        Set<Integer> patchIds = new HashSet<>();
        for (Patch patch : patches) {
            if (!patchIds.add(patch.id())) throw new IllegalArgumentException("Duplicate patch");
        }
        long food = 0, water = 0;
        Map<Long, PersonalMemory.Event> identities = new HashMap<>();
        Set<Long> decisions = new HashSet<>();
        for (int i = 0; i < residents.size(); i++) {
            Resident resident = residents.get(i);
            if (resident.id() != i) throw new IllegalArgumentException("Resident IDs must be ordered and contiguous");
            if (resident.nextSocialTick() > tick + 100)
                throw new IllegalArgumentException("Social cooldown outside bounds");
            validateAutonomy(resident, residents.size(), tick, nextInteractionId);
            validateTrace(resident, residents.size(), patchIds, tick, nextInteractionId);
            if (resident.lastDecision().choice() != AutonomySystem.Choice.NONE
                    && !decisions.add(resident.lastDecision().proposalId()))
                throw new IllegalArgumentException("One proposal cannot have multiple recipient decisions");
            food += resident.inventory().food();
            water += resident.inventory().water();
            validateCognition(resident, residents.size(), tick, nextEventId, identities);
            if (!memoryEnabled && (!resident.memory().equals(PersonalMemory.empty(i))
                    || !resident.knowledge().equals(KnowledgeBase.empty())
                    || !resident.relationships().equals(RelationshipGraph.empty())
                    || !resident.beliefs().equals(BeliefSystem.empty())
                    || !resident.reflection().equals(ReflectionSystem.empty())))
                throw new IllegalArgumentException("Memory-disabled run contains social cognition");
            for (KnownPatch known : resident.knownPatches()) {
                Patch actual = patches.stream().filter(patch -> patch.id() == known.patchId()).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Unknown patch reference"));
                if (actual.resource() != known.resource() || !actual.position().equals(known.position())
                        || known.observedAt() > tick)
                    throw new IllegalArgumentException("Invalid personal patch knowledge");
            }
            for (CareObservation observation : resident.careObservations()) {
                if (observation.dependentId() >= residents.size() || observation.dependentId() == resident.id()
                        || observation.observedAt() > tick)
                    throw new IllegalArgumentException("Invalid personal care observation reference/time");
            }
        }
        long remainingFood = patches.stream().filter(patch -> patch.resource() == Resource.FOOD)
                .mapToLong(Patch::remaining).sum();
        long remainingWater = patches.stream().filter(patch -> patch.resource() == Resource.WATER)
                .mapToLong(Patch::remaining).sum();
        if (ledger.initialFood() + dynamics.foodGenerated() - dynamics.foodLost() != remainingFood + food + ledger.foodConsumed()
                || ledger.initialWater() + dynamics.waterGenerated() - dynamics.waterLost() != remainingWater + water + ledger.waterConsumed()
                || ledger.foodHarvested() != food + ledger.foodConsumed()
                || ledger.waterHarvested() != water + ledger.waterConsumed())
            throw new IllegalArgumentException("Social resource conservation violated");
        long previous = 0;
        for (PersonalMemory.Event event : events) {
            if (event.id() <= previous)
                throw new IllegalArgumentException("Invalid event history");
            validateEvent(event, residents.size(), tick, nextEventId, identities);
            previous = event.id();
        }
        long retainedPressureEvents = identities.values().stream()
                .filter(event -> event.kind() == PersonalMemory.Kind.PRESSURED_TRANSFER).count();
        long retainedPressureDecisions = residents.stream()
                .filter(resident -> resident.lastDecision().choice() == AutonomySystem.Choice.PRESSURED_COMPLIANCE).count();
        if (retainedPressureEvents > metrics.pressuredTransfers()
                || retainedPressureDecisions > metrics.pressuredTransfers())
            throw new IllegalArgumentException("Retained pressured transfers exceed cumulative counter");
        if (metrics.consumptions() != ledger.foodConsumed() + ledger.waterConsumed()
                || metrics.gathers() > ledger.foodHarvested() + ledger.waterHarvested()
                || 2 * metrics.gathers() < ledger.foodHarvested() + ledger.waterHarvested()
                || nextInteractionId - 1 != metrics.trades() + metrics.gifts() + metrics.pressuredTransfers()
                + metrics.refusals() + metrics.invalidActions()
                || nextEventId - 1 != metrics.gathers() + metrics.consumptions() + metrics.requests()
                + metrics.trades() + metrics.gifts() + metrics.pressuredTransfers() + metrics.refusals())
            throw new IllegalArgumentException("Social event counters disagree");
        lifecycle.validate(residents, tick);
        dynamics.validate(residents, patches, lifecycle, tick);
    }

    public enum Condition { ABUNDANT, SCARCE }
    public enum Resource { FOOD, WATER }
    public enum ForagingPolicy { LEGACY_WANTED_ONLY, KNOWN_RESERVE_V1 }

    public record Position(int x, int z) {
        public Position {
            if (x < 0 || z < 0 || x >= WIDTH || z >= HEIGHT)
                throw new IllegalArgumentException("Position outside social world");
        }
        public int distance(Position other) { return Math.abs(x - other.x) + Math.abs(z - other.z); }
    }

    public record Inventory(int food, int water) {
        public static final Inventory EMPTY = new Inventory(0, 0);
        public Inventory {
            if (food < 0 || water < 0 || food > 1_000_000 || water > 1_000_000)
                throw new IllegalArgumentException("Invalid inventory");
        }
        public int total() { return food + water; }
        public int quantity(Resource resource) { return resource == Resource.FOOD ? food : water; }
        public boolean contains(Inventory other) { return food >= other.food && water >= other.water; }
        public Inventory plus(Inventory other) { return new Inventory(food + other.food, water + other.water); }
        public Inventory minus(Inventory other) {
            if (!contains(other)) throw new IllegalArgumentException("Insufficient inventory");
            return new Inventory(food - other.food, water - other.water);
        }
        public static Inventory of(Resource resource, int amount) {
            return resource == Resource.FOOD ? new Inventory(amount, 0) : new Inventory(0, amount);
        }
    }

    public record Resident(
            int id, Position position, double hunger, double thirst, double fatigue, double health,
            Inventory inventory, PersonalMemory memory, KnowledgeBase knowledge,
            RelationshipGraph relationships, BeliefSystem beliefs, ReflectionSystem reflection,
            List<KnownPatch> knownPatches, long nextSocialTick, String lastAction,
            BiologicalProfile biology, AutonomySystem.Context autonomy, AutonomySystem.Decision lastDecision,
            DecisionTrace decisionTrace, List<CareObservation> careObservations) {
        /** Prior snapshots and callers do not establish an unrecorded encounter with a dependent. */
        public Resident(int id, Position position, double hunger, double thirst, double fatigue, double health,
                        Inventory inventory, PersonalMemory memory, KnowledgeBase knowledge,
                        RelationshipGraph relationships, BeliefSystem beliefs, ReflectionSystem reflection,
                        List<KnownPatch> knownPatches, long nextSocialTick, String lastAction,
                        BiologicalProfile biology, AutonomySystem.Context autonomy, AutonomySystem.Decision lastDecision,
                        DecisionTrace decisionTrace) {
            this(id, position, hunger, thirst, fatigue, health, inventory, memory, knowledge, relationships,
                    beliefs, reflection, knownPatches, nextSocialTick, lastAction, biology, autonomy,
                    lastDecision, decisionTrace, List.of());
        }
        /** Existing construction sites have no historical choice evidence to invent. */
        public Resident(int id, Position position, double hunger, double thirst, double fatigue, double health,
                        Inventory inventory, PersonalMemory memory, KnowledgeBase knowledge,
                        RelationshipGraph relationships, BeliefSystem beliefs, ReflectionSystem reflection,
                        List<KnownPatch> knownPatches, long nextSocialTick, String lastAction,
                        BiologicalProfile biology, AutonomySystem.Context autonomy, AutonomySystem.Decision lastDecision) {
            this(id, position, hunger, thirst, fatigue, health, inventory, memory, knowledge, relationships,
                    beliefs, reflection, knownPatches, nextSocialTick, lastAction, biology, autonomy,
                    lastDecision, DecisionTrace.empty());
        }
        /** Source compatibility; absent biographical data must not imply a known adult age. */
        public Resident(int id, Position position, double hunger, double thirst, double fatigue, double health,
                        Inventory inventory, PersonalMemory memory, KnowledgeBase knowledge,
                        RelationshipGraph relationships, BeliefSystem beliefs, ReflectionSystem reflection,
                        List<KnownPatch> knownPatches, long nextSocialTick, String lastAction) {
            this(id, position, hunger, thirst, fatigue, health, inventory, memory, knowledge, relationships,
                    beliefs, reflection, knownPatches, nextSocialTick, lastAction,
                    BiologicalProfile.unspecified(), AutonomySystem.Context.neutral(), AutonomySystem.Decision.none());
        }

        public Resident {
            if (id < 0 || id >= MAX_RESIDENTS || nextSocialTick < 0)
                throw new IllegalArgumentException("Invalid resident ID/cooldown");
            unit(hunger); unit(thirst); unit(fatigue); unit(health);
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(inventory, "inventory");
            Objects.requireNonNull(memory, "memory");
            Objects.requireNonNull(knowledge, "knowledge");
            Objects.requireNonNull(relationships, "relationships");
            Objects.requireNonNull(beliefs, "beliefs");
            Objects.requireNonNull(reflection, "reflection");
            Objects.requireNonNull(lastAction, "lastAction");
            Objects.requireNonNull(biology, "biology");
            Objects.requireNonNull(autonomy, "autonomy");
            Objects.requireNonNull(lastDecision, "lastDecision");
            Objects.requireNonNull(decisionTrace, "decisionTrace");
            knownPatches = List.copyOf(knownPatches);
            careObservations = List.copyOf(careObservations);
            if (inventory.total() > CARRY_LIMIT || memory.ownerId() != id
                    || knownPatches.size() > MAX_PATCHES || lastAction.length() > 80
                    || knownPatches.stream().map(KnownPatch::patchId).distinct().count() != knownPatches.size()
                    || careObservations.size() > MAX_RESIDENTS
                    || careObservations.stream().map(CareObservation::dependentId).distinct().count() != careObservations.size())
                throw new IllegalArgumentException("Invalid resident state");
        }
        public boolean alive() { return health > 0; }
    }

    public record Patch(int id, Resource resource, Position position, int remaining) {
        public Patch {
            if (id < 0 || id >= MAX_PATCHES || remaining < 0 || remaining > 1_000_000)
                throw new IllegalArgumentException("Invalid patch");
            Objects.requireNonNull(resource, "resource");
            Objects.requireNonNull(position, "position");
        }
    }

    /** A last sighting, not a live reference into the world's resource map. */
    public record KnownPatch(int patchId, Resource resource, Position position, int lastAmount, long observedAt) {
        public KnownPatch {
            if (patchId < 0 || patchId >= MAX_PATCHES || lastAmount < 0 || lastAmount > 1_000_000 || observedAt < 0)
                throw new IllegalArgumentException("Invalid patch sighting");
            Objects.requireNonNull(resource, "resource");
            Objects.requireNonNull(position, "position");
        }
    }

    /** Direct, personal contact evidence. Values may be stale and never refer to mutable world fields. */
    public record CareObservation(int dependentId, Position position, Position observerPosition,
                                  double hunger, double thirst, Inventory inventory,
                                  boolean alive, boolean dependent, long observedAt) {
        public CareObservation {
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(observerPosition, "observerPosition");
            Objects.requireNonNull(inventory, "inventory");
            unit(hunger); unit(thirst);
            if (dependentId < 0 || dependentId >= MAX_RESIDENTS || observedAt < 0
                    || observedAt > 1_000_000_000_000L || inventory.total() > CARRY_LIMIT
                    || position.distance(observerPosition) > SocialSimulation.INTERACTION_RADIUS)
                throw new IllegalArgumentException("Invalid direct care observation");
        }
    }

    public record Ledger(
            long initialFood, long initialWater, long foodHarvested, long waterHarvested,
            long foodConsumed, long waterConsumed) {
        public Ledger {
            if (initialFood < 0 || initialWater < 0 || foodHarvested < 0 || waterHarvested < 0
                    || foodConsumed < 0 || waterConsumed < 0
                    || initialFood > 32_000_000 || initialWater > 32_000_000
                    || foodHarvested > 1_000_000_000_000L || waterHarvested > 1_000_000_000_000L
                    || foodConsumed > foodHarvested || waterConsumed > waterHarvested)
                throw new IllegalArgumentException("Invalid resource ledger");
        }
    }

    public record Metrics(
            long moves, long gathers, long consumptions, long requests, long offers,
            long trades, long gifts, long refusals, long invalidActions, long pressuredTransfers) {
        public Metrics(long moves, long gathers, long consumptions, long requests, long offers,
                       long trades, long gifts, long refusals, long invalidActions) {
            this(moves, gathers, consumptions, requests, offers, trades, gifts, refusals, invalidActions, 0);
        }

        public Metrics {
            if (moves < 0 || gathers < 0 || consumptions < 0 || requests < 0 || offers < 0
                    || trades < 0 || gifts < 0 || refusals < 0 || invalidActions < 0 || pressuredTransfers < 0)
                throw new IllegalArgumentException("Negative social counter");
            if (moves > 1_000_000_000_000L || gathers > 1_000_000_000_000L
                    || consumptions > 1_000_000_000_000L || requests > 1_000_000_000_000L
                    || offers > 1_000_000_000_000L || trades > 1_000_000_000_000L
                    || gifts > 1_000_000_000_000L || refusals > 1_000_000_000_000L
                    || invalidActions > 1_000_000_000_000L || pressuredTransfers > 1_000_000_000_000L)
                throw new IllegalArgumentException("Social counter exceeds bounds");
        }
    }

    private static void validateTrace(Resident resident, int population, Set<Integer> patches,
                                      long tick, long nextInteractionId) {
        for (DecisionTrace.Entry entry : resident.decisionTrace().entries()) {
            if (entry.tick() > tick || entry.targetResidentId() >= population
                    || entry.targetResidentId() == resident.id()
                    || entry.targetPatchId() >= 0 && !patches.contains(entry.targetPatchId())
                    || entry.proposalId() >= nextInteractionId
                    || entry.context().knownPatchCount() > resident.knownPatches().size()
                    || entry.targetPatchId() >= 0 && resident.knownPatches().stream()
                        .noneMatch(known -> known.patchId() == entry.targetPatchId()))
                throw new IllegalArgumentException("Invalid decision trace reference/time");
            validateContextSource(entry.context().autonomy(), resident.id(), population);
            for (CareObservation observation : entry.context().careEvidence()) {
                if (observation.dependentId() >= population || observation.dependentId() == resident.id())
                    throw new IllegalArgumentException("Invalid decision care evidence reference");
            }
            var response = DecisionTrace.responseChoice(entry.action());
            var latest = resident.lastDecision();
            // Migration starts with an empty trace and the bounded tail may have evicted
            // this response. Compare only overlapping evidence, never today's intervention.
            if (response != AutonomySystem.Choice.NONE && entry.proposalId() == latest.proposalId()
                    && (response != latest.choice() || !entry.reason().name().equals(latest.reason().name())
                    || entry.targetResidentId() != latest.counterpartId() || entry.tick() != latest.tick()
                    || !entry.context().autonomy().equals(latest.contextAtDecision())))
                throw new IllegalArgumentException("Recorded response disagrees with its saved appraisal");
        }
    }

    private static void validateAutonomy(Resident resident, int population, long tick, long nextInteractionId) {
        validateContextSource(resident.autonomy(), resident.id(), population);
        var decision = resident.lastDecision();
        validateContextSource(decision.contextAtDecision(), resident.id(), population);
        if (decision.choice() != AutonomySystem.Choice.NONE
                && (decision.counterpartId() >= population || decision.counterpartId() == resident.id()
                || decision.tick() > tick || decision.proposalId() >= nextInteractionId))
            throw new IllegalArgumentException("Invalid saved economic decision reference/time");
    }

    private static void validateContextSource(AutonomySystem.Context context, int owner, int population) {
        if (context.sourceId() >= population || context.sourceId() == owner)
            throw new IllegalArgumentException("Invalid autonomy source");
    }

    private static void validateCognition(Resident resident, int population, long tick, long nextEventId,
                                          Map<Long, PersonalMemory.Event> identities) {
        PersonalMemory memory = resident.memory();
        ReflectionSystem reflection = resident.reflection();
        if (memory.lastDirectEventId() >= nextEventId || memory.nextSequence() > 1_000_000_000_000L
                || reflection.lastSequence() >= memory.nextSequence()
                || reflection.lastVerifiedEventId() > memory.lastDirectEventId())
            throw new IllegalArgumentException("Invalid cognition cursors");
        for (PersonalMemory.Entry entry : memory.entries()) {
            if (entry.source() >= population || entry.observedAt() > tick)
                throw new IllegalArgumentException("Unknown memory source or future observation");
            validateEvent(entry.event(), population, tick, nextEventId, identities);
        }
        for (KnowledgeBase.Claim claim : resident.knowledge().claims()) {
            if (claim.source() >= population || claim.learnedAt() > tick
                    || (claim.verified() && (claim.source() != resident.id() || !claim.event().visibleTo(resident.id())))
                    || (!claim.verified() && claim.source() == resident.id()))
                throw new IllegalArgumentException("Invalid personal knowledge provenance");
            validateEvent(claim.event(), population, tick, nextEventId, identities);
        }
        resident.relationships().relationships().forEach((other, relationship) -> {
            if (other >= population || other == resident.id() || relationship.updatedAt() > tick)
                throw new IllegalArgumentException("Invalid relationship reference/time");
        });
        resident.beliefs().beliefs().values().forEach(estimate -> {
            if (estimate.updatedAt() > tick) throw new IllegalArgumentException("Future belief");
        });
    }

    private static void validateEvent(PersonalMemory.Event event, int population, long tick, long nextEventId,
                                      Map<Long, PersonalMemory.Event> identities) {
        if (event.id() < 1 || event.id() >= nextEventId || event.tick() > tick
                || event.actor() >= population || event.target() >= population
                || event.food() > 2 * CARRY_LIMIT || event.water() > 2 * CARRY_LIMIT
                || event.witnesses().stream().anyMatch(id -> id >= population))
            throw new IllegalArgumentException("Invalid personal/world event");
        if (event.kind() == PersonalMemory.Kind.PRESSURED_TRANSFER
                && (event.target() < 0 || event.target() == event.actor() || event.food() + event.water() == 0))
            throw new IllegalArgumentException("Pressured transfer requires counterpart and resources");
        PersonalMemory.Event existing = identities.putIfAbsent(event.id(), event);
        if (existing != null && !existing.equals(event))
            throw new IllegalArgumentException("Conflicting versions of one event");
    }

    private static void unit(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1)
            throw new IllegalArgumentException("Need must be finite and normalized");
    }
}
