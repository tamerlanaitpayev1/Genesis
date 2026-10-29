package dev.genesis.core.biology;

import dev.genesis.core.social.SocialState;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Bounded experimental calendar and family history in the social world's own snapshot. */
public record LifecycleState(Config config, long startedAtTick, long month, long nextPlanId,
                             List<Plan> plans, List<Family> families, List<Death> deaths) {
    public static final int MAX_PLANS = 128;
    public static final int MAX_PEOPLE = 32;
    public static final long MAX_TIME = 1_000_000_000_000L;

    public LifecycleState {
        Objects.requireNonNull(config, "config");
        if (startedAtTick < 0 || startedAtTick > MAX_TIME || month < 0 || month > MAX_TIME
                || nextPlanId < 1 || nextPlanId > MAX_TIME)
            throw new IllegalArgumentException("Invalid lifecycle clock or proposal cursor");
        plans = List.copyOf(plans);
        families = List.copyOf(families);
        deaths = List.copyOf(deaths);
        if (plans.size() > MAX_PLANS || families.size() > MAX_PEOPLE || deaths.size() > MAX_PEOPLE)
            throw new IllegalArgumentException("Lifecycle history exceeds bounded capacity");
        if (!config.enabled() && (startedAtTick != 0 || month != 0 || nextPlanId != 1
                || !plans.isEmpty() || !families.isEmpty() || !deaths.isEmpty()))
            throw new IllegalArgumentException("Disabled lifecycle cannot contain a running history");
        long previous = 0;
        for (Plan plan : plans) {
            if (plan.proposal().id() <= previous || plan.proposal().id() >= nextPlanId
                    || plan.createdMonth() > month || plan.resolvedMonth() > month)
                throw new IllegalArgumentException("Invalid ordered family proposal history");
            previous = plan.proposal().id();
        }
        Set<Integer> children = new HashSet<>(), departed = new HashSet<>();
        for (Family family : families)
            if (!children.add(family.childId()) || family.careSinceMonth() > month || family.birthMonth() > month)
                throw new IllegalArgumentException("Invalid family history");
        for (Death death : deaths)
            if (!departed.add(death.residentId()) || death.month() > month)
                throw new IllegalArgumentException("Invalid death history");
    }

    public static LifecycleState disabled() {
        return new LifecycleState(Config.disabled(), 0, 0, 1, List.of(), List.of(), List.of());
    }

    /** Replay seed for synthetic inheritance; no world RNG draws are consumed. */
    public static long offspringSeed(long worldSeed, long proposalId) {
        return worldSeed ^ (proposalId * 0x6a09e667f3bcc909L);
    }

    public void validate(List<SocialState.Resident> residents, long tick) {
        if (!config.enabled()) return;
        if (startedAtTick > tick || month != (tick - startedAtTick) / config.ticksPerMonth())
            throw new IllegalArgumentException("Lifecycle month does not match persisted clock phase");
        Set<Integer> born = new HashSet<>();
        for (Plan plan : plans) {
            Proposal proposal = plan.proposal();
            for (Agreement agreement : proposal.agreements()) reference(agreement.residentId(), residents.size());
            if (proposal.route() == FamilyFormation.Route.ADOPTION) reference(proposal.adoptedChildId(), residents.size());
            if (plan.status() == Status.BORN || plan.status() == Status.ADOPTED) {
                reference(plan.childId(), residents.size());
                if (families.stream().noneMatch(family -> family.childId() == plan.childId()))
                    throw new IllegalArgumentException("Completed family proposal has no family record");
            }
            if (plan.status() == Status.BORN && !born.add(plan.childId()))
                throw new IllegalArgumentException("A resident cannot be born twice");
            if (plan.status() == Status.PENDING && plan.dueMonth() <= month)
                throw new IllegalArgumentException("A due family plan must already have a terminal result");
            if (plan.status() == Status.ADOPTED && plan.childId() != proposal.adoptedChildId())
                throw new IllegalArgumentException("Adoption result names a different child");
            if (plan.status() == Status.BORN) {
                Family family = families.stream().filter(value -> value.childId() == plan.childId()).findFirst().orElseThrow();
                if (!family.geneticContributorIds().equals(List.of(proposal.ovaId(), proposal.spermId()))
                        || family.gestationalId() != proposal.gestationalId() || family.birthMonth() != plan.resolvedMonth()
                        || plan.resolvedMonth() != plan.dueMonth())
                    throw new IllegalArgumentException("Birth result disagrees with genetic or calendar history");
            }
            if (proposal.route() == FamilyFormation.Route.BIOLOGICAL
                    && plan.dueMonth() != plan.createdMonth() + config.gestationMonths())
                throw new IllegalArgumentException("Biological proposal duration differs from configuration");
            if (proposal.route() == FamilyFormation.Route.ADOPTION && plan.dueMonth() != plan.createdMonth())
                throw new IllegalArgumentException("Adoption cannot contain a gestation clock");
        }
        for (Family family : families) {
            reference(family.childId(), residents.size());
            for (int caregiver : family.caregiverIds()) {
                reference(caregiver, residents.size());
                if (!residents.get(caregiver).biology().isAdult())
                    throw new IllegalArgumentException("Family caregiver is not a known adult");
            }
            for (int genetic : family.geneticContributorIds()) reference(genetic, residents.size());
            if (family.gestationalId() >= 0) reference(family.gestationalId(), residents.size());
            if (family.birthMonth() >= 0 && !born.contains(family.childId()))
                throw new IllegalArgumentException("Recorded birth lacks a completed proposal");
            Plan latest = plans.stream().filter(plan -> plan.childId() == family.childId()
                    && (plan.status() == Status.BORN || plan.status() == Status.ADOPTED))
                    .reduce((first, second) -> second).orElseThrow(() -> new IllegalArgumentException("Family lacks a completed proposal"));
            if (!latest.proposal().caregiverIds().equals(family.caregiverIds())
                    || latest.resolvedMonth() != family.careSinceMonth()
                    || (latest.status() == Status.ADOPTED) != family.adopted())
                throw new IllegalArgumentException("Current caregivers disagree with last completed family proposal");
            if (family.birthMonth() >= 0) {
                SocialState.Resident child = residents.get(family.childId());
                long ageAtMonth = child.alive() ? month : deaths.stream()
                        .filter(death -> death.residentId() == child.id()).mapToLong(Death::month).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("Born resident lacks a death record"));
                if (child.biology().ageMonths() != ageAtMonth - family.birthMonth())
                    throw new IllegalArgumentException("Born resident age disagrees with lifecycle history");
            }
        }
        for (Death death : deaths) {
            reference(death.residentId(), residents.size());
            SocialState.Resident resident = residents.get(death.residentId());
            if (resident.alive() || death.tick() > tick || death.tick() < startedAtTick
                    || death.month() != (death.tick() - startedAtTick) / config.ticksPerMonth())
                throw new IllegalArgumentException("Death record disagrees with resident or clock");
            if (death.cause() == Cause.AGE_LIMIT && resident.biology().ageMonths() < config.ageLimitMonths())
                throw new IllegalArgumentException("Age-limit death lacks the configured age");
        }
    }

    private static void reference(int id, int population) {
        if (id < 0 || id >= population) throw new IllegalArgumentException("Invalid lifecycle resident reference");
    }

    public record Config(int ticksPerMonth, int gestationMonths, int ageLimitMonths) {
        public Config {
            if (ticksPerMonth < 0 || ticksPerMonth > 1_000_000 || gestationMonths < 1 || gestationMonths > 24
                    || ageLimitMonths < BiologicalProfile.ADULT_AGE_MONTHS
                    || ageLimitMonths > BiologicalProfile.MAX_AGE_MONTHS)
                throw new IllegalArgumentException("Invalid illustrative calendar configuration");
        }
        public static Config disabled() { return new Config(0, 9, 1200); }
        public boolean enabled() { return ticksPerMonth > 0; }
    }

    public enum Submission { QUEUED, ADOPTED, REJECTED, DUPLICATE }
    public enum Status { PENDING, BORN, ADOPTED, REVOKED, CANCELLED }
    public enum Resolution { NONE, COMPLETED, WITHDRAWN, NOT_ALIVE, NOT_ADULT, NO_FREE_AGREEMENT,
        PRESSURE, RESOURCES, CAPACITY, FUNCTION_UNAVAILABLE, UNSUPPORTED_GENOTYPE, CHILD_INELIGIBLE, GESTATION_BUSY, CLOSE_KIN }
    public enum Cause { AGE_LIMIT, NEEDS }

    public record Agreement(int residentId, FamilyFormation.Consent consent) {
        public Agreement {
            reference(residentId, MAX_PEOPLE);
            Objects.requireNonNull(consent, "consent");
        }
    }

    public record Proposal(long id, FamilyFormation.Route route, List<Integer> caregiverIds,
                           int ovaId, int spermId, int gestationalId, int adoptedChildId,
                           List<Agreement> agreements) {
        public Proposal {
            if (id < 1 || id >= MAX_TIME) throw new IllegalArgumentException("Invalid family proposal ID");
            Objects.requireNonNull(route, "route");
            caregiverIds = List.copyOf(caregiverIds);
            agreements = List.copyOf(agreements);
            if (caregiverIds.isEmpty() || caregiverIds.size() > FamilyFormation.MAX_CAREGIVERS
                    || new HashSet<>(caregiverIds).size() != caregiverIds.size()
                    || agreements.size() > FamilyFormation.MAX_CAREGIVERS + 3)
                throw new IllegalArgumentException("Invalid bounded family participants");
            Set<Integer> participants = new HashSet<>(caregiverIds);
            for (int idValue : caregiverIds) reference(idValue, MAX_PEOPLE);
            if (route == FamilyFormation.Route.BIOLOGICAL) {
                reference(ovaId, MAX_PEOPLE); reference(spermId, MAX_PEOPLE); reference(gestationalId, MAX_PEOPLE);
                if (ovaId == spermId || adoptedChildId != -1)
                    throw new IllegalArgumentException("Invalid genetic or adoption role");
                participants.add(ovaId); participants.add(spermId); participants.add(gestationalId);
            } else {
                reference(adoptedChildId, MAX_PEOPLE);
                if (ovaId != -1 || spermId != -1 || gestationalId != -1 || participants.contains(adoptedChildId))
                    throw new IllegalArgumentException("Invalid adoption roles");
            }
            Set<Integer> consentIds = new HashSet<>();
            for (Agreement agreement : agreements)
                if (!consentIds.add(agreement.residentId())) throw new IllegalArgumentException("Duplicate family agreement");
            if (!participants.equals(consentIds))
                throw new IllegalArgumentException("Each proposed adult role needs its own agreement");
        }
    }

    public record Plan(Proposal proposal, long createdMonth, long dueMonth, Status status,
                       int childId, long resolvedMonth, Resolution resolution) {
        public Plan {
            Objects.requireNonNull(proposal, "proposal"); Objects.requireNonNull(status, "status");
            Objects.requireNonNull(resolution, "resolution");
            if ((status == Status.PENDING || status == Status.BORN || status == Status.ADOPTED)
                    && proposal.agreements().stream().anyMatch(agreement -> !agreement.consent().freelyGiven()))
                throw new IllegalArgumentException("Active or completed family lacks freely given agreement");
            if (createdMonth < 0 || dueMonth < createdMonth || dueMonth > MAX_TIME)
                throw new IllegalArgumentException("Invalid family calendar");
            if (status == Status.PENDING) {
                if (childId != -1 || resolvedMonth != -1 || resolution != Resolution.NONE)
                    throw new IllegalArgumentException("Pending family contains a terminal result");
            } else {
                if (resolvedMonth < createdMonth || resolvedMonth > MAX_TIME || resolution == Resolution.NONE)
                    throw new IllegalArgumentException("Terminal family lacks a resolution");
                boolean completed = status == Status.BORN || status == Status.ADOPTED;
                if (completed != (resolution == Resolution.COMPLETED) || (!completed && childId != -1))
                    throw new IllegalArgumentException("Family completion disagrees with result");
                if (completed) reference(childId, MAX_PEOPLE);
                if (status == Status.BORN && proposal.route() != FamilyFormation.Route.BIOLOGICAL
                        || status == Status.ADOPTED && proposal.route() != FamilyFormation.Route.ADOPTION)
                    throw new IllegalArgumentException("Family route and completion disagree");
                if (status == Status.REVOKED && resolution != Resolution.WITHDRAWN)
                    throw new IllegalArgumentException("Revocation needs explicit withdrawal");
            }
        }
    }

    public record Family(int childId, List<Integer> caregiverIds, List<Integer> geneticContributorIds,
                         int gestationalId, long birthMonth, long careSinceMonth, boolean adopted) {
        public Family {
            reference(childId, MAX_PEOPLE);
            caregiverIds = List.copyOf(caregiverIds); geneticContributorIds = List.copyOf(geneticContributorIds);
            if (caregiverIds.isEmpty() || caregiverIds.size() > FamilyFormation.MAX_CAREGIVERS
                    || new HashSet<>(caregiverIds).size() != caregiverIds.size() || caregiverIds.contains(childId)
                    || birthMonth < -1 || careSinceMonth < 0 || careSinceMonth > MAX_TIME
                    || birthMonth > careSinceMonth)
                throw new IllegalArgumentException("Invalid family relationship");
            for (int caregiver : caregiverIds) reference(caregiver, MAX_PEOPLE);
            if (geneticContributorIds.size() != 0 && geneticContributorIds.size() != 2)
                throw new IllegalArgumentException("Genetic parentage must be unknown or have two contributors");
            if (new HashSet<>(geneticContributorIds).size() != geneticContributorIds.size())
                throw new IllegalArgumentException("Duplicate genetic parentage");
            for (int contributor : geneticContributorIds)
                if (contributor < 0 || contributor >= childId)
                    throw new IllegalArgumentException("Genetic contributors must precede the registered child");
            if (geneticContributorIds.isEmpty() != (gestationalId == -1)
                    || gestationalId >= childId || gestationalId < -1
                    || (birthMonth >= 0 && geneticContributorIds.isEmpty()))
                throw new IllegalArgumentException("Invalid genetic or gestational history");
        }
    }

    public record Death(int residentId, long month, long tick, Cause cause) {
        public Death {
            reference(residentId, MAX_PEOPLE); Objects.requireNonNull(cause, "cause");
            if (month < 0 || month > MAX_TIME || tick < 0 || tick > MAX_TIME)
                throw new IllegalArgumentException("Invalid death timestamp");
        }
    }
}
