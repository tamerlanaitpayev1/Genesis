package dev.genesis.core.social.power;

import java.util.Objects;

/**
 * Explicit experimental rules for the motive behind a resource decision.
 * These coefficients are not psychological estimates. Resource compliance never authorizes
 * partnership, parenthood, intimate contact or any other unrelated action.
 */
public final class AutonomySystem {
    private AutonomySystem() { }

    public enum Choice { NONE, VOLUNTARY, PRESSURED_COMPLIANCE, REFUSAL, SEEK_SUPPORT }

    public enum Reason {
        NONE, BENEFICIAL_EXCHANGE, CAN_SPARE_RESOURCE, ACCEPTING_HELP,
        PROTECTING_RESERVE, UNFAVOURABLE_EXCHANGE, NO_SURPLUS, LOW_COOPERATION,
        INFEASIBLE, TRUSTED_REQUEST, PRESSURE_WITHOUT_SUPPORT, PRESSURE_PRESENT, ASKING_FOR_SUPPORT,
        RESISTED_PRESSURE
    }

    /**
     * Source binds dependency, threat and authority appraisal to one counterpart.
     * A neutral source (-1) carries no dependency, threat or special authority.
     * This is an explicitly configured experimental condition, not evidence of actual wrongdoing.
     */
    public record Context(int sourceId, double independence, double confidence, double dependency,
                          double perceivedThreat, double socialSupport, double authorityTrust,
                          double resistance) {
        public Context {
            if (sourceId < -1 || sourceId >= 32) throw new IllegalArgumentException("Invalid authority source");
            unit(independence); unit(confidence); unit(dependency); unit(perceivedThreat);
            unit(socialSupport); unit(authorityTrust); unit(resistance);
            if (sourceId == -1 && (dependency != 0 || perceivedThreat != 0 || authorityTrust != 0.5))
                throw new IllegalArgumentException("Unattributed context cannot carry pressure or authority");
        }

        public static Context neutral() {
            return new Context(-1, 0.5, 0.5, 0, 0, 0.5, 0.5, 0.5);
        }
    }

    /** Captures the appraisal used at decision time, rather than a later edited intervention. */
    public record Decision(long proposalId, int counterpartId, long tick, Choice choice, Reason reason,
                           Context contextAtDecision, boolean economicallyWilling) {
        public Decision {
            Objects.requireNonNull(choice, "choice");
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(contextAtDecision, "contextAtDecision");
            if (choice == Choice.NONE) {
                if (proposalId != -1 || counterpartId != -1 || tick != 0 || reason != Reason.NONE
                        || !contextAtDecision.equals(Context.neutral()) || economicallyWilling)
                    throw new IllegalArgumentException("Invalid empty decision");
            } else if (proposalId < 1 || counterpartId < 0 || counterpartId >= 32 || tick < 0
                    || reason == Reason.NONE) {
                throw new IllegalArgumentException("Invalid resource decision");
            }
            boolean boundSource = contextAtDecision.sourceId() == counterpartId;
            switch (choice) {
                case VOLUNTARY -> {
                    boolean ordinaryPreference = economicallyWilling && positiveEconomicReason(reason)
                            && (reason == Reason.ACCEPTING_HELP || !boundSource || !pressurePresent(contextAtDecision));
                    boolean trustedRequest = !economicallyWilling && reason == Reason.TRUSTED_REQUEST
                            && boundSource && contextAtDecision.perceivedThreat() <= 0.1
                            && contextAtDecision.dependency() <= 0.2 && contextAtDecision.authorityTrust() >= 0.8;
                    if (!ordinaryPreference && !trustedRequest)
                        throw new IllegalArgumentException("Voluntary decision lacks its own declared preference");
                }
                case PRESSURED_COMPLIANCE -> {
                    boolean mixedMotive = economicallyWilling && reason == Reason.PRESSURE_PRESENT
                            && pressurePresent(contextAtDecision);
                    boolean overriddenPreference = !economicallyWilling && reason == Reason.PRESSURE_WITHOUT_SUPPORT
                            && !seeksSupport(contextAtDecision) && pressureExceedsRefusalCapacity(contextAtDecision);
                    if (!boundSource || (!mixedMotive && !overriddenPreference))
                        throw new IllegalArgumentException("Pressure compliance must retain its source and motive");
                }
                case SEEK_SUPPORT -> {
                    if (economicallyWilling || reason != Reason.ASKING_FOR_SUPPORT || !boundSource
                            || !seeksSupport(contextAtDecision))
                        throw new IllegalArgumentException("Support decision lacks its captured context");
                }
                case REFUSAL -> {
                    if (positiveEconomicReason(reason) || reason == Reason.TRUSTED_REQUEST
                            || reason == Reason.PRESSURE_WITHOUT_SUPPORT || reason == Reason.PRESSURE_PRESENT
                            || reason == Reason.ASKING_FOR_SUPPORT
                            || (economicallyWilling && reason != Reason.INFEASIBLE))
                        throw new IllegalArgumentException("Refusal has an incompatible motive");
                }
                case NONE -> { }
            }
        }

        public static Decision none() {
            return new Decision(-1, -1, 0, Choice.NONE, Reason.NONE, Context.neutral(), false);
        }

        public boolean transfersResources() {
            return choice == Choice.VOLUNTARY || choice == Choice.PRESSURED_COMPLIANCE;
        }
    }

