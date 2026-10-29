package dev.genesis.core.social;

import java.util.Objects;

import dev.genesis.core.social.SocialState.Inventory;

/** Atomic exchange arithmetic. The world separately checks distance, identity and recipient consent. */
public final class SocialInteraction {
    private SocialInteraction() { }

    public enum Outcome { ACCEPTED, REFUSED, INVALID, DUPLICATE }

    /** One monotonic operation ID identifies a complete gift, request or barter, never an individual leg. */
    public record Proposal(
            long id, int initiator, int recipient, Inventory offered, Inventory requested) {
        public Proposal {
            if (id < 1 || initiator < 0 || recipient < 0)
                throw new IllegalArgumentException("Invalid proposal identity");
            Objects.requireNonNull(offered, "offered");
            Objects.requireNonNull(requested, "requested");
            if (offered.total() + requested.total() == 0)
                throw new IllegalArgumentException("Empty exchange");
        }
    }

    public record Result(Outcome outcome, Inventory initiatorInventory, Inventory recipientInventory) { }

    /** Returns both resulting inventories together; a refused/invalid action leaves both untouched. */
    public static Result resolve(Proposal proposal, Inventory initiator, Inventory recipient, boolean consent) {
        Objects.requireNonNull(proposal, "proposal");
        Objects.requireNonNull(initiator, "initiator");
        Objects.requireNonNull(recipient, "recipient");
        if (proposal.initiator() == proposal.recipient() || !initiator.contains(proposal.offered())
                || !recipient.contains(proposal.requested()))
            return new Result(Outcome.INVALID, initiator, recipient);
        Inventory first = initiator.minus(proposal.offered()).plus(proposal.requested());
        Inventory second = recipient.minus(proposal.requested()).plus(proposal.offered());
        if (first.total() > SocialState.CARRY_LIMIT || second.total() > SocialState.CARRY_LIMIT)
            return new Result(Outcome.INVALID, initiator, recipient);
        return consent ? new Result(Outcome.ACCEPTED, first, second)
                : new Result(Outcome.REFUSED, initiator, recipient);
    }
}
