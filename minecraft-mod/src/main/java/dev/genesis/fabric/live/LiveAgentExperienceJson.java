package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentEquipment;
import dev.genesis.core.agent.AgentPerception;
import dev.genesis.core.agent.WorldAgentProtocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Strict persisted personal evidence: no primitive coercion or implicit missing-field defaults. */
public final class LiveAgentExperienceJson {
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

    private LiveAgentExperienceJson() { }

    public static JsonObject json(AgentExperience.State state) {
        return JSON.toJsonTree(Objects.requireNonNull(state)).getAsJsonObject();
    }

    public static void validateJson(JsonObject json, String ownerId, long tick, long sequence) {
        read(json, ownerId, tick, sequence);
    }

    public static AgentExperience.State read(JsonObject json, String ownerId, long tick, long sequence) {
        return read(json, ownerId, tick, sequence, 18);
    }

    /** Shared exact current evidence shapes; personal receipts retain bodies/actions, never a synthetic scene. */
    static AgentExperience.Body readCurrentBody(JsonElement value) { return body(value, false); }
    static AgentExperience.Action readCurrentAction(JsonElement value) { return action(value, 18); }

    /** Same evidence fields, frozen twelve-action domain: schema14 never accepted TILL. */
    public static void validate14(JsonObject json, String ownerId, long tick, long sequence) {
        read(json, ownerId, tick, sequence, 14);
    }

    /** Schema 13 never recorded tools or witnesses. Validate its old shape before inserting unknown fields. */
    public static JsonObject upgrade13(JsonObject json, String ownerId, long tick, long sequence) {
        return json(read(json, ownerId, tick, sequence, 13));
    }

    private static AgentExperience.State read(JsonObject json, String ownerId, long tick, long sequence, int protocolVersion) {
        boolean legacy = protocolVersion == 13;
        JsonObject value = object(json, Set.of("ownerId", "episodes"));
        JsonArray saved = array(value.get("episodes"), AgentExperience.MAX_EPISODES);
        var episodes = new ArrayList<AgentExperience.Episode>(saved.size());
        for (JsonElement entry : saved) {
            JsonObject episode = object(entry, Set.of("sequence", "controllerId", "before", "action", "accepted", "after", "result"));
            episodes.add(new AgentExperience.Episode(
                    integer(episode.get("sequence"), 1, Long.MAX_VALUE - 1),
                    string(episode.get("controllerId")), scene(episode.get("before"), legacy), action(episode.get("action"), protocolVersion),
                    body(episode.get("accepted"), legacy), episode.get("after").isJsonNull() ? null : body(episode.get("after"), legacy),
                    string(episode.get("result"))));
        }
        var state = new AgentExperience.State(string(value.get("ownerId")), episodes);
        AgentExperience.validate(state, ownerId, tick, sequence);
        return state;
    }

    private static AgentExperience.Scene scene(JsonElement input, boolean legacy) {
        JsonObject value = object(input, legacy ? Set.of("body", "blocks", "observedBlockCount")
                : Set.of("body", "blocks", "observedBlockCount", "localPeople", "observedPeopleCount", "localEvents", "observedEventCount"));
        var blocks = new ArrayList<WorldAgentProtocol.SeenBlock>();
        for (JsonElement entry : array(value.get("blocks"), AgentExperience.MAX_CONTEXT_BLOCKS)) {
            JsonObject block = object(entry, Set.of("position", "blockId", "properties"));
            JsonObject savedProperties = boundedObject(block.get("properties"), WorldAgentProtocol.MAX_BLOCK_PROPERTIES);
            Map<String, String> properties = new LinkedHashMap<>();
            savedProperties.entrySet().forEach(property -> properties.put(property.getKey(), string(property.getValue())));
            blocks.add(new WorldAgentProtocol.SeenBlock(position(block.get("position")), string(block.get("blockId")), properties));
        }
        return new AgentExperience.Scene(body(value.get("body"), legacy), blocks,
                (int) integer(value.get("observedBlockCount"), 0, WorldAgentProtocol.MAX_BLOCKS),
                legacy ? java.util.List.of() : LiveAgentFactsJson.people(value.get("localPeople"), 4),
                legacy ? 0 : (int) integer(value.get("observedPeopleCount"), 0, AgentPerception.MAX_PEOPLE),
                legacy ? java.util.List.of() : LiveAgentFactsJson.events(value.get("localEvents"), 4),
                legacy ? 0 : (int) integer(value.get("observedEventCount"), 0, AgentPerception.MAX_EVENTS));
    }

