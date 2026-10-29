package dev.genesis.fabric.live;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentSpatialMemory;
import dev.genesis.core.agent.WorldAgentProtocol;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Minecraft-module codec and migration unit checks, not a native world experiment. */
class LiveAgentSpatialMemoryJsonTest {
    private static final String OWNER = "resident-1";
    private static final WorldAgentProtocol.Position POSITION = new WorldAgentProtocol.Position(3, 64, -2);
    private static final WorldAgentProtocol.Needs ALIVE = new WorldAgentProtocol.Needs(10, 20, 30, 100);

    @Test
    void populatedMemoryAndItsPermanentDeathSealRoundTripWithoutSourceMutation() {
        var source = valid(); var original = source.deepCopy();
        var restored = LiveAgentSpatialMemoryJson.read(source, OWNER, 8, 7, false);
        assertEquals(original, source);
        assertEquals(original, LiveAgentSpatialMemoryJson.json(restored));
        var sealed = AgentSpatialMemory.terminate(restored);
        assertEquals(sealed, LiveAgentSpatialMemoryJson.read(LiveAgentSpatialMemoryJson.json(sealed), OWNER, 8, 7, true));
        assertEquals(restored.cells(), sealed.cells());
        var gson = new GsonBuilder().registerTypeAdapter(AgentSpatialMemory.State.class, new LiveAgentSpatialMemoryJson.Adapter()).create();
        assertEquals(sealed, gson.fromJson(gson.toJson(sealed), AgentSpatialMemory.State.class));
    }

    @Test
    void exactRootCellAndPositionShapesRejectMissingUnknownAndNullFields() {
        for (int level = 0; level < 3; level++) {
            int fixedLevel = level;
            for (String field : new ArrayList<>(object(valid(), level).keySet()))
                invalid(value -> object(value, fixedLevel).remove(field));
            invalid(value -> object(value, fixedLevel).addProperty("injected", true));
        }
        invalid(value -> value.add("cells", JsonNull.INSTANCE));
        invalid(value -> value.getAsJsonArray("cells").set(0, JsonNull.INSTANCE));
        invalid(value -> cell(value).add("position", JsonNull.INSTANCE));
        invalid(value -> value.add("ownerId", JsonNull.INSTANCE));
        invalid(value -> value.add("dead", JsonNull.INSTANCE));
    }

    @Test
    void coercionFractionsNumericOverflowAndOutOfWorldCoordinatesStayRejected() {
        for (String number : List.of("\"7\"", "false", "7.1", "-1", "9223372036854775808"))
            invalid(value -> value.add("lastProcessedSequence", JsonParser.parseString(number)));
        for (String number : List.of("\"8\"", "false", "8.1", "-1", "9223372036854775808"))
            invalid(value -> cell(value).add("lastSeenTick", JsonParser.parseString(number)));
        for (String number : List.of("\"2\"", "false", "2.1", "0", "256", "2147483648"))
            invalid(value -> cell(value).add("visitCount", JsonParser.parseString(number)));
        invalid(value -> value.addProperty("ownerId", 1));
        invalid(value -> value.addProperty("dead", "false"));
        invalid(value -> value.addProperty("version", 2));
        invalid(value -> value.addProperty("version", "1"));
        invalid(value -> position(value).addProperty("x", "3"));
        invalid(value -> position(value).addProperty("x", 0.5));
        invalid(value -> position(value).addProperty("x", 30_000_000));
        invalid(value -> position(value).addProperty("z", -30_000_001));
        invalid(value -> position(value).addProperty("y", 2048));
        invalid(value -> position(value).addProperty("y", -2049));
        invalid(value -> position(value).addProperty("x", 2147483648L));
    }

    @Test
    void duplicateExcessCellsAndImpossibleCountersCannotExpandSavedMemory() {
        invalid(value -> value.getAsJsonArray("cells").add(cell(value).deepCopy()));
        invalid(value -> {
            var cells = value.getAsJsonArray("cells");
            while (cells.size() <= AgentSpatialMemory.MAX_CELLS) cells.add(cells.get(0).deepCopy());
        });
        invalid(value -> value.addProperty("lastProcessedSequence", 1));
        invalid(value -> value.addProperty("lastProcessedSequence", Long.MAX_VALUE));
    }

    @Test
    void enclosingOwnerTimeSequenceAndPhysicalDeathAreAuthoritative() {
        assertThrows(IllegalArgumentException.class, () -> LiveAgentSpatialMemoryJson.read(valid(), "resident-2", 8, 7, false));
        assertThrows(IllegalArgumentException.class, () -> LiveAgentSpatialMemoryJson.read(valid(), OWNER, 7, 7, false));
        assertThrows(IllegalArgumentException.class, () -> LiveAgentSpatialMemoryJson.read(valid(), OWNER, 8, 6, false));
        assertThrows(IllegalArgumentException.class, () -> LiveAgentSpatialMemoryJson.read(valid(), OWNER, 8, 7, true));
        var dead = valid(); dead.addProperty("dead", true);
        assertThrows(IllegalArgumentException.class, () -> LiveAgentSpatialMemoryJson.read(dead, OWNER, 8, 7, false));
    }