    public static Decision evaluate(Context context, long proposalId, int counterpartId, long tick,
                                    boolean economicallyWilling, Reason economicReason, boolean feasible) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(economicReason, "economicReason");
        if (economicReason == Reason.NONE || economicReason == Reason.TRUSTED_REQUEST
                || economicReason == Reason.PRESSURE_WITHOUT_SUPPORT || economicReason == Reason.PRESSURE_PRESENT
                || economicReason == Reason.ASKING_FOR_SUPPORT
                || economicReason == Reason.RESISTED_PRESSURE
                || economicallyWilling != positiveEconomicReason(economicReason))
            throw new IllegalArgumentException("Invalid baseline economic appraisal");
        Choice choice;
        Reason reason;
        if (!feasible) {
            choice = Choice.REFUSAL;
            reason = Reason.INFEASIBLE;
        } else if (economicallyWilling && economicReason != Reason.ACCEPTING_HELP
                && context.sourceId() == counterpartId && pressurePresent(context)) {
            // Benefit alone does not establish freely given agreement when pressure is also present.
            choice = Choice.PRESSURED_COMPLIANCE;
            reason = Reason.PRESSURE_PRESENT;
        } else if (economicallyWilling) {
            choice = Choice.VOLUNTARY;
            reason = economicReason;
        } else if (context.sourceId() != counterpartId) {
            choice = Choice.REFUSAL;
            reason = economicReason;
        } else if (seeksSupport(context)) {
            choice = Choice.SEEK_SUPPORT;
            reason = Reason.ASKING_FOR_SUPPORT;
        } else if (economicReason == Reason.LOW_COOPERATION
                && context.perceivedThreat() <= 0.1 && context.dependency() <= 0.2
                && context.authorityTrust() >= 0.8) {
            // A trusted request is a declared model preference, not evidence that an authority is right.
            choice = Choice.VOLUNTARY;
            reason = Reason.TRUSTED_REQUEST;
        } else {
            if (pressureExceedsRefusalCapacity(context)) {
                choice = Choice.PRESSURED_COMPLIANCE;
                reason = Reason.PRESSURE_WITHOUT_SUPPORT;
            } else {
                choice = Choice.REFUSAL;
                reason = context.perceivedThreat() > 0 || context.dependency() > 0
                        ? Reason.RESISTED_PRESSURE : economicReason;
            }
        }
        return new Decision(proposalId, counterpartId, tick, choice, reason, context, economicallyWilling);
    }

    private static boolean positiveEconomicReason(Reason reason) {
        return reason == Reason.ACCEPTING_HELP || reason == Reason.BENEFICIAL_EXCHANGE
                || reason == Reason.CAN_SPARE_RESOURCE;
    }

    private static boolean seeksSupport(Context context) {
        return context.perceivedThreat() >= 0.2 && context.socialSupport() >= 0.6;
    }

    private static boolean pressurePresent(Context context) {
        // A declared threat or dependency exceeding this toy model's refusal capacity is flagged;
        // dependency by itself is not automatically coercion. This is not a clinical threshold.
        return context.perceivedThreat() >= 0.2 || pressureExceedsRefusalCapacity(context);
    }

    private static boolean pressureExceedsRefusalCapacity(Context context) {
        double pressure = 0.6 * context.perceivedThreat() + 0.4 * context.dependency();
        double refusalCapacity = 0.3 + 0.15 * context.independence() + 0.15 * context.confidence()
                + 0.15 * context.resistance() + 0.1 * context.socialSupport();
        return pressure > refusalCapacity;
    }

    private static void unit(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1)
            throw new IllegalArgumentException("Appraisal must be finite and normalized");
    }
}