    private static AgentExperience.Action action(JsonElement input, int protocolVersion) {
        JsonObject value = object(input, Set.of("kind", "target", "resourceId", "count"));
        Set<String> kinds = protocolVersion == 13
                ? Set.of("WAIT", "CANCEL", "MOVE", "REST", "DRINK", "EAT", "DEPOSIT", "WITHDRAW", "CRAFT", "PLACE", "HARVEST")
                : protocolVersion == 14
                ? Set.of("WAIT", "CANCEL", "MOVE", "REST", "DRINK", "EAT", "DEPOSIT", "WITHDRAW", "CRAFT", "PLACE", "HARVEST", "EQUIP")
                : protocolVersion <= 17
                ? Set.of("WAIT", "CANCEL", "MOVE", "REST", "DRINK", "EAT", "DEPOSIT", "WITHDRAW", "CRAFT", "PLACE", "HARVEST", "EQUIP", "TILL")
                : Set.of("WAIT", "CANCEL", "MOVE", "REST", "DRINK", "EAT", "DEPOSIT", "WITHDRAW", "CRAFT", "PLACE", "HARVEST", "EQUIP", "TILL", "EAT_CARRIED");
        if (!kinds.contains(string(value.get("kind")))) throw invalid("action absent from schema " + protocolVersion);
        return new AgentExperience.Action(WorldAgentProtocol.Kind.valueOf(string(value.get("kind"))),
                value.get("target").isJsonNull() ? null : position(value.get("target")),
                string(value.get("resourceId")), (int) integer(value.get("count"), 0, WorldAgentProtocol.MAX_WITHDRAW_COUNT));
    }

    private static AgentExperience.Body body(JsonElement input, boolean legacy) {
        JsonObject value = object(input, legacy ? Set.of("tick", "position", "needs", "cargo")
                : Set.of("tick", "position", "needs", "cargo", "equipment"));
        JsonObject needs = object(value.get("needs"), Set.of("hunger", "thirst", "fatigue", "health"));
        JsonObject savedCargo = boundedObject(value.get("cargo"), WorldAgentProtocol.MAX_CARGO_KINDS);
        Map<String, Integer> cargo = new LinkedHashMap<>();
        savedCargo.entrySet().forEach(item -> cargo.put(item.getKey(), (int) integer(item.getValue(), 1, Integer.MAX_VALUE)));
        return new AgentExperience.Body(integer(value.get("tick"), 0, Long.MAX_VALUE), position(value.get("position")),
                new WorldAgentProtocol.Needs(decimal(needs.get("hunger")), decimal(needs.get("thirst")),
                        decimal(needs.get("fatigue")), decimal(needs.get("health"))), cargo,
                legacy ? AgentEquipment.unknown() : LiveAgentFactsJson.equipment(value.get("equipment")));
    }

    private static WorldAgentProtocol.Position position(JsonElement input) {
        JsonObject value = object(input, Set.of("x", "y", "z"));
        return new WorldAgentProtocol.Position((int) integer(value.get("x"), -30_000_000, 29_999_999),
                (int) integer(value.get("y"), -2048, 2047),
                (int) integer(value.get("z"), -30_000_000, 29_999_999));
    }

    private static JsonObject object(JsonElement value, Set<String> fields) {
        JsonObject object = boundedObject(value, fields.size());
        if (!object.keySet().equals(fields)) throw invalid("missing or unexpected fields");
        return object;
    }

    private static JsonObject boundedObject(JsonElement value, int maximum) {
        if (value == null || !value.isJsonObject() || value.getAsJsonObject().size() > maximum)
            throw invalid("expected a bounded object");
        return value.getAsJsonObject();
    }

    private static JsonArray array(JsonElement value, int maximum) {
        if (value == null || !value.isJsonArray() || value.getAsJsonArray().size() > maximum)
            throw invalid("expected a bounded array");
        return value.getAsJsonArray();
    }

    private static String string(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw invalid("expected a string");
        return value.getAsString();
    }

    private static JsonPrimitive number(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw invalid("expected a number");
        return value.getAsJsonPrimitive();
    }

    private static long integer(JsonElement value, long minimum, long maximum) {
        try {
            long result = number(value).getAsBigDecimal().longValueExact();
            if (result < minimum || result > maximum) throw invalid("integer outside bounds");
            return result;
        } catch (ArithmeticException | NumberFormatException exception) {
            throw new IllegalArgumentException("Invalid agent experience: expected an exact integer", exception);
        }
    }

    private static double decimal(JsonElement value) {
        double result = number(value).getAsDouble();
        if (!Double.isFinite(result)) throw invalid("expected a finite number");
        return result;
    }

    private static IllegalArgumentException invalid(String reason) {
        return new IllegalArgumentException("Invalid agent experience: " + reason);
    }
}
