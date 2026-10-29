package dev.genesis.fabric.factory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.genesis.core.factory.circuit.CircuitLogic;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import static dev.genesis.core.factory.circuit.CircuitLogic.*;

/** Strict namespaced circuit persistence; display/configuration never contains an item inventory. */
public record FactorySignalConfig(String type, String channel, JsonObject program, Signals output, boolean known) {
    public static final String NAMESPACE = "circuit";
    private static final Set<String> TYPES = Set.of("wire", "constant", "arithmetic", "decider", "reader", "gate");
    public FactorySignalConfig {
        if (!TYPES.contains(type) || !Set.of("red", "green").contains(channel)) throw new IllegalArgumentException("Invalid circuit type/channel");
        program = program.deepCopy(); validateProgram(type, program);
        if (output == null) throw new IllegalArgumentException("Missing circuit output");
    }
    @Override public JsonObject program() { return program.deepCopy(); }
    public FactorySignalConfig withOutput(Signals next, boolean available) { return new FactorySignalConfig(type, channel, program, next, available); }
    public FactorySignalConfig withChannel(String next) { return new FactorySignalConfig(type, next, program, Signals.empty(), !type.equals("reader")); }
    public Signals evaluate(Signals input) {
        return switch (type) {
            case "constant" -> signals(program.getAsJsonObject("signals"));
            case "arithmetic" -> arithmetic(program).evaluate(input);
            case "decider" -> decider(program).evaluate(input);
            default -> throw new IllegalArgumentException("Not a combinator");
        };
    }
    public Condition condition() { return condition(program); }
    public String readerMode() { return text(program, "mode"); }
    public JsonObject encode() {
        var result = configuration(); result.add("output", signals(output)); result.addProperty("known", known); return result;
    }
    public JsonObject configuration() {
        var result = new JsonObject(); result.addProperty("version", 1); result.addProperty("type", type);
        result.addProperty("channel", channel); result.add("program", program.deepCopy()); return result;
    }
    public static void validate(JsonObject value) { decode(value); }
    public static FactorySignalConfig decode(JsonObject value) {
        keys(value, Set.of("version", "type", "channel", "program", "output", "known"));
        if (integer(value.get("version")) != 1 || !value.get("program").isJsonObject()
                || !value.get("output").isJsonObject() || !value.get("known").isJsonPrimitive()
                || !value.getAsJsonPrimitive("known").isBoolean()) throw new IllegalArgumentException("Invalid circuit version/fields");
        return new FactorySignalConfig(text(value, "type"), text(value, "channel"), value.getAsJsonObject("program"),
                signals(value.getAsJsonObject("output")), value.get("known").getAsBoolean());
    }
    public static FactorySignalConfig configuration(JsonObject value) {
        keys(value, Set.of("version", "type", "channel", "program"));
        var full = value.deepCopy(); full.add("output", new JsonObject()); full.addProperty("known", !text(value, "type").equals("reader")); return decode(full);
    }
    public static FactorySignalConfig get(FactoryNodeState node, String blockKind) {
        if (node.data.has(NAMESPACE)) {
            if (!node.data.get(NAMESPACE).isJsonObject()) throw new IllegalArgumentException("Circuit namespace must be an object");
            return decode(node.data.getAsJsonObject(NAMESPACE));
        }
        return defaults(blockKind);
    }
    public static void put(FactoryNodeState node, FactorySignalConfig value) { node.data.add(NAMESPACE, value.encode()); }
    public static FactorySignalConfig defaults(String kind) {
        var program = new JsonObject(); String type;
        switch (kind) {
            case "signal_wire" -> type = "wire";
            case "constant_combinator" -> { type = "constant"; program.add("signals", new JsonObject()); }
            case "arithmetic_combinator" -> {
                type = "arithmetic"; program.add("left", operand(Operand.channel("virtual:genesis:a")));
                program.addProperty("operator", "add"); program.add("right", operand(Operand.value(0)));
                program.addProperty("output", "virtual:genesis:a");
            }
            case "decider_combinator" -> {
                type = "decider"; program = condition(new Condition(Operand.channel("virtual:genesis:a"), Comparison.GREATER, Operand.value(0)));
                program.addProperty("output", "virtual:genesis:a"); program.addProperty("copy", false);
            }
            case "signal_reader" -> { type = "reader"; program.addProperty("mode", "items"); }
            default -> { type = "gate"; program = condition(new Condition(Operand.channel("virtual:genesis:a"), Comparison.GREATER, Operand.value(0))); }
        }
        return new FactorySignalConfig(type, "red", program, Signals.empty(), !type.equals("reader"));
    }
    public static boolean matchesKind(String kind, String type) {
        return switch (kind) {
            case "signal_wire" -> type.equals("wire"); case "constant_combinator" -> type.equals("constant");
            case "arithmetic_combinator" -> type.equals("arithmetic"); case "decider_combinator" -> type.equals("decider");
            case "signal_reader" -> type.equals("reader"); default -> type.equals("gate");
        };
    }
    public static Signals signals(JsonObject value) {
        if (value.size() > MAX_SIGNALS) throw new IllegalArgumentException("More than 32 circuit signals");
        var result = new TreeMap<String, Integer>(); value.entrySet().forEach(entry -> result.put(signal(entry.getKey()), integer(entry.getValue())));
        return new Signals(result);
    }
    public static JsonObject signals(Signals value) {
        var result = new JsonObject(); value.values().forEach(result::addProperty); return result;
    }
    public static JsonObject operand(Operand operand) {
        var result = new JsonObject();
        if (operand.constant() != null) result.addProperty("constant", operand.constant()); else result.addProperty("signal", operand.signal());
        return result;
    }
    public static JsonObject condition(Condition condition) {
        var result = new JsonObject(); result.add("left", operand(condition.left())); result.add("right", operand(condition.right()));
        result.addProperty("comparison", condition.comparison().name().toLowerCase(Locale.ROOT)); return result;
    }
    private static Operand operand(JsonElement value) {
        if (value == null || !value.isJsonObject()) throw new IllegalArgumentException("Circuit operand must be an object");
        var object = value.getAsJsonObject();
        if (object.keySet().equals(Set.of("constant"))) return Operand.value(integer(object.get("constant")));
        keys(object, Set.of("signal")); return Operand.channel(text(object, "signal"));
    }
    private static Arithmetic arithmetic(JsonObject value) {
        return new Arithmetic(operand(value.get("left")), Operator.valueOf(text(value, "operator").toUpperCase(Locale.ROOT)),
                operand(value.get("right")), text(value, "output"));
    }
    private static Condition condition(JsonObject value) {
        return new Condition(operand(value.get("left")), Comparison.valueOf(text(value, "comparison").toUpperCase(Locale.ROOT)), operand(value.get("right")));
    }
    private static Decider decider(JsonObject value) {
        if (!value.get("copy").isJsonPrimitive() || !value.getAsJsonPrimitive("copy").isBoolean()) throw new IllegalArgumentException("Circuit copy must be boolean");
        return new Decider(condition(value), text(value, "output"), value.get("copy").getAsBoolean());
    }
    private static void validateProgram(String type, JsonObject value) {
        switch (type) {
            case "wire" -> keys(value, Set.of());
            case "constant" -> { keys(value, Set.of("signals")); if (!value.get("signals").isJsonObject()) throw new IllegalArgumentException("Constant signals must be an object"); signals(value.getAsJsonObject("signals")); }
            case "arithmetic" -> { keys(value, Set.of("left", "operator", "right", "output")); arithmetic(value); }
            case "decider" -> { keys(value, Set.of("left", "comparison", "right", "output", "copy")); decider(value); }
            case "reader" -> { keys(value, Set.of("mode")); if (!Set.of("items", "fluids", "energy", "all").contains(text(value, "mode"))) throw new IllegalArgumentException("Invalid circuit reader mode"); }
            case "gate" -> { keys(value, Set.of("left", "comparison", "right")); condition(value); }
            default -> throw new IllegalArgumentException("Unknown circuit type");
        }
    }
    private static void keys(JsonObject value, Set<String> expected) {
        if (value == null || !value.keySet().equals(expected)) throw new IllegalArgumentException("Unexpected circuit fields; expected " + expected);
    }
    private static String text(JsonObject value, String key) {
        JsonElement element = value.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Circuit field must be a string: " + key);
        String result = element.getAsString(); if (result.length() > 160) throw new IllegalArgumentException("Circuit string is too long"); return result;
    }
    private static int integer(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !value.toString().matches("-?(0|[1-9][0-9]*)")) throw new IllegalArgumentException("Circuit integer required");
        try { return Integer.parseInt(value.toString()); } catch (NumberFormatException error) { throw new IllegalArgumentException("Circuit integer out of range", error); }
    }
}
