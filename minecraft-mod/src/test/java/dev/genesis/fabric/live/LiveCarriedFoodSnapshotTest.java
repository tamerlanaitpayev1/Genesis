package dev.genesis.fabric.live;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentSpatialMemory;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.WorldAgentProtocol;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.*;

class LiveCarriedFoodSnapshotTest {
    private static final String BREAD = "minecraft:bread", BERRY = "minecraft:sweet_berries";
    private static final WorldAgentProtocol.Position HOME = new WorldAgentProtocol.Position(0, 64, 0);

    @Test void oldSchemasCannotBorrowTheExpandedPersonalFeatureCapacity() {
        var state = base();
        var archived = new PersonalLearning.State("resident-1", new PersonalLearning.Contract(9,
                "a".repeat(64), "b".repeat(64), 300, "c".repeat(64)), 0, 0, 0, PersonalLearning.Status.ACTIVE,
                java.util.Collections.nCopies(300, 0.0), null, "");
        person(state).add("personalLearning", LivePersonalLearningJson.json(archived));
        LiveSnapshotValidator.validate(state); // Shape-valid future contract remains archived, not activated.
        state.addProperty("version", 17);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(state));
    }

    @Test void schemaSeventeenMigratesWithoutEditingExistingMemoryOrInventingFood() {
        var old = base(); old.addProperty("version", 17); var original = old.deepCopy();
        var current = LiveSnapshotValidator.upgrade(old);
        assertEquals(18, current.get("version").getAsInt());
        var restored = current.deepCopy(); restored.addProperty("version", 17);
        assertEquals(original, restored); assertEquals(original, old);
        assertEquals(current, LiveSnapshotValidator.upgrade(current));
    }
    @Test void currentSchemaRetainsExactPendingOwnFoodAndCompletedBodyEvidence() {
        var pending = pending(); LiveSnapshotValidator.validate(pending);
        assertEquals(pending, LiveSnapshotValidator.upgrade(pending));
        var done = completed(pending); LiveSnapshotValidator.validate(done);
        assertEquals(done, LiveSnapshotValidator.upgrade(done));
        assertEquals(1, person(done).getAsJsonObject("cargo").get(BREAD).getAsInt());
        assertEquals(1, done.getAsJsonObject("consumed").get(BREAD).getAsInt());
        assertEquals(20, person(done).get("hunger").getAsDouble());
    }
    @Test void oldSchemaRejectsNewTaskAndNewCompletedActionRatherThanGuessingItsMeaning() {
        for (var state : List.of(pending(), completed(pending()))) for (int version : List.of(15, 16, 17)) {
            var old = state.deepCopy(); old.addProperty("version", version);
            if (version <= 16) person(old).remove("spatialMemory");
            if (version <= 15) { person(old).remove("personalLearning"); old.remove("personalLearningEnabled"); }
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old));
        }
    }
    @Test void pendingOwnFoodMustMatchTheAcceptedItemOwnershipAndAction() {
        List<Consumer<JsonObject>> changes = List.of(
                state -> person(state).addProperty("agentCount", 2),
                state -> person(state).addProperty("material", BERRY),
                state -> person(state).getAsJsonObject("cargo").remove(BREAD),
                state -> person(state).addProperty("actionResult", "COMPLETED"),
                state -> person(state).addProperty("decisionSource", "BASELINE"),
                state -> person(state).add("destination", JsonParser.parseString("{\"x\":0,\"y\":64,\"z\":0}")),
                state -> person(state).getAsJsonObject("agentExperience").getAsJsonArray("episodes").get(0).getAsJsonObject()
                        .getAsJsonObject("before").getAsJsonObject("body").getAsJsonObject("cargo").remove(BREAD));
        for (var edit : changes) { var state = pending(); edit.accept(state);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state)); }
    }
    private static JsonObject pending() {
        var state = base(); state.addProperty("controller", "AGENT"); state.addProperty("controllerId", "test-carried-food");
        var resident = person(state); resident.addProperty("decisionSource", "AGENT");
        resident.addProperty("agentSequence", 1); resident.addProperty("actionResult", "ACCEPTED");
        resident.addProperty("task", "AGENT_EAT_CARRIED"); resident.addProperty("material", BREAD); resident.addProperty("agentCount", 1);
        resident.add("target", JsonParser.parseString("{\"x\":0,\"y\":64,\"z\":0}"));
        var needs = new WorldAgentProtocol.Needs(70, 15, 0, 100);
        var view = new WorldAgentProtocol.Observation("own-food", "resident-1", 0, 1, HOME, needs,
                Map.of(BREAD, 2, BERRY, 1), List.of(), "IDLE");
        var intent = new WorldAgentProtocol.Intent(view.token(), 1, WorldAgentProtocol.Kind.EAT_CARRIED, null, BREAD, 1);
        var memory = AgentExperience.begin(AgentExperience.empty("resident-1"), view, intent, "test-carried-food",
                new AgentExperience.Body(0, HOME, needs, view.cargo()));
        resident.add("agentExperience", LiveAgentExperienceJson.json(memory)); return state;
    }
    private static JsonObject completed(JsonObject pending) {
        var state = pending.deepCopy(); state.addProperty("tick", 12); var resident = person(state);
        var old = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"), "resident-1", 0, 1);
        var memory = AgentExperience.finish(old, 1, new AgentExperience.Body(12, HOME,
                new WorldAgentProtocol.Needs(20, 15, 0, 100), Map.of(BREAD, 1, BERRY, 1)), "COMPLETED");
        resident.add("agentExperience", LiveAgentExperienceJson.json(memory));
        resident.add("spatialMemory", LiveAgentSpatialMemoryJson.json(AgentSpatialMemory.resolve(
                AgentSpatialMemory.empty("resident-1", 0), memory, 12, 1)));
        resident.addProperty("task", "IDLE"); resident.add("target", JsonNull.INSTANCE); resident.add("material", JsonNull.INSTANCE);
        resident.addProperty("agentCount", 0); resident.addProperty("actionResult", "COMPLETED"); resident.addProperty("hunger", 20);
        resident.getAsJsonObject("cargo").addProperty(BREAD, 1); state.getAsJsonObject("consumed").addProperty(BREAD, 1); return state;
    }
    private static JsonObject person(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static JsonObject base() {
        return JsonParser.parseString("""
                {"version":18,"personalLearningEnabled":false,"controller":"BASELINE","controllerId":"baseline","agentBlocks":[],
                "needs":{"version":1,"profile":"LEGACY"},"dimension":"minecraft:overworld","stockpile":{"x":0,"y":64,"z":0},
                "autonomousDevelopment":false,"lastDevelopmentPlanTick":0,"quarryCenter":null,"sawmill":null,"smelter":null,"mechanicalPlan":null,
                "origin":{"x":0,"y":64,"z":0},"relocation":null,"unusableTicks":0,"retiredBlocks":[],"tick":0,"paused":false,"society":null,"incidents":[],
                "residents":[{"id":"resident-1","x":0.5,"y":64,"z":0.5,"hunger":70,"thirst":15,"fatigue":0,"health":100,"task":"IDLE",
                "target":null,"destination":null,"work":0,"stalled":0,"cargo":{"minecraft:bread":2,"minecraft:sweet_berries":1},
                "lastDecision":"Arrived","tools":{},"recipe":null,"material":null,"haul":null,"careTarget":null,
                "resourceMemory":{"ownerId":"resident-1","lastTick":0,"sightings":[]},"agentExperience":{"ownerId":"resident-1","episodes":[]},
                "witnessMemory":{"ownerId":"resident-1","nextSequence":1,"events":[]},"environmentalBurden":{"version":1,"load":0},"personalLearning":null,
                "spatialMemory":{"version":1,"ownerId":"resident-1","lastProcessedSequence":0,"dead":false,"cells":[]},
                "agentSequence":0,"decisionSource":"BASELINE","actionResult":"NONE","agentCount":0}],
                "shelterBlocks":[{"x":0,"y":64,"z":0}],"built":[],"replantSites":[],"initialItems":{"minecraft:bread":2,"minecraft:sweet_berries":1},
                "produced":{},"consumed":{},"history":[],"developing":false,"farmPlots":[],"developmentPlan":[],"developmentBuilt":[],"crafted":{},
                "imported":{},"exported":{},"exchangeInput":null,"exchangeOutput":null,"exportReserves":{}}
                """).getAsJsonObject();
    }
}
