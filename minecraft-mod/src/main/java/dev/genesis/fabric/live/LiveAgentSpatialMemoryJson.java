package dev.genesis.fabric.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.TypeAdapter;
import com.google.gson.internal.Streams;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import dev.genesis.core.agent.AgentSpatialMemory;
import dev.genesis.core.agent.WorldAgentProtocol;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Set;

/** Strict saved shape: coordinates come only from this life’s terminal physical observations. */
final class LiveAgentSpatialMemoryJson {
    private LiveAgentSpatialMemoryJson() { }

    static JsonObject json(AgentSpatialMemory.State state) {
        JsonObject result = new JsonObject();
        result.addProperty("version", 1);
        result.addProperty("ownerId", state.ownerId());
        result.addProperty("lastProcessedSequence", state.lastProcessedSequence());
        result.addProperty("dead", state.dead());
        JsonArray cells = new JsonArray();
        for (var cell : state.cells()) {
            JsonObject entry = new JsonObject(), position = new JsonObject();
            position.addProperty("x", cell.position().x());
            position.addProperty("y", cell.position().y());
            position.addProperty("z", cell.position().z());
            entry.add("position", position);
            entry.addProperty("lastSeenTick", cell.lastSeenTick());
            entry.addProperty("visitCount", cell.visitCount());
            cells.add(entry);
        }
        result.add("cells", cells);
        return result;
    }

    static AgentSpatialMemory.State read(JsonElement element) {
        JsonObject value = object(element, Set.of("version", "ownerId", "lastProcessedSequence", "dead", "cells"));
        if (integer(value.get("version")) != 1) throw new IllegalArgumentException("Unsupported spatial memory version");
        if (!value.get("ownerId").isJsonPrimitive() || !value.getAsJsonPrimitive("ownerId").isString())
            throw new IllegalArgumentException("Spatial memory owner must be a string");
        if (!value.get("dead").isJsonPrimitive() || !value.getAsJsonPrimitive("dead").isBoolean())
            throw new IllegalArgumentException("Spatial memory death marker must be boolean");
        if (!value.get("cells").isJsonArray() || value.getAsJsonArray("cells").size() > AgentSpatialMemory.MAX_CELLS)
            throw new IllegalArgumentException("Spatial memory cells exceed the bound or are missing");
        var cells = new ArrayList<AgentSpatialMemory.Cell>();
        for (JsonElement entry : value.getAsJsonArray("cells")) {
            JsonObject cell = object(entry, Set.of("position", "lastSeenTick", "visitCount"));
            JsonObject p = object(cell.get("position"), Set.of("x", "y", "z"));
            cells.add(new AgentSpatialMemory.Cell(new WorldAgentProtocol.Position(intValue(p.get("x")), intValue(p.get("y")),
                    intValue(p.get("z"))), integer(cell.get("lastSeenTick")), intValue(cell.get("visitCount"))));
        }
        return new AgentSpatialMemory.State(value.get("ownerId").getAsString(), integer(value.get("lastProcessedSequence")),
                value.get("dead").getAsBoolean(), cells);
    }

    static AgentSpatialMemory.State read(JsonElement value, String owner, long tick, long sequence, boolean dead) {
        AgentSpatialMemory.State state = read(value);
        validate(state, owner, tick, sequence, dead);
        return state;
    }

    static void validate(AgentSpatialMemory.State state, String owner, long tick, long sequence, boolean dead) {
        AgentSpatialMemory.validate(state, owner, tick, sequence);
        if (state.dead() != dead) throw new IllegalArgumentException("Spatial memory death marker disagrees with its physical life");
    }

    /** Do not pretend old retained episodes form a complete travel history. A pending action may finish later. */
    static JsonObject migrate(JsonObject resident, long tick) {
        String owner = resident.get("id").getAsString();
        long sequence = resident.get("agentSequence").getAsLong();
        var experience = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"), owner, tick, sequence);
        long watermark = sequence;
        if (!experience.episodes().isEmpty()) {
            var latest = experience.episodes().getLast();
            if (latest.sequence() == sequence && latest.result().equals("ACCEPTED")) watermark = sequence - 1;
        }
        AgentSpatialMemory.State state = AgentSpatialMemory.empty(owner, watermark);
        if (resident.get("health").getAsDouble() == 0) state = AgentSpatialMemory.terminate(state);
        return json(state);
    }

    private static JsonObject object(JsonElement value, Set<String> fields) {
        if (value == null || !value.isJsonObject() || !value.getAsJsonObject().keySet().equals(fields))
            throw new IllegalArgumentException("Unexpected or missing spatial memory fields");
        return value.getAsJsonObject();
    }

    private static long integer(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("Spatial memory integer must be numeric");
        try { return value.getAsBigDecimal().longValueExact(); }
        catch (ArithmeticException | NumberFormatException bad) { throw new IllegalArgumentException("Invalid spatial memory integer", bad); }
    }

    private static int intValue(JsonElement value) {
        try { return Math.toIntExact(integer(value)); }
        catch (ArithmeticException bad) { throw new IllegalArgumentException("Spatial memory integer overflow", bad); }
    }

    static final class Adapter extends TypeAdapter<AgentSpatialMemory.State> {
        @Override public void write(JsonWriter out, AgentSpatialMemory.State value) throws IOException { Streams.write(json(value), out); }
        @Override public AgentSpatialMemory.State read(JsonReader in) throws IOException { return LiveAgentSpatialMemoryJson.read(Streams.parse(in)); }
    }
}
