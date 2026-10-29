package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentEquipment;
import dev.genesis.core.agent.AgentPerception;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.core.biology.EnvironmentalBurden;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** Strict immutable personal facts; legacy defaults belong in a versioned migration, never in these readers. */
public final class LiveAgentFactsJson {
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private LiveAgentFactsJson() { }

    public static JsonObject json(AgentPerception.WitnessMemory state) { return JSON.toJsonTree(state).getAsJsonObject(); }
    public static JsonObject json(AgentEquipment.Snapshot state) { return JSON.toJsonTree(state).getAsJsonObject(); }
    public static JsonObject json(EnvironmentalBurden.State state) { return JSON.toJsonTree(state).getAsJsonObject(); }

    public static AgentEquipment.Snapshot equipment(JsonElement input) {
        var value = object(input, Set.of("known", "remainingUses"));
        var tools = boundedObject(value.get("remainingUses"), AgentEquipment.MAX_EQUIPPED_TOOLS);
        var uses = new LinkedHashMap<String, Integer>();
        tools.entrySet().forEach(entry -> uses.put(entry.getKey(), (int) integer(entry.getValue(), 1, Integer.MAX_VALUE)));
        return new AgentEquipment.Snapshot(bool(value.get("known")), uses);
    }

    public static EnvironmentalBurden.State burden(JsonElement input) {
        var value = object(input, Set.of("version", "load"));
        return new EnvironmentalBurden.State((int) integer(value.get("version"), 1, EnvironmentalBurden.VERSION),
                (int) integer(value.get("load"), 0, EnvironmentalBurden.MAX_LOAD));
    }

    public static AgentPerception.WitnessMemory witness(JsonElement input, String owner, long tick) {
        var value = object(input, Set.of("ownerId", "nextSequence", "events"));
        var memory = new AgentPerception.WitnessMemory(string(value.get("ownerId")),
                integer(value.get("nextSequence"), 1, Long.MAX_VALUE), events(value.get("events"), AgentPerception.MAX_EVENTS));
        if (!owner.equals(memory.ownerId())) throw invalid("witness owner mismatch");
        AgentPerception.eventsFor(owner, tick, memory.events());
        return memory;
    }

    static List<AgentPerception.SeenPerson> people(JsonElement input, int maximum) {
        var result = new ArrayList<AgentPerception.SeenPerson>();
        for (var entry : array(input, maximum)) {
            var value = object(entry, Set.of("id", "entityTypeId", "position", "hurt", "onFire"));
            result.add(new AgentPerception.SeenPerson(string(value.get("id")), string(value.get("entityTypeId")),
                    position(value.get("position")), bool(value.get("hurt")), bool(value.get("onFire"))));
        }
        return AgentPerception.people(result);
    }

    static List<AgentPerception.LocalEvent> events(JsonElement input, int maximum) {
        var result = new ArrayList<AgentPerception.LocalEvent>();
        for (var entry : array(input, maximum)) {
            var value = object(entry, Set.of("witnessId", "sequence", "tick", "kind", "position", "subjectId", "actorId"));
            result.add(new AgentPerception.LocalEvent(string(value.get("witnessId")),
                    integer(value.get("sequence"), 1, Long.MAX_VALUE - 1), integer(value.get("tick"), 0, Long.MAX_VALUE),
                    AgentPerception.EventKind.valueOf(string(value.get("kind"))), position(value.get("position")),
                    string(value.get("subjectId")), string(value.get("actorId"))));
        }
        return List.copyOf(result);
    }

    private static WorldAgentProtocol.Position position(JsonElement input) {
        var value = object(input, Set.of("x", "y", "z"));
        return new WorldAgentProtocol.Position((int) integer(value.get("x"), -30_000_000, 29_999_999),
                (int) integer(value.get("y"), -2048, 2047), (int) integer(value.get("z"), -30_000_000, 29_999_999));
    }

    private static JsonObject object(JsonElement input, Set<String> fields) {
        var value = boundedObject(input, fields.size());
        if (!value.keySet().equals(fields)) throw invalid("missing or unexpected fields");
        return value;
    }

    private static JsonObject boundedObject(JsonElement input, int maximum) {
        if (input == null || !input.isJsonObject() || input.getAsJsonObject().size() > maximum)
            throw invalid("expected bounded object");
        return input.getAsJsonObject();
    }

    private static JsonArray array(JsonElement input, int maximum) {
        if (input == null || !input.isJsonArray() || input.getAsJsonArray().size() > maximum)
            throw invalid("expected bounded array");
        return input.getAsJsonArray();
    }

    private static boolean bool(JsonElement input) {
        if (input == null || !input.isJsonPrimitive() || !input.getAsJsonPrimitive().isBoolean())
            throw invalid("expected boolean");
        return input.getAsBoolean();
    }

    private static String string(JsonElement input) {
        if (input == null || !input.isJsonPrimitive() || !input.getAsJsonPrimitive().isString())
            throw invalid("expected string");
        return input.getAsString();
    }

    private static long integer(JsonElement input, long minimum, long maximum) {
        if (input == null || !input.isJsonPrimitive() || !input.getAsJsonPrimitive().isNumber())
            throw invalid("expected integer");
        try {
            long value = input.getAsBigDecimal().longValueExact();
            if (value < minimum || value > maximum) throw invalid("integer outside bounds");
            return value;
        } catch (ArithmeticException | NumberFormatException bad) { throw invalid("expected exact bounded integer"); }
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException("Invalid agent/body fact: " + message);
    }
}
