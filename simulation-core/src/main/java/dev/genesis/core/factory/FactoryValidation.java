package dev.genesis.core.factory;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Shared, deterministic defensive copies. Zero stock is represented by an absent key. */
final class FactoryValidation {
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");

    private FactoryValidation() { }

    static String id(String value) {
        Objects.requireNonNull(value, "identifier");
        if (!ID.matcher(value).matches()) throw new IllegalArgumentException("Invalid namespaced identifier: " + value);
        return value;
    }

    static Map<String, Integer> counts(Map<String, Integer> values, boolean positive, boolean nonempty) {
        Objects.requireNonNull(values, "counts");
        TreeMap<String, Integer> result = new TreeMap<>();
        values.forEach((key, value) -> {
            id(key);
            Objects.requireNonNull(value, "count");
            if (value < (positive ? 1 : 0)) throw new IllegalArgumentException("Invalid count for " + key);
            if (value != 0) result.put(key, value);
        });
        if (nonempty && result.isEmpty()) throw new IllegalArgumentException("At least one resource is required");
        return Collections.unmodifiableMap(result);
    }

    static Set<String> ids(Set<String> values) {
        Objects.requireNonNull(values, "identifiers");
        TreeSet<String> result = new TreeSet<>();
        values.forEach(value -> result.add(id(value)));
        return Collections.unmodifiableSet(result);
    }

    static void nonnegative(int value, String name) {
        if (value < 0) throw new IllegalArgumentException(name + " must not be negative");
    }

    static void positive(int value, String name) {
        if (value < 1) throw new IllegalArgumentException(name + " must be positive");
    }

    static long total(Map<String, Integer> stock) {
        long total = 0;
        for (int count : stock.values()) total += count;
        return total;
    }
}
