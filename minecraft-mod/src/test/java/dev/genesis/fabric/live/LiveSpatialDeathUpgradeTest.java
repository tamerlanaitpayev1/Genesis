package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentSpatialMemory;
import dev.genesis.core.agent.WorldAgentProtocol;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** Pure snapshot/codec regressions; existing native death tests separately check projection and disk recovery. */
class LiveSpatialDeathUpgradeTest {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final String OWNER = "resident-1", OTHER = "resident-2";
    private static final long TICK = 11, SEQUENCE = 7;

    @Test
    void currentZeroHealthSealsMemoryWithoutChangingTheCallerCellsOrLivingNeighbour() {
        assertCurrentRepair(false);
    }

    @Test
    void currentDeadBiographySealsMemoryBeforeStalePositiveHealthCanAuthorizeIt() {
        assertCurrentRepair(true);
    }

    @Test
    void legacySixteenRecognizesEitherDeathSignalWithoutInventingTravelHistory() {
        for (boolean biography : List.of(false, true)) {
            var source = legacy16(); death(source, biography); var original = source.deepCopy();
            var upgraded = LiveSnapshotValidator.upgrade(source);
            assertEquals(original, source, "Migration mutated the caller's old-schema record");
            assertEquals(18, upgraded.get("version").getAsInt());
            assertEquals(AgentSpatialMemory.terminate(AgentSpatialMemory.empty(OWNER, SEQUENCE)), memory(upgraded));
            assertEquals(AgentSpatialMemory.empty(OTHER, 3), LiveAgentSpatialMemoryJson.read(person(upgraded, OTHER).get("spatialMemory")));
            var oldDomain = upgraded.deepCopy(); oldDomain.addProperty("version", 16);
            oldDomain.getAsJsonArray("residents").forEach(value -> value.getAsJsonObject().remove("spatialMemory"));
            assertEquals(original, oldDomain, "Spatial migration changed unrelated schema16 state");
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(upgraded));
        }
    }

    @Test
    void alreadySealedDeadMemoryIsIdempotentForEitherValidatedDeathSignal() {
        for (boolean biography : List.of(false, true)) {
            var source = current(); death(source, biography); spatial(source).addProperty("dead", true);
            var original = source.deepCopy();
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(source));
            assertEquals(original, LiveSnapshotValidator.upgrade(source));
            assertEquals(original, source);
        }
    }

    @Test
    void sealedMemoryCannotBeClearedToMatchAnOtherwiseLivingResident() {
        var source = current(); spatial(source).addProperty("dead", true); var original = source.deepCopy();
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(source));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(source));
        assertEquals(original, source);
        assertTrue(spatial(source).get("dead").getAsBoolean());
    }

    @Test
    void ordinaryLivingMemoryRemainsUnsealedAndUnchanged() {
        var source = current(); var original = source.deepCopy();
        assertEquals(original, LiveSnapshotValidator.upgrade(source));
        assertEquals(original, source);
        assertFalse(memory(source).dead());
    }

    @Test
    void deathNeverHidesForeignOwnerFutureCellsOrImpossibleWatermarks() {
        List<Consumer<JsonObject>> invalid = List.of(
                state -> spatial(state).addProperty("ownerId", OTHER),
                state -> spatial(state).getAsJsonArray("cells").get(0).getAsJsonObject().addProperty("lastSeenTick", TICK + 1),
                state -> spatial(state).addProperty("lastProcessedSequence", SEQUENCE + 1),
                state -> spatial(state).addProperty("lastProcessedSequence", 4),
                state -> spatial(state).getAsJsonArray("cells").get(0).getAsJsonObject().addProperty("visitCount", 0),
                state -> spatial(state).getAsJsonArray("cells").add(spatial(state).getAsJsonArray("cells").get(0).deepCopy()),
                state -> spatial(state).addProperty("unknown", true),
                state -> spatial(state).addProperty("dead", "false"));
        for (boolean biography : List.of(false, true)) for (boolean sealed : List.of(false, true)) for (var edit : invalid) {
            var source = current(); death(source, biography); spatial(source).addProperty("dead", sealed); edit.accept(source);
            var original = source.deepCopy();
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(source));
            assertEquals(original, source, "Failed repair mutated the source before rejecting bad spatial evidence");
        }
    }

    @Test
    void malformedBiographyCannotSupplyDeathAuthorityEvenWhenHealthIsAlreadyZero() {
        List<Consumer<JsonObject>> invalid = List.of(
                state -> biography(state).addProperty("alive", "false"),
                state -> biography(state).addProperty("deathTick", TICK + 1),
                state -> biography(state).addProperty("unknown", true),
                state -> state.getAsJsonObject("society").getAsJsonArray("people").remove(0));
        for (int version : List.of(16, 17, 18)) for (boolean zeroHealth : List.of(false, true)) for (var edit : invalid) {
            var source = version == 16 ? legacy16() : current(); source.addProperty("version", version); death(source, true);
            if (zeroHealth) person(source, OWNER).addProperty("health", 0);
            edit.accept(source); var original = source.deepCopy();
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(source));
            assertEquals(original, source);
        }
    }

    @Test
    void legacySchemaStillRejectsInjectedNewMemoryFieldsBeforeMigration() {
        for (boolean biography : List.of(false, true)) {
            var source = legacy16(); death(source, biography);
            person(source, OWNER).add("spatialMemory", LiveAgentSpatialMemoryJson.json(AgentSpatialMemory.empty(OWNER, SEQUENCE)));
            var original = source.deepCopy();
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(source));
            assertEquals(original, source);
        }
    }

    @Test
    void repairedDeathRemainsSealedAgainstLateLivingOutcomesAndAResurrectionRewrite() {
        for (int version : List.of(16, 17, 18)) for (boolean biography : List.of(false, true)) {
            var source = version == 16 ? legacy16() : current(); source.addProperty("version", version); death(source, biography);
            var upgraded = LiveSnapshotValidator.upgrade(source); var sealed = memory(upgraded);
            assertTrue(sealed.dead());
            assertSame(sealed, AgentSpatialMemory.resolve(sealed, lateLivingOutcome(), TICK + 1, SEQUENCE + 1));
            assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded), "Second load changed the permanent seal");
            var rewritten = upgraded.deepCopy(); person(rewritten, OWNER).addProperty("health", 100);
            rewritten.add("society", JSON.toJsonTree(LiveSociety.founders(73, 0, List.of(OWNER, OTHER))));
            var original = rewritten.deepCopy();
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(rewritten));
            assertEquals(original, rewritten, "Rejected resurrection cleared or rewrote the sealed evidence");
        }
    }

    private static void assertCurrentRepair(boolean deadBiography) {
        var source = current(); death(source, deadBiography); var original = source.deepCopy(); var oldMemory = memory(source);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(source),
                "Strict current-schema validation must not accept an unsealed deceased life");
        var upgraded = LiveSnapshotValidator.upgrade(source); var restored = memory(upgraded);
        assertEquals(original, source, "Loading mutated caller-owned JSON");
        assertTrue(restored.dead()); assertEquals(oldMemory.cells(), restored.cells());
        assertEquals(oldMemory.lastProcessedSequence(), restored.lastProcessedSequence());
        assertEquals(oldMemory.ownerId(), restored.ownerId());
        var expected = original.deepCopy(); spatial(expected).addProperty("dead", true);
        assertEquals(expected, upgraded, "The narrow repair changed more than the affected spatial death seal");
        assertFalse(LiveAgentSpatialMemoryJson.read(person(upgraded, OTHER).get("spatialMemory")).dead());
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(upgraded));
        var gson = new GsonBuilder().registerTypeAdapter(AgentSpatialMemory.State.class, new LiveAgentSpatialMemoryJson.Adapter()).create();
        assertEquals(restored, gson.fromJson(gson.toJson(restored), AgentSpatialMemory.State.class));
    }

    private static AgentExperience.State lateLivingOutcome() {
        var position = new WorldAgentProtocol.Position(20, 64, 20);
        var needs = new WorldAgentProtocol.Needs(20, 15, 0, 100);
        var before = new AgentExperience.Body(TICK, new WorldAgentProtocol.Position(19, 64, 20), needs, Map.of());
        var after = new AgentExperience.Body(TICK + 1, position, needs, Map.of());
        return new AgentExperience.State(OWNER, List.of(new AgentExperience.Episode(SEQUENCE + 1, "late-fixture",
                new AgentExperience.Scene(before, List.of(new WorldAgentProtocol.SeenBlock(position, "minecraft:air"),
                        new WorldAgentProtocol.SeenBlock(new WorldAgentProtocol.Position(20, 63, 20), "minecraft:dirt"),
                        new WorldAgentProtocol.SeenBlock(new WorldAgentProtocol.Position(20, 65, 20), "minecraft:air")), 3),
                new AgentExperience.Action(WorldAgentProtocol.Kind.MOVE, position, "", 0), before, after, "COMPLETED")));
    }

    private static void death(JsonObject state, boolean deadBiography) {
        if (!deadBiography) { person(state, OWNER).addProperty("health", 0); return; }
        var living = JSON.fromJson(state.get("society"), LiveSociety.State.class);
        state.add("society", JSON.toJsonTree(LiveSociety.observeThreat(living, OWNER, List.of(), TICK, true)));
    }
    private static JsonObject biography(JsonObject state) {
        return state.getAsJsonObject("society").getAsJsonArray("people").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("id").getAsString().equals(OWNER)).findFirst().orElseThrow();
    }
    private static JsonObject person(JsonObject state, String owner) {
        return state.getAsJsonArray("residents").asList().stream().map(value -> value.getAsJsonObject())
                .filter(value -> value.get("id").getAsString().equals(owner)).findFirst().orElseThrow();
    }
    private static JsonObject spatial(JsonObject state) { return person(state, OWNER).getAsJsonObject("spatialMemory"); }
    private static AgentSpatialMemory.State memory(JsonObject state) { return LiveAgentSpatialMemoryJson.read(spatial(state)); }
    private static JsonObject legacy16() {
        var source = current(); source.addProperty("version", 16);
        source.getAsJsonArray("residents").forEach(value -> value.getAsJsonObject().remove("spatialMemory"));
        return source;
    }

    /** Minimal current snapshot shape copied from the existing validator fixture, without reflection/private helpers. */
    private static JsonObject current() {
        var state = JsonParser.parseString("""
                {
                  "version":18,"personalLearningEnabled":false,"controller":"BASELINE","controllerId":"baseline","agentBlocks":[],
                  "needs":{"version":1,"profile":"LEGACY"},"dimension":"minecraft:overworld","stockpile":{"x":0,"y":64,"z":0},
                  "autonomousDevelopment":false,"lastDevelopmentPlanTick":0,
                  "quarryCenter":null,"sawmill":null,"smelter":null,"mechanicalPlan":null,
                  "origin":{"x":0,"y":64,"z":0},"relocation":null,"unusableTicks":0,"retiredBlocks":[],
                  "tick":11,"paused":false,"society":null,"incidents":[],
                  "residents":[{"id":"resident-1","x":0.5,"y":64,"z":0.5,"hunger":20,"thirst":15,
                    "fatigue":0,"health":100,"task":"IDLE","target":null,"destination":null,
                    "work":0,"stalled":0,"cargo":{},"lastDecision":"Arrived","tools":{},"recipe":null,"material":null,"haul":null,"careTarget":null,
                    "resourceMemory":{"ownerId":"resident-1","lastTick":0,"sightings":[]},
                    "agentExperience":{"ownerId":"resident-1","episodes":[]},
                    "witnessMemory":{"ownerId":"resident-1","nextSequence":1,"events":[]},
                    "environmentalBurden":{"version":1,"load":0},"personalLearning":null,
                    "spatialMemory":{"version":1,"ownerId":"resident-1","lastProcessedSequence":7,"dead":false,"cells":[]},
                    "agentSequence":7,"decisionSource":"BASELINE","actionResult":"NONE","agentCount":0}],
                  "shelterBlocks":[{"x":0,"y":64,"z":0}],"built":[],"replantSites":[],
                  "initialItems":{},"produced":{},"consumed":{},"history":[],
                  "developing":false,"farmPlots":[],"developmentPlan":[],"developmentBuilt":[],"crafted":{},
                  "imported":{},"exported":{},"exchangeInput":null,"exchangeOutput":null,"exportReserves":{}
                }
                """).getAsJsonObject();
        person(state, OWNER).add("spatialMemory", LiveAgentSpatialMemoryJson.json(new AgentSpatialMemory.State(OWNER, SEQUENCE, false,
                List.of(new AgentSpatialMemory.Cell(new WorldAgentProtocol.Position(-2, 64, 0), 8, 2),
                        new AgentSpatialMemory.Cell(new WorldAgentProtocol.Position(3, 64, -2), 10, 3)))));
        var other = person(state, OWNER).deepCopy(); other.addProperty("id", OTHER); other.addProperty("x", 3.5); other.addProperty("agentSequence", 3);
        for (String field : List.of("resourceMemory", "agentExperience", "witnessMemory")) other.getAsJsonObject(field).addProperty("ownerId", OTHER);
        other.add("spatialMemory", LiveAgentSpatialMemoryJson.json(AgentSpatialMemory.empty(OTHER, 3)));
        state.getAsJsonArray("residents").add(other);
        state.add("society", JSON.toJsonTree(LiveSociety.founders(73, 0, List.of(OWNER, OTHER))));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state), "Baseline fixture must be valid before each mutation");
        return state;
    }
}
