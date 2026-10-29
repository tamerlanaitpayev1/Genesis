package dev.genesis.core.social;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;

import dev.genesis.core.social.PersonalMemory.Event;
import dev.genesis.core.social.PersonalMemory.Kind;
import dev.genesis.core.social.SocialInteraction.Outcome;
import dev.genesis.core.social.SocialInteraction.Proposal;
import dev.genesis.core.social.SocialState.*;
import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.FamilyFormation;
import dev.genesis.core.biology.GeneticsEngine;
import dev.genesis.core.biology.Genotype;
import dev.genesis.core.biology.ReproductiveHealth;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.power.AutonomySystem;
import dev.genesis.core.social.power.AutonomySystem.Choice;
import dev.genesis.core.social.power.AutonomySystem.Reason;

/**
 * Deterministic, bounded social laboratory. These transparent decision rules are not a trained
 * model or a claim to human psychology. The observer snapshot is not an agent's observation.
 */
public final class SocialSimulation {
    public static final int VISION_RADIUS = 3;
    public static final int INTERACTION_RADIUS = 1;
    public static final int CARE_RECHECK_TICKS = 16;
    private final long seed;
    private final Condition condition;
    private final boolean memoryEnabled;
    private final ForagingPolicy foragingPolicy;
    private final List<Actor> actors = new ArrayList<>();
    private final List<Patch> patches = new ArrayList<>();
    private final List<Event> events = new ArrayList<>();
    private long tick;
    private long randomState;
    private long nextEventId = 1;
    private long nextInteractionId = 1;
    private long initialFood, initialWater, foodHarvested, waterHarvested, foodConsumed, waterConsumed;
    private long moves, gathers, consumptions, requests, offers, trades, gifts, refusals, invalidActions;
    private long pressuredTransfers;
    private LifecycleState.Config lifecycleConfig = LifecycleState.Config.disabled();
    private long lifecycleStartedAtTick, lifecycleMonth, nextFamilyPlanId = 1;
    private final List<LifecycleState.Plan> familyPlans = new ArrayList<>();
    private final List<LifecycleState.Family> families = new ArrayList<>();
    private final List<LifecycleState.Death> deaths = new ArrayList<>();
    private SettlementDynamics.Config dynamicsConfig = SettlementDynamics.Config.disabled();
    private long dynamicsStartedAtTick, renewalCycles, foodGenerated, waterGenerated, foodLost, waterLost;
    private long nextFamilyCheckTick, familyChecks;
    private final List<SettlementDynamics.Encounter> encounters = new ArrayList<>();
    private final List<SettlementDynamics.Decision> familyDecisions = new ArrayList<>();
    private final List<Long> autonomousPlanIds = new ArrayList<>();

    private SocialSimulation(long seed, Condition condition, boolean memoryEnabled, ForagingPolicy foragingPolicy) {
        this.seed = seed;
        this.condition = Objects.requireNonNull(condition, "condition");
        this.memoryEnabled = memoryEnabled;
        this.foragingPolicy = Objects.requireNonNull(foragingPolicy, "foragingPolicy");
        randomState = seed;
    }

    public static SocialSimulation create(long seed, int population) {
        return create(seed, population, Condition.ABUNDANT, true);
    }

    public static SocialSimulation create(long seed, int population, Condition condition, boolean memoryEnabled) {
        return create(seed, population, condition, memoryEnabled, ForagingPolicy.KNOWN_RESERVE_V1);
    }

    /** Explicit policy selection keeps experiment controls independent of biography and memory settings. */
    public static SocialSimulation create(long seed, int population, Condition condition, boolean memoryEnabled,
                                          ForagingPolicy foragingPolicy) {
        if (population < 1 || population > SocialState.MAX_RESIDENTS)
            throw new IllegalArgumentException("Population must be 1.." + SocialState.MAX_RESIDENTS);
        SocialSimulation simulation = new SocialSimulation(seed, condition, memoryEnabled, foragingPolicy);
        int[][] positions = {{4, 5}, {5, 10}, {10, 4}, {12, 10}, {4, 10}, {6, 4}, {10, 11}, {12, 5}};
        int amount = condition == Condition.ABUNDANT ? 160 : 20;
        for (int i = 0; i < positions.length; i++) {
            Position position = new Position(positions[i][0] + simulation.random(3) - 1,
                    positions[i][1] + simulation.random(3) - 1);
            Resource resource = i < 4 ? Resource.FOOD : Resource.WATER;
            simulation.patches.add(new Patch(i, resource, position, amount));
            if (resource == Resource.FOOD) simulation.initialFood += amount;
            else simulation.initialWater += amount;
        }
        for (int i = 0; i < population; i++) {
            simulation.actors.add(new Actor(new Resident(i,
                    new Position(5 + simulation.random(6), 5 + simulation.random(6)),
                    0.2, 0.2, 0.1, 1.0, Inventory.EMPTY,
                    PersonalMemory.empty(i), KnowledgeBase.empty(), RelationshipGraph.empty(),
                    BeliefSystem.empty(), ReflectionSystem.empty(), List.of(), 0, "UNASSIGNED",
                    BiologicalProfile.seededAdult(seed, i), AutonomySystem.Context.neutral(),
                    AutonomySystem.Decision.none())));
        }
        return simulation;
    }

    public static SocialSimulation restore(SocialState snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        // Reconstructing validates even snapshots delivered by an alternate persistence adapter.
        SocialState checked = new SocialState(snapshot.schemaVersion(), snapshot.seed(), snapshot.tick(),
                snapshot.randomState(), snapshot.nextEventId(), snapshot.nextInteractionId(),
                snapshot.condition(), snapshot.memoryEnabled(), snapshot.residents(), snapshot.patches(),
                snapshot.ledger(), snapshot.metrics(), snapshot.events(), snapshot.lifecycle(), snapshot.dynamics(),
                snapshot.foragingPolicy());
        SocialSimulation simulation = new SocialSimulation(checked.seed(), checked.condition(), checked.memoryEnabled(),
                checked.foragingPolicy());
        simulation.tick = checked.tick();
        simulation.randomState = checked.randomState();
        simulation.nextEventId = checked.nextEventId();
        simulation.nextInteractionId = checked.nextInteractionId();
        checked.residents().forEach(resident -> simulation.actors.add(new Actor(resident)));
        simulation.patches.addAll(checked.patches());
        simulation.events.addAll(checked.events());
        Ledger ledger = checked.ledger();
        simulation.initialFood = ledger.initialFood();
        simulation.initialWater = ledger.initialWater();
        simulation.foodHarvested = ledger.foodHarvested();
        simulation.waterHarvested = ledger.waterHarvested();
        simulation.foodConsumed = ledger.foodConsumed();
        simulation.waterConsumed = ledger.waterConsumed();
        Metrics metrics = checked.metrics();
        simulation.moves = metrics.moves();
        simulation.gathers = metrics.gathers();
        simulation.consumptions = metrics.consumptions();
        simulation.requests = metrics.requests();
        simulation.offers = metrics.offers();
        simulation.trades = metrics.trades();
        simulation.gifts = metrics.gifts();
        simulation.refusals = metrics.refusals();
        simulation.invalidActions = metrics.invalidActions();
        simulation.pressuredTransfers = metrics.pressuredTransfers();
        LifecycleState lifecycle = checked.lifecycle();
        simulation.lifecycleConfig = lifecycle.config();
        simulation.lifecycleStartedAtTick = lifecycle.startedAtTick();
        simulation.lifecycleMonth = lifecycle.month();
        simulation.nextFamilyPlanId = lifecycle.nextPlanId();
        simulation.familyPlans.addAll(lifecycle.plans());
        simulation.families.addAll(lifecycle.families());
        simulation.deaths.addAll(lifecycle.deaths());
        SettlementDynamics dynamics = checked.dynamics();
        simulation.dynamicsConfig = dynamics.config();
        simulation.dynamicsStartedAtTick = dynamics.startedAtTick();
        simulation.renewalCycles = dynamics.renewalCycles();
        simulation.foodGenerated = dynamics.foodGenerated(); simulation.waterGenerated = dynamics.waterGenerated();
        simulation.foodLost = dynamics.foodLost(); simulation.waterLost = dynamics.waterLost();
        simulation.nextFamilyCheckTick = dynamics.nextFamilyCheckTick(); simulation.familyChecks = dynamics.familyChecks();
        simulation.encounters.addAll(dynamics.encounters()); simulation.familyDecisions.addAll(dynamics.decisions());
        simulation.autonomousPlanIds.addAll(dynamics.autonomousPlanIds());
        return simulation;
    }

