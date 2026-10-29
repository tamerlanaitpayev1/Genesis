package dev.genesis.core.social;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Local claims with provenance; absence means unknown, not false. No global world lookup. */
public record KnowledgeBase(List<Claim> claims) {
    public static final int CAPACITY = 64;

    public record Claim(long eventId, PersonalMemory.Event event, PersonalMemory.Provenance provenance,
                        int source, long learnedAt, double confidence) {
        public Claim {
            Objects.requireNonNull(event, "event");
            Objects.requireNonNull(provenance, "provenance");
            PersonalMemory.resident(source);
            if (eventId != event.id() || learnedAt < event.tick()
                    || !Double.isFinite(confidence)
                    || confidence != (provenance == PersonalMemory.Provenance.DIRECT ? 1.0 : 0.25)
                    || (provenance == PersonalMemory.Provenance.DIRECT && !event.visibleTo(source))) {
                throw new IllegalArgumentException("Invalid knowledge provenance or confidence");
            }
        }

        public boolean verified() {
            return provenance == PersonalMemory.Provenance.DIRECT;
        }
    }

    public KnowledgeBase {
        claims = List.copyOf(claims);
        HashSet<Long> ids = new HashSet<>();
        if (claims.size() > CAPACITY) throw new IllegalArgumentException("Knowledge capacity exceeded");
        for (Claim claim : claims) {
            if (!ids.add(claim.eventId())) throw new IllegalArgumentException("Duplicate knowledge event");
        }
    }

    public static KnowledgeBase empty() {
        return new KnowledgeBase(List.of());
    }

    public Optional<Claim> find(long eventId) {
        return claims.stream().filter(claim -> claim.eventId() == eventId).findFirst();
    }

    public KnowledgeBase observe(PersonalMemory.Entry entry) {
        ArrayList<Claim> result = new ArrayList<>(claims);
        for (int index = 0; index < result.size(); index++) {
            Claim previous = result.get(index);
            if (previous.eventId() != entry.event().id()) continue;
            if (!previous.event().equals(entry.event())) {
                throw new IllegalArgumentException("Conflicting event identity");
            }
            if (previous.verified() || entry.provenance() == PersonalMemory.Provenance.HEARSAY) return this;
            result.remove(index); // A new firsthand observation can verify a story.
            break;
        }
        if (result.size() == CAPACITY) result.removeFirst();
        result.add(new Claim(entry.event().id(), entry.event(), entry.provenance(), entry.source(),
                entry.observedAt(), entry.provenance() == PersonalMemory.Provenance.DIRECT ? 1.0 : 0.25));
        return new KnowledgeBase(result);
    }
}
