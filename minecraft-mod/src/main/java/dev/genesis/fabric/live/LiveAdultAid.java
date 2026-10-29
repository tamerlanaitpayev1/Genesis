package dev.genesis.fabric.live;

import dev.genesis.core.social.PersonalMemory;

import java.util.Objects;

/**
 * Bounded decisions about a locally observed adult's request for a communal meal.
 * This class owns no inventory and grants no food or relationship credit. The physical
 * adapter must supply loaded line of sight, arrange real delivery and commit its result.
 * Differences come from current needs and firsthand relationships, not assigned moral traits.
 */
public final class LiveAdultAid {
    public static final double OBSERVATION_RADIUS = 8;
    public static final long REQUEST_COOLDOWN = 600;
    private static final double ACCEPTANCE = 0.5;

    private LiveAdultAid() { }

    public enum Reason {
        REQUEST_ACCEPTED, SAME_PERSON, NOT_ADULT_OR_ALIVE, NOT_OBSERVED, NO_REQUEST,
        DANGER, DEPENDENT_CARE, OWN_NEEDS, NO_MEAL, RECENT_REQUEST, UNWILLING
    }

    /** Larger willingness/urgency ranks accepted candidates; neither value moves resources. */
    public record Decision(boolean accepted, Reason reason, double urgency, double willingness) {
        public Decision {
            Objects.requireNonNull(reason);
            if (accepted != (reason == Reason.REQUEST_ACCEPTED) || !Double.isFinite(urgency)
                    || !Double.isFinite(willingness) || urgency < 0 || urgency > 1
                    || willingness < 0 || willingness > 1)
                throw new IllegalArgumentException("Invalid adult aid decision");
        }
    }

    /**
     * visible means that the adapter checked loaded chunks AND actual line of sight.
     * Own needs and dependent care take precedence even when the requester is a friend.
     */
    public static Decision evaluate(LiveSociety.Person helper, LiveSociety.Observation helperNeeds,
                                    LiveSociety.Person requester, LiveSociety.Observation requesterNeeds,
                                    boolean visible, boolean danger, boolean dependentCareNeeded,
                                    boolean mealAvailable, long tick) {
        observation(helper, helperNeeds); observation(requester, requesterNeeds);
        if (tick < 0) throw new IllegalArgumentException("Negative aid decision time");
        if (helper.id().equals(requester.id())) return reject(Reason.SAME_PERSON);
        if (!livingAdult(helper, helperNeeds) || !livingAdult(requester, requesterNeeds))
            return reject(Reason.NOT_ADULT_OR_ALIVE);
        double distanceSquared = helperNeeds.distanceSquared(requesterNeeds);
        if (!visible || distanceSquared > OBSERVATION_RADIUS * OBSERVATION_RADIUS)
            return reject(Reason.NOT_OBSERVED);
        if (!requesting(requester, requesterNeeds)) return reject(Reason.NO_REQUEST);
        if (danger || helperNeeds.environmentStress() >= 0.6 || requesterNeeds.environmentStress() >= 0.6)
            return reject(Reason.DANGER);
        if (dependentCareNeeded) return reject(Reason.DEPENDENT_CARE);
        if (!available(helper, helperNeeds)) return reject(Reason.OWN_NEEDS);
        if (!mealAvailable) return reject(Reason.NO_MEAL);
        if (recentRequest(helper, requester, tick)) return reject(Reason.RECENT_REQUEST);

        double urgency = Math.min(1, 0.55 + 0.45 * Math.max(0, requesterNeeds.hunger() - 75) / 25
                + (requesterNeeds.health() <= 60 ? 0.10 : 0)
                + (requesterNeeds.fatigue() >= 75 ? 0.08 : 0));
        var relationship = helper.relationships().get(requester.memory().ownerId()).at(tick);
        double willingness = clamp(urgency - 0.2 * StrictMath.sqrt(distanceSquared) / OBSERVATION_RADIUS
                - 0.15 * helper.stress() + 0.12 * relationship.trust() + 0.08 * relationship.gratitude());
        return new Decision(willingness >= ACCEPTANCE,
                willingness >= ACCEPTANCE ? Reason.REQUEST_ACCEPTED : Reason.UNWILLING, urgency, willingness);
    }

    /** A visible bodily request, not an omniscient colony-wide shortage signal. */
    public static boolean requesting(LiveSociety.Person requester, LiveSociety.Observation needs) {
        observation(requester, needs);
        return livingAdult(requester, needs) && (needs.hunger() >= 90
                || needs.hunger() >= 75 && (needs.health() <= 60 || needs.fatigue() >= 75));
    }

    /** Recheck at delivery: an adult who has already eaten does not consume another meal. */
    public static boolean acceptsMeal(LiveSociety.Person recipient, LiveSociety.Observation needs) {
        observation(recipient, needs);
        return livingAdult(recipient, needs) && needs.hunger() >= 55;
    }

    /** Also usable to cancel an ongoing offer safely; the adapter retains carried food. */
    public static boolean available(LiveSociety.Person helper, LiveSociety.Observation needs) {
        observation(helper, needs);
        return livingAdult(helper, needs) && needs.hunger() < 55 && needs.thirst() < 55
                && needs.fatigue() < 65 && needs.health() >= 70 && helper.stress() < 0.6
                && needs.environmentStress() < 0.6;
    }

    private static boolean recentRequest(LiveSociety.Person helper, LiveSociety.Person requester, long tick) {
        for (var entry : helper.memory().entries()) {
            var event = entry.event();
            if (entry.provenance() != PersonalMemory.Provenance.DIRECT || event.kind() != PersonalMemory.Kind.REQUEST
                    || event.actor() != requester.memory().ownerId() || event.target() != helper.memory().ownerId()) continue;
            if (event.tick() > tick) throw new IllegalArgumentException("Future request in adult aid memory");
            if (tick - event.tick() < REQUEST_COOLDOWN) return true;
        }
        return false;
    }

    private static boolean livingAdult(LiveSociety.Person person, LiveSociety.Observation needs) {
        return person.alive() && !person.child() && needs.health() > 0;
    }
    private static void observation(LiveSociety.Person person, LiveSociety.Observation needs) {
        Objects.requireNonNull(person); Objects.requireNonNull(needs);
        if (!person.id().equals(needs.id())) throw new IllegalArgumentException("Aid observation belongs to another resident");
    }
    private static Decision reject(Reason reason) { return new Decision(false, reason, 0, 0); }
    private static double clamp(double value) { return Math.max(0, Math.min(1, value)); }
}