    public SocialState state() {
        return new SocialState(SocialState.SCHEMA_VERSION, seed, tick, randomState, nextEventId,
                nextInteractionId, condition, memoryEnabled, actors.stream().map(Actor::snapshot).toList(),
                patches, new Ledger(initialFood, initialWater, foodHarvested, waterHarvested,
                foodConsumed, waterConsumed), new Metrics(moves, gathers, consumptions, requests,
                offers, trades, gifts, refusals, invalidActions, pressuredTransfers), events,
                new LifecycleState(lifecycleConfig, lifecycleStartedAtTick, lifecycleMonth, nextFamilyPlanId,
                        familyPlans, families, deaths),
                new SettlementDynamics(dynamicsConfig, dynamicsStartedAtTick, renewalCycles,
                        foodGenerated, waterGenerated, foodLost, waterLost, nextFamilyCheckTick, familyChecks,
                        autonomousPlanIds.size(), encounters, familyDecisions, autonomousPlanIds), foragingPolicy);
    }

    public void advance(int ticks) {
        if (ticks < 0) throw new IllegalArgumentException("Negative tick count");
        for (int i = 0; i < ticks; i++) tick();
    }

    /** Cheap observation for unattended runners; avoids allocating a complete snapshot merely to detect extinction. */
    public boolean hasLivingResidents() {
        return actors.stream().anyMatch(actor -> actor.health > 0);
    }

    /** Bounded immutable observer view; runners can drain new IDs without copying every resident. */
    public List<Event> recentEvents() { return List.copyOf(events); }

    public void tick() {
        tick = Math.addExact(tick, 1);
        renewResources();
        advanceLifecycle();
        // Rotate order to avoid giving resident zero first access to every contested resource.
        int start = (int) (tick % actors.size());
        for (int offset = 0; offset < actors.size(); offset++) {
            Actor actor = actors.get((start + offset) % actors.size());
            if (actor.health <= 0) continue;
            actor.hunger = Math.min(1, actor.hunger + 0.003);
            actor.thirst = Math.min(1, actor.thirst + 0.004);
            if (actor.hunger >= 1 || actor.thirst >= 1) actor.health = Math.max(0, actor.health - 0.004);
            if (actor.health <= 0) { recordDeath(actor, LifecycleState.Cause.NEEDS); continue; }
            observePatches(actor);
            observeDependents(actor);
            reflect(actor);
            act(actor);
        }
        cancelInvalidPendingPlans();
        considerAutonomousFamilies();
    }

    /** Resource inputs and family initiative are explicitly opt-in and never rewrite existing calendar phases. */
    public void configureDynamics(SettlementDynamics.Config config) {
        Objects.requireNonNull(config, "config");
        if (dynamicsConfig.enabled() || !config.enabled()
                || config.autonomousFamilies() && !lifecycleConfig.enabled()
                || patches.stream().anyMatch(patch -> patch.remaining() > config.patchCapacity())
                || tick > SettlementDynamics.MAX_COUNTER - config.familyCheckIntervalTicks())
            throw new IllegalArgumentException("Cannot enable this dynamics configuration on the current world");
        dynamicsConfig = config;
        dynamicsStartedAtTick = tick;
        nextFamilyCheckTick = config.autonomousFamilies() ? tick + config.familyCheckIntervalTicks() : 0;
    }

    private void renewResources() {
        if (!dynamicsConfig.enabled() || (tick - dynamicsStartedAtTick) % dynamicsConfig.renewalIntervalTicks() != 0) return;
        renewalCycles++;
        for (int i = 0; i < patches.size(); i++) {
            Patch patch = patches.get(i);
            boolean food = patch.resource() == Resource.FOOD;
            int loss = dynamicsConfig.regime() == SettlementDynamics.Regime.DROUGHT
                    && (!food || renewalCycles % 10 == 0) ? Math.min(1, patch.remaining()) : 0;
            int remaining = patch.remaining() - loss;
            int input = dynamicsConfig.regime() == SettlementDynamics.Regime.NORMAL ? food ? 2 : 3
                    : renewalCycles % (food ? 5 : 10) == 0 ? 1 : 0;
            int generated = Math.min(input, dynamicsConfig.patchCapacity() - remaining);
            patches.set(i, new Patch(patch.id(), patch.resource(), patch.position(), remaining + generated));
            if (food) { foodLost += loss; foodGenerated += generated; }
            else { waterLost += loss; waterGenerated += generated; }
        }
    }

    private void withdrawAutonomousCommitments() {
        if (!dynamicsConfig.autonomousFamilies()) return;
        for (long id : autonomousPlanIds) {
            LifecycleState.Plan plan = familyPlans.stream().filter(value -> value.proposal().id() == id).findFirst().orElseThrow();
            if (plan.status() != LifecycleState.Status.PENDING) continue;
            for (LifecycleState.Agreement agreement : plan.proposal().agreements()) {
                Actor actor = actors.get(agreement.residentId());
                if (actor.health < 0.5 || actor.hunger > 0.85 || actor.thirst > 0.85 || feelsFamilyPressure(actor)) {
                    if (revokeFamily(id, actor.id)) {
                        int other = plan.proposal().agreements().stream().mapToInt(LifecycleState.Agreement::residentId)
                                .filter(value -> value != actor.id).findFirst().orElse(actor.id);
                        if (other != actor.id) rememberFamilyDecision(actor.id, other, false, SettlementDynamics.Reason.WITHDREW, id);
                    }
                    break;
                }
            }
        }
    }

