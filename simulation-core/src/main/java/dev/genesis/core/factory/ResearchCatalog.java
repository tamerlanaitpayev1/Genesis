package dev.genesis.core.factory;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** Small acyclic technology graph. Costs are permanently consumed science items, never a possession check. */
public final class ResearchCatalog {
    public static final String AUTOMATION = "genesis:automation";
    public static final String LOGISTICS = "genesis:logistics";
    public static final String STEEL_PROCESSING = "genesis:steel_processing";
    public static final String OIL_PROCESSING = "genesis:oil_processing";
    public static final String ADVANCED_ELECTRONICS = "genesis:advanced_electronics";
    public static final String NUCLEAR_PROCESSING = "genesis:nuclear_processing";
    public static final String RED = "genesis:science_red";
    public static final String GREEN = "genesis:science_green";
    public static final String BLUE = "genesis:science_blue";
    public static final String MILITARY = "genesis:science_military", PRODUCTION = "genesis:science_production",
            HIGHTECH = "genesis:science_hightech", SPACE = "genesis:science_space";

    public record Technology(String id, Set<String> prerequisites, Map<String, Integer> scienceCost) {
        public Technology {
            FactoryValidation.id(id);
            prerequisites = FactoryValidation.ids(prerequisites);
            scienceCost = FactoryValidation.counts(scienceCost, true, true);
            if (prerequisites.contains(id)) throw new IllegalArgumentException("A technology cannot require itself");
            if (!Set.of(RED, GREEN, BLUE, MILITARY, PRODUCTION, HIGHTECH, SPACE).containsAll(scienceCost.keySet())) throw new IllegalArgumentException("Unknown science item");
        }
    }

    private static final Map<String, Technology> TECHNOLOGIES = create();

    private ResearchCatalog() { }

    public static Optional<Technology> technology(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(TECHNOLOGIES.get(id));
    }

    public static Map<String, Technology> all() { return TECHNOLOGIES; }

    /** Accepts only this catalog and a dependency-closed set, including when restoring a saved state. */
    static Set<String> validateUnlocked(Set<String> unlocked) {
        Set<String> copy = FactoryValidation.ids(unlocked);
        for (String id : copy) {
            Technology tech = technology(id).orElseThrow(() -> new IllegalArgumentException("Unknown technology " + id));
            if (!copy.containsAll(tech.prerequisites())) throw new IllegalArgumentException("Missing prerequisite for " + id);
        }
        return copy;
    }

    private static Map<String, Technology> create() {
        TreeMap<String, Technology> result = new TreeMap<>();
        add(result, new Technology(AUTOMATION, Set.of(), Map.of(RED, 10)));
        add(result, new Technology(LOGISTICS, Set.of(AUTOMATION), Map.of(RED, 10, GREEN, 10)));
        add(result, new Technology(STEEL_PROCESSING, Set.of(AUTOMATION), Map.of(RED, 15)));
        add(result, new Technology(OIL_PROCESSING, Set.of(AUTOMATION, STEEL_PROCESSING), Map.of(RED, 25, GREEN, 15)));
        add(result, new Technology(ADVANCED_ELECTRONICS, Set.of(OIL_PROCESSING), Map.of(RED, 30, GREEN, 25)));
        add(result, new Technology(NUCLEAR_PROCESSING, Set.of(ADVANCED_ELECTRONICS), Map.of(RED, 40, GREEN, 40, BLUE, 30)));
        add(result, new Technology("genesis:military_engineering", Set.of(STEEL_PROCESSING, LOGISTICS), Map.of(RED,20,GREEN,20,MILITARY,20)));
        add(result, new Technology("genesis:production_engineering", Set.of(ADVANCED_ELECTRONICS), Map.of(RED,30,GREEN,30,BLUE,20,PRODUCTION,20)));
        add(result, new Technology("genesis:high_technology", Set.of(ADVANCED_ELECTRONICS), Map.of(RED,30,GREEN,30,BLUE,20,HIGHTECH,20)));
        add(result, new Technology("genesis:rocket_engineering", Set.of("genesis:production_engineering","genesis:high_technology"), Map.of(RED,40,GREEN,40,BLUE,40,PRODUCTION,30,HIGHTECH,30)));
        add(result, new Technology("genesis:orbital_engineering", Set.of("genesis:rocket_engineering"), Map.of(SPACE,100,HIGHTECH,50)));
        Set<String> resolved = new HashSet<>();
        while (resolved.size() != result.size()) {
            int previous = resolved.size();
            result.values().stream().filter(tech -> resolved.containsAll(tech.prerequisites())).forEach(tech -> resolved.add(tech.id()));
            if (resolved.size() == previous) throw new IllegalStateException("Missing or cyclic technology prerequisite");
        }
        return Collections.unmodifiableMap(result);
    }

    private static void add(Map<String, Technology> result, Technology tech) {
        if (result.putIfAbsent(tech.id(), tech) != null) throw new IllegalStateException("Duplicate technology " + tech.id());
    }
}