    @Test
    void completedMigrationStartsEmptyAtTheCurrentSequenceInsteadOfReplayingOldTravel() {
        for (String result : List.of("COMPLETED", "CANCELLED")) {
            var resident = resident(outcome(result, 100), 100); var original = resident.deepCopy();
            var migrated = LiveAgentSpatialMemoryJson.read(LiveAgentSpatialMemoryJson.migrate(resident, 11), OWNER, 11, 9, false);
            assertEquals(AgentSpatialMemory.empty(OWNER, 9), migrated);
            assertEquals(original, resident);
            var experience = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"), OWNER, 11, 9);
            assertSame(migrated, AgentSpatialMemory.resolve(migrated, experience, 11, 9));
        }
    }

    @Test
    void pendingMigrationReservesExactlyItsOneUnfinishedSequenceForTheRealLaterOutcome() {
        var resident = resident(outcome("ACCEPTED", 100), 100);
        var migrated = LiveAgentSpatialMemoryJson.read(LiveAgentSpatialMemoryJson.migrate(resident, 10), OWNER, 10, 9, false);
        assertEquals(AgentSpatialMemory.empty(OWNER, 8), migrated);
        var experience = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"), OWNER, 10, 9);
        assertSame(migrated, AgentSpatialMemory.resolve(migrated, experience, 10, 9));
        var completed = AgentExperience.finish(experience, 9, new AgentExperience.Body(11, POSITION, ALIVE, Map.of()), "COMPLETED");
        var resolved = AgentSpatialMemory.resolve(migrated, completed, 11, 9);
        assertEquals(List.of(new AgentSpatialMemory.Cell(POSITION, 11, 1)), resolved.cells());
        assertEquals(9, resolved.lastProcessedSequence());
    }

    @Test
    void deadAndEmptyHistoricalMigrationsDoNotInventLocationsOrReviveTheLife() {
        var died = resident(outcome("DIED", 0), 0);
        var sealed = LiveAgentSpatialMemoryJson.read(LiveAgentSpatialMemoryJson.migrate(died, 11), OWNER, 11, 9, true);
        assertEquals(AgentSpatialMemory.terminate(AgentSpatialMemory.empty(OWNER, 9)), sealed);
        var noHistory = resident(outcome("COMPLETED", 100), 100);
        noHistory.add("agentExperience", LiveAgentExperienceJson.json(AgentExperience.empty(OWNER)));
        assertEquals(AgentSpatialMemory.empty(OWNER, 9), LiveAgentSpatialMemoryJson.read(LiveAgentSpatialMemoryJson.migrate(noHistory, 11)));
        noHistory.addProperty("agentSequence", 0);
        assertEquals(AgentSpatialMemory.empty(OWNER), LiveAgentSpatialMemoryJson.read(LiveAgentSpatialMemoryJson.migrate(noHistory, 11)));
    }

    private static JsonObject valid() {
        return LiveAgentSpatialMemoryJson.json(new AgentSpatialMemory.State(OWNER, 7, false,
                List.of(new AgentSpatialMemory.Cell(POSITION, 8, 2))));
    }
    private static JsonObject cell(JsonObject value) { return value.getAsJsonArray("cells").get(0).getAsJsonObject(); }
    private static JsonObject position(JsonObject value) { return cell(value).getAsJsonObject("position"); }
    private static JsonObject object(JsonObject value, int level) { return level == 0 ? value : level == 1 ? cell(value) : position(value); }
    private static void invalid(Consumer<JsonObject> edit) {
        var value = valid(); edit.accept(value);
        assertThrows(IllegalArgumentException.class, () -> LiveAgentSpatialMemoryJson.read(value));
    }
    private static AgentExperience.Episode outcome(String result, double health) {
        var before = new AgentExperience.Body(10, POSITION, ALIVE, Map.of());
        var after = result.equals("ACCEPTED") ? null : new AgentExperience.Body(11, POSITION,
                new WorldAgentProtocol.Needs(10, 20, 30, health), Map.of());
        return new AgentExperience.Episode(9, "fixture-v3", new AgentExperience.Scene(before, List.of(), 0),
                new AgentExperience.Action(WorldAgentProtocol.Kind.WAIT, null, "", 0), before, after, result);
    }
    private static JsonObject resident(AgentExperience.Episode episode, double health) {
        var result = new JsonObject(); result.addProperty("id", OWNER); result.addProperty("agentSequence", 9); result.addProperty("health", health);
        result.add("agentExperience", LiveAgentExperienceJson.json(new AgentExperience.State(OWNER, List.of(episode))));
        return result;
    }
}