    private void considerAutonomousFamilies() {
        if (!dynamicsConfig.autonomousFamilies()) return;
        withdrawAutonomousCommitments();
        if (tick < nextFamilyCheckTick) return;
        familyChecks++;
        nextFamilyCheckTick += dynamicsConfig.familyCheckIntervalTicks();
        observeEncounters();
        if (familyPlans.size() >= LifecycleState.MAX_PLANS) return;
        int start = (int) (familyChecks % actors.size());
        for (int offset = 0; offset < actors.size(); offset++) {
            Actor actor = actors.get((start + offset) % actors.size());
            if (actor.health <= 0 || !actor.biology.isAdult()) continue;
            List<Actor> nearby = actors.stream().filter(other -> other.id != actor.id && other.health > 0
                    && actor.position.distance(other.position) <= INTERACTION_RADIUS)
                    .sorted(Comparator.<Actor>comparingDouble(other -> -actor.relationships.get(other.id).trust())
                            .thenComparingInt(other -> Math.floorMod(other.id - actor.id - start, actors.size())))
                    .toList();
            for (Actor other : nearby) {
                if (dependent(other)) {
                    LifecycleState.Family oldFamily = familyOf(other.id);
                    if (oldFamily != null && oldFamily.caregiverIds().stream().anyMatch(id -> actors.get(id).health > 0)) continue;
                    SettlementDynamics.Reason choice = familyPreference(actor, other.id, 1);
                    if (choice != SettlementDynamics.Reason.WILLING) {
                        rememberFamilyDecision(actor.id, other.id, false, choice, -1);
                        continue;
                    }
                    LifecycleState.Proposal proposal = new LifecycleState.Proposal(nextFamilyPlanId, FamilyFormation.Route.ADOPTION,
                            List.of(actor.id), -1, -1, -1, other.id, List.of(freeAgreement(actor.id)));
                    if (familyReadiness(proposal, true) != LifecycleState.Resolution.NONE) continue;
                    if (submitFamily(proposal) == LifecycleState.Submission.ADOPTED) {
                        autonomousPlanIds.add(proposal.id());
                        rememberFamilyDecision(actor.id, other.id, true, choice, proposal.id());
                        break;
                    }
                    continue;
                }
                if (!other.biology.isAdult()) continue;
                SettlementDynamics.Reason ownChoice = familyPreference(actor, other.id, 3);
                SettlementDynamics.Reason otherChoice = familyPreference(other, actor.id, 3);
                if (ownChoice != SettlementDynamics.Reason.WILLING || otherChoice != SettlementDynamics.Reason.WILLING) {
                    rememberFamilyDecision(actor.id, other.id, ownChoice == SettlementDynamics.Reason.WILLING, ownChoice, -1);
                    rememberFamilyDecision(other.id, actor.id, otherChoice == SettlementDynamics.Reason.WILLING, otherChoice, -1);
                    continue;
                }
                Actor ova = actor.biology.familyFunctionIndices().ova() > 0 ? actor : other;
                Actor sperm = ova == actor ? other : actor;
                if (ova.biology.familyFunctionIndices().ova() <= 0 || sperm.biology.familyFunctionIndices().sperm() <= 0
                        || ova.biology.familyFunctionIndices().gestation() <= 0) continue;
                LifecycleState.Proposal proposal = new LifecycleState.Proposal(nextFamilyPlanId, FamilyFormation.Route.BIOLOGICAL,
                        List.of(actor.id, other.id), ova.id, sperm.id, ova.id, -1,
                        List.of(freeAgreement(actor.id), freeAgreement(other.id)));
                // The world enforces lineage and physical compatibility after each resident's own choice.
                // An unready pair never consumes a proposal ID or a retained history slot.
                if (familyReadiness(proposal, true) != LifecycleState.Resolution.NONE) continue;
                if (submitFamily(proposal) == LifecycleState.Submission.QUEUED) {
                    autonomousPlanIds.add(proposal.id());
                    rememberFamilyDecision(actor.id, other.id, true, ownChoice, proposal.id());
                    rememberFamilyDecision(other.id, actor.id, true, otherChoice, proposal.id());
                    break;
                }
            }
        }
    }

    private void observeEncounters() {
        for (int first = 0; first < actors.size(); first++) {
            Actor a = actors.get(first);
            if (a.health <= 0) continue;
            for (int second = first + 1; second < actors.size(); second++) {
                Actor b = actors.get(second);
                if (b.health <= 0 || a.position.distance(b.position) > INTERACTION_RADIUS) continue;
                int index = -1;
                for (int i = 0; i < encounters.size(); i++) {
                    SettlementDynamics.Encounter known = encounters.get(i);
                    if (known.firstId() == first && known.secondId() == second) { index = i; break; }
                }
                if (index < 0) encounters.add(new SettlementDynamics.Encounter(first, second, 1, tick, tick));
                else {
                    SettlementDynamics.Encounter known = encounters.get(index);
                    encounters.set(index, new SettlementDynamics.Encounter(first, second, known.meetings() + 1, known.firstTick(), tick));
                }
            }
        }
        encounters.sort(Comparator.comparingInt(SettlementDynamics.Encounter::firstId)
                .thenComparingInt(SettlementDynamics.Encounter::secondId));
    }

    private SettlementDynamics.Reason familyPreference(Actor actor, int otherId, int requiredMeetings) {
        if (!actor.biology.isAdult()) return SettlementDynamics.Reason.NOT_ADULT;
        if (actor.health < 0.75) return SettlementDynamics.Reason.HEALTH;
        if (actor.hunger > 0.55 || actor.thirst > 0.55 || actor.fatigue > 0.8) return SettlementDynamics.Reason.NEEDS;
        if (actor.inventory.food() < 3 || actor.inventory.water() < 3) return SettlementDynamics.Reason.RESERVES;
        if (feelsFamilyPressure(actor)) return SettlementDynamics.Reason.PRESSURE;
        if (actor.biology.ageMonths() + lifecycleConfig.gestationMonths() >= lifecycleConfig.ageLimitMonths())
            return SettlementDynamics.Reason.AGE_LIMIT;
        if (families.stream().anyMatch(family -> family.caregiverIds().contains(actor.id)
                && actors.get(family.childId()).health > 0 && dependent(actors.get(family.childId()))))
            return SettlementDynamics.Reason.HAS_DEPENDENT;
        for (LifecycleState.Plan plan : familyPlans) {
            if (plan.proposal().agreements().stream().noneMatch(agreement -> agreement.residentId() == actor.id)) continue;
            if (plan.status() == LifecycleState.Status.PENDING) return SettlementDynamics.Reason.ALREADY_COMMITTED;
            if (lifecycleMonth - plan.createdMonth() < dynamicsConfig.familyCooldownMonths()) return SettlementDynamics.Reason.COOLDOWN;
        }
        int first = Math.min(actor.id, otherId), second = Math.max(actor.id, otherId);
        long meetings = encounters.stream().filter(encounter -> encounter.firstId() == first && encounter.secondId() == second)
                .mapToLong(SettlementDynamics.Encounter::meetings).findFirst().orElse(0);
        if (meetings < requiredMeetings) return SettlementDynamics.Reason.NOT_FAMILIAR;
        if (actor.relationships.get(otherId).trust() < -0.05) return SettlementDynamics.Reason.DISTRUST;
        return SettlementDynamics.Reason.WILLING;
    }

    private static boolean feelsFamilyPressure(Actor actor) {
        return actor.autonomy.perceivedThreat() >= 0.2 || actor.autonomy.dependency() >= 0.8;
    }

    private static LifecycleState.Agreement freeAgreement(int actorId) {
        return new LifecycleState.Agreement(actorId, new FamilyFormation.Consent(true, true, true, false, true));
    }

    private void rememberFamilyDecision(int actorId, int partnerId, boolean willing, SettlementDynamics.Reason reason, long proposalId) {
        familyDecisions.add(new SettlementDynamics.Decision(actorId, partnerId, tick, willing, reason, proposalId));
        if (familyDecisions.size() > SettlementDynamics.MAX_DECISIONS) familyDecisions.removeFirst();
    }

    /** Opt-in clock starts now; it never retroactively ages a legacy snapshot. Configuration is immutable. */
    public void configureLifecycle(LifecycleState.Config config) {
        Objects.requireNonNull(config, "config");
        if (lifecycleConfig.enabled() || !config.enabled())
            throw new IllegalArgumentException("A lifecycle can be enabled once with a running clock");
        lifecycleConfig = config;
        lifecycleStartedAtTick = tick;
    }

    /** Explicit adult agreements are supplied by the experiment, not inferred from resource compliance. */
    public LifecycleState.Submission submitFamily(LifecycleState.Proposal proposal) {
        Objects.requireNonNull(proposal, "proposal");
        if (!lifecycleConfig.enabled()) return LifecycleState.Submission.REJECTED;
        if (proposal.id() < nextFamilyPlanId) return LifecycleState.Submission.DUPLICATE;
        if (proposal.id() != nextFamilyPlanId) return LifecycleState.Submission.REJECTED;
        nextFamilyPlanId++;
        if (familyPlans.size() >= LifecycleState.MAX_PLANS
                || proposal.agreements().stream().anyMatch(agreement -> agreement.residentId() >= actors.size())
                || proposal.route() == FamilyFormation.Route.ADOPTION && proposal.adoptedChildId() >= actors.size())
            return LifecycleState.Submission.REJECTED;
        long due = lifecycleMonth + (proposal.route() == FamilyFormation.Route.BIOLOGICAL
                ? lifecycleConfig.gestationMonths() : 0);
        LifecycleState.Resolution readiness = familyReadiness(proposal, true);
        if (readiness != LifecycleState.Resolution.NONE) {
            familyPlans.add(new LifecycleState.Plan(proposal, lifecycleMonth, due, LifecycleState.Status.CANCELLED,
                    -1, lifecycleMonth, readiness));
            return LifecycleState.Submission.REJECTED;
        }
        if (proposal.route() == FamilyFormation.Route.ADOPTION) {
            adopt(proposal);
            familyPlans.add(new LifecycleState.Plan(proposal, lifecycleMonth, due, LifecycleState.Status.ADOPTED,
                    proposal.adoptedChildId(), lifecycleMonth, LifecycleState.Resolution.COMPLETED));
            return LifecycleState.Submission.ADOPTED;
        }
        familyPlans.add(new LifecycleState.Plan(proposal, lifecycleMonth, due, LifecycleState.Status.PENDING,
                -1, -1, LifecycleState.Resolution.NONE));
        return LifecycleState.Submission.QUEUED;
    }

