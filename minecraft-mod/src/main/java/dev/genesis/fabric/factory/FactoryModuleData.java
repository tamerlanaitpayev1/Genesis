package dev.genesis.fabric.factory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.Set;

/** Structural limits before deep copying module snapshots; modules additionally validate their own schema. */
public final class FactoryModuleData {
    public static final int MAX_CHARS = 32_768;
    private static final Set<String> MODULES = Set.of("thermal", "circuit", "rail", "logistics", "blueprint",
            "ports", "mining", "science", "defense", "equipment", "rocket", "statistics", "beacon");
    private FactoryModuleData() { }
    public static void validate(JsonObject data) {
        if (data == null || !MODULES.containsAll(data.keySet())) throw new IllegalArgumentException("Unknown factory module");
        record Entry(JsonElement value, int depth) { }
        var queue = new ArrayDeque<Entry>(); queue.add(new Entry(data, 0)); int elements = 0;
        while (!queue.isEmpty()) {
            Entry next = queue.removeFirst();
            if (++elements > 2048 || next.depth > 8 || next.value == null || next.value.isJsonNull())
                throw new IllegalArgumentException("Factory module structure exceeds limits");
            if (next.value.isJsonObject()) {
                var object = next.value.getAsJsonObject();
                if (object.size() > 256) throw new IllegalArgumentException("Factory module object exceeds limits");
                for (var member : object.entrySet()) {
                    if (member.getKey().isEmpty() || member.getKey().length() > 160) throw new IllegalArgumentException("Invalid module key");
                    queue.add(new Entry(member.getValue(), next.depth + 1));
                }
            } else if (next.value.isJsonArray()) {
                if (next.value.getAsJsonArray().size() > 256) throw new IllegalArgumentException("Factory module array exceeds limits");
                next.value.getAsJsonArray().forEach(value -> queue.add(new Entry(value, next.depth + 1)));
            } else if (next.value.getAsJsonPrimitive().isString() && next.value.getAsString().length() > 4096)
                throw new IllegalArgumentException("Factory module text exceeds limits");
        }
        if (data.toString().length() > MAX_CHARS) throw new IllegalArgumentException("Factory module state exceeds 32 KiB characters");
        for (var entry : data.entrySet()) if (!entry.getValue().isJsonObject()) throw new IllegalArgumentException("Module must be an object");
        if (data.has("thermal")) FactoryThermal.validate(data.getAsJsonObject("thermal"));
        if (data.has("circuit")) FactorySignalConfig.validate(data.getAsJsonObject("circuit"));
        if (data.has("rail")) dev.genesis.fabric.factory.rail.RailState.decode(data.getAsJsonObject("rail"));
        if (data.has("beacon")) FactoryAdvanced.validateBeacon(data.getAsJsonObject("beacon"));
        if (data.has("ports")) FactoryPorts.validate(data.getAsJsonObject("ports"));
        if (data.has("science")) FactoryResearchQueue.validate(data.getAsJsonObject("science"));
        if (data.has("blueprint")) FactoryConstruction.validate(data.getAsJsonObject("blueprint"));
        if (data.has("defense")) FactoryDefense.validate(data.getAsJsonObject("defense"));
        if (data.has("statistics")) FactoryEnvironment.validateStatistics(data.getAsJsonObject("statistics"));
    }
    public static long integer(JsonObject object, String key, long minimum, long maximum) {
        var value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("Expected integer: " + key);
        try {
            long number = value.getAsBigDecimal().longValueExact();
            if (number < minimum || number > maximum) throw new IllegalArgumentException("Integer out of bounds: " + key);
            return number;
        } catch (ArithmeticException error) { throw new IllegalArgumentException("Invalid integer: " + key, error); }
    }
}
