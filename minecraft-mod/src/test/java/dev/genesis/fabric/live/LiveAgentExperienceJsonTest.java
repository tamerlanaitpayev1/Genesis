package dev.genesis.fabric.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.agent.AgentExperience;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class LiveAgentExperienceJsonTest {
    @Test
    void historicalFourteenKeepsEquipmentButRejectsCurrentTillVocabulary() {
        var current = valid(); var original = current.deepCopy();
        assertDoesNotThrow(() -> LiveAgentExperienceJson.validate14(current, "resident-1", 7, 3));
        assertEquals(original, current);
        var action = episode(current).getAsJsonObject("action");
        action.addProperty("kind", "TILL"); action.addProperty("resourceId", ""); action.addProperty("count", 0);
        // The fixture already has an explicitly observed target, so the only old-domain difference is TILL.
        action.add("target", block(current).get("position").deepCopy());
        assertDoesNotThrow(() -> LiveAgentExperienceJson.read(current, "resident-1", 7, 3));
        assertThrows(IllegalArgumentException.class, () -> LiveAgentExperienceJson.validate14(current, "resident-1", 7, 3));
        var missing = original.deepCopy(); before(missing).getAsJsonObject("body").remove("equipment");
        assertThrows(IllegalArgumentException.class, () -> LiveAgentExperienceJson.validate14(missing, "resident-1", 7, 3));
    }

    @Test
    void pendingAndCompletedEvidenceRoundTripWithoutMutatingSource() {
        JsonObject pending = valid(), original = pending.deepCopy();
        var restored = LiveAgentExperienceJson.read(pending, "resident-1", 7, 3);
        assertEquals(original, pending);
        assertEquals(pending, LiveAgentExperienceJson.json(restored));
        assertEquals("ACCEPTED", restored.episodes().getFirst().result());
        assertNull(restored.episodes().getFirst().after());

        JsonObject completed = valid();
        episode(completed).addProperty("result", "COMPLETED");
        JsonObject after = episode(completed).getAsJsonObject("accepted").deepCopy();
        after.addProperty("tick", 7);
        episode(completed).add("after", after);
        assertEquals(completed, LiveAgentExperienceJson.json(LiveAgentExperienceJson.read(completed, "resident-1", 7, 3)));
    }

    @Test
    void everyFixedShapeRejectsMissingAndUnknownFieldsIncludingExplicitNullAfter() {
        for (int index = 0; index < fixedObjects(valid()).size(); index++) {
            int objectIndex = index;
            for (String field : new ArrayList<>(fixedObjects(valid()).get(index).keySet()))
                invalid(value -> fixedObjects(value).get(objectIndex).remove(field));
            invalid(value -> fixedObjects(value).get(objectIndex).addProperty("unexpected", true));
        }
        invalid(value -> value.add("episodes", JsonNull.INSTANCE));
        invalid(value -> before(value).add("blocks", JsonNull.INSTANCE));
        invalid(value -> episode(value).add("accepted", JsonNull.INSTANCE));
    }

    @Test
    void numericalStringsBooleansFractionsAndOverflowNeverBecomeSavedEvidence() {
        for (String invalidNumber : List.of("\"3\"", "true", "3.5", "-1", "9223372036854775808"))
            invalid(value -> episode(value).add("sequence", JsonParser.parseString(invalidNumber)));
        for (String invalidNumber : List.of("\"5\"", "false", "5.1", "-1", "9223372036854775808"))
            invalid(value -> episode(value).getAsJsonObject("accepted").add("tick", JsonParser.parseString(invalidNumber)));
        invalid(value -> before(value).addProperty("observedBlockCount", "1"));
        invalid(value -> before(value).addProperty("observedBlockCount", 1.5));
        invalid(value -> before(value).getAsJsonObject("body").getAsJsonObject("position").addProperty("x", 0.5));
        invalid(value -> before(value).getAsJsonObject("body").getAsJsonObject("position").addProperty("y", 2048));
        invalid(value -> before(value).getAsJsonObject("body").getAsJsonObject("needs").addProperty("health", "100"));
        invalid(value -> before(value).getAsJsonObject("body").getAsJsonObject("needs").addProperty("health", Double.POSITIVE_INFINITY));
        invalid(value -> before(value).getAsJsonObject("body").getAsJsonObject("needs").addProperty("health", 101));
        invalid(value -> before(value).getAsJsonObject("body").getAsJsonObject("cargo").addProperty("minecraft:oak_log", "2"));
        invalid(value -> before(value).getAsJsonObject("body").getAsJsonObject("cargo").addProperty("minecraft:oak_log", 2.5));
        invalid(value -> before(value).getAsJsonObject("body").getAsJsonObject("cargo").addProperty("minecraft:oak_log", 2147483648L));
        invalid(value -> episode(value).getAsJsonObject("action").addProperty("count", "0"));
        invalid(value -> block(value).getAsJsonObject("properties").addProperty("axis", 1));
    }

    @Test
    void boundedContainersCannotExpandDuringLoading() {
        invalid(value -> {
            JsonArray episodes = value.getAsJsonArray("episodes");
            while (episodes.size() <= AgentExperience.MAX_EPISODES) episodes.add(episodes.get(0).deepCopy());
        });
        invalid(value -> {
            JsonArray blocks = before(value).getAsJsonArray("blocks");
            while (blocks.size() <= AgentExperience.MAX_CONTEXT_BLOCKS) blocks.add(blocks.get(0).deepCopy());
        });
        invalid(value -> before(value).addProperty("observedBlockCount", 65));
        invalid(value -> {
            JsonObject properties = block(value).getAsJsonObject("properties");
            for (int index = 0; index < 17; index++) properties.addProperty("field_" + index, "value");
        });
        invalid(value -> {
            JsonObject cargo = episode(value).getAsJsonObject("accepted").getAsJsonObject("cargo");
            for (int index = 0; index < 65; index++) cargo.addProperty("minecraft:item_" + index, 1);
        });
    }

    @Test
    void otherOwnersFutureTimesAndUnacceptedSequencesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> LiveAgentExperienceJson.read(valid(), "resident-2", 7, 3));
        assertThrows(IllegalArgumentException.class, () -> LiveAgentExperienceJson.read(valid(), "resident-1", 4, 3));
        assertThrows(IllegalArgumentException.class, () -> LiveAgentExperienceJson.read(valid(), "resident-1", 7, 2));
        invalid(value -> value.addProperty("ownerId", 1));
        invalid(value -> episode(value).getAsJsonObject("accepted").addProperty("tick", 8));
        invalid(value -> episode(value).getAsJsonObject("accepted").addProperty("tick", 3));
    }

    @Test
    void tokenSmugglingInvalidCommandsAndContradictoryResultsAreRejected() {
        invalid(value -> episode(value).getAsJsonObject("action").addProperty("token", "old-observation"));
        invalid(value -> episode(value).getAsJsonObject("action").addProperty("kind", "SPAWN_ITEMS"));
        invalid(value -> episode(value).getAsJsonObject("action").addProperty("kind", 1));
        invalid(value -> episode(value).getAsJsonObject("action").addProperty("count", 1));
        invalid(value -> episode(value).addProperty("controllerId", "private\ncommand"));
        invalid(value -> episode(value).addProperty("result", "COMPLETED"));
        invalid(value -> episode(value).addProperty("result", "DIED"));
        invalid(value -> episode(value).add("after", episode(value).get("accepted").deepCopy()));
    }

    private static void invalid(Consumer<JsonObject> mutation) {
        JsonObject value = valid(); mutation.accept(value);
        assertThrows(IllegalArgumentException.class, () -> LiveAgentExperienceJson.read(value, "resident-1", 7, 3));
    }

    private static List<JsonObject> fixedObjects(JsonObject value) {
        JsonObject episode = episode(value), before = before(value);
        JsonObject start = before.getAsJsonObject("body"), accepted = episode.getAsJsonObject("accepted");
        return List.of(value, episode, before, start, start.getAsJsonObject("position"), start.getAsJsonObject("needs"), start.getAsJsonObject("equipment"),
                episode.getAsJsonObject("action"), accepted, accepted.getAsJsonObject("position"),
                accepted.getAsJsonObject("needs"), accepted.getAsJsonObject("equipment"), block(value), block(value).getAsJsonObject("position"));
    }

    private static JsonObject episode(JsonObject value) { return value.getAsJsonArray("episodes").get(0).getAsJsonObject(); }
    private static JsonObject before(JsonObject value) { return episode(value).getAsJsonObject("before"); }
    private static JsonObject block(JsonObject value) { return before(value).getAsJsonArray("blocks").get(0).getAsJsonObject(); }

    private static JsonObject valid() {
        return JsonParser.parseString("""
                {"ownerId":"resident-1","episodes":[{
                  "sequence":3,"controllerId":"local:test","result":"ACCEPTED",
                  "before":{"body":{"tick":4,"position":{"x":0,"y":64,"z":0},
                    "needs":{"hunger":20,"thirst":15,"fatigue":3,"health":100},"cargo":{"minecraft:oak_log":2},"equipment":{"known":false,"remainingUses":{}}},
                    "blocks":[{"position":{"x":1,"y":64,"z":0},"blockId":"minecraft:oak_log","properties":{"axis":"y"}}],
                    "observedBlockCount":1,"localPeople":[],"observedPeopleCount":0,"localEvents":[],"observedEventCount":0},
                  "action":{"kind":"WAIT","target":null,"resourceId":"","count":0},
                  "accepted":{"tick":5,"position":{"x":0,"y":64,"z":0},
                    "needs":{"hunger":21,"thirst":15,"fatigue":3,"health":100},"cargo":{"minecraft:oak_log":2},"equipment":{"known":false,"remainingUses":{}}},
                  "after":null
                }]}
                """).getAsJsonObject();
    }
}
