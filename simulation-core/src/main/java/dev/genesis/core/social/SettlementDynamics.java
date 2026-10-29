package dev.genesis.core.social;

import dev.genesis.core.biology.LifecycleState;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Opt-in, dimensionless resource renewal and explicit family decision rules in the same social world. */
public record SettlementDynamics(Config config, long startedAtTick, long renewalCycles,
                                 long foodGenerated, long waterGenerated, long foodLost, long waterLost,
                                 long nextFamilyCheckTick, long familyChecks, long autonomousPlans,
                                 List<Encounter> encounters, List<Decision> decisions,
                                 List<Long> autonomousPlanIds) {
    public static final int MAX_ENCOUNTERS = SocialState.MAX_RESIDENTS * (SocialState.MAX_RESIDENTS - 1) / 2;
    public static final int MAX_DECISIONS = 64;
    public static final long MAX_COUNTER = 1_000_000_000_000L;

    public SettlementDynamics {
        Objects.requireNonNull(config, "config");
        for (long value : new long[]{startedAtTick, renewalCycles, foodGenerated, waterGenerated,
                foodLost, waterLost, nextFamilyCheckTick, familyChecks, autonomousPlans})
            if (value < 0 || value > MAX_COUNTER) throw new IllegalArgumentException("Dynamics counter outside bounds");
        encounters = List.copyOf(encounters); decisions = List.copyOf(decisions);
        autonomousPlanIds = List.copyOf(autonomousPlanIds);
        if (encounters.size() > MAX_ENCOUNTERS || decisions.size() > MAX_DECISIONS
                || autonomousPlanIds.size() > LifecycleState.MAX_PLANS || autonomousPlans != autonomousPlanIds.size())
            throw new IllegalArgumentException("Dynamics history outside bounds");
        Set<Integer> pairs = new HashSet<>();
        for (Encounter encounter : encounters)
            if (!pairs.add(encounter.firstId() * SocialState.MAX_RESIDENTS + encounter.secondId()))
                throw new IllegalArgumentException("Duplicate direct encounter pair");
        long previousPlan = 0;
        for (long id : autonomousPlanIds) {
            if (id <= previousPlan || id >= MAX_COUNTER) throw new IllegalArgumentException("Invalid autonomous plan history");
            previousPlan = id;
        }
        if (!config.enabled() && (startedAtTick != 0 || renewalCycles != 0 || foodGenerated != 0 || waterGenerated != 0
                || foodLost != 0 || waterLost != 0 || nextFamilyCheckTick != 0 || familyChecks != 0
                || autonomousPlans != 0 || !encounters.isEmpty() || !decisions.isEmpty()))
            throw new IllegalArgumentException("Disabled dynamics contains running state");
        if (!config.autonomousFamilies() && (nextFamilyCheckTick != 0 || familyChecks != 0 || autonomousPlans != 0
                || !encounters.isEmpty() || !decisions.isEmpty()))
            throw new IllegalArgumentException("Disabled family initiative contains decisions");
    }

    public static SettlementDynamics disabled() {
        return new SettlementDynamics(Config.disabled(), 0, 0, 0, 0, 0, 0, 0, 0, 0,
                List.of(), List.of(), List.of());
    }

    public void validate(List<SocialState.Resident> residents, List<SocialState.Patch> patches,
                         LifecycleState lifecycle, long tick) {
        if (!config.enabled()) return;
        if (startedAtTick > tick || renewalCycles != (tick - startedAtTick) / config.renewalIntervalTicks())
            throw new IllegalArgumentException("Renewal cycle differs from persisted phase");
        if (patches.stream().anyMatch(patch -> patch.remaining() > config.patchCapacity()))
            throw new IllegalArgumentException("Renewable patch exceeds configured capacity");
        long foodPatches = patches.stream().filter(patch -> patch.resource() == SocialState.Resource.FOOD).count();
        long waterPatches = patches.size() - foodPatches;
        long foodInputLimit = config.regime() == Regime.NORMAL ? renewalCycles * foodPatches * 2
                : renewalCycles / 5 * foodPatches;
        long waterInputLimit = config.regime() == Regime.NORMAL ? renewalCycles * waterPatches * 3
                : renewalCycles / 10 * waterPatches;
        if (foodGenerated > foodInputLimit || waterGenerated > waterInputLimit
                || foodLost > (config.regime() == Regime.DROUGHT ? renewalCycles / 10 * foodPatches : 0)
                || waterLost > (config.regime() == Regime.DROUGHT ? renewalCycles * waterPatches : 0))
            throw new IllegalArgumentException("Resource flows exceed the configured cycle inputs");
        if (config.autonomousFamilies()) {
            if (!lifecycle.config().enabled()) throw new IllegalArgumentException("Family initiative requires lifecycle clock");
            long expectedChecks = (tick - startedAtTick) / config.familyCheckIntervalTicks();
            if (familyChecks != expectedChecks || nextFamilyCheckTick != startedAtTick
                    + (familyChecks + 1) * config.familyCheckIntervalTicks())
                throw new IllegalArgumentException("Family decision phase is inconsistent");
        }
        for (Encounter encounter : encounters) {
            reference(encounter.firstId(), residents.size()); reference(encounter.secondId(), residents.size());
            if (encounter.firstTick() <= startedAtTick || encounter.lastTick() > tick
                    || encounter.meetings() > familyChecks
                    || encounter.meetings() > (encounter.lastTick() - encounter.firstTick()) / config.familyCheckIntervalTicks() + 1
                    || (encounter.firstTick() - startedAtTick) % config.familyCheckIntervalTicks() != 0
                    || (encounter.lastTick() - startedAtTick) % config.familyCheckIntervalTicks() != 0)
                throw new IllegalArgumentException("Encounter is outside direct observation checks");
        }
        for (long id : autonomousPlanIds) {
            LifecycleState.Plan plan = lifecycle.plans().stream().filter(value -> value.proposal().id() == id).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Unknown autonomous family proposal"));
            if (plan.proposal().agreements().stream().anyMatch(agreement -> !agreement.consent().freelyGiven()))
                throw new IllegalArgumentException("Autonomous plan lacks its independent agreements");
        }
        long previousTick = startedAtTick;
        for (Decision decision : decisions) {
            reference(decision.actorId(), residents.size()); reference(decision.partnerId(), residents.size());
            if (decision.tick() < previousTick || decision.tick() > tick
                    || decision.proposalId() > 0 && !autonomousPlanIds.contains(decision.proposalId()))
                throw new IllegalArgumentException("Decision has an invalid time or proposal source");
            if (decision.proposalId() > 0) {
                LifecycleState.Proposal proposal = lifecycle.plans().stream()
                        .filter(plan -> plan.proposal().id() == decision.proposalId()).findFirst().orElseThrow().proposal();
                if (proposal.agreements().stream().noneMatch(agreement -> agreement.residentId() == decision.actorId())
                        || proposal.agreements().stream().noneMatch(agreement -> agreement.residentId() == decision.partnerId())
                        && proposal.adoptedChildId() != decision.partnerId())
                    throw new IllegalArgumentException("Decision actors do not belong to their family proposal");
            }
            previousTick = decision.tick();
        }
    }

    private static void reference(int id, int population) {
        if (id < 0 || id >= population) throw new IllegalArgumentException("Invalid dynamics resident reference");
    }

    public enum Regime { DISABLED, NORMAL, DROUGHT }

    public record Config(Regime regime, boolean autonomousFamilies, int renewalIntervalTicks,
                         int patchCapacity, int revisitAfterTicks, int familyCheckIntervalTicks,
                         int familyCooldownMonths) {
        public Config {
            Objects.requireNonNull(regime, "regime");
            if (renewalIntervalTicks < 1 || renewalIntervalTicks > 10_000
                    || patchCapacity < 1 || patchCapacity > 1_000_000
                    || revisitAfterTicks < 1 || revisitAfterTicks > 10_000
                    || familyCheckIntervalTicks < 1 || familyCheckIntervalTicks > 10_000
                    || familyCooldownMonths < 1 || familyCooldownMonths > 1200
                    || regime == Regime.DISABLED && autonomousFamilies)
                throw new IllegalArgumentException("Invalid settlement dynamics configuration");
        }
        public static Config normal(boolean families) { return new Config(Regime.NORMAL, families, 20, 160, 80, 40, 60); }
        public static Config drought(boolean families) { return new Config(Regime.DROUGHT, families, 20, 160, 80, 40, 60); }
        public static Config disabled() { return new Config(Regime.DISABLED, false, 20, 160, 80, 40, 60); }
        public boolean enabled() { return regime != Regime.DISABLED; }
    }

    /** Both residents were directly within conversation range at these periodic observations. */
    public record Encounter(int firstId, int secondId, long meetings, long firstTick, long lastTick) {
        public Encounter {
            reference(firstId, SocialState.MAX_RESIDENTS); reference(secondId, SocialState.MAX_RESIDENTS);
            if (firstId >= secondId || meetings < 1 || meetings > MAX_COUNTER
                    || firstTick < 0 || lastTick < firstTick || lastTick > MAX_COUNTER)
                throw new IllegalArgumentException("Invalid encounter history");
        }
    }

    public enum Reason { WILLING, NOT_ADULT, NOT_FAMILIAR, NEEDS, HEALTH, RESERVES, PRESSURE,
        HAS_DEPENDENT, COOLDOWN, ALREADY_COMMITTED, DISTRUST, WITHDREW, AGE_LIMIT }

    public record Decision(int actorId, int partnerId, long tick, boolean willing, Reason reason, long proposalId) {
        public Decision {
            reference(actorId, SocialState.MAX_RESIDENTS); reference(partnerId, SocialState.MAX_RESIDENTS);
            Objects.requireNonNull(reason, "reason");
            if (actorId == partnerId || tick < 0 || tick > MAX_COUNTER || proposalId < -1 || proposalId == 0
                    || proposalId >= MAX_COUNTER || willing != (reason == Reason.WILLING)
                    || reason == Reason.WITHDREW && proposalId < 1
                    || !willing && reason != Reason.WITHDREW && proposalId != -1)
                throw new IllegalArgumentException("Invalid independent family decision");
        }
    }
}
