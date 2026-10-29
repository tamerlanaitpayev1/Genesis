package dev.genesis.fabric.performance;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.runtime.TickBudget;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** Finite operation caps; no heap detection or claim that an individual operation can be preempted. */
public record PerformanceConfig(String profile, int scanCellsPerTick, int pathProbesPerTick,
                                int machineOperationsPerTick, int structuralNodesPerTick, int metricSamples) {
    private static final Set<String> FIELDS = Set.of("profile", "scanCellsPerTick", "pathProbesPerTick",
            "machineOperationsPerTick", "structuralNodesPerTick", "metricSamples");

    public PerformanceConfig {
        if (!Set.of("low", "balanced", "custom").contains(profile)) throw new IllegalArgumentException("Unknown profile");
        range("scanCellsPerTick", scanCellsPerTick, 64, 65536);
        range("pathProbesPerTick", pathProbesPerTick, 1, 64);
        range("machineOperationsPerTick", machineOperationsPerTick, 1, 256);
        range("structuralNodesPerTick", structuralNodesPerTick, 16, 4096);
        range("metricSamples", metricSamples, 32, 4096);
    }

    public static PerformanceConfig balanced() { return new PerformanceConfig("balanced", 4096, 8, 16, 256, 512); }
    public static PerformanceConfig low() { return new PerformanceConfig("low", 1024, 4, 4, 64, 256); }
    public TickBudget createBudget() {
        return new TickBudget(Map.of(TickBudget.Kind.SCAN_CELL, scanCellsPerTick,
                TickBudget.Kind.PATH_PROBE, pathProbesPerTick, TickBudget.Kind.MACHINE_OPERATION, machineOperationsPerTick,
                TickBudget.Kind.STRUCTURE_NODE, structuralNodesPerTick));
    }

    /** Missing means defaults. Invalid files are preserved, never silently rewritten. */
    public static PerformanceConfig load(Path file, Consumer<String> diagnostic) {
        if (!Files.exists(file)) return balanced();
        try {
            if (Files.size(file) > 16_384) throw new IllegalArgumentException("Config exceeds 16 KiB");
            var element = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (!element.isJsonObject()) throw new IllegalArgumentException("Expected JSON object");
            JsonObject object = element.getAsJsonObject();
            if (!FIELDS.containsAll(object.keySet())) throw new IllegalArgumentException("Unknown config field");
            if (!object.has("profile") || !object.get("profile").isJsonPrimitive()
                    || !object.getAsJsonPrimitive("profile").isString()) throw new IllegalArgumentException("Missing profile");
            String profile = object.get("profile").getAsString();
            if (profile.equals("low") || profile.equals("balanced")) {
                if (object.size() != 1) throw new IllegalArgumentException("Use custom profile for explicit caps");
                return profile.equals("low") ? low() : balanced();
            }
            if (!profile.equals("custom") || !object.keySet().equals(FIELDS)) throw new IllegalArgumentException("Custom requires all caps");
            return new PerformanceConfig(profile, integer(object, "scanCellsPerTick"), integer(object, "pathProbesPerTick"),
                    integer(object, "machineOperationsPerTick"), integer(object, "structuralNodesPerTick"), integer(object, "metricSamples"));
        } catch (IOException | RuntimeException error) {
            diagnostic.accept("Genesis performance config rejected; balanced defaults used; file preserved: " + file + " (" + error.getMessage() + ")");
            return balanced();
        }
    }

    private static int integer(JsonObject object, String key) {
        var value = object.get(key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !value.toString().matches("[0-9]+")) throw new IllegalArgumentException("Expected integer: " + key);
        return value.getAsBigDecimal().intValueExact();
    }
    private static void range(String key, int value, int min, int max) {
        if (value < min || value > max) throw new IllegalArgumentException(key + " must be " + min + ".." + max);
    }
}
