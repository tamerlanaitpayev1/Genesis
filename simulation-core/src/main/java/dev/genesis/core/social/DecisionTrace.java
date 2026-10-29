package dev.genesis.core.social;

import dev.genesis.core.social.power.AutonomySystem;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Observer evidence captured when a choice is made, never consulted by the policy as memory. */
public record DecisionTrace(long nextSequence, List<Entry> entries) {
    public static final int CAPACITY = 32;
    public enum Action {
        CONSUME_WATER, CONSUME_FOOD, REST, WAIT_FOR_CARE, MOVE_TO_DEPENDENT, OFFER_CARE, CHECK_DEPENDENT,
        REQUEST_RESOURCE, OFFER_GIFT, OFFER_BARTER, ACCEPT_PROPOSAL, REFUSE_PROPOSAL,
        SEEK_SUPPORT, COMPLY_UNDER_PRESSURE, MOVE_TO_PATCH, RECHECK_PATCH, HARVEST, EXPLORE, SHARE_MEMORY
    }
    public enum Reason {
        OWN_THIRST, OWN_HUNGER, FATIGUE_OR_LOW_HEALTH, DEPENDENT_NEEDS_CARE,
        DEPENDENT_NEEDS_RESOURCE, DEPENDENT_OBSERVATION_STALE, LOW_PERSONAL_STOCK, NEIGHBOR_LACKS_RESOURCE,
        TRADE_SPARE_RESOURCE, KNOWN_RESOURCE, REVISIT_DEPLETED_PATCH,
        NO_KNOWN_RESOURCE, RESERVE_SATISFIED, CARRY_CAPACITY_REACHED, REMEMBERED_EVENT,
        BENEFICIAL_EXCHANGE, CAN_SPARE_RESOURCE, ACCEPTING_HELP, PROTECTING_RESERVE,
        UNFAVOURABLE_EXCHANGE, NO_SURPLUS, LOW_COOPERATION, INFEASIBLE, TRUSTED_REQUEST,
        PRESSURE_WITHOUT_SUPPORT, PRESSURE_PRESENT, ASKING_FOR_SUPPORT, RESISTED_PRESSURE
    }

    /** Only the actor's state, known patch evidence and conversation-distance holdings. */
    public record Context(SocialState.Position position, MotivationSystem.Needs needs,
                          SocialState.Inventory inventory, double cooperationBelief, double exchangeBelief,
                          int knownPatchCount, double partnerTrust, int otherFood, int otherWater,
                          int patchAmount, long patchObservedAt, AutonomySystem.Context autonomy,
                          List<SocialState.CareObservation> careEvidence) {
        /** Existing historical traces contain no recorded direct care evidence. */
        public Context(SocialState.Position position, MotivationSystem.Needs needs,
                       SocialState.Inventory inventory, double cooperationBelief, double exchangeBelief,
                       int knownPatchCount, double partnerTrust, int otherFood, int otherWater,
                       int patchAmount, long patchObservedAt, AutonomySystem.Context autonomy) {
            this(position, needs, inventory, cooperationBelief, exchangeBelief, knownPatchCount, partnerTrust,
                    otherFood, otherWater, patchAmount, patchObservedAt, autonomy, List.of());
        }
        public Context {
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(needs, "needs");
            Objects.requireNonNull(inventory, "inventory");
            Objects.requireNonNull(autonomy, "autonomy");
            careEvidence = List.copyOf(careEvidence);
            unit(cooperationBelief); unit(exchangeBelief);
            if (careEvidence.size() > 1 || needs.health() <= 0 || inventory.total() > SocialState.CARRY_LIMIT
                    || knownPatchCount < 0 || knownPatchCount > SocialState.MAX_PATCHES
                    || !Double.isFinite(partnerTrust) || partnerTrust < -1 || partnerTrust > 1
                    || otherFood < -1 || otherWater < -1 || otherFood > SocialState.CARRY_LIMIT
                    || otherWater > SocialState.CARRY_LIMIT || (otherFood == -1) != (otherWater == -1)
                    || otherFood + otherWater > SocialState.CARRY_LIMIT
                    || patchAmount < -1 || patchAmount > 1_000_000
                    || patchObservedAt < -1 || (patchAmount == -1) != (patchObservedAt == -1))
                throw new IllegalArgumentException("Invalid decision context");
        }
    }