    /** Any participating adult can withdraw a pending plan. Terminal plans are never revived. */
    public boolean revokeFamily(long planId, int participantId) {
        for (int i = 0; i < familyPlans.size(); i++) {
            LifecycleState.Plan plan = familyPlans.get(i);
            if (plan.proposal().id() == planId && plan.status() == LifecycleState.Status.PENDING
                    && plan.proposal().agreements().stream().anyMatch(agreement -> agreement.residentId() == participantId)) {
                resolvePlan(i, LifecycleState.Status.REVOKED, -1, LifecycleState.Resolution.WITHDRAWN);
                return true;
            }
        }
        return false;
    }

    private void advanceLifecycle() {
        if (!lifecycleConfig.enabled()) return;
        long currentMonth = (tick - lifecycleStartedAtTick) / lifecycleConfig.ticksPerMonth();
        if (currentMonth > lifecycleMonth) {
            lifecycleMonth = currentMonth;
            for (Actor actor : actors) {
                if (actor.health <= 0 || !actor.biology.ageKnown()) continue;
                if (actor.biology.ageMonths() < lifecycleConfig.ageLimitMonths()) {
                    int previousAge = actor.biology.ageMonths();
                    actor.biology = actor.biology.advanceMonths(1);
                    if (previousAge < BiologicalProfile.ADULT_AGE_MONTHS && actor.biology.isAdult()
                            && families.stream().anyMatch(family -> family.childId() == actor.id && family.birthMonth() >= 0)) {
                        // Artificial cohort initialization is independent of the synthetic marker chromosomes.
                        BiologicalProfile grown = BiologicalProfile.seededAdult(seed, actor.id);
                        actor.biology = new BiologicalProfile(actor.biology.ageMonths(), grown.sexDevelopment(),
                                grown.reproductiveCapabilities(), BiologicalProfile.SexualOrientation.UNSPECIFIED,
                                grown.reproductiveHealth(), actor.biology.genotype());
                    }
                }
                if (actor.biology.ageMonths() >= lifecycleConfig.ageLimitMonths()) {
                    actor.health = 0;
                    recordDeath(actor, LifecycleState.Cause.AGE_LIMIT);
                }
            }
        }
        cancelInvalidPendingPlans();
        withdrawAutonomousCommitments();
        // Births occur before the actor iteration, never while its size is changing.
        for (int i = 0; i < familyPlans.size(); i++) {
            LifecycleState.Plan plan = familyPlans.get(i);
            if (plan.status() != LifecycleState.Status.PENDING || plan.dueMonth() > lifecycleMonth) continue;
            LifecycleState.Resolution readiness = familyReadiness(plan.proposal(), true);
            if (readiness != LifecycleState.Resolution.NONE) {
                resolvePlan(i, LifecycleState.Status.CANCELLED, -1, readiness);
                continue;
            }
            LifecycleState.Proposal proposal = plan.proposal();
            Genotype genotype = GeneticsEngine.inherit(actors.get(proposal.ovaId()).biology.genotype(),
                    actors.get(proposal.spermId()).biology.genotype(), LifecycleState.offspringSeed(seed, proposal.id()));
            int id = actors.size();
            BiologicalProfile newborn = new BiologicalProfile(0, BiologicalProfile.SexDevelopment.UNSPECIFIED,
                    BiologicalProfile.ReproductiveCapabilities.unspecified(), BiologicalProfile.SexualOrientation.UNSPECIFIED,
                    ReproductiveHealth.unspecified(), genotype);
            actors.add(new Actor(new Resident(id, actors.get(proposal.gestationalId()).position,
                    0.2, 0.2, 0.1, 1, Inventory.EMPTY, PersonalMemory.empty(id), KnowledgeBase.empty(),
                    RelationshipGraph.empty(), BeliefSystem.empty(), ReflectionSystem.empty(), List.of(), tick,
                    "BORN", newborn, AutonomySystem.Context.neutral(), AutonomySystem.Decision.none())));
            families.add(new LifecycleState.Family(id, proposal.caregiverIds(),
                    List.of(proposal.ovaId(), proposal.spermId()), proposal.gestationalId(), lifecycleMonth,
                    lifecycleMonth, false));
            families.sort(Comparator.comparingInt(LifecycleState.Family::childId));
            resolvePlan(i, LifecycleState.Status.BORN, id, LifecycleState.Resolution.COMPLETED);
        }
    }

    private void recordDeath(Actor actor, LifecycleState.Cause cause) {
        actor.lastAction = cause == LifecycleState.Cause.AGE_LIMIT ? "DEAD_AGE_LIMIT" : "DEAD";
        if (lifecycleConfig.enabled() && deaths.stream().noneMatch(death -> death.residentId() == actor.id))
            deaths.add(new LifecycleState.Death(actor.id, lifecycleMonth, tick, cause));
        // Inventory remains in this registered resident's estate and in the resource ledger.
    }

    private void resolvePlan(int index, LifecycleState.Status status, int childId, LifecycleState.Resolution resolution) {
        LifecycleState.Plan previous = familyPlans.get(index);
        familyPlans.set(index, new LifecycleState.Plan(previous.proposal(), previous.createdMonth(), previous.dueMonth(),
                status, childId, lifecycleMonth, resolution));
    }

    private void cancelInvalidPendingPlans() {
        for (int i = 0; i < familyPlans.size(); i++) {
            LifecycleState.Plan plan = familyPlans.get(i);
            if (plan.status() != LifecycleState.Status.PENDING) continue;
            LifecycleState.Resolution readiness = familyReadiness(plan.proposal(), false);
            if (readiness != LifecycleState.Resolution.NONE)
                resolvePlan(i, LifecycleState.Status.CANCELLED, -1, readiness);
        }
    }

    private LifecycleState.Resolution familyReadiness(LifecycleState.Proposal proposal, boolean checkResources) {
        for (LifecycleState.Agreement agreement : proposal.agreements()) {
            Actor actor = actors.get(agreement.residentId());
            if (actor.health <= 0) return LifecycleState.Resolution.NOT_ALIVE;
            if (!actor.biology.isAdult()) return LifecycleState.Resolution.NOT_ADULT;
            if (!agreement.consent().freelyGiven()) return LifecycleState.Resolution.NO_FREE_AGREEMENT;
            // Conservative experimental guard; a resource agreement never supplies family consent.
            if (actor.autonomy.sourceId() >= 0 && actors.get(actor.autonomy.sourceId()).health > 0
                    && (actor.autonomy.perceivedThreat() >= 0.2 || actor.autonomy.dependency() >= 0.8))
                return LifecycleState.Resolution.PRESSURE;
        }
        if (checkResources) {
            int food = proposal.caregiverIds().stream().mapToInt(id -> actors.get(id).inventory.food()).sum();
            int water = proposal.caregiverIds().stream().mapToInt(id -> actors.get(id).inventory.water()).sum();
            if (food < 2 || water < 2) return LifecycleState.Resolution.RESOURCES;
        }
        if (proposal.route() == FamilyFormation.Route.ADOPTION) {
            Actor child = actors.get(proposal.adoptedChildId());
            if (child.health <= 0 || !dependent(child)) return LifecycleState.Resolution.CHILD_INELIGIBLE;
            LifecycleState.Family existing = familyOf(child.id);
            if (existing != null && existing.caregiverIds().stream().anyMatch(id -> actors.get(id).health > 0))
                return LifecycleState.Resolution.CHILD_INELIGIBLE;
            return LifecycleState.Resolution.NONE;
        }
        if (actors.size() >= SocialState.MAX_RESIDENTS) return LifecycleState.Resolution.CAPACITY;
        if (familyPlans.stream().anyMatch(plan -> plan.status() == LifecycleState.Status.PENDING
                && plan.proposal().id() != proposal.id()
                && plan.proposal().gestationalId() == proposal.gestationalId()))
            return LifecycleState.Resolution.GESTATION_BUSY;
        BiologicalProfile ova = actors.get(proposal.ovaId()).biology;
        BiologicalProfile sperm = actors.get(proposal.spermId()).biology;
        BiologicalProfile gestation = actors.get(proposal.gestationalId()).biology;
        if (ova.familyFunctionIndices().ova() <= 0 || sperm.familyFunctionIndices().sperm() <= 0
                || gestation.familyFunctionIndices().gestation() <= 0)
            return LifecycleState.Resolution.FUNCTION_UNAVAILABLE;
        if (ova.genotype().xLinkedMarker().chromosomes() != Genotype.Chromosomes.XX
                || sperm.genotype().xLinkedMarker().chromosomes() != Genotype.Chromosomes.XY)
            return LifecycleState.Resolution.UNSUPPORTED_GENOTYPE;
        if (closeGeneticKin(proposal.ovaId(), proposal.spermId())) return LifecycleState.Resolution.CLOSE_KIN;
        return LifecycleState.Resolution.NONE;
    }

