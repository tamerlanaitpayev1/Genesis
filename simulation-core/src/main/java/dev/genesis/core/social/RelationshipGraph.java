package dev.genesis.core.social;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/** Directional, neutral-start empirical estimates, not personality labels. */
public record RelationshipGraph(Map<Integer, Relationship> relationships) {
    public static final int CAPACITY = 100;
    public static final double DECAY_TICKS = 8192.0;

    public record Relationship(double trust, double gratitude, long updatedAt) {
        public Relationship {
            bounded(trust);
            bounded(gratitude);
            if (updatedAt < 0) throw new IllegalArgumentException("Negative relationship time");
        }

        public Relationship at(long tick) {
            if (tick < updatedAt) throw new IllegalArgumentException("Relationship time reversal");
            double decay = StrictMath.exp(-(tick - updatedAt) / DECAY_TICKS);
            return new Relationship(trust * decay, gratitude * decay, tick);
        }
    }

    public RelationshipGraph {
        TreeMap<Integer, Relationship> copy = new TreeMap<>(relationships);
        if (copy.size() > CAPACITY) throw new IllegalArgumentException("Too many relationships");
        copy.forEach((id, relationship) -> {
            PersonalMemory.resident(id);
            if (relationship == null) throw new IllegalArgumentException("Missing relationship");
        });
        relationships = Collections.unmodifiableMap(copy);
    }

    public static RelationshipGraph empty() {
        return new RelationshipGraph(Map.of());
    }

    public Relationship get(int otherId) {
        PersonalMemory.resident(otherId);
        return relationships.getOrDefault(otherId, new Relationship(0, 0, 0));
    }

    public RelationshipGraph at(long tick) {
        if (tick < 0) throw new IllegalArgumentException("Negative relationship time");
        TreeMap<Integer, Relationship> result = new TreeMap<>();
        relationships.forEach((id, value) -> result.put(id, value.at(tick)));
        return new RelationshipGraph(result);
    }

    public RelationshipGraph apply(int otherId, double trustDelta, double gratitudeDelta, long tick) {
        PersonalMemory.resident(otherId);
        bounded(trustDelta);
        bounded(gratitudeDelta);
        Relationship before = get(otherId).at(tick);
        TreeMap<Integer, Relationship> result = new TreeMap<>(relationships);
        result.put(otherId, new Relationship(clamp(before.trust() + trustDelta),
                clamp(before.gratitude() + gratitudeDelta), tick));
        return new RelationshipGraph(result);
    }

    private static void bounded(double value) {
        if (!Double.isFinite(value) || value < -1 || value > 1) {
            throw new IllegalArgumentException("Relationship value outside -1..1");
        }
    }

    private static double clamp(double value) {
        return Math.max(-1, Math.min(1, value));
    }
}