    public record Entry(long sequence, long tick, MotivationSystem.Goal goal, Action action, Reason reason,
                        int targetResidentId, int targetPatchId, long proposalId, Context context) {
        public Entry {
            Objects.requireNonNull(goal, "goal"); Objects.requireNonNull(action, "action");
            Objects.requireNonNull(reason, "reason"); Objects.requireNonNull(context, "context");
            if (sequence < 1 || tick < 0 || tick > 1_000_000_000_000L
                    || targetResidentId < -1 || targetResidentId >= SocialState.MAX_RESIDENTS
                    || targetPatchId < -1 || targetPatchId >= SocialState.MAX_PATCHES
                    || targetResidentId >= 0 && targetPatchId >= 0 || proposalId < -1 || proposalId == 0
                    || context.patchObservedAt() > tick
                    || (targetPatchId == -1) != (context.patchAmount() == -1)
                    || targetResidentId == -1 && (context.otherFood() != -1 || context.partnerTrust() != 0))
                throw new IllegalArgumentException("Invalid recorded decision");
            boolean proposal = switch (action) {
                case OFFER_CARE, REQUEST_RESOURCE, OFFER_GIFT, OFFER_BARTER, ACCEPT_PROPOSAL,
                     REFUSE_PROPOSAL, SEEK_SUPPORT, COMPLY_UNDER_PRESSURE -> true;
                default -> false;
            };
            boolean patch = action == Action.MOVE_TO_PATCH || action == Action.RECHECK_PATCH || action == Action.HARVEST;
            boolean person = proposal || action == Action.MOVE_TO_DEPENDENT || action == Action.CHECK_DEPENDENT
                    || action == Action.SHARE_MEMORY;
            if (proposal != (proposalId >= 1) || patch != (targetPatchId >= 0)
                    || person != (targetResidentId >= 0) || patch && context.knownPatchCount() == 0
                    || proposal && context.otherFood() < 0)
                throw new IllegalArgumentException("Decision target does not match action");
            boolean compatible = switch (action) {
                case CONSUME_WATER -> goal == MotivationSystem.Goal.SATISFY_THIRST && reason == Reason.OWN_THIRST
                        && context.inventory().water() > 0 && context.needs().thirst() >= 0.4;
                case CONSUME_FOOD -> goal == MotivationSystem.Goal.SATISFY_HUNGER && reason == Reason.OWN_HUNGER
                        && context.inventory().food() > 0 && context.needs().hunger() >= 0.4;
                case REST -> goal == MotivationSystem.Goal.REST && reason == Reason.FATIGUE_OR_LOW_HEALTH
                        && (context.needs().fatigue() >= 0.7 || context.needs().health() < 0.4);
                case WAIT_FOR_CARE -> goal == MotivationSystem.Goal.WAIT_FOR_CARE && reason == Reason.DEPENDENT_NEEDS_CARE;
                case MOVE_TO_DEPENDENT, OFFER_CARE -> goal == MotivationSystem.Goal.CARE_FOR_DEPENDENT
                        && reason == Reason.DEPENDENT_NEEDS_RESOURCE;
                case CHECK_DEPENDENT -> goal == MotivationSystem.Goal.CARE_FOR_DEPENDENT
                        && reason == Reason.DEPENDENT_OBSERVATION_STALE && !context.careEvidence().isEmpty();
                case REQUEST_RESOURCE -> reason == Reason.LOW_PERSONAL_STOCK;
                case OFFER_BARTER -> reason == Reason.TRADE_SPARE_RESOURCE;
                case OFFER_GIFT -> reason == Reason.NEIGHBOR_LACKS_RESOURCE;
                case ACCEPT_PROPOSAL -> goal == MotivationSystem.Goal.RESPOND_TO_PROPOSAL
                        && (reason == Reason.BENEFICIAL_EXCHANGE || reason == Reason.CAN_SPARE_RESOURCE
                        || reason == Reason.ACCEPTING_HELP || reason == Reason.TRUSTED_REQUEST);
                case REFUSE_PROPOSAL -> goal == MotivationSystem.Goal.RESPOND_TO_PROPOSAL
                        && (reason == Reason.PROTECTING_RESERVE || reason == Reason.UNFAVOURABLE_EXCHANGE
                        || reason == Reason.NO_SURPLUS || reason == Reason.LOW_COOPERATION
                        || reason == Reason.INFEASIBLE || reason == Reason.RESISTED_PRESSURE);
                case SEEK_SUPPORT -> goal == MotivationSystem.Goal.RESPOND_TO_PROPOSAL && reason == Reason.ASKING_FOR_SUPPORT;
                case COMPLY_UNDER_PRESSURE -> goal == MotivationSystem.Goal.RESPOND_TO_PROPOSAL
                        && (reason == Reason.PRESSURE_PRESENT || reason == Reason.PRESSURE_WITHOUT_SUPPORT);
                case MOVE_TO_PATCH, RECHECK_PATCH, HARVEST -> reason == Reason.KNOWN_RESOURCE
                        || reason == Reason.REVISIT_DEPLETED_PATCH || reason == Reason.DEPENDENT_NEEDS_RESOURCE;
                case EXPLORE -> explorationReasonMatches(goal, reason, context.inventory());
                case SHARE_MEMORY -> goal == MotivationSystem.Goal.SHARE_INFORMATION && reason == Reason.REMEMBERED_EVENT;
            };
            if (!compatible) throw new IllegalArgumentException("Recorded reason does not support the chosen action");
            for (SocialState.CareObservation evidence : context.careEvidence()) {
                if (goal != MotivationSystem.Goal.CARE_FOR_DEPENDENT || !evidence.alive() || !evidence.dependent()
                        || evidence.observedAt() > tick
                        || targetResidentId >= 0 && targetResidentId != evidence.dependentId())
                    throw new IllegalArgumentException("Invalid historical care evidence");
                if (action == Action.CHECK_DEPENDENT
                        && tick - evidence.observedAt() < SocialSimulation.CARE_RECHECK_TICKS)
                    throw new IllegalArgumentException("Care recheck lacks stale evidence");
                if (reason == Reason.DEPENDENT_NEEDS_RESOURCE
                        && !(evidence.thirst() >= .3 && evidence.inventory().water() == 0)
                        && !(evidence.hunger() >= .3 && evidence.inventory().food() == 0))
                    throw new IllegalArgumentException("Care reason lacks an observed deficit");
            }
            AutonomySystem.Choice response = responseChoice(action);
            if (response != AutonomySystem.Choice.NONE) {
                // Validate the captured appraisal using the same rules as the runtime. This is
                // evidence of a choice, not proof that a transfer or support request succeeded.
                boolean willing = reason == Reason.BENEFICIAL_EXCHANGE || reason == Reason.CAN_SPARE_RESOURCE
                        || reason == Reason.ACCEPTING_HELP || reason == Reason.PRESSURE_PRESENT;
                // INFEASIBLE does not reveal the prior preference; false is a valid witness,
                // not a reconstruction of the missing economic appraisal.
                new AutonomySystem.Decision(proposalId, targetResidentId, tick, response,
                        AutonomySystem.Reason.valueOf(reason.name()), context.autonomy(), willing);
            }
        }
    }