    private boolean closeGeneticKin(int first, int second) {
        Set<Integer> firstAncestors = ancestors(first), secondAncestors = ancestors(second);
        if (firstAncestors.contains(second) || secondAncestors.contains(first)) return true;
        LifecycleState.Family a = familyOf(first), b = familyOf(second);
        return a != null && b != null && a.geneticContributorIds().stream().anyMatch(b.geneticContributorIds()::contains);
    }

    private Set<Integer> ancestors(int id) {
        Set<Integer> result = new HashSet<>();
        List<Integer> queue = new ArrayList<>(List.of(id));
        for (int i = 0; i < queue.size(); i++) {
            LifecycleState.Family family = familyOf(queue.get(i));
            if (family == null) continue;
            for (int parent : family.geneticContributorIds()) if (result.add(parent)) queue.add(parent);
        }
        return result;
    }

    private LifecycleState.Family familyOf(int childId) {
        return families.stream().filter(family -> family.childId() == childId).findFirst().orElse(null);
    }

    private void adopt(LifecycleState.Proposal proposal) {
        LifecycleState.Family prior = familyOf(proposal.adoptedChildId());
        families.removeIf(family -> family.childId() == proposal.adoptedChildId());
        families.add(new LifecycleState.Family(proposal.adoptedChildId(), proposal.caregiverIds(),
                prior == null ? List.of() : prior.geneticContributorIds(), prior == null ? -1 : prior.gestationalId(),
                prior == null ? -1 : prior.birthMonth(), lifecycleMonth, true));
        families.sort(Comparator.comparingInt(LifecycleState.Family::childId));
    }

    /**
     * Explicit experimental intervention. The autonomous baseline never creates pressure.
     * Resource cooperation never supplies family consent; perceived pressure can invalidate it.
     */
    public void configureAutonomy(int residentId, AutonomySystem.Context context) {
        Objects.requireNonNull(context, "context");
        if (residentId < 0 || residentId >= actors.size() || context.sourceId() >= actors.size()
                || context.sourceId() == residentId)
            throw new IllegalArgumentException("Invalid autonomy intervention participant");
        actors.get(residentId).autonomy = context;
        cancelInvalidPendingPlans();
        withdrawAutonomousCommitments();
    }

    /** Native boundary: proposal authors cannot bypass proximity, holdings, appraisal or replay checks. */
    public Outcome interact(Proposal proposal) {
        Objects.requireNonNull(proposal, "proposal");
        if (proposal.id() < nextInteractionId) return Outcome.DUPLICATE;
        if (proposal.id() != nextInteractionId) return Outcome.INVALID;
        nextInteractionId = Math.addExact(nextInteractionId, 1);
        if (proposal.initiator() >= actors.size() || proposal.recipient() >= actors.size()
                || proposal.initiator() == proposal.recipient()) {
            invalidActions++;
            return Outcome.INVALID;
        }
        Actor initiator = actors.get(proposal.initiator());
        Actor recipient = actors.get(proposal.recipient());
        if (initiator.health <= 0 || recipient.health <= 0
                || dependent(initiator) || (dependent(recipient) && proposal.requested().total() > 0)
                || initiator.position.distance(recipient.position) > INTERACTION_RADIUS) {
            invalidActions++;
            return Outcome.INVALID;
        }
        SocialInteraction.Result preview = SocialInteraction.resolve(proposal, initiator.inventory,
                recipient.inventory, false);
        if (preview.outcome() == Outcome.INVALID) {
            invalidActions++;
            return Outcome.INVALID;
        }
        Reason economicReason = economicAppraisal(recipient, proposal);
        boolean economicallyWilling = economicReason == Reason.ACCEPTING_HELP
                || economicReason == Reason.CAN_SPARE_RESOURCE || economicReason == Reason.BENEFICIAL_EXCHANGE;
        recipient.lastDecision = AutonomySystem.evaluate(recipient.autonomy, proposal.id(),
                initiator.id, tick, economicallyWilling, economicReason, true);
        DecisionTrace.Action response = switch (recipient.lastDecision.choice()) {
            case VOLUNTARY -> DecisionTrace.Action.ACCEPT_PROPOSAL;
            case REFUSAL -> DecisionTrace.Action.REFUSE_PROPOSAL;
            case SEEK_SUPPORT -> DecisionTrace.Action.SEEK_SUPPORT;
            case PRESSURED_COMPLIANCE -> DecisionTrace.Action.COMPLY_UNDER_PRESSURE;
            case NONE -> throw new IllegalStateException("Appraised proposal has no decision");
        };
        trace(recipient, MotivationSystem.Goal.RESPOND_TO_PROPOSAL, response,
                DecisionTrace.Reason.valueOf(recipient.lastDecision.reason().name()), initiator, null, proposal.id());
        SocialInteraction.Result result = recipient.lastDecision.transfersResources()
                ? SocialInteraction.resolve(proposal, initiator.inventory, recipient.inventory, true) : preview;
        if (proposal.requested().total() > 0) {
            requests++;
            publish(Kind.REQUEST, initiator.id, recipient.id, proposal.requested());
        }
        if (proposal.offered().total() > 0) offers++;
        if (result.outcome() == Outcome.REFUSED) {
            refusals++;
            publish(Kind.REFUSAL, recipient.id, initiator.id, proposal.requested());
            initiator.lastAction = "REQUEST_REFUSED";
            recipient.lastAction = recipient.lastDecision.choice() == Choice.SEEK_SUPPORT ? "SEEKING_SUPPORT" : "REFUSED";
            return Outcome.REFUSED;
        }
        // Both legs were checked together before either field is mutated.
        initiator.inventory = result.initiatorInventory();
        recipient.inventory = result.recipientInventory();
        if (recipient.lastDecision.choice() == Choice.PRESSURED_COMPLIANCE) {
            pressuredTransfers++;
            publish(Kind.PRESSURED_TRANSFER, initiator.id, recipient.id,
                    proposal.offered().plus(proposal.requested()));
            initiator.lastAction = "RECEIVED_PRESSURED_TRANSFER";
            recipient.lastAction = "COMPLIED_UNDER_PRESSURE";
        } else if (proposal.requested().total() > 0 && proposal.offered().total() > 0) {
            trades++;
            publish(Kind.TRADE, initiator.id, recipient.id, proposal.offered().plus(proposal.requested()));
            initiator.lastAction = "TRADED";
            recipient.lastAction = "TRADED";
        } else {
            gifts++;
            boolean initiatorGives = proposal.offered().total() > 0;
            publish(Kind.GIFT, initiatorGives ? initiator.id : recipient.id,
                    initiatorGives ? recipient.id : initiator.id,
                    initiatorGives ? proposal.offered() : proposal.requested());
            initiator.lastAction = initiatorGives ? "SHARED" : "RECEIVED_HELP";
            recipient.lastAction = initiatorGives ? "RECEIVED_HELP" : "SHARED";
        }
        return Outcome.ACCEPTED;
    }

