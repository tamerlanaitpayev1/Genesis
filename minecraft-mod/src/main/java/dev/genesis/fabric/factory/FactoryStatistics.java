package dev.genesis.fabric.factory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

/** Gross committed production, with bounded minute history. Transport is neither production nor consumption. */
public final class FactoryStatistics {
    public static final int MAX_IDS = 512, HISTORY_BUCKETS = 32, HISTORY_IDS = 32, MAX_CHARS = 1_048_576;
    private static final Set<String> TYPES = Set.of("item", "fluid", "energy", "event");
    private FactoryStatistics() { }
    public static void record(FactorySession.Batch batch, String type, Map<String, ? extends Number> produced, Map<String, ? extends Number> consumed) {
        recordAt(batch.global, FactoryProduction.now(batch), type, produced, consumed);
    }
    static void recordAt(JsonObject global, long tick, String type, Map<String, ? extends Number> produced, Map<String, ? extends Number> consumed) {
        if (!type.equals("item") && !type.equals("fluid")) throw new IllegalArgumentException("Expected item or fluid statistics");
        recordTyped(global, tick, prefix(type, produced), prefix(type, consumed));
    }
    public static void energy(FactorySession.Batch batch, long produced, long consumed) {
        if (produced < 0 || consumed < 0) throw new IllegalArgumentException("Negative energy statistics");
        recordTyped(batch.global, FactoryProduction.now(batch), produced == 0 ? Map.of() : Map.of("energy:genesis:energy", produced), consumed == 0 ? Map.of() : Map.of("energy:genesis:energy", consumed));
    }
    public static void event(FactorySession.Batch batch, String id, long count) {
        if (count < 0) throw new IllegalArgumentException("Negative event statistics");
        recordTyped(batch.global, FactoryProduction.now(batch), count == 0 ? Map.of() : Map.of(key("event", id), count), Map.of());
    }
    private static Map<String, Long> prefix(String type, Map<String, ? extends Number> values) {
        if (values == null || values.size() > MAX_IDS) throw new IllegalArgumentException("Statistics input exceeds ID limit");
        var result = new TreeMap<String, Long>();
        for (var entry : values.entrySet()) {
            String key = key(type, entry.getKey()); var value = entry.getValue();
            if (value == null || !value.toString().matches("0|[1-9][0-9]*")) throw new IllegalArgumentException("Statistics require nonnegative integral amounts");
            long amount;
            try { amount = Long.parseLong(value.toString()); } catch (NumberFormatException failure) { throw new IllegalArgumentException("Statistics amount exceeds int64", failure); }
            if (amount > 0) result.put(key, amount);
        }
        return result;
    }
    private static String key(String type, String id) {
        if (id == null || id.length() > 150 || !id.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) throw new IllegalArgumentException("Invalid production statistic ID");
        return type + ":" + id;
    }
    private static void recordTyped(JsonObject global, long tick, Map<String, Long> produced, Map<String, Long> consumed) {
        if (tick < 0) throw new IllegalArgumentException("Negative production history time");
        if (produced.isEmpty() && consumed.isEmpty()) return;
        // Batch.global is already an isolated snapshot. Preflight scalar changes instead of copying its bounded history per item.
        var data = global.has("production") ? global.getAsJsonObject("production") : empty();
        var keys = new TreeSet<String>(produced.keySet()); keys.addAll(consumed.keySet());
        var history = data.getAsJsonArray("history"); long bucket = tick / 1200 * 1200;
        JsonObject frame = history.isEmpty() ? null : history.get(history.size() - 1).getAsJsonObject();
        // The level clock can lag its WAL after a crash. Keep history monotonic without inventing a second payment.
        if (frame != null) bucket = Math.max(bucket, frame.get("tick").getAsLong());
        boolean newFrame = frame == null || frame.get("tick").getAsLong() != bucket;
        if (newFrame) frame = frame(bucket);
        var totalChanges = plan(data, keys, produced, consumed, MAX_IDS);
        var frameChanges = plan(frame, keys, produced, consumed, HISTORY_IDS);
        apply(data, totalChanges); apply(frame, frameChanges);
        if (newFrame) { history.add(frame); if (history.size() > HISTORY_BUCKETS) history.remove(0); }
        global.addProperty("version", 2); global.add("production", data);
    }
    private record Changes(Map<String, long[]> totals, Map<String, long[]> overflow) { }
    private static Changes plan(JsonObject target, Set<String> keys, Map<String, Long> produced, Map<String, Long> consumed, int maximum) {
        var result = new Changes(new LinkedHashMap<>(), new LinkedHashMap<>());
        var totals = target.getAsJsonObject("totals"); int size = totals.size();
        for (String key : keys) {
            boolean admitted = totals.has(key) || size < maximum;
            if (admitted && !totals.has(key)) size++;
            String id = admitted ? key : key.substring(0, key.indexOf(':'));
            var updates = admitted ? result.totals : result.overflow;
            var source = admitted ? totals : target.getAsJsonObject("overflow");
            var count = updates.computeIfAbsent(id, ignored -> source.has(id)
                    ? new long[]{source.getAsJsonObject(id).get("produced").getAsLong(), source.getAsJsonObject(id).get("consumed").getAsLong()} : new long[2]);
            count[0] = Math.addExact(count[0], produced.getOrDefault(key, 0L));
            count[1] = Math.addExact(count[1], consumed.getOrDefault(key, 0L));
        }
        return result;
    }
    private static void apply(JsonObject target, Changes changes) {
        for (var pair : Map.of("totals", changes.totals, "overflow", changes.overflow).entrySet())
            for (var entry : pair.getValue().entrySet()) {
                var count = flow(); count.addProperty("produced", entry.getValue()[0]); count.addProperty("consumed", entry.getValue()[1]);
                target.getAsJsonObject(pair.getKey()).add(entry.getKey(), count);
            }
    }
    public static JsonObject empty() {
        var data = frame(0); data.remove("tick"); data.addProperty("version", 1); data.add("history", new JsonArray()); return data;
    }
    private static JsonObject frame(long tick) {
        var frame = new JsonObject(); frame.addProperty("tick", tick); frame.add("totals", new JsonObject());
        var overflow = new JsonObject(); TYPES.stream().sorted().forEach(type -> overflow.add(type, flow())); frame.add("overflow", overflow); return frame;
    }
    private static JsonObject flow() { var result = new JsonObject(); result.addProperty("produced", 0); result.addProperty("consumed", 0); return result; }
    public static long total(JsonObject data, String type, boolean produced) {
        if (!TYPES.contains(type)) throw new IllegalArgumentException("Invalid production quantity type");
        String field = produced ? "produced" : "consumed"; long result = data.getAsJsonObject("overflow").getAsJsonObject(type).get(field).getAsLong();
        for (var entry : data.getAsJsonObject("totals").entrySet()) if (entry.getKey().startsWith(type + ":")) result = Math.addExact(result, entry.getValue().getAsJsonObject().get(field).getAsLong());
        return result;
    }
    public static String summary(JsonObject global) {
        if (!global.has("production")) return "No committed production recorded yet";
        var data = global.getAsJsonObject("production");
        return "items +" + total(data, "item", true) + "/-" + total(data, "item", false)
                + "; fluids +" + total(data, "fluid", true) + "/-" + total(data, "fluid", false)
                + "; energy +" + total(data, "energy", true) + "/-" + total(data, "energy", false)
                + "; event count=" + total(data, "event", true) + "; IDs=" + data.getAsJsonObject("totals").size()
                + "; minute buckets=" + data.getAsJsonArray("history").size();
    }
    public static String describe(JsonObject global, String signal) {
        if (signal == null || signal.length() > 160 || !signal.matches("(item|fluid|energy|event):[a-z0-9_.-]+:[a-z0-9_./-]+"))
            throw new IllegalArgumentException("Use item:<id>, fluid:<id>, energy:genesis:energy or event:<id>");
        if (!global.has("production")) return "No committed production recorded yet";
        var data = global.getAsJsonObject("production"); String type = signal.substring(0, signal.indexOf(':'));
        var total = data.getAsJsonObject("totals").getAsJsonObject(signal);
        if (total == null) return signal + " was not retained individually; aggregate " + type + " overflow=" + data.getAsJsonObject("overflow").get(type);
        var text = new StringBuilder(signal).append(" total +").append(total.get("produced")).append("/-").append(total.get("consumed")).append("; minute buckets: ");
        for (var entry : data.getAsJsonArray("history")) {
            var frame = entry.getAsJsonObject(); var count = frame.getAsJsonObject("totals").getAsJsonObject(signal);
            text.append(frame.get("tick")).append('=');
            if (count != null) text.append('+').append(count.get("produced")).append("/-").append(count.get("consumed"));
            else {
                var overflow = frame.getAsJsonObject("overflow").getAsJsonObject(type);
                text.append(overflow.get("produced").getAsLong() != 0 || overflow.get("consumed").getAsLong() != 0 ? "not retained" : "+0/-0");
            }
            text.append(' ');
        }
        return text.toString();
    }
    public static void validate(JsonObject data) {
        if (data == null || !data.keySet().equals(Set.of("version", "totals", "overflow", "history"))
                || integer(data, "version") != 1 || !data.get("history").isJsonArray() || data.toString().length() > MAX_CHARS)
            throw new IllegalArgumentException("Invalid factory production statistics");
        validateCounters(data, MAX_IDS);
        var history = data.getAsJsonArray("history"); if (history.size() > HISTORY_BUCKETS) throw new IllegalArgumentException("Production history exceeds limit");
        long last = -1;
        for (var element : history) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Invalid production history frame");
            var frame = element.getAsJsonObject();
            if (!frame.keySet().equals(Set.of("tick", "totals", "overflow"))) throw new IllegalArgumentException("Invalid production history fields");
            long tick = integer(frame, "tick"); if (tick % 1200 != 0 || tick <= last) throw new IllegalArgumentException("Production history must be monotonic minute buckets");
            last = tick; validateCounters(frame, HISTORY_IDS);
        }
    }
    private static void validateCounters(JsonObject data, int maximum) {
        if (!data.has("totals") || !data.get("totals").isJsonObject() || !data.has("overflow") || !data.get("overflow").isJsonObject())
            throw new IllegalArgumentException("Invalid production counters");
        var totals = data.getAsJsonObject("totals"); if (totals.size() > maximum) throw new IllegalArgumentException("Too many production IDs");
        for (var entry : totals.entrySet()) {
            if (entry.getKey().length() > 160 || !entry.getKey().matches("(item|fluid|energy|event):[a-z0-9_.-]+:[a-z0-9_./-]+") || !entry.getValue().isJsonObject())
                throw new IllegalArgumentException("Invalid production ID");
            validateFlow(entry.getValue().getAsJsonObject());
        }
        var overflow = data.getAsJsonObject("overflow"); if (!overflow.keySet().equals(TYPES)) throw new IllegalArgumentException("Invalid production overflow units");
        for (var entry : overflow.entrySet()) { if (!entry.getValue().isJsonObject()) throw new IllegalArgumentException("Invalid production overflow"); validateFlow(entry.getValue().getAsJsonObject()); }
    }
    private static void validateFlow(JsonObject flow) {
        if (!flow.keySet().equals(Set.of("produced", "consumed"))) throw new IllegalArgumentException("Invalid production flow");
        integer(flow, "produced"); integer(flow, "consumed");
    }
    private static long integer(JsonObject data, String field) {
        var value = data.get(field);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber() || !value.getAsString().matches("0|[1-9][0-9]*"))
            throw new IllegalArgumentException("Expected nonnegative production integer: " + field);
        try { return Long.parseLong(value.getAsString()); } catch (NumberFormatException failure) { throw new IllegalArgumentException("Production integer exceeds int64", failure); }
    }
}