    private static boolean explorationReasonMatches(MotivationSystem.Goal goal, Reason reason,
                                                     SocialState.Inventory inventory) {
        int selectedStock = switch (goal) {
            case SATISFY_THIRST -> inventory.water();
            case SATISFY_HUNGER -> inventory.food();
            default -> Math.min(inventory.food(), inventory.water());
        };
        // Care would already have returned to the child if the required item were held.
        // The trace does not name that item, so only its absence can be checked here.
        if (goal == MotivationSystem.Goal.CARE_FOR_DEPENDENT && selectedStock != 0) return false;
        return switch (reason) {
            case CARRY_CAPACITY_REACHED -> inventory.total() == SocialState.CARRY_LIMIT;
            case RESERVE_SATISFIED -> inventory.total() < SocialState.CARRY_LIMIT && selectedStock >= 6;
            // A known patch may be empty or have the wrong resource. The count alone cannot
            // establish whether the actor had an eligible destination at this earlier time.
            case NO_KNOWN_RESOURCE -> inventory.total() < SocialState.CARRY_LIMIT && selectedStock < 6;
            default -> false;
        };
    }

    static AutonomySystem.Choice responseChoice(Action action) {
        return switch (action) {
            case ACCEPT_PROPOSAL -> AutonomySystem.Choice.VOLUNTARY;
            case REFUSE_PROPOSAL -> AutonomySystem.Choice.REFUSAL;
            case SEEK_SUPPORT -> AutonomySystem.Choice.SEEK_SUPPORT;
            case COMPLY_UNDER_PRESSURE -> AutonomySystem.Choice.PRESSURED_COMPLIANCE;
            default -> AutonomySystem.Choice.NONE;
        };
    }

    public DecisionTrace {
        entries = List.copyOf(entries);
        if (nextSequence < 1 || nextSequence > 1_000_000_000_000L || entries.size() > CAPACITY
                || entries.size() != Math.min(nextSequence - 1, CAPACITY))
            throw new IllegalArgumentException("Invalid decision trace bound/cursor");
        long expected = nextSequence - entries.size(), previousTick = -1;
        for (Entry entry : entries) {
            if (entry.sequence() != expected++ || entry.tick() < previousTick)
                throw new IllegalArgumentException("Unordered decision trace");
            previousTick = entry.tick();
        }
    }

    public static DecisionTrace empty() { return new DecisionTrace(1, List.of()); }

    public DecisionTrace append(long tick, MotivationSystem.Goal goal, Action action, Reason reason,
                                int resident, int patch, long proposal, Context context) {
        ArrayList<Entry> copy = new ArrayList<>(entries);
        if (copy.size() == CAPACITY) copy.removeFirst();
        copy.add(new Entry(nextSequence, tick, goal, action, reason, resident, patch, proposal, context));
        return new DecisionTrace(Math.addExact(nextSequence, 1), copy);
    }

    private static void unit(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1)
            throw new IllegalArgumentException("Decision belief must be in 0..1");
    }
}