    /** Hearsay is accepted only from a nearby living teller who actually remembers this event. */
    public boolean relay(int tellerId, int listenerId, long eventId) {
        if (!memoryEnabled || tellerId < 0 || listenerId < 0 || tellerId >= actors.size()
                || listenerId >= actors.size() || tellerId == listenerId) return false;
        Actor teller = actors.get(tellerId), listener = actors.get(listenerId);
        if (teller.health <= 0 || listener.health <= 0 || dependent(teller)
                || teller.position.distance(listener.position) > INTERACTION_RADIUS) return false;
        for (PersonalMemory.Entry entry : teller.memory.entries()) {
            if (entry.event().id() == eventId) {
                PersonalMemory updated = listener.memory.hear(entry.event(), tellerId, tick);
                boolean changed = !updated.equals(listener.memory);
                listener.memory = updated;
                return changed;
            }
        }
        return false;
    }

    private void act(Actor actor) {
        MotivationSystem.Goal goal = MotivationSystem.decide(
                new MotivationSystem.Needs(actor.hunger, actor.thirst, actor.fatigue, actor.health),
                actor.inventory.food(), actor.inventory.water(), actor.beliefs);
        if (actor.thirst >= 0.4 && actor.inventory.water() > 0) {
            trace(actor, MotivationSystem.Goal.SATISFY_THIRST, DecisionTrace.Action.CONSUME_WATER,
                    DecisionTrace.Reason.OWN_THIRST, null, null, -1);
            consume(actor, Resource.WATER);
            return;
        }
        if (actor.hunger >= 0.4 && actor.inventory.food() > 0) {
            trace(actor, MotivationSystem.Goal.SATISFY_HUNGER, DecisionTrace.Action.CONSUME_FOOD,
                    DecisionTrace.Reason.OWN_HUNGER, null, null, -1);
            consume(actor, Resource.FOOD);
            return;
        }
        if (dependent(actor)) {
            trace(actor, MotivationSystem.Goal.WAIT_FOR_CARE, DecisionTrace.Action.WAIT_FOR_CARE,
                    DecisionTrace.Reason.DEPENDENT_NEEDS_CARE, null, null, -1);
            actor.fatigue = Math.max(0, actor.fatigue - 0.06);
            actor.lastAction = "WAITING_FOR_CARE";
            return;
        }
        if (goal == MotivationSystem.Goal.REST || actor.fatigue > 0.85) {
            trace(actor, MotivationSystem.Goal.REST, DecisionTrace.Action.REST,
                    DecisionTrace.Reason.FATIGUE_OR_LOW_HEALTH, null, null, -1);
            actor.fatigue = Math.max(0, actor.fatigue - 0.06);
            actor.lastAction = "RESTED";
            return;
        }
        CareNeed care = careNeed(actor);
        if (care != null && care.recheck()) {
            trace(actor, MotivationSystem.Goal.CARE_FOR_DEPENDENT, DecisionTrace.Action.CHECK_DEPENDENT,
                    DecisionTrace.Reason.DEPENDENT_OBSERVATION_STALE, actors.get(care.observation().dependentId()),
                    null, -1, care.observation());
            moveToward(actor, care.observation().position());
            actor.lastAction = "RECHECKING_DEPENDENT";
            return;
        }
        if (care != null && actor.inventory.quantity(care.resource()) > 0) {
            if (actor.position.distance(care.observation().position()) > INTERACTION_RADIUS) {
                trace(actor, MotivationSystem.Goal.CARE_FOR_DEPENDENT, DecisionTrace.Action.MOVE_TO_DEPENDENT,
                        DecisionTrace.Reason.DEPENDENT_NEEDS_RESOURCE, actors.get(care.observation().dependentId()),
                        null, -1, care.observation());
                moveToward(actor, care.observation().position());
                actor.lastAction = "RETURNING_TO_DEPENDENT";
            } else {
                trace(actor, MotivationSystem.Goal.CARE_FOR_DEPENDENT, DecisionTrace.Action.OFFER_CARE,
                        DecisionTrace.Reason.DEPENDENT_NEEDS_RESOURCE, actors.get(care.observation().dependentId()),
                        null, nextInteractionId, care.observation());
                Outcome result = interact(new Proposal(nextInteractionId, actor.id, care.observation().dependentId(),
                        Inventory.of(care.resource(), 1), Inventory.EMPTY));
                if (result == Outcome.ACCEPTED) actor.lastAction = "DELIVERED_CARE_" + care.resource();
            }
            return;
        }
        if (care == null && tick >= actor.nextSocialTick) {
            // Experiencing useful barter increases later initiative, without guaranteeing an agreement.
            actor.nextSocialTick = tick + (goal == MotivationSystem.Goal.CONSIDER_EXCHANGE ? 4 : 8);
            if (considerExchange(actor, goal)) return;
        }
        Resource wanted = care != null ? care.resource() : goal == MotivationSystem.Goal.SATISFY_THIRST ? Resource.WATER
                : goal == MotivationSystem.Goal.SATISFY_HUNGER ? Resource.FOOD
                : actor.inventory.water() <= actor.inventory.food() ? Resource.WATER : Resource.FOOD;
        if (actor.inventory.quantity(wanted) < 6 && actor.inventory.total() < SocialState.CARRY_LIMIT) {
            KnownPatch destination = knownResourceDestination(actor, wanted);
            boolean alternativeReserve = false;
            if (destination == null && care == null && foragingPolicy == ForagingPolicy.KNOWN_RESERVE_V1) {
                Resource other = wanted == Resource.FOOD ? Resource.WATER : Resource.FOOD;
                // Take a useful, personally known supply before blind exploration, without
                // replacing a known route to the preferred resource or collecting unlimited surplus.
                if (actor.inventory.quantity(other) < 6) {
                    destination = knownResourceDestination(actor, other);
                    alternativeReserve = destination != null;
                }
            }
            if (destination != null) {
                MotivationSystem.Goal resourceGoal = care != null ? MotivationSystem.Goal.CARE_FOR_DEPENDENT
                        : alternativeReserve ? MotivationSystem.Goal.BUILD_RESERVE : goal;
                DecisionTrace.Reason resourceReason = care != null ? DecisionTrace.Reason.DEPENDENT_NEEDS_RESOURCE
                        : destination.lastAmount() == 0 ? DecisionTrace.Reason.REVISIT_DEPLETED_PATCH
                        : DecisionTrace.Reason.KNOWN_RESOURCE;
                if (actor.position.equals(destination.position())) {
                    trace(actor, resourceGoal, DecisionTrace.Action.HARVEST, resourceReason, null, destination, -1,
                            care == null ? null : care.observation());
                    harvest(actor, destination.patchId(), alternativeReserve
                            ? Math.min(2, 6 - actor.inventory.quantity(destination.resource())) : 2);
                }
                else {
                    trace(actor, resourceGoal, destination.lastAmount() == 0 ? DecisionTrace.Action.RECHECK_PATCH
                            : DecisionTrace.Action.MOVE_TO_PATCH, resourceReason, null, destination, -1,
                            care == null ? null : care.observation());
                    moveToward(actor, destination.position());
                    if (destination.lastAmount() == 0) actor.lastAction = "RECHECKING_RESOURCE_PATCH";
                }
                return;
            }
        }
        // Exploration depends on persisted RNG, never an omniscient query for undiscovered resources.
        trace(actor, care == null ? goal : MotivationSystem.Goal.CARE_FOR_DEPENDENT, DecisionTrace.Action.EXPLORE,
                actor.inventory.total() >= SocialState.CARRY_LIMIT ? DecisionTrace.Reason.CARRY_CAPACITY_REACHED
                        : actor.inventory.quantity(wanted) >= 6 ? DecisionTrace.Reason.RESERVE_SATISFIED
                        : DecisionTrace.Reason.NO_KNOWN_RESOURCE, null, null, -1,
                care == null ? null : care.observation());
        int direction = random(4);
        int x = actor.position.x(), z = actor.position.z();
        switch (direction) {
            case 0 -> x = Math.min(SocialState.WIDTH - 1, x + 1);
            case 1 -> x = Math.max(0, x - 1);
            case 2 -> z = Math.min(SocialState.HEIGHT - 1, z + 1);
            default -> z = Math.max(0, z - 1);
        }
        move(actor, new Position(x, z));
        actor.lastAction = "EXPLORED";
    }

