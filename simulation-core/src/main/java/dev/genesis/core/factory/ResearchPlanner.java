package dev.genesis.core.factory;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Atomic science payment; rebuilding State from saved maps preserves exactly the remaining cost. */
public final class ResearchPlanner {
    private ResearchPlanner() { }

    public record State(Set<String> unlocked, Map<String, Map<String, Integer>> paid) {
        public State {
            unlocked = ResearchCatalog.validateUnlocked(unlocked);
            Objects.requireNonNull(paid, "paid");
            TreeMap<String, Map<String, Integer>> copy = new TreeMap<>();
            for (var entry : paid.entrySet()) {
                ResearchCatalog.Technology tech = ResearchCatalog.technology(entry.getKey())
                        .orElseThrow(() -> new IllegalArgumentException("Unknown research " + entry.getKey()));
                if (unlocked.contains(tech.id())) throw new IllegalArgumentException("Completed research must not retain a payment");
                if (!unlocked.containsAll(tech.prerequisites())) throw new IllegalArgumentException("Research prerequisites not met");
                Map<String, Integer> progress = FactoryValidation.counts(entry.getValue(), true, true);
                progress.forEach((item, count) -> {
                    if (count > tech.scienceCost().getOrDefault(item, 0)) throw new IllegalArgumentException("Excess or unrelated science payment");
                });
                if (progress.equals(tech.scienceCost())) throw new IllegalArgumentException("Fully paid research must be unlocked");
                copy.put(tech.id(), progress);
            }
            paid = Collections.unmodifiableMap(copy);
        }

        public static State initial() { return new State(Set.of(), Map.of()); }
    }

    public record ResearchPlan(State stateAfter, Map<String, Integer> stockAfter, boolean completed) {
        public ResearchPlan {
            Objects.requireNonNull(stateAfter, "stateAfter");
            stockAfter = FactoryValidation.counts(stockAfter, false, false);
        }
    }

    /** A deterministic partial payment, capped by total packs across all science types. */
    public static Optional<ResearchPlan> contribute(State state, String technologyId,
                                                     Map<String, Integer> stock, int maxPacks) {
        Objects.requireNonNull(state, "state");
        Map<String, Integer> available = FactoryValidation.counts(stock, false, false);
        FactoryValidation.positive(maxPacks, "maxPacks");
        Optional<ResearchCatalog.Technology> found = ResearchCatalog.technology(technologyId);
        if (found.isEmpty() || state.unlocked().contains(technologyId)) return Optional.empty();
        ResearchCatalog.Technology tech = found.get();
        if (!state.unlocked().containsAll(tech.prerequisites())) return Optional.empty();
        TreeMap<String, Integer> progress = new TreeMap<>(state.paid().getOrDefault(tech.id(), Map.of()));
        TreeMap<String, Integer> payment = new TreeMap<>();
        int remaining = maxPacks;
        for (var entry : tech.scienceCost().entrySet()) {
            int due = entry.getValue() - progress.getOrDefault(entry.getKey(), 0);
            int count = Math.min(remaining, Math.min(due, available.getOrDefault(entry.getKey(), 0)));
            if (count > 0) {
                payment.put(entry.getKey(), count);
                progress.put(entry.getKey(), progress.getOrDefault(entry.getKey(), 0) + count);
                remaining -= count;
            }
        }
        if (payment.isEmpty()) return Optional.empty();
        boolean completed = progress.equals(tech.scienceCost());
        TreeSet<String> unlocked = new TreeSet<>(state.unlocked());
        TreeMap<String, Map<String, Integer>> paid = new TreeMap<>(state.paid());
        if (completed) { unlocked.add(tech.id()); paid.remove(tech.id()); }
        else paid.put(tech.id(), progress);
        return Optional.of(new ResearchPlan(new State(unlocked, paid), FactoryPlanner.consume(available, payment), completed));
    }
}
