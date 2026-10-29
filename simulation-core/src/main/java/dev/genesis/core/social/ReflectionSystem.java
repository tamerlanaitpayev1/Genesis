package dev.genesis.core.social;

import java.util.Objects;

/**
 * Exactly-once incremental processing of personal evidence, with persisted cursors.
 * Only firsthand outcomes involving this resident affect their experiential estimates.
 * Stories, observed strangers and refusal alone do not establish benefit or betrayal.
 */
public record ReflectionSystem(long lastSequence, long lastVerifiedEventId) {
    public ReflectionSystem {
        if (lastSequence < 0 || lastVerifiedEventId < -1) {
            throw new IllegalArgumentException("Invalid reflection cursor");
        }
    }

    public record Result(ReflectionSystem state, KnowledgeBase knowledge,
                         RelationshipGraph relationships, BeliefSystem beliefs) {
        public Result {
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(knowledge, "knowledge");
            Objects.requireNonNull(relationships, "relationships");
            Objects.requireNonNull(beliefs, "beliefs");
        }
    }

    public static ReflectionSystem empty() {
        return new ReflectionSystem(0, -1);
    }

    public Result reflect(PersonalMemory memory, KnowledgeBase knowledge, RelationshipGraph relationships,
                          BeliefSystem beliefs, long tick) {
        Objects.requireNonNull(memory, "memory");
        Objects.requireNonNull(knowledge, "knowledge");
        if (tick < 0 || lastSequence >= memory.nextSequence()
                || lastVerifiedEventId > memory.lastDirectEventId()) {
            throw new IllegalArgumentException("Reflection cursor or tick incompatible with memory");
        }
        relationships = relationships.at(tick);
        beliefs = beliefs.at(tick);
        long sequence = lastSequence;
        long verified = lastVerifiedEventId;
        for (PersonalMemory.Entry entry : memory.entries()) {
            if (entry.observedAt() > tick) throw new IllegalArgumentException("Future memory");
            if (entry.sequence() <= lastSequence) continue;
            sequence = entry.sequence();
            knowledge = knowledge.observe(entry);
            PersonalMemory.Event event = entry.event();
            if (entry.provenance() != PersonalMemory.Provenance.DIRECT || event.id() <= verified) continue;
            verified = event.id();
            int owner = memory.ownerId();
            int other = event.actor() == owner ? event.target() : event.actor();
            if (other < 0 || (owner != event.actor() && owner != event.target())) continue;
            double trust = 0;
            double gratitude = 0;
            double cooperation = 0;
            double exchange = 0;
            switch (event.kind()) {
                case GIFT -> {
                    if (owner == event.target() && ((long) event.food() + event.water()) > 0) {
                        trust = 0.08;
                        gratitude = 0.12;
                        cooperation = 0.5;
                    }
                }
                case TRADE -> {
                    if (((long) event.food() + event.water()) > 0) {
                        trust = 0.04;
                        cooperation = 0.25;
                        exchange = 0.5;
                    }
                }
                case PROMISE_KEPT -> {
                    if (owner == event.target()) {
                        trust = 0.06;
                        cooperation = 0.25;
                    }
                }
                case PROMISE_BROKEN -> {
                    if (owner == event.target()) {
                        trust = -0.06;
                        cooperation = -0.25;
                    }
                }
                default -> { }
            }
            // Old unprocessed experiences carry less evidence, rather than looking newly experienced.
            double ageWeight = StrictMath.exp(-(tick - entry.observedAt()) / BeliefSystem.DECAY_TICKS);
            if (trust != 0 || gratitude != 0) {
                relationships = relationships.apply(other, trust * ageWeight, gratitude * ageWeight, tick);
            }
            if (cooperation != 0) {
                beliefs = beliefs.observe(BeliefSystem.Topic.COOPERATION, cooperation * ageWeight, tick);
            }
            if (exchange != 0) {
                beliefs = beliefs.observe(BeliefSystem.Topic.EXCHANGE_BENEFIT, exchange * ageWeight, tick);
            }
        }
        return new Result(new ReflectionSystem(sequence, verified), knowledge, relationships, beliefs);
    }
}