    private KnownPatch knownResourceDestination(Actor actor, Resource resource) {
        return actor.knownPatches.stream()
                .filter(patch -> patch.resource() == resource && (patch.lastAmount() > 0
                        || dynamicsConfig.enabled() && tick - patch.observedAt() >= dynamicsConfig.revisitAfterTicks()))
                .min(Comparator.comparingInt((KnownPatch patch) -> actor.position.distance(patch.position()))
                        .thenComparingInt(KnownPatch::patchId)).orElse(null);
    }

    private boolean considerExchange(Actor actor, MotivationSystem.Goal goal) {
        List<Actor> nearby = actors.stream().filter(other -> other.id != actor.id && other.health > 0
                        && !dependent(other)
                        && actor.position.distance(other.position) <= INTERACTION_RADIUS)
                .sorted(Comparator.<Actor>comparingDouble(other -> -actor.relationships.get(other.id).trust())
                        .thenComparingInt(other -> Math.floorMod(other.id - actor.id - (int) (tick % actors.size()), actors.size())))
                .toList();
        for (Actor other : nearby) {
            // Holdings are directly visible only at conversation distance in this simplified laboratory.
            for (Resource wanted : Resource.values()) {
                Resource spare = wanted == Resource.FOOD ? Resource.WATER : Resource.FOOD;
                if (actor.inventory.quantity(wanted) <= 1 && other.inventory.quantity(wanted) > 0) {
                    Inventory offered = actor.inventory.quantity(spare) >= 4
                            ? Inventory.of(spare, 1) : Inventory.EMPTY;
                    // Describe this acquisition, preserving the existing resource-selection policy.
                    MotivationSystem.Goal acquisitionGoal = wanted == Resource.WATER && actor.thirst >= 0.65
                            ? MotivationSystem.Goal.SATISFY_THIRST
                            : wanted == Resource.FOOD && actor.hunger >= 0.65
                            ? MotivationSystem.Goal.SATISFY_HUNGER : MotivationSystem.Goal.BUILD_RESERVE;
                    trace(actor, acquisitionGoal, offered.total() > 0 ? DecisionTrace.Action.OFFER_BARTER
                                    : DecisionTrace.Action.REQUEST_RESOURCE,
                            offered.total() > 0 ? DecisionTrace.Reason.TRADE_SPARE_RESOURCE
                                    : DecisionTrace.Reason.LOW_PERSONAL_STOCK, other, null, nextInteractionId);
                    return interact(new Proposal(nextInteractionId, actor.id, other.id,
                            offered, Inventory.of(wanted, 1))) != Outcome.INVALID;
                }
            }
            for (Resource resource : Resource.values()) {
                if (actor.inventory.quantity(resource) >= 5 && other.inventory.quantity(resource) == 0
                        && cooperation(actor, other.id) >= 0.48) {
                    trace(actor, MotivationSystem.Goal.CONSIDER_EXCHANGE, DecisionTrace.Action.OFFER_GIFT,
                            DecisionTrace.Reason.NEIGHBOR_LACKS_RESOURCE, other, null, nextInteractionId);
                    return interact(new Proposal(nextInteractionId, actor.id, other.id,
                            Inventory.of(resource, 1), Inventory.EMPTY)) == Outcome.ACCEPTED;
                }
            }
        }
        if (memoryEnabled && !nearby.isEmpty() && !actor.memory.entries().isEmpty()) {
            List<PersonalMemory.Entry> entries = actor.memory.entries();
            trace(actor, MotivationSystem.Goal.SHARE_INFORMATION, DecisionTrace.Action.SHARE_MEMORY,
                    DecisionTrace.Reason.REMEMBERED_EVENT, nearby.getFirst(), null, -1);
            relay(actor.id, nearby.getFirst().id, entries.getLast().event().id());
        }
        return false;
    }

    private static boolean dependent(Actor actor) {
        return actor.biology.ageKnown() && !actor.biology.isAdult();
    }

    private void trace(Actor actor, MotivationSystem.Goal goal, DecisionTrace.Action action,
                       DecisionTrace.Reason reason, Actor partner, KnownPatch patch, long proposal) {
        trace(actor, goal, action, reason, partner, patch, proposal, null);
    }

    private void trace(Actor actor, MotivationSystem.Goal goal, DecisionTrace.Action action,
                       DecisionTrace.Reason reason, Actor partner, KnownPatch patch, long proposal,
                       CareObservation careEvidence) {
        boolean visibleHoldings = partner != null
                && actor.position.distance(partner.position) <= INTERACTION_RADIUS;
        DecisionTrace.Context context = new DecisionTrace.Context(actor.position,
                new MotivationSystem.Needs(actor.hunger, actor.thirst, actor.fatigue, actor.health),
                actor.inventory, actor.beliefs.value(BeliefSystem.Topic.COOPERATION),
                actor.beliefs.value(BeliefSystem.Topic.EXCHANGE_BENEFIT), actor.knownPatches.size(),
                partner == null ? 0 : actor.relationships.get(partner.id).trust(),
                visibleHoldings ? partner.inventory.food() : -1,
                visibleHoldings ? partner.inventory.water() : -1,
                patch == null ? -1 : patch.lastAmount(), patch == null ? -1 : patch.observedAt(), actor.autonomy,
                careEvidence == null ? List.of() : List.of(careEvidence));
        actor.decisionTrace = actor.decisionTrace.append(tick, goal, action, reason,
                partner == null ? -1 : partner.id, patch == null ? -1 : patch.patchId(), proposal, context);
    }

    private CareNeed careNeed(Actor caregiver) {
        if (!caregiver.biology.isAdult()) return null;
        CareNeed oldest = null;
        for (CareObservation observation : caregiver.careObservations) {
            if (!observation.alive() || !observation.dependent()
                    || families.stream().noneMatch(family -> family.childId() == observation.dependentId()
                    && family.caregiverIds().contains(caregiver.id))) continue;
            boolean stale = tick - observation.observedAt() >= CARE_RECHECK_TICKS;
            Resource resource = observation.thirst() >= .3 && observation.inventory().water() == 0 ? Resource.WATER
                    : observation.hunger() >= .3 && observation.inventory().food() == 0 ? Resource.FOOD : null;
            if (!stale && resource == null) continue;
            if (oldest == null || observation.observedAt() < oldest.observation().observedAt()
                    || observation.observedAt() == oldest.observation().observedAt()
                    && observation.dependentId() < oldest.observation().dependentId())
                oldest = new CareNeed(observation, resource, stale);
        }
        return oldest;
    }

    private record CareNeed(CareObservation observation, Resource resource, boolean recheck) { }

    private Reason economicAppraisal(Actor recipient, Proposal proposal) {
        if (!recipient.inventory.contains(proposal.requested())) return Reason.INFEASIBLE;
        if (proposal.requested().total() == 0) return Reason.ACCEPTING_HELP;
        Inventory afterward = recipient.inventory.minus(proposal.requested()).plus(proposal.offered());
        // Counterfactual baseline preference, kept separately from pressure compliance.
        if ((proposal.requested().food() > 0 && afterward.food() < 2)
                || (proposal.requested().water() > 0 && afterward.water() < 2)) return Reason.PROTECTING_RESERVE;
        if (proposal.offered().total() == 0) {
            if (recipient.hunger >= 0.8 || recipient.thirst >= 0.8 || recipient.inventory.total() < 5)
                return Reason.NO_SURPLUS;
            return cooperation(recipient, proposal.initiator()) >= 0.48
                    ? Reason.CAN_SPARE_RESOURCE : Reason.LOW_COOPERATION;
        }
        double before = stockUtility(recipient.inventory, recipient.hunger, recipient.thirst);
        double after = stockUtility(afterward, recipient.hunger, recipient.thirst);
        return after + 0.025 * recipient.relationships.get(proposal.initiator()).trust() >= before
                ? Reason.BENEFICIAL_EXCHANGE : Reason.UNFAVOURABLE_EXCHANGE;
    }

    private static double cooperation(Actor actor, int partner) {
        return actor.beliefs.value(BeliefSystem.Topic.COOPERATION)
                + 0.12 * actor.relationships.get(partner).trust();
    }

    private static double stockUtility(Inventory stock, double hunger, double thirst) {
        return (1 + hunger) * StrictMath.log1p(stock.food()) + (1 + thirst) * StrictMath.log1p(stock.water());
    }

    private void consume(Actor actor, Resource resource) {
        actor.inventory = actor.inventory.minus(Inventory.of(resource, 1));
        if (resource == Resource.FOOD) {
            actor.hunger = Math.max(0, actor.hunger - 0.36);
            foodConsumed++;
        } else {
            actor.thirst = Math.max(0, actor.thirst - 0.44);
            waterConsumed++;
        }
        consumptions++;
        actor.lastAction = resource == Resource.FOOD ? "ATE" : "DRANK";
        publish(Kind.CONSUME, actor.id, -1, Inventory.of(resource, 1));
    }

    private void harvest(Actor actor, int patchId, int limit) {
        for (int i = 0; i < patches.size(); i++) {
            Patch patch = patches.get(i);
            if (patch.id() != patchId) continue;
            if (!actor.position.equals(patch.position()) || patch.remaining() == 0) return;
            int amount = Math.min(limit, Math.min(patch.remaining(), SocialState.CARRY_LIMIT - actor.inventory.total()));
            if (amount <= 0) return;
            patches.set(i, new Patch(patch.id(), patch.resource(), patch.position(), patch.remaining() - amount));
            actor.inventory = actor.inventory.plus(Inventory.of(patch.resource(), amount));
            if (patch.resource() == Resource.FOOD) foodHarvested += amount;
            else waterHarvested += amount;
            gathers++;
            actor.fatigue = Math.min(1, actor.fatigue + 0.006);
            actor.lastAction = "GATHERED_" + patch.resource();
            publish(Kind.GATHER, actor.id, -1, Inventory.of(patch.resource(), amount));
            observePatches(actor);
            return;
        }
    }

    private void moveToward(Actor actor, Position destination) {
        int dx = Integer.compare(destination.x(), actor.position.x());
        int dz = Integer.compare(destination.z(), actor.position.z());
        if (dx != 0 && (dz == 0 || random(2) == 0))
            move(actor, new Position(actor.position.x() + dx, actor.position.z()));
        else move(actor, new Position(actor.position.x(), actor.position.z() + dz));
    }

    private void move(Actor actor, Position destination) {
        if (actor.position.distance(destination) > 1) throw new IllegalArgumentException("Nonlocal movement");
        if (!actor.position.equals(destination)) {
            actor.position = destination;
            moves++;
            actor.fatigue = Math.min(1, actor.fatigue + 0.001);
        }
        actor.lastAction = "MOVED";
    }

    private void observePatches(Actor actor) {
        for (Patch patch : patches) {
            if (actor.position.distance(patch.position()) > VISION_RADIUS) continue;
            actor.knownPatches.removeIf(known -> known.patchId() == patch.id());
            actor.knownPatches.add(new KnownPatch(patch.id(), patch.resource(), patch.position(), patch.remaining(), tick));
        }
        actor.knownPatches.sort(Comparator.comparingInt(KnownPatch::patchId));
    }

    /** Conversation-distance sensing, independent of the social-memory ablation like knownPatches. */
    private void observeDependents(Actor caregiver) {
        if (!caregiver.biology.isAdult()) return;
        for (LifecycleState.Family family : families) {
            if (!family.caregiverIds().contains(caregiver.id)) continue;
            Actor child = actors.get(family.childId());
            if (caregiver.position.distance(child.position) <= INTERACTION_RADIUS) {
                caregiver.careObservations.removeIf(known -> known.dependentId() == child.id);
                caregiver.careObservations.add(new CareObservation(child.id, child.position, caregiver.position,
                        child.hunger, child.thirst, child.inventory, child.health > 0, dependent(child), tick));
            } else {
                // Arriving at the remembered location without finding the child invalidates that
                // target. No remote position or state is substituted into the personal record.
                caregiver.careObservations.removeIf(known -> known.dependentId() == child.id
                        && caregiver.position.distance(known.position()) <= INTERACTION_RADIUS);
            }
        }
        caregiver.careObservations.sort(Comparator.comparingInt(CareObservation::dependentId));
    }

    private void publish(Kind kind, int actorId, int targetId, Inventory quantity) {
        Position location = actors.get(actorId).position;
        List<Integer> witnesses = actors.stream().filter(actor -> actor.health > 0
                        && actor.position.distance(location) <= VISION_RADIUS)
                .map(actor -> actor.id).toList();
        Event event = new Event(nextEventId++, tick, kind, actorId, targetId,
                quantity.food(), quantity.water(), witnesses);
        events.add(event);
        if (events.size() > SocialState.MAX_EVENTS) events.removeFirst();
        if (memoryEnabled) {
            for (Actor actor : actors) {
                if (actor.id == actorId || actor.id == targetId || witnesses.contains(actor.id))
                    actor.memory = actor.memory.observe(event);
            }
        }
    }

    private void reflect(Actor actor) {
        if (!memoryEnabled) return;
        ReflectionSystem.Result result = actor.reflection.reflect(actor.memory, actor.knowledge,
                actor.relationships, actor.beliefs, tick);
        actor.reflection = result.state();
        actor.knowledge = result.knowledge();
        actor.relationships = result.relationships();
        actor.beliefs = result.beliefs();
    }

    private int random(int bound) {
        randomState += 0x9e3779b97f4a7c15L;
        long value = randomState;
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        value ^= value >>> 31;
        return (int) Long.remainderUnsigned(value, bound);
    }

    private static final class Actor {
        final int id;
        Position position;
        double hunger, thirst, fatigue, health;
        Inventory inventory;
        PersonalMemory memory;
        KnowledgeBase knowledge;
        RelationshipGraph relationships;
        BeliefSystem beliefs;
        ReflectionSystem reflection;
        final List<KnownPatch> knownPatches;
        final List<CareObservation> careObservations;
        long nextSocialTick;
        String lastAction;
        BiologicalProfile biology;
        AutonomySystem.Context autonomy;
        AutonomySystem.Decision lastDecision;
        DecisionTrace decisionTrace;
        Actor(Resident state) {
            id = state.id(); position = state.position(); hunger = state.hunger(); thirst = state.thirst();
            fatigue = state.fatigue(); health = state.health(); inventory = state.inventory();
            memory = state.memory(); knowledge = state.knowledge(); relationships = state.relationships();
            beliefs = state.beliefs(); reflection = state.reflection();
            knownPatches = new ArrayList<>(state.knownPatches());
            careObservations = new ArrayList<>(state.careObservations());
            nextSocialTick = state.nextSocialTick(); lastAction = state.lastAction();
            biology = state.biology(); autonomy = state.autonomy(); lastDecision = state.lastDecision();
            decisionTrace = state.decisionTrace();
        }
        Resident snapshot() {
            return new Resident(id, position, hunger, thirst, fatigue, health, inventory, memory, knowledge,
                    relationships, beliefs, reflection, knownPatches, nextSocialTick, lastAction,
                    biology, autonomy, lastDecision, decisionTrace, careObservations);
        }
    }
}
