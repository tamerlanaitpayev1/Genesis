package dev.genesis.fabric.live;

import com.google.gson.JsonNull;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentSpatialMemory;
import dev.genesis.core.agent.AgentEquipment;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.PersonalPolicyAdapter;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.core.production.SmeltingCatalog;
import dev.genesis.core.production.Blueprint;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LiveSnapshotValidatorTest {
    @Test
    void sixteenMigrationPreservesItsDomainAndUsesTerminalVersusPendingSpatialWatermarks() {
        var died = learningSnapshot(true, true);
        finishLearningEpisode(died, "DIED", 0);
        resident(died).add("personalLearning", LivePersonalLearningJson.json(PersonalLearning.terminate(learningState(died))));
        for (var current : List.of(valid(), withRecordedEpisode(), learningSnapshot(true, true), died)) {
            var old = asVersionSixteen(current); var original = old.deepCopy();
            var upgraded = LiveSnapshotValidator.upgrade(old);
            assertEquals(17, upgraded.get("version").getAsInt());
            assertEquals(original, old);
            assertEquals(original, asVersionSixteen(upgraded));
            for (var entry : upgraded.getAsJsonArray("residents")) {
                var person = entry.getAsJsonObject();
                String owner = person.get("id").getAsString();
                long sequence = person.get("agentSequence").getAsLong(), tick = upgraded.get("tick").getAsLong();
                var episodes = LiveAgentExperienceJson.read(person.getAsJsonObject("agentExperience"), owner, tick, sequence).episodes();
                long expected = !episodes.isEmpty() && episodes.getLast().result().equals("ACCEPTED") ? sequence - 1 : sequence;
                var memory = LiveAgentSpatialMemoryJson.read(person.get("spatialMemory"), owner, tick, sequence, person.get("health").getAsDouble() == 0);
                assertEquals(expected, memory.lastProcessedSequence());
                assertTrue(memory.cells().isEmpty(), "Migration must not replay old retained locations as complete travel history");
            }
            assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded));
        }
    }

    @Test
    void sixteenMigrationRetainsNonzeroV2ParametersAndAllowsOnlyItsPendingPhysicalVisit() {
        var current = learningSnapshot(true, true); finishLearningEpisode(current, "COMPLETED", 100);
        var learned = PersonalLearning.apply(learningState(current), PersonalLearning.propose(learningState(current), learningMemory(current))).state();
        assertEquals(1, learned.updates());
        assertTrue(learned.residual().stream().anyMatch(value -> value != 0));
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()]; weights[CandidatePolicyV2.FEATURES.indexOf("rest.bias")] = 2;
        var adapter = new PersonalPolicyAdapter(CandidatePolicyV2.fromWeights(weights));
        var at = new WorldAgentProtocol.Position(0, 64, 0); var needs = new WorldAgentProtocol.Needs(20, 15, 50, 100);
        var equipment = AgentEquipment.observed(Map.of()); var memory = learningMemory(current);
        var view = new WorldAgentProtocol.Observation("migration-pending-two", "resident-1", 7, 2, at, needs, Map.of(), List.of(), "IDLE",
                new WorldAgentProtocol.Feedback("AGENT", 1, "COMPLETED", "synthetic fixture"), memory, equipment);
        var selected = adapter.select(view, learned);
        assertEquals(WorldAgentProtocol.Kind.REST, selected.decision().intent().kind());
        var pending = AgentExperience.begin(memory, view, selected.decision().intent(), adapter.contract().controllerId(),
                new AgentExperience.Body(8, at, needs, Map.of(), equipment));
        var worker = resident(current);
        worker.add("personalLearning", LivePersonalLearningJson.json(PersonalLearning.accept(learned, selected.receipt(), pending)));
        worker.add("agentExperience", LiveAgentExperienceJson.json(pending));
        worker.addProperty("agentSequence", 2); worker.addProperty("actionResult", "ACCEPTED");
        worker.addProperty("task", "REST"); worker.add("target", position(0, 64, 0)); worker.addProperty("work", 5);
        current.addProperty("tick", 9);
        var old = asVersionSixteen(current); var personal = resident(old).get("personalLearning").deepCopy();
        var upgraded = LiveSnapshotValidator.upgrade(old);
        assertEquals(old, asVersionSixteen(upgraded));
        assertEquals(personal, resident(upgraded).get("personalLearning"));
        var spatial = LiveAgentSpatialMemoryJson.read(resident(upgraded).get("spatialMemory"), "resident-1", 9, 2, false);
        assertEquals(AgentSpatialMemory.empty("resident-1", 1), spatial);
        assertEquals(pending, learningMemory(upgraded));
        var completed = AgentExperience.finish(pending, 2, new AgentExperience.Body(10, at, needs, Map.of(), equipment), "COMPLETED");
        var resolved = AgentSpatialMemory.resolve(spatial, completed, 10, 2);
        assertEquals(List.of(new AgentSpatialMemory.Cell(at, 10, 1)), resolved.cells());
        assertEquals(2, resolved.lastProcessedSequence());
        assertEquals(personal, resident(upgraded).get("personalLearning"));
    }

    @Test
    void sixteenCannotSmuggleSpatialFieldsBeforeStrictHistoricalValidation() {
        var old = asVersionSixteen(valid());
        resident(old).add("spatialMemory", resident(valid()).get("spatialMemory").deepCopy());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old));
        var current = valid(); resident(current).remove("spatialMemory");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(current));
    }

    @Test
    void currentSpatialStateMustMatchItsPhysicalOwnerClockSequenceAndDeath() {
        for (Consumer<JsonObject> edit : List.<Consumer<JsonObject>>of(
                value -> resident(value).getAsJsonObject("spatialMemory").addProperty("ownerId", "resident-2"),
                value -> resident(value).getAsJsonObject("spatialMemory").addProperty("lastProcessedSequence", 1),
                value -> resident(value).getAsJsonObject("spatialMemory").addProperty("dead", true),
                value -> resident(value).getAsJsonObject("spatialMemory").addProperty("unexpected", true),
                value -> resident(value).addProperty("health", 0))) {
            var bad = valid(); edit.accept(bad);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(bad));
        }
        var visited = valid(); resident(visited).addProperty("agentSequence", 1);
        resident(visited).add("spatialMemory", LiveAgentSpatialMemoryJson.json(new AgentSpatialMemory.State("resident-1", 1, false,
                List.of(new AgentSpatialMemory.Cell(new WorldAgentProtocol.Position(3, 64, 0), 0, 1)))));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(visited));
        var future = visited.deepCopy();
        resident(future).getAsJsonObject("spatialMemory").getAsJsonArray("cells").get(0).getAsJsonObject().addProperty("lastSeenTick", 1);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(future));
        resident(visited).addProperty("health", 0); sealSpatial(resident(visited));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(visited));
        assertEquals(visited, LiveSnapshotValidator.upgrade(visited));
    }

    @Test
    void fifteenMigrationPreservesItsWholeDomainAndAddsDisabledLearningAndEmptySpatialMemory() {
        for (JsonObject current : List.of(valid(), withRecordedEpisode(), farmingOperation(true), farmingOperation(false), withIncident())) {
            var old = asVersionFifteen(current); var original = old.deepCopy();
            var upgraded = LiveSnapshotValidator.upgrade(old);
            assertEquals(17, upgraded.get("version").getAsInt());
            assertFalse(upgraded.get("personalLearningEnabled").getAsBoolean());
            for (var entry : upgraded.getAsJsonArray("residents")) assertTrue(entry.getAsJsonObject().get("personalLearning").isJsonNull());
            for (var entry : upgraded.getAsJsonArray("residents"))
                assertTrue(entry.getAsJsonObject().getAsJsonObject("spatialMemory").getAsJsonArray("cells").isEmpty());
            assertEquals(original, old); assertEquals(original, asVersionFifteen(upgraded));
            assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded));
        }
    }

    @Test
    void fifteenRejectsLearningSmugglingAndFutureVocabularyBeforeAnyMigration() {
        var old = asVersionFifteen(valid());
        for (Consumer<JsonObject> edit : List.<Consumer<JsonObject>>of(
                value -> value.addProperty("personalLearningEnabled", false),
                value -> resident(value).add("personalLearning", JsonNull.INSTANCE),
                value -> resident(value).add("personalLearning", resident(learningSnapshot(false, false)).get("personalLearning")),
                value -> resident(value).addProperty("task", "AGENT_INVENT_FUTURE"))) {
            var bad = old.deepCopy(); edit.accept(bad);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(bad));
        }
        var history = asVersionFifteen(withRecordedEpisode());
        recordedEpisode(history).getAsJsonObject("action").addProperty("kind", "INVENT_FUTURE");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(history));
        var future = valid(); future.addProperty("version", Integer.MAX_VALUE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(future));
    }

    @Test
    void currentLearningFlagIsExplicitBooleanAndRequiresRecordedLocalAgentEnrollment() {
        for (String wrong : List.of("\"false\"", "0", "null", "{}"))
            invalid(value -> value.add("personalLearningEnabled", JsonParser.parseString(wrong)));
        invalid(value -> value.remove("personalLearningEnabled"));
        invalid(value -> resident(value).remove("personalLearning"));
        invalid(value -> value.addProperty("personalLearningEnabled", true));
        for (Consumer<JsonObject> edit : List.<Consumer<JsonObject>>of(
                value -> value.addProperty("controller", "BASELINE"),
                value -> value.addProperty("controllerId", "operator:test"),
                value -> value.addProperty("controllerId", "local-v17:" + "a".repeat(64)),
                value -> value.addProperty("controllerId", "local-v2:" + "b".repeat(64)),
                value -> resident(value).add("personalLearning", JsonNull.INSTANCE))) {
            var bad = learningSnapshot(true, false); edit.accept(bad);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(bad));
        }
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(learningSnapshot(true, false)));
    }

    @Test
    void disabledHistoryAndEnabledIncompatibleContractsRemainReadableWithoutExecution() {
        var historical = learningSnapshot(false, true);
        historical.addProperty("controller", "BASELINE"); historical.addProperty("controllerId", "baseline");
        // Resolve its real action before selecting the baseline; keep the personal receipt as historical evidence.
        finishLearningEpisode(historical, "CANCELLED", 100);
        var original = historical.deepCopy();
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(historical));
        assertEquals(original, LiveSnapshotValidator.upgrade(historical));
        var enabled = learningSnapshot(true, true);
        replaceLearningRule(enabled, "e".repeat(64));
        assertFalse(PersonalLearning.compatible(learningState(enabled).contract()));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(enabled));
        assertEquals(enabled, LiveSnapshotValidator.upgrade(enabled));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(learningState(enabled), learningMemory(enabled)));
    }

    @Test
    void enabledLivingResidentsShareTheFullRecordedContractButDeadHistoryIsIndependent() {
        var state = learningSnapshot(true, false); var second = resident(state).deepCopy();
        second.addProperty("id", "resident-2");
        second.add("resourceMemory", LiveResourceMemory.json(LiveResourceMemory.empty("resident-2")));
        second.add("agentExperience", LiveAgentExperienceJson.json(AgentExperience.empty("resident-2")));
        second.add("witnessMemory", LiveAgentFactsJson.json(dev.genesis.core.agent.AgentPerception.empty("resident-2")));
        second.add("personalLearning", LivePersonalLearningJson.json(PersonalLearning.fresh("resident-2", learningState(state).contract(), 0)));
        second.add("spatialMemory", LiveAgentSpatialMemoryJson.json(AgentSpatialMemory.empty("resident-2")));
        state.getAsJsonArray("residents").add(second);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        second.getAsJsonObject("personalLearning").getAsJsonObject("contract").addProperty("ruleHash", "e".repeat(64));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        resident(state).getAsJsonObject("personalLearning").getAsJsonObject("contract").addProperty("ruleHash", "e".repeat(64));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        second.getAsJsonObject("personalLearning").getAsJsonObject("contract").addProperty("ruleHash", "f".repeat(64));
        second.addProperty("health", 0);
        sealSpatial(second);
        second.add("personalLearning", LivePersonalLearningJson.json(PersonalLearning.terminate(LivePersonalLearningJson.read(second.get("personalLearning")))));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        second.add("personalLearning", JsonNull.INSTANCE); // A never-enabled dead life needs no invented parameters.
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
    }

    @Test
    void personalStateCannotCrossOwnerFutureSequenceOrPhysicalDeathBoundaries() {
        for (Consumer<JsonObject> edit : List.<Consumer<JsonObject>>of(
                value -> resident(value).getAsJsonObject("personalLearning").addProperty("ownerId", "resident-2"),
                value -> resident(value).getAsJsonObject("personalLearning").addProperty("lastResolvedSequence", 1),
                value -> resident(value).getAsJsonObject("personalLearning").addProperty("status", "DEAD"),
                value -> resident(value).addProperty("health", 0),
                value -> resident(value).addProperty("personalLearning", "null"))) {
            var bad = learningSnapshot(false, false); edit.accept(bad);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(bad));
        }
        var dead = learningSnapshot(true, true); replaceLearningRule(dead, "e".repeat(64));
        finishLearningEpisode(dead, "DIED", 0);
        resident(dead).add("personalLearning", LivePersonalLearningJson.json(PersonalLearning.terminate(learningState(dead))));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(dead));
        assertEquals(dead, LiveSnapshotValidator.upgrade(dead));
        resident(dead).addProperty("health", 100);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(dead));
    }

    @Test
    void pendingLearningRequiresItsExactRecordedBodyActionAndRetainedEpisode() {
        var good = learningSnapshot(true, true); assertDoesNotThrow(() -> LiveSnapshotValidator.validate(good));
        for (Consumer<JsonObject> edit : List.<Consumer<JsonObject>>of(
                value -> resident(value).getAsJsonObject("agentExperience").getAsJsonArray("episodes").remove(0),
                value -> learningReceipt(value).addProperty("sequence", 2),
                value -> learningReceipt(value).addProperty("expectedRevision", 1),
                value -> learningReceipt(value).getAsJsonObject("observedBody").getAsJsonObject("needs").addProperty("fatigue", 49),
                value -> resident(value).getAsJsonObject("personalLearning").getAsJsonObject("pending").getAsJsonObject("acceptedBody").addProperty("tick", 8),
                value -> learningReceipt(value).getAsJsonObject("action").addProperty("kind", "WAIT"),
                value -> learningReceipt(value).addProperty("token", "not-authority"))) {
            var bad = good.deepCopy(); edit.accept(bad);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(bad));
        }
        var malformed = good.deepCopy(); learningReceipt(malformed).getAsJsonArray("features").remove(0);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(malformed));
    }

    /** Zero/hand-weighted policy and synthetic own REST episode; these unit fixtures are not native learning trials. */
    private static JsonObject learningSnapshot(boolean enabled, boolean pending) {
        var state = valid(); var worker = resident(state);
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()]; weights[CandidatePolicyV2.FEATURES.indexOf("rest.bias")] = 2;
        var adapter = new PersonalPolicyAdapter(CandidatePolicyV2.fromWeights(weights));
        var fresh = adapter.fresh("resident-1", 0);
        state.addProperty("personalLearningEnabled", enabled);
        if (enabled || pending) { state.addProperty("controller", "AGENT"); state.addProperty("controllerId", adapter.contract().controllerId()); }
        worker.add("personalLearning", LivePersonalLearningJson.json(fresh));
        if (!pending) return state;
        var needs = new WorldAgentProtocol.Needs(20, 15, 50, 100); worker.addProperty("fatigue", 50);
        var at = new WorldAgentProtocol.Position(0, 64, 0); var equipment = AgentEquipment.observed(Map.of());
        var empty = AgentExperience.empty("resident-1");
        var view = new WorldAgentProtocol.Observation("schema-fixture", "resident-1", 0, 1, at, needs, Map.of(), List.of(), "IDLE",
                new WorldAgentProtocol.Feedback("AGENT", 0, "NONE", "synthetic"), empty, equipment);
        var selected = adapter.select(view, fresh); assertEquals(WorldAgentProtocol.Kind.REST, selected.decision().intent().kind());
        var memory = AgentExperience.begin(empty, view, selected.decision().intent(), adapter.contract().controllerId(),
                new AgentExperience.Body(1, at, needs, Map.of(), equipment));
        worker.add("agentExperience", LiveAgentExperienceJson.json(memory));
        worker.add("personalLearning", LivePersonalLearningJson.json(PersonalLearning.accept(fresh, selected.receipt(), memory)));
        worker.addProperty("agentSequence", 1); worker.addProperty("decisionSource", "AGENT"); worker.addProperty("actionResult", "ACCEPTED");
        worker.addProperty("task", "REST"); worker.add("target", position(0, 64, 0)); worker.addProperty("work", 5);
        state.addProperty("tick", 7); return state;
    }

    private static PersonalLearning.State learningState(JsonObject state) { return LivePersonalLearningJson.read(resident(state).get("personalLearning")); }
    private static JsonObject learningReceipt(JsonObject state) { return resident(state).getAsJsonObject("personalLearning").getAsJsonObject("pending").getAsJsonObject("receipt"); }
    private static AgentExperience.State learningMemory(JsonObject state) {
        return LiveAgentExperienceJson.read(resident(state).getAsJsonObject("agentExperience"), "resident-1", state.get("tick").getAsLong(), resident(state).get("agentSequence").getAsLong());
    }
    private static void replaceLearningRule(JsonObject state, String hash) {
        var personal = resident(state).getAsJsonObject("personalLearning"); personal.getAsJsonObject("contract").addProperty("ruleHash", hash);
        if (!personal.get("pending").isJsonNull()) learningReceipt(state).getAsJsonObject("contract").addProperty("ruleHash", hash);
    }
    private static void finishLearningEpisode(JsonObject state, String result, double health) {
        var worker = resident(state); var current = learningMemory(state).episodes().getLast().accepted();
        var after = new AgentExperience.Body(state.get("tick").getAsLong(), current.position(),
                new WorldAgentProtocol.Needs(20, 15, 50, health), current.cargo(), current.equipment());
        worker.add("agentExperience", LiveAgentExperienceJson.json(AgentExperience.finish(learningMemory(state), 1, after, result)));
        worker.addProperty("task", "IDLE"); worker.add("target", JsonNull.INSTANCE); worker.addProperty("work", 0);
        worker.addProperty("health", health); worker.addProperty("actionResult", result.equals("COMPLETED") ? "COMPLETED" : "CANCELLED");
        if (health == 0) sealSpatial(worker);
    }

    @Test
    void fourteenRetainsActualEquipmentAndSceneFactsWithoutInventingLearning() {
        JsonObject old = asVersionFifteen(withRecordedEpisode()); old.addProperty("version", 14);
        JsonObject event = JsonParser.parseString("""
                {"witnessId":"resident-1","sequence":1,"tick":3,"kind":"INJURY",
                 "position":{"x":1,"y":64,"z":0},"subjectId":"resident:resident-2","actorId":""}
                """).getAsJsonObject();
        var ring = resident(old).getAsJsonObject("witnessMemory");
        ring.addProperty("nextSequence", 2); ring.getAsJsonArray("events").add(event.deepCopy());
        var scene = recordedEpisode(old).getAsJsonObject("before");
        scene.getAsJsonArray("localEvents").add(event); scene.addProperty("observedEventCount", 1);
        resident(old).getAsJsonObject("environmentalBurden").addProperty("load", 73);
        JsonObject original = old.deepCopy(), expected = old.deepCopy(); expected.addProperty("version", 17);
        expected.addProperty("personalLearningEnabled", false);
        for (var entry : expected.getAsJsonArray("residents")) entry.getAsJsonObject().add("personalLearning", JsonNull.INSTANCE);
        for (var entry : expected.getAsJsonArray("residents")) {
            var worker = entry.getAsJsonObject();
            worker.add("spatialMemory", LiveAgentSpatialMemoryJson.json(AgentSpatialMemory.empty(
                    worker.get("id").getAsString(), worker.get("agentSequence").getAsLong())));
        }
        assertEquals(expected, LiveSnapshotValidator.upgrade(old)); assertEquals(original, old);
        for (String field : List.of("equipment")) {
            var bad = old.deepCopy(); recordedBodies(bad).getFirst().remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(bad));
        }
    }

    @Test
    void fourteenCannotSmuggleFifteenTaskOrTillActionThroughMigration() {
        for (boolean till : List.of(true, false)) {
            var old = asVersionFifteen(farmingOperation(till)); old.addProperty("version", 14);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old));
        }
        var completed = farmingOperation(true); var worker = resident(completed); var episode = recordedEpisode(completed);
        worker.addProperty("task", "IDLE"); worker.add("target", JsonNull.INSTANCE); worker.add("destination", JsonNull.INSTANCE);
        worker.addProperty("actionResult", "COMPLETED");
        episode.addProperty("result", "COMPLETED"); episode.add("after", episode.get("accepted").deepCopy());
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(completed));
        var oldCompleted = asVersionFifteen(completed); oldCompleted.addProperty("version", 14);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(oldCompleted),
                "A structurally valid completed TILL must still be outside schema14's historical action domain");
    }

    @Test
    void explicitFarmingRequiresItsPaidInputsAndRetainedObservedPair() {
        for (boolean till : List.of(true, false)) {
            var reference = farmingOperation(till); assertDoesNotThrow(() -> LiveSnapshotValidator.validate(reference));
            for (Consumer<JsonObject> mutation : List.<Consumer<JsonObject>>of(
                    value -> resident(value).add("destination", JsonNull.INSTANCE),
                    value -> resident(value).add("destination", position(5, 64, 0)),
                    value -> resident(value).addProperty("agentCount", 2),
                    value -> resident(value).addProperty("decisionSource", "BASELINE"),
                    value -> value.addProperty("controller", "BASELINE"),
                    value -> resident(value).getAsJsonObject("agentExperience").getAsJsonArray("episodes").remove(0),
                    value -> { var scene = recordedEpisode(value).getAsJsonObject("before");
                        scene.getAsJsonArray("blocks").remove(1); scene.addProperty("observedBlockCount", 1); })) {
                var bad = reference.deepCopy(); mutation.accept(bad);
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(bad));
            }
            var unpaid = reference.deepCopy(); resident(unpaid).getAsJsonObject(till ? "tools" : "cargo").remove(
                    till ? "minecraft:wooden_hoe" : "minecraft:wheat_seeds");
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(unpaid));
        }
        var wrongMaterial = farmingOperation(false);
        recordedEpisode(wrongMaterial).getAsJsonObject("action").addProperty("resourceId", "minecraft:oak_sapling");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(wrongMaterial));
    }

    private static JsonObject farmingOperation(boolean till) {
        var state = withRecordedEpisode(); state.addProperty("controller", "AGENT"); state.addProperty("controllerId", "test:farming");
        var worker = resident(state); var soil = position(2, 63, 0); var air = position(2, 64, 0);
        worker.addProperty("task", till ? "AGENT_TILL" : "AGENT_PLANT"); worker.addProperty("decisionSource", "AGENT");
        worker.addProperty("actionResult", "ACCEPTED"); worker.addProperty("agentCount", till ? 0 : 1);
        worker.add("target", (till ? soil : air).deepCopy()); worker.add("destination", (till ? air : soil).deepCopy());
        if (till) { worker.getAsJsonObject("tools").addProperty("minecraft:wooden_hoe", 5);
            state.getAsJsonObject("initialItems").addProperty("minecraft:wooden_hoe", 1); }
        else { worker.addProperty("material", "minecraft:wheat_seeds"); worker.getAsJsonObject("cargo").addProperty("minecraft:wheat_seeds", 1);
            state.getAsJsonObject("initialItems").addProperty("minecraft:wheat_seeds", 1); }
        var episode = recordedEpisode(state); episode.addProperty("controllerId", "test:farming");
        episode.addProperty("result", "ACCEPTED"); episode.add("after", JsonNull.INSTANCE);
        for (var body : List.of(episode.getAsJsonObject("before").getAsJsonObject("body"), episode.getAsJsonObject("accepted"))) {
            body.add("cargo", worker.get("cargo").deepCopy());
            var equipment = new JsonObject(); equipment.addProperty("known", true); equipment.add("remainingUses", worker.get("tools").deepCopy());
            body.add("equipment", equipment);
        }
        var action = episode.getAsJsonObject("action"); action.addProperty("kind", till ? "TILL" : "PLACE");
        action.add("target", (till ? soil : air).deepCopy()); action.addProperty("resourceId", till ? "" : "minecraft:wheat_seeds");
        action.addProperty("count", till ? 0 : 1);
        var scene = episode.getAsJsonObject("before"); scene.addProperty("observedBlockCount", 2);
        var dirt = new JsonObject(); dirt.add("position", soil); dirt.addProperty("blockId", till ? "minecraft:dirt" : "minecraft:farmland"); dirt.add("properties", new JsonObject());
        var empty = new JsonObject(); empty.add("position", air); empty.addProperty("blockId", "minecraft:air"); empty.add("properties", new JsonObject());
        var blocks = new JsonArray(); blocks.add(till ? dirt : empty); blocks.add(till ? empty : dirt); scene.add("blocks", blocks);
        return state;
    }

    @Test
    void versionThirteenMigratesExactOldEvidenceWithoutInventingToolsWitnessesOrExposure() {
        JsonObject old = asVersionThirteen(withRecordedEpisode()), original = old.deepCopy();
        // An equipped tool now says nothing about which equipment was observed in a historical episode.
        resident(old).getAsJsonObject("tools").addProperty("minecraft:wooden_axe", 17);
        original = old.deepCopy();
        JsonObject upgraded = LiveSnapshotValidator.upgrade(old);
        assertEquals(original, old);
        assertEquals(original, asVersionThirteen(upgraded));
        assertEquals(17, upgraded.get("version").getAsInt());
        assertEquals(LiveAgentFactsJson.json(dev.genesis.core.agent.AgentPerception.empty("resident-1")),
                resident(upgraded).get("witnessMemory"));
        assertEquals(LiveAgentFactsJson.json(dev.genesis.core.biology.EnvironmentalBurden.State.clear()),
                resident(upgraded).get("environmentalBurden"));
        for (JsonObject body : recordedBodies(upgraded)) {
            assertFalse(body.getAsJsonObject("equipment").get("known").getAsBoolean());
            assertTrue(body.getAsJsonObject("equipment").getAsJsonObject("remainingUses").isEmpty());
        }
        JsonObject scene = recordedEpisode(upgraded).getAsJsonObject("before");
        assertTrue(scene.getAsJsonArray("localPeople").isEmpty());
        assertTrue(scene.getAsJsonArray("localEvents").isEmpty());
        assertEquals(0, scene.get("observedPeopleCount").getAsInt());
        assertEquals(0, scene.get("observedEventCount").getAsInt());
        assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded));
    }

    @Test
    void historicalGlobalIncidentsNeverBecomeNewPersonalWitnessesDuringMigration() {
        JsonObject old = asVersionThirteen(withIncident());
        JsonObject upgraded = LiveSnapshotValidator.upgrade(old);
        assertEquals(old.get("incidents"), upgraded.get("incidents"));
        for (var entry : upgraded.getAsJsonArray("residents")) {
            JsonObject person = entry.getAsJsonObject();
            assertEquals(LiveAgentFactsJson.json(dev.genesis.core.agent.AgentPerception.empty(person.get("id").getAsString())),
                    person.get("witnessMemory"));
        }
    }

    @Test
    void versionThirteenMustValidateItsExactShapeBeforeMigration() {
        for (String field : List.of("witnessMemory", "environmentalBurden")) {
            JsonObject bad = asVersionThirteen(withRecordedEpisode());
            resident(bad).add(field, resident(valid()).get(field).deepCopy());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(bad), field);
        }
        for (int index = 0; index < 3; index++) {
            JsonObject bad = asVersionThirteen(withRecordedEpisode());
            recordedBodies(bad).get(index).add("equipment", JsonParser.parseString("{\"known\":false,\"remainingUses\":{}}"));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(bad), "legacy equipment " + index);
        }
        for (String field : List.of("localPeople", "localEvents", "observedPeopleCount", "observedEventCount")) {
            JsonObject bad = asVersionThirteen(withRecordedEpisode());
            recordedEpisode(bad).getAsJsonObject("before").add(field,
                    recordedEpisode(withRecordedEpisode()).getAsJsonObject("before").get(field).deepCopy());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(bad), field);
        }
        JsonObject missing = asVersionThirteen(withRecordedEpisode());
        recordedBodies(missing).getFirst().remove("cargo");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(missing));
        JsonObject coerced = asVersionThirteen(withRecordedEpisode());
        recordedBodies(coerced).getFirst().addProperty("tick", "4");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(coerced));
        JsonObject novelAction = asVersionThirteen(withRecordedEpisode());
        recordedEpisode(novelAction).getAsJsonObject("action").addProperty("kind", "EQUIP");
        recordedEpisode(novelAction).getAsJsonObject("action").addProperty("resourceId", "minecraft:wooden_axe");
        recordedEpisode(novelAction).getAsJsonObject("action").addProperty("count", 1);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(novelAction));
    }

    @Test
    void currentSchemaMissingFactsAreErrorsAndNeverImplicitLegacyDefaults() {
        for (String field : List.of("witnessMemory", "environmentalBurden")) {
            invalid(value -> resident(value).remove(field));
            invalid(value -> resident(value).add(field, JsonNull.INSTANCE));
        }
        for (int index = 0; index < 3; index++) {
            JsonObject missing = withRecordedEpisode();
            recordedBodies(missing).get(index).remove("equipment");
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(missing));
        }
        for (String field : List.of("localPeople", "observedPeopleCount", "localEvents", "observedEventCount")) {
            JsonObject missing = withRecordedEpisode();
            recordedEpisode(missing).getAsJsonObject("before").remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(missing), field);
        }
    }

    @Test
    void currentSchemaFactsRejectMismatchedOwnersInvalidDosesAndPrimitiveCoercion() {
        invalid(value -> resident(value).getAsJsonObject("witnessMemory").addProperty("ownerId", "resident-2"));
        invalid(value -> resident(value).getAsJsonObject("witnessMemory").addProperty("nextSequence", 2));
        invalid(value -> resident(value).getAsJsonObject("witnessMemory").addProperty("hiddenWorldHistory", true));
        for (String field : List.of("ownerId", "nextSequence", "events"))
            invalid(value -> resident(value).getAsJsonObject("witnessMemory").remove(field));
        for (String bad : List.of("-1", "24001", "0.5", "\"0\"", "false"))
            invalid(value -> resident(value).getAsJsonObject("environmentalBurden").add("load", JsonParser.parseString(bad)));
        invalid(value -> resident(value).getAsJsonObject("environmentalBurden").remove("load"));
        invalid(value -> resident(value).getAsJsonObject("environmentalBurden").addProperty("version", 2));
        JsonObject unknownWithTools = withRecordedEpisode();
        var equipment = recordedBodies(unknownWithTools).getFirst().getAsJsonObject("equipment");
        equipment.addProperty("known", false);
        equipment.getAsJsonObject("remainingUses").addProperty("minecraft:wooden_axe", 1);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(unknownWithTools));
        JsonObject coercedKnown = withRecordedEpisode();
        recordedBodies(coercedKnown).getFirst().getAsJsonObject("equipment").addProperty("known", "true");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(coercedKnown));
    }

    @Test
    void currentFactsRoundTripWithRealHistoryAndRejectFutureOrOtherWitnessEvidence() {
        JsonObject state = withRecordedEpisode();
        var event = JsonParser.parseString("""
                {"witnessId":"resident-1","sequence":1,"tick":3,"kind":"INJURY",
                "position":{"x":1,"y":64,"z":0},"subjectId":"resident:resident-2","actorId":""}
                """).getAsJsonObject();
        JsonObject witness = resident(state).getAsJsonObject("witnessMemory");
        witness.addProperty("nextSequence", 2); witness.getAsJsonArray("events").add(event);
        resident(state).getAsJsonObject("environmentalBurden").addProperty("load", 3607);
        JsonObject scene = recordedEpisode(state).getAsJsonObject("before");
        scene.getAsJsonArray("localEvents").add(event.deepCopy()); scene.addProperty("observedEventCount", 1);
        scene.getAsJsonArray("localPeople").add(JsonParser.parseString("""
                {"id":"resident:resident-2","entityTypeId":"genesis:resident",
                 "position":{"x":1,"y":64,"z":0},"hurt":true,"onFire":false}
                """));
        scene.addProperty("observedPeopleCount", 1);
        assertEquals(state, LiveSnapshotValidator.upgrade(state));
        JsonObject future = state.deepCopy();
        resident(future).getAsJsonObject("witnessMemory").getAsJsonArray("events").get(0).getAsJsonObject().addProperty("tick", 8);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(future));
        JsonObject foreign = state.deepCopy();
        recordedEpisode(foreign).getAsJsonObject("before").getAsJsonArray("localEvents").get(0).getAsJsonObject()
                .addProperty("witnessId", "resident-2");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(foreign));
        JsonObject hiddenHealth = state.deepCopy();
        recordedEpisode(hiddenHealth).getAsJsonObject("before").getAsJsonArray("localPeople").get(0).getAsJsonObject()
                .addProperty("health", 5);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(hiddenHealth));
        JsonObject wrongCount = state.deepCopy();
        recordedEpisode(wrongCount).getAsJsonObject("before").addProperty("observedPeopleCount", 0);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(wrongCount));
    }

    private static JsonObject withRecordedEpisode() {
        JsonObject state = valid(); state.addProperty("tick", 7);
        resident(state).addProperty("agentSequence", 3);
        resident(state).getAsJsonObject("agentExperience").getAsJsonArray("episodes").add(JsonParser.parseString("""
                {"sequence":3,"controllerId":"local:test","result":"COMPLETED",
                 "before":{"body":{"tick":4,"position":{"x":0,"y":64,"z":0},
                  "needs":{"hunger":20,"thirst":15,"fatigue":3,"health":100},"cargo":{},
                  "equipment":{"known":true,"remainingUses":{"minecraft:wooden_axe":25}}},
                  "blocks":[],"observedBlockCount":0,"localPeople":[],"observedPeopleCount":0,
                  "localEvents":[],"observedEventCount":0},
                 "action":{"kind":"WAIT","target":null,"resourceId":"","count":0},
                 "accepted":{"tick":5,"position":{"x":0,"y":64,"z":0},
                  "needs":{"hunger":21,"thirst":15,"fatigue":3,"health":100},"cargo":{},
                  "equipment":{"known":true,"remainingUses":{"minecraft:wooden_axe":25}}},
                 "after":{"tick":7,"position":{"x":0,"y":64,"z":0},
                  "needs":{"hunger":21,"thirst":15,"fatigue":3,"health":100},"cargo":{},
                  "equipment":{"known":true,"remainingUses":{"minecraft:wooden_axe":24}}}}
                """));
        return state;
    }

    private static JsonObject recordedEpisode(JsonObject state) {
        return resident(state).getAsJsonObject("agentExperience").getAsJsonArray("episodes").get(0).getAsJsonObject();
    }

    private static List<JsonObject> recordedBodies(JsonObject state) {
        JsonObject episode = recordedEpisode(state);
        return List.of(episode.getAsJsonObject("before").getAsJsonObject("body"),
                episode.getAsJsonObject("accepted"), episode.getAsJsonObject("after"));
    }

    private static JsonObject asVersionThirteen(JsonObject input) {
        JsonObject result = asVersionFifteen(input); result.addProperty("version", 13);
        for (var entry : result.getAsJsonArray("residents")) {
            JsonObject person = entry.getAsJsonObject();
            person.remove("witnessMemory"); person.remove("environmentalBurden");
            for (var saved : person.getAsJsonObject("agentExperience").getAsJsonArray("episodes")) {
                JsonObject episode = saved.getAsJsonObject(), scene = episode.getAsJsonObject("before");
                scene.getAsJsonObject("body").remove("equipment");
                episode.getAsJsonObject("accepted").remove("equipment");
                if (!episode.get("after").isJsonNull()) episode.getAsJsonObject("after").remove("equipment");
                for (String field : List.of("localPeople", "observedPeopleCount", "localEvents", "observedEventCount")) scene.remove(field);
            }
        }
        return result;
    }

    private static JsonObject asVersionFifteen(JsonObject input) {
        JsonObject result = asVersionSixteen(input); result.addProperty("version", 15); result.remove("personalLearningEnabled");
        for (var entry : result.getAsJsonArray("residents")) entry.getAsJsonObject().remove("personalLearning");
        return result;
    }

    private static JsonObject asVersionSixteen(JsonObject input) {
        JsonObject result = input.deepCopy(); result.addProperty("version", 16);
        for (var entry : result.getAsJsonArray("residents")) entry.getAsJsonObject().remove("spatialMemory");
        return result;
    }

    private static void sealSpatial(JsonObject resident) {
        resident.add("spatialMemory", LiveAgentSpatialMemoryJson.json(AgentSpatialMemory.terminate(
                LiveAgentSpatialMemoryJson.read(resident.get("spatialMemory")))));
    }


    @Test
    void versionTwelveMigrationKeepsPaidWorkAndAddsNoInventedPersonalExperience() {
        JsonObject current = agentOperation("AGENT_WITHDRAW");
        current.addProperty("tick", 45);
        resident(current).addProperty("work", 3);
        resident(current).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 2);
        JsonObject old = asVersionTwelve(current), original = old.deepCopy();
        JsonObject upgraded = LiveSnapshotValidator.upgrade(old);
        assertEquals(original, old);
        assertEquals(original, asVersionTwelve(upgraded));
        assertEquals(17, upgraded.get("version").getAsInt());
        assertEquals(LiveAgentExperienceJson.json(AgentExperience.empty("resident-1")), resident(upgraded).get("agentExperience"));
        assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded));
    }

    @Test
    void versionTwelveCannotSmuggleExperienceBeforeMigration() {
        JsonObject old = asVersionTwelve(valid());
        resident(old).add("agentExperience", LiveAgentExperienceJson.json(AgentExperience.empty("resident-1")));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old));
    }

    @Test
    void personalExperienceRequiresStrictShapeAndOwnIdentity() {
        invalid(state -> resident(state).remove("agentExperience"));
        invalid(state -> resident(state).add("agentExperience", JsonNull.INSTANCE));
        invalid(state -> resident(state).getAsJsonObject("agentExperience").addProperty("ownerId", "resident-2"));
        invalid(state -> resident(state).getAsJsonObject("agentExperience").addProperty("ownerId", 1));
        invalid(state -> resident(state).getAsJsonObject("agentExperience").remove("episodes"));
        invalid(state -> resident(state).getAsJsonObject("agentExperience").addProperty("episodes", "[]"));
        invalid(state -> resident(state).getAsJsonObject("agentExperience").addProperty("hiddenWorldKnowledge", true));
    }

    @Test
    void versionElevenMigrationPreservesAcceptedMovementAndCargoWithoutInventingPaidBlocks() {
        JsonObject current = valid(); current.addProperty("controller", "AGENT");
        current.addProperty("controllerId", "local:old-controller");
        JsonObject worker = resident(current);
        worker.addProperty("task", "AGENT_MOVE"); worker.add("target", position(2, 64, 0));
        worker.addProperty("agentSequence", 7); worker.addProperty("decisionSource", "AGENT");
        worker.addProperty("actionResult", "ACCEPTED"); worker.addProperty("work", 5);
        worker.getAsJsonObject("cargo").addProperty("minecraft:oak_log", 1);
        JsonObject old = asVersionEleven(current), original = old.deepCopy();
        JsonObject upgraded = LiveSnapshotValidator.upgrade(old);
        assertEquals(original, old);
        assertEquals(original, asVersionEleven(upgraded));
        assertEquals(17, upgraded.get("version").getAsInt());
        assertTrue(upgraded.getAsJsonArray("agentBlocks").isEmpty());
        assertEquals(0, resident(upgraded).get("agentCount").getAsInt());
        assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded));
    }

    @Test
    void frozenVersionElevenRejectsAgentConstructionFieldsAndTasksBeforeAddingDefaults() {
        JsonObject paidBlocks = asVersionEleven(valid()); paidBlocks.add("agentBlocks", new JsonArray());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(paidBlocks));
        JsonObject count = asVersionEleven(valid()); resident(count).addProperty("agentCount", 0);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(count));
        for (String task : List.of("AGENT_WITHDRAW", "AGENT_CRAFT", "AGENT_PLACE")) {
            JsonObject old = asVersionEleven(valid()); resident(old).addProperty("task", task);
            resident(old).add("target", position());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old), task);
        }
    }

    @Test
    void explicitAgentOperationsPersistExactPayloadWithoutRequiringABaselineBuildingPlan() {
        for (String task : List.of("AGENT_WITHDRAW", "AGENT_CRAFT", "AGENT_PLACE")) {
            JsonObject state = agentOperation(task);
            resident(state).addProperty("work", 9);
            resident(state).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 3);
            assertEquals(state, LiveSnapshotValidator.upgrade(state), task);
            assertTrue(state.getAsJsonArray("developmentPlan").isEmpty());
        }
        JsonObject withdraw = agentOperation("AGENT_WITHDRAW"); resident(withdraw).addProperty("agentCount", 64);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(withdraw));
        JsonObject workbenchRecipe = agentOperation("AGENT_CRAFT");
        resident(workbenchRecipe).addProperty("recipe", "minecraft:wooden_axe");
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(workbenchRecipe));
        for (String block : List.of("minecraft:oak_log", "minecraft:oak_planks", "minecraft:crafting_table")) {
            JsonObject state = agentOperation("AGENT_PLACE"); resident(state).addProperty("material", block);
            state.getAsJsonArray("agentBlocks").add(agentBlock(4, block));
            assertEquals(state, LiveSnapshotValidator.upgrade(state));
        }
    }

    @Test
    void explicitAgentPayloadRejectsWrongSourceCountRecipeMaterialAndWithdrawalTarget() {
        for (String task : List.of("AGENT_WITHDRAW", "AGENT_CRAFT", "AGENT_PLACE")) {
            JsonObject baseline = agentOperation(task); baseline.addProperty("controller", "BASELINE");
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(baseline));
            for (String source : List.of("BASELINE", "OPERATOR")) {
                JsonObject state = agentOperation(task); resident(state).addProperty("decisionSource", source);
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            }
            for (String count : List.of("0", "-1", "65", "1.5", "\"1\"", "null", "true")) {
                JsonObject state = agentOperation(task); resident(state).add("agentCount", JsonParser.parseString(count));
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            }
            JsonObject noTarget = agentOperation(task); resident(noTarget).add("target", JsonNull.INSTANCE);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(noTarget));
        }
        for (String task : List.of("AGENT_CRAFT", "AGENT_PLACE")) {
            JsonObject state = agentOperation(task); resident(state).addProperty("agentCount", 2);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        }
        invalid(state -> resident(state).addProperty("agentCount", 1));
        JsonObject moved = agentOperation("AGENT_WITHDRAW"); resident(moved).add("target", position(1, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(moved));
        for (String task : List.of("AGENT_WITHDRAW", "AGENT_PLACE")) {
            JsonObject unknown = agentOperation(task); resident(unknown).addProperty("material", "minecraft:bedrock");
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(unknown));
            JsonObject noMaterial = agentOperation(task); resident(noMaterial).add("material", JsonNull.INSTANCE);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(noMaterial));
            JsonObject extraRecipe = agentOperation(task); resident(extraRecipe).addProperty("recipe", "minecraft:oak_planks");
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(extraRecipe));
        }
        for (String recipe : List.of("genesis:sawn_planks", "genesis:smelt_iron_1", "genesis:unknown")) {
            JsonObject state = agentOperation("AGENT_CRAFT"); resident(state).addProperty("recipe", recipe);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        }
        JsonObject noRecipe = agentOperation("AGENT_CRAFT"); resident(noRecipe).add("recipe", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(noRecipe));
        JsonObject extraMaterial = agentOperation("AGENT_CRAFT"); resident(extraMaterial).addProperty("material", "minecraft:oak_log");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(extraMaterial));
    }

    @Test
    void paidAgentBlockRecordsAreStrictUniqueAndBoundedWithoutAssumingTheyStillExist() {
        JsonObject full = valid();
        for (int i = 0; i < 256; i++) full.getAsJsonArray("agentBlocks").add(agentBlock(i + 2, "minecraft:oak_planks"));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(full));
        full.getAsJsonArray("agentBlocks").add(agentBlock(258, "minecraft:oak_planks"));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(full));
        JsonObject duplicate = valid(); duplicate.getAsJsonArray("agentBlocks").add(agentBlock(4, "minecraft:oak_log"));
        duplicate.getAsJsonArray("agentBlocks").add(agentBlock(4, "minecraft:oak_planks"));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(duplicate));
        invalid(state -> state.add("agentBlocks", JsonNull.INSTANCE));
        invalid(state -> state.add("agentBlocks", new JsonObject()));
        for (Consumer<JsonObject> mutation : List.<Consumer<JsonObject>>of(
                block -> block.remove("position"), block -> block.remove("block"),
                block -> block.addProperty("paid", true), block -> block.addProperty("block", "minecraft:stone"),
                block -> block.addProperty("block", 1), block -> block.add("position", JsonNull.INSTANCE),
                block -> block.add("position", position(30_000_000, 64, 0)),
                block -> block.add("position", position(0, 2048, 0)))) {
            JsonObject state = valid(), block = agentBlock(4, "minecraft:oak_log"); mutation.accept(block);
            state.getAsJsonArray("agentBlocks").add(block);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        }
    }

    private static JsonObject agentOperation(String task) {
        JsonObject state = valid(); state.addProperty("controller", "AGENT");
        JsonObject worker = resident(state); worker.addProperty("task", task);
        worker.addProperty("decisionSource", "AGENT"); worker.addProperty("actionResult", "ACCEPTED");
        worker.addProperty("agentSequence", 1); worker.addProperty("agentCount", 1);
        worker.add("target", task.equals("AGENT_WITHDRAW") ? position() : position(2, 64, 0));
        if (task.equals("AGENT_CRAFT")) worker.addProperty("recipe", "minecraft:oak_planks");
        else worker.addProperty("material", "minecraft:oak_log");
        return state;
    }

    private static JsonObject agentBlock(int x, String id) {
        JsonObject block = new JsonObject(); block.add("position", position(x, 64, 0)); block.addProperty("block", id); return block;
    }

    @Test
    void versionTenMigrationKeepsPaidTasksAndExplicitlySelectsBaseline() {
        JsonObject current = mechanical("X");
        var worker = resident(current);
        worker.addProperty("task", "PLACE_MECHANICAL");
        worker.addProperty("material", "minecraft:stonecutter");
        worker.add("target", current.getAsJsonObject("mechanicalPlan").get("machine").deepCopy());
        worker.getAsJsonObject("cargo").addProperty("minecraft:stonecutter", 1);
        worker.addProperty("work", 11);
        JsonObject old = asVersionTen(current), before = old.deepCopy();
        JsonObject upgraded = LiveSnapshotValidator.upgrade(old);
        assertEquals(before, old);
        assertEquals(before, asVersionTen(upgraded), "Migration changed paid work or another legacy field");
        assertEquals("BASELINE", upgraded.get("controller").getAsString());
        assertEquals("baseline", upgraded.get("controllerId").getAsString());
        assertEquals(0, resident(upgraded).get("agentSequence").getAsLong());
        assertEquals("BASELINE", resident(upgraded).get("decisionSource").getAsString());
        assertEquals("NONE", resident(upgraded).get("actionResult").getAsString());
        assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded));
    }

    @Test
    void versionTenRejectsAgentFieldsAndMovementBeforeMigration() {
        for (String field : List.of("controller", "controllerId")) {
            JsonObject old = asVersionTen(valid()); old.add(field, valid().get(field));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old), field);
        }
        for (String field : List.of("agentSequence", "decisionSource", "actionResult")) {
            JsonObject old = asVersionTen(valid()); resident(old).add(field, resident(valid()).get(field));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old), field);
        }
        JsonObject old = asVersionTen(valid()); resident(old).addProperty("task", "AGENT_MOVE");
        resident(old).add("target", position());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old));
    }

    @Test
    void agentControlAndDecisionMetadataRoundtripWithoutCoercionOrFallback() {
        JsonObject state = valid(); state.addProperty("controller", "AGENT");
        state.addProperty("controllerId", "local:model-1.2_test");
        var worker = resident(state); worker.addProperty("task", "AGENT_MOVE");
        worker.add("target", position(2, 64, 0)); worker.addProperty("agentSequence", Long.MAX_VALUE - 1);
        worker.addProperty("decisionSource", "AGENT"); worker.addProperty("actionResult", "ACCEPTED");
        assertEquals(state, LiveSnapshotValidator.upgrade(state));
        state.addProperty("controllerId", "a".repeat(96));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        for (String source : List.of("BASELINE", "AGENT", "OPERATOR"))
            for (String result : List.of("NONE", "ACCEPTED", "COMPLETED", "CANCELLED", "REJECTED")) {
                JsonObject copy = valid(); resident(copy).addProperty("decisionSource", source);
                resident(copy).addProperty("actionResult", result);
                assertDoesNotThrow(() -> LiveSnapshotValidator.validate(copy));
            }
        for (String controller : List.of("", "baseline", "AUTO", "AGENT "))
            invalid(snapshot -> snapshot.addProperty("controller", controller));
        for (String controllerId : List.of("", "a".repeat(97), "agent space", "agent\nline", "agent/path", "модель"))
            invalid(snapshot -> snapshot.addProperty("controllerId", controllerId));
        for (String sequence : List.of("-1", "9223372036854775807", "9223372036854775808", "0.5", "\"1\"", "null", "true"))
            invalid(snapshot -> resident(snapshot).add("agentSequence", JsonParser.parseString(sequence)));
        invalid(snapshot -> snapshot.addProperty("controller", true));
        invalid(snapshot -> snapshot.addProperty("controllerId", 1));
        invalid(snapshot -> resident(snapshot).addProperty("decisionSource", "MODEL"));
        invalid(snapshot -> resident(snapshot).addProperty("actionResult", "DONE"));
        JsonObject missingTarget = state.deepCopy(); resident(missingTarget).add("target", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(missingTarget));
    }

    @Test
    void versionNineMigrationPreservesInterruptedSawingMemoryAndAutonomyWithoutClaimingPaidConstruction() {
        JsonObject old = asVersionNine(valid());
        old.addProperty("tick", 80); old.addProperty("developing", true); old.addProperty("autonomousDevelopment", true);
        old.addProperty("lastDevelopmentPlanTick", 60); old.add("sawmill", position(6, 64, 0));
        resident(old).addProperty("task", "CRAFT"); resident(old).addProperty("recipe", "genesis:sawn_planks");
        resident(old).add("target", old.get("sawmill").deepCopy()); resident(old).addProperty("work", 19);
        resident(old).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 1);
        var memory = LiveResourceMemory.observeNearby(LiveResourceMemory.empty("resident-1"), LiveResourceMemory.Kind.OAK_LOG,
                new LiveResourceMemory.Cell(2, 64, 0), new LiveResourceMemory.Cell(0, 64, 0), 20, true);
        resident(old).add("resourceMemory", LiveResourceMemory.json(memory));
        JsonObject original = old.deepCopy(), upgraded = LiveSnapshotValidator.upgrade(old);
        assertEquals(original, old); assertEquals(17, upgraded.get("version").getAsInt());
        assertTrue(upgraded.get("mechanicalPlan").isJsonNull());
        assertEquals(original, asVersionNine(upgraded));
        assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded));
    }

    @Test
    void oldSchemasRejectNewMechanicalAidFieldsTasksAndStonecutterRecipeButKeepOldStoneSmelting() {
        JsonObject newField = asVersionNine(valid()); newField.add("mechanicalPlan", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(newField));
        for (String task : List.of("TAKE_MECHANICAL", "PLACE_MECHANICAL", "TAKE_AID_FOOD", "FEED_ADULT")) {
            JsonObject old = asVersionNine(valid()); resident(old).addProperty("task", task); resident(old).add("target", position());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old), task);
        }
        for (int version : List.of(6, 7, 8, 9)) {
            JsonObject current = smelting(); resident(current).addProperty("task", "CRAFT");
            resident(current).addProperty("recipe", "genesis:smelt_stone_8"); resident(current).add("target", current.get("smelter").deepCopy());
            JsonObject old = switch (version) {
                case 6 -> asVersionSix(current); case 7 -> asVersionSeven(current);
                case 8 -> asVersionEight(current); default -> asVersionNine(current);
            };
            assertDoesNotThrow(() -> LiveSnapshotValidator.upgrade(old), "Old stone smelting version " + version);
            resident(old).addProperty("recipe", "minecraft:stonecutter");
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old));
        }
        JsonObject current = valid(); resident(current).addProperty("task", "CRAFT");
        resident(current).addProperty("recipe", "minecraft:stonecutter"); resident(current).add("target", position());
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(current));
    }

    @Test
    void mechanicalPlanRequiresExactBoundedWaterMachineShaftGeometryAndExplicitPaidFlags() {
        for (String axis : List.of("X", "Z")) for (boolean machinePaid : List.of(false, true)) for (boolean shaftPaid : List.of(false, true)) {
            JsonObject state = mechanical(axis); var plan = state.getAsJsonObject("mechanicalPlan");
            plan.addProperty("machinePaid", machinePaid); plan.addProperty("shaftPaid", shaftPaid);
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        }
        List<Consumer<JsonObject>> invalid = List.of(
                state -> state.getAsJsonObject("mechanicalPlan").remove("water"),
                state -> state.getAsJsonObject("mechanicalPlan").addProperty("machinePaid", "false"),
                state -> state.getAsJsonObject("mechanicalPlan").addProperty("shaftPaid", 0),
                state -> state.getAsJsonObject("mechanicalPlan").addProperty("axis", "Y"),
                state -> state.getAsJsonObject("mechanicalPlan").addProperty("axis", "Z"),
                state -> state.getAsJsonObject("mechanicalPlan").addProperty("unknown", 1),
                state -> state.getAsJsonObject("mechanicalPlan").add("water", position(8, 64, 0)),
                state -> state.getAsJsonObject("mechanicalPlan").add("shaft", position(9, 64, 0)),
                state -> state.getAsJsonObject("mechanicalPlan").add("water", position(5, 65, 0)),
                state -> state.add("sawmill", position(7, 64, 0)),
                state -> state.addProperty("developing", false),
                state -> state.add("smelter", position(5, 64, 0)),
                state -> state.getAsJsonArray("retiredBlocks").add(position(7, 64, 0)),
                state -> state.getAsJsonArray("farmPlots").add(position(5, 63, 0)),
                state -> state.getAsJsonArray("shelterBlocks").add(position(5, 64, 0)),
                state -> state.getAsJsonArray("developmentPlan").add(buildCell(5, 64, 0)),
                state -> state.add("exchangeInput", position(7, 64, 0)));
        for (Consumer<JsonObject> mutation : invalid) {
            JsonObject state = mechanical("X"); mutation.accept(state);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        }
        JsonObject edge = mechanical("X"); edge.add("sawmill", position(24, 64, 0));
        var plan = edge.getAsJsonObject("mechanicalPlan"); plan.add("machine", position(24, 64, 0));
        plan.add("water", position(23, 64, 0)); plan.add("shaft", position(25, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(edge));
    }

    @Test
    void mechanicalTasksKeepPartTargetMaterialAndExactlyOnePaidCargoAcrossInterruptedPlacement() {
        for (String material : List.of("minecraft:stonecutter", "minecraft:oak_log")) {
            JsonObject take = mechanical("X"); JsonObject worker = resident(take);
            JsonObject site = take.getAsJsonObject("mechanicalPlan").getAsJsonObject(material.endsWith("stonecutter") ? "machine" : "shaft");
            worker.addProperty("task", "TAKE_MECHANICAL"); worker.addProperty("material", material);
            worker.add("target", take.get("stockpile").deepCopy()); worker.add("destination", site.deepCopy());
            assertEquals(take, LiveSnapshotValidator.upgrade(take));
            JsonObject place = take.deepCopy(); worker = resident(place);
            worker.addProperty("task", "PLACE_MECHANICAL"); worker.add("target", site.deepCopy()); worker.add("destination", JsonNull.INSTANCE);
            worker.getAsJsonObject("cargo").addProperty(material, 1); worker.addProperty("work", 11);
            assertEquals(place, LiveSnapshotValidator.upgrade(place));
            for (Consumer<JsonObject> mutation : List.<Consumer<JsonObject>>of(
                    state -> state.add("mechanicalPlan", JsonNull.INSTANCE),
                    state -> resident(state).add("target", position(9, 64, 9)),
                    state -> resident(state).add("destination", site.deepCopy()),
                    state -> resident(state).addProperty("material", "minecraft:stone"),
                    state -> resident(state).getAsJsonObject("cargo").addProperty(material, 2),
                    state -> resident(state).getAsJsonObject("cargo").addProperty("minecraft:stick", 1))) {
                JsonObject broken = place.deepCopy(); mutation.accept(broken);
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(broken));
            }
            resident(take).getAsJsonObject("cargo").addProperty(material, 1);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(take));
        }
    }

    @Test
    void adultAidRequiresAnotherRegisteredRecipientAndPreservesCargoAcrossTheirDeath() {
        for (String item : List.of("minecraft:bread", "minecraft:apple", "minecraft:sweet_berries")) {
            JsonObject take = twoResidents(); var worker = resident(take);
            worker.addProperty("task", "TAKE_AID_FOOD"); worker.addProperty("careTarget", "resident-2"); worker.add("target", position());
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(take));
            JsonObject feed = take.deepCopy(); worker = resident(feed); worker.addProperty("task", "FEED_ADULT");
            worker.add("target", position(1, 64, 0)); worker.getAsJsonObject("cargo").addProperty(item, 1);
            assertEquals(feed, LiveSnapshotValidator.upgrade(feed));
            JsonObject deadRecipient = feed.deepCopy();
            deadRecipient.getAsJsonArray("residents").get(1).getAsJsonObject().addProperty("health", 0);
            sealSpatial(deadRecipient.getAsJsonArray("residents").get(1).getAsJsonObject());
            assertEquals(deadRecipient, LiveSnapshotValidator.upgrade(deadRecipient),
                    "A native death must preserve the helper's paid cargo for safe cancellation after reopening");
            for (Consumer<JsonObject> mutation : List.<Consumer<JsonObject>>of(
                    state -> resident(state).add("careTarget", JsonNull.INSTANCE),
                    state -> resident(state).addProperty("careTarget", "resident-1"),
                    state -> resident(state).addProperty("careTarget", "resident-3"),
                    state -> resident(state).addProperty("material", item),
                    state -> resident(state).getAsJsonObject("cargo").addProperty(item, 2),
                    state -> resident(state).getAsJsonObject("cargo").addProperty("minecraft:stone", 1),
                    state -> resident(state).add("cargo", new JsonObject()))) {
                JsonObject broken = feed.deepCopy(); mutation.accept(broken);
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(broken));
            }
            resident(take).getAsJsonObject("cargo").addProperty(item, 1);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(take));
        }
    }

    private static JsonObject mechanical(String axis) {
        JsonObject state = valid(); state.addProperty("developing", true); state.add("sawmill", position(6, 64, 0));
        var plan = new JsonObject(); plan.add("machine", position(6, 64, 0));
        plan.add("shaft", axis.equals("X") ? position(7, 64, 0) : position(6, 64, 1));
        plan.add("water", axis.equals("X") ? position(5, 64, 0) : position(6, 64, -1));
        plan.addProperty("axis", axis); plan.addProperty("machinePaid", false); plan.addProperty("shaftPaid", false);
        state.add("mechanicalPlan", plan); return state;
    }

    @Test
    void versionEightMigrationPreservesPaidInterruptedWorkWithoutInventingExperienceOrAutonomy() {
        JsonObject old = asVersionEight(valid());
        old.addProperty("tick", 123);
        old.add("needs", new LiveNeeds.Config(1, LiveNeeds.Profile.NATIVE_LONG).json());
        old.getAsJsonObject("initialItems").addProperty("minecraft:sweet_berries", 1);
        resident(old).addProperty("task", "PLANT_BERRY");
        resident(old).add("target", position(9, 64, 9));
        resident(old).addProperty("work", 11);
        resident(old).addProperty("lastDecision", "Paid berry carried to planting site");
        resident(old).getAsJsonObject("cargo").addProperty("minecraft:sweet_berries", 1);
        JsonObject original = old.deepCopy();
        JsonObject migrated = LiveSnapshotValidator.upgrade(old);
        assertEquals(original, old, "Migration mutated its input");
        assertEquals(17, migrated.get("version").getAsInt());
        assertFalse(migrated.get("autonomousDevelopment").getAsBoolean());
        assertEquals(0, migrated.get("lastDevelopmentPlanTick").getAsLong());
        assertEquals(LiveResourceMemory.json(LiveResourceMemory.empty("resident-1")), resident(migrated).get("resourceMemory"));
        assertEquals(original, asVersionEight(migrated), "Migration changed paid cargo, tasks, needs or another old field");
        assertEquals(migrated, LiveSnapshotValidator.upgrade(migrated), "Repeated migration changed current state");
        resident(migrated).getAsJsonObject("cargo").addProperty("minecraft:sweet_berries", 2);
        assertEquals(1, resident(old).getAsJsonObject("cargo").get("minecraft:sweet_berries").getAsInt());
    }

    @Test
    void schemaEightRejectsNewAutonomyAndPersonalMemoryFieldsBeforeAddingDefaults() {
        for (String field : List.of("autonomousDevelopment", "lastDevelopmentPlanTick")) {
            JsonObject old = asVersionEight(valid());
            old.add(field, valid().get(field).deepCopy());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old), field);
        }
        JsonObject smuggledMemory = asVersionEight(valid());
        resident(smuggledMemory).add("resourceMemory", LiveResourceMemory.json(LiveResourceMemory.empty("resident-1")));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(smuggledMemory));
        for (String field : new ArrayList<>(asVersionEight(valid()).keySet())) {
            JsonObject missing = asVersionEight(valid()); missing.remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(missing), field);
        }
    }

    @Test
    void personalMemoryRejectsForeignOwnerFutureEvidenceAndCoercedState() {
        JsonObject state = valid(); state.addProperty("tick", 30);
        var memory = LiveResourceMemory.observeNearby(LiveResourceMemory.empty("resident-1"), LiveResourceMemory.Kind.WHEAT,
                new LiveResourceMemory.Cell(2, 64, 0), new LiveResourceMemory.Cell(0, 64, 0), 20, true);
        resident(state).add("resourceMemory", LiveResourceMemory.json(memory));
        assertEquals(state, LiveSnapshotValidator.upgrade(state));
        JsonObject foreign = state.deepCopy();
        resident(foreign).getAsJsonObject("resourceMemory").addProperty("ownerId", "resident-2");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(foreign));
        JsonObject future = state.deepCopy();
        resident(future).add("resourceMemory", LiveResourceMemory.json(LiveResourceMemory.observeNearby(memory,
                LiveResourceMemory.Kind.WHEAT, new LiveResourceMemory.Cell(2, 64, 0),
                new LiveResourceMemory.Cell(0, 64, 0), 31, true)));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(future));
        invalid(snapshot -> resident(snapshot).add("resourceMemory", JsonNull.INSTANCE));
        invalid(snapshot -> resident(snapshot).getAsJsonObject("resourceMemory").addProperty("lastTick", "0"));
        invalid(snapshot -> resident(snapshot).getAsJsonObject("resourceMemory").addProperty("lastTick", 1));
        invalid(snapshot -> resident(snapshot).getAsJsonObject("resourceMemory").addProperty("unknown", true));
        invalid(snapshot -> resident(snapshot).getAsJsonObject("resourceMemory").remove("sightings"));
        invalid(snapshot -> snapshot.addProperty("autonomousDevelopment", "false"));
        invalid(snapshot -> snapshot.addProperty("autonomousDevelopment", true));
        invalid(snapshot -> snapshot.addProperty("lastDevelopmentPlanTick", -1));
        invalid(snapshot -> snapshot.addProperty("lastDevelopmentPlanTick", 1));
    }

    @Test
    void berryPropagationRequiresAnExplicitDestinationAndExactlyOnePaidBerry() {
        JsonObject taking = valid();
        resident(taking).addProperty("task", "TAKE_BERRY");
        resident(taking).add("target", taking.get("stockpile").deepCopy());
        resident(taking).add("destination", position(9, 1, 9));
        assertEquals(taking, LiveSnapshotValidator.upgrade(taking));
        JsonObject missingSite = taking.deepCopy(); resident(missingSite).add("destination", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(missingSite));
        JsonObject wrongSource = taking.deepCopy(); resident(wrongSource).add("target", position(9, 1, 9));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(wrongSource));
        JsonObject planting = taking.deepCopy();
        resident(planting).addProperty("task", "PLANT_BERRY");
        resident(planting).add("target", resident(planting).get("destination").deepCopy());
        resident(planting).add("destination", JsonNull.INSTANCE);
        resident(planting).getAsJsonObject("cargo").addProperty("minecraft:sweet_berries", 1);
        assertEquals(planting, LiveSnapshotValidator.upgrade(planting));
        for (int amount : List.of(0, 2)) {
            JsonObject forged = planting.deepCopy();
            resident(forged).getAsJsonObject("cargo").addProperty("minecraft:sweet_berries", amount);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(forged));
        }
        JsonObject legacy = asVersionSeven(taking);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(legacy));
    }

    @Test
    void versionSevenMigrationAddsExactLegacyProfileAndPreservesInterruptedWork() {
        JsonObject old = asVersionSeven(valid());
        resident(old).addProperty("task", "BUILD");
        resident(old).add("target", position());
        resident(old).addProperty("work", 7);
        resident(old).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 1);
        JsonObject original = old.deepCopy();
        JsonObject upgraded = LiveSnapshotValidator.upgrade(old);
        assertEquals(original, old);
        assertEquals(LiveNeeds.Config.legacy().json(), upgraded.get("needs"));
        JsonObject restoredDomain = asVersionSeven(upgraded);
        assertEquals(original, restoredDomain);
        assertEquals(upgraded, LiveSnapshotValidator.upgrade(upgraded));
        old.add("needs", new LiveNeeds.Config(1, LiveNeeds.Profile.NATIVE_LONG).json());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(old), "Old schema must not smuggle a new profile");
    }

    @Test
    void currentNeedsProfilesAreExactVersionedObjectsAndUnknownOrCoercedValuesFail() {
        for (var profile : LiveNeeds.Profile.values()) {
            JsonObject state = valid();
            state.add("needs", new LiveNeeds.Config(1, profile).json());
            assertEquals(state, LiveSnapshotValidator.upgrade(state));
        }
        invalid(state -> state.add("needs", JsonNull.INSTANCE));
        invalid(state -> state.addProperty("needs", "LEGACY"));
        for (String field : List.of("version", "profile")) invalid(state -> state.getAsJsonObject("needs").remove(field));
        invalid(state -> state.getAsJsonObject("needs").addProperty("scale", 0.05));
        invalid(state -> state.getAsJsonObject("needs").addProperty("version", "1"));
        invalid(state -> state.getAsJsonObject("needs").addProperty("version", 1.5));
        invalid(state -> state.getAsJsonObject("needs").addProperty("version", 2));
        invalid(state -> state.getAsJsonObject("needs").addProperty("profile", "native_long"));
        invalid(state -> state.getAsJsonObject("needs").addProperty("profile", "UNKNOWN"));
        invalid(state -> state.getAsJsonObject("needs").addProperty("profile", true));
    }

    @Test
    void validSnapshotAndExplicitNullableTargetsAreAccepted() {
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(valid()));
        JsonObject state = valid();
        JsonObject resident = resident(state);
        resident.addProperty("task", "TAKE_LOG");
        resident.add("target", position());
        resident.add("destination", position());
        resident.getAsJsonObject("cargo").addProperty("minecraft:oak_log", 1);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
    }

    @Test
    void everyMissingRequiredFieldAndUnknownFieldIsRejected() {
        for (String field : new ArrayList<>(valid().keySet())) {
            invalid(state -> state.remove(field));
        }
        for (String field : new ArrayList<>(resident(valid()).keySet())) {
            invalid(state -> resident(state).remove(field));
        }
        for (String field : List.of("x", "y", "z")) {
            invalid(state -> state.getAsJsonObject("stockpile").remove(field));
        }
        invalid(state -> state.addProperty("unknown", true));
        invalid(state -> resident(state).addProperty("unknown", true));
        invalid(state -> state.getAsJsonObject("stockpile").addProperty("unknown", true));
    }

    @Test
    void coerceableValuesNonfiniteValuesAndOutOfRangeNumbersAreRejected() {
        invalid(state -> state.addProperty("version", "1"));
        invalid(state -> state.addProperty("version", Integer.MAX_VALUE));
        invalid(state -> state.addProperty("tick", 0.5));
        invalid(state -> state.addProperty("tick", -1));
        invalid(state -> state.add("tick", JsonParser.parseString("9223372036854775808")));
        invalid(state -> state.addProperty("paused", "false"));
        invalid(state -> state.getAsJsonObject("stockpile").addProperty("x", 2147483648L));
        invalid(state -> resident(state).addProperty("x", Double.POSITIVE_INFINITY));
        invalid(state -> resident(state).addProperty("x", "0"));
        invalid(state -> resident(state).addProperty("hunger", 100.1));
        invalid(state -> resident(state).addProperty("health", -1));
        invalid(state -> resident(state).addProperty("work", 0.5));
        invalid(state -> resident(state).addProperty("stalled", -1));
        invalid(state -> resident(state).getAsJsonObject("cargo").addProperty("minecraft:oak_log", "1"));
        invalid(state -> resident(state).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 0));
        invalid(state -> resident(state).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 2147483648L));
    }

    @Test
    void nativeBlockBoxUpperEdgeCannotOverflowWhileCustomHeightsRemainReadable() {
        JsonObject state = valid();
        state.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject().addProperty("y", Integer.MAX_VALUE);
        // Even one cell has span zero, but vanilla's y+1 would overflow its box.
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(asLegacy(state)));
        state.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject().addProperty("y", 400);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        state.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject().addProperty("y", Integer.MAX_VALUE - 1);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        invalid(snapshot -> {
            resident(snapshot).addProperty("task", "BUILD");
            resident(snapshot).add("target", position(3, Integer.MAX_VALUE, 0));
        });
        JsonObject furnace = smelting();
        furnace.getAsJsonObject("stockpile").addProperty("y", Integer.MAX_VALUE - 1);
        furnace.getAsJsonObject("smelter").addProperty("y", Integer.MAX_VALUE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(furnace));
    }

    @Test
    void nullsDuplicateIdsPositionsUnknownTasksAndExcessHistoryAreRejected() {
        for (String field : List.of("stockpile", "residents", "shelterBlocks", "built", "replantSites",
                "history", "initialItems", "produced", "consumed")) {
            invalid(state -> state.add(field, JsonNull.INSTANCE));
        }
        invalid(state -> resident(state).addProperty("id", "resident-33"));
        invalid(state -> state.getAsJsonArray("residents").add(resident(state).deepCopy()));
        invalid(state -> resident(state).addProperty("task", "UNKNOWN"));
        invalid(state -> resident(state).addProperty("task", "BUILD"));
        invalid(state -> resident(state).add("cargo", JsonNull.INSTANCE));
        for (String field : List.of("shelterBlocks", "built", "replantSites")) {
            invalid(state -> state.getAsJsonArray(field).add(JsonNull.INSTANCE));
            invalid(state -> {
                state.getAsJsonArray(field).add(position());
                state.getAsJsonArray(field).add(position());
            });
        }
        invalid(state -> state.getAsJsonArray("history").add(JsonNull.INSTANCE));
        invalid(state -> {
            for (int index = 0; index <= 2000; index++) state.getAsJsonArray("history").add("event");
        });
    }

    @Test
    void legacyUpgradePreservesEveryExistingValueAndDoesNotMutateInput() {
        JsonObject legacy = legacy();
        resident(legacy).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 4);
        resident(legacy).addProperty("task", "WOOD");
        resident(legacy).add("target", position());
        resident(legacy).addProperty("work", 39);
        JsonObject original = legacy.deepCopy();
        JsonObject upgraded = LiveSnapshotValidator.upgrade(legacy);
        assertEquals(original, legacy);
        assertEquals(17, upgraded.get("version").getAsInt());
        assertFalse(upgraded.get("developing").getAsBoolean());
        for (String field : List.of("farmPlots", "developmentPlan", "developmentBuilt")) {
            assertTrue(upgraded.getAsJsonArray(field).isEmpty());
        }
        assertTrue(upgraded.getAsJsonObject("crafted").isEmpty());
        assertTrue(resident(upgraded).getAsJsonObject("tools").isEmpty());
        assertTrue(resident(upgraded).get("recipe").isJsonNull());
        assertTrue(resident(upgraded).get("material").isJsonNull());
        assertEmptyExchange(upgraded);
        assertEmptyRelocation(upgraded);
        assertEquals(original, asLegacy(upgraded));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(upgraded));
    }

    @Test
    void legacyUpgradeRejectsIncompleteOrCoercedOldSchemaBeforeApplyingDefaults() {
        for (String field : new ArrayList<>(legacy().keySet())) {
            JsonObject broken = legacy();
            broken.remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(broken), field);
        }
        JsonObject broken = legacy();
        resident(broken).remove("x");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(broken));
        JsonObject futureTask = legacy();
        resident(futureTask).addProperty("task", "TILL");
        resident(futureTask).add("target", position());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(futureTask));
        JsonObject coerced = legacy();
        coerced.addProperty("version", "1");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(coerced));
        JsonObject mixed = legacy();
        mixed.addProperty("developing", false);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(mixed));
    }

    @Test
    void upgradingCurrentSchemaIsAnIndependentValidatedCopy() {
        JsonObject original = valid();
        JsonObject copy = LiveSnapshotValidator.upgrade(original);
        assertEquals(original, copy);
        assertNotSame(original, copy);
        resident(copy).addProperty("work", 1);
        assertEquals(0, resident(original).get("work").getAsInt());
        original.remove("farmPlots");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(original));
    }

    @Test
    void genuineVersionSixFixturePreservesEveryOldFieldAndDoesNotStartSociety() throws IOException {
        JsonObject original = versionSixFixture();
        JsonObject before = original.deepCopy();
        assertEquals(6, original.get("version").getAsInt());
        assertFalse(original.has("society"));
        assertFalse(original.has("incidents"));
        assertFalse(resident(original).has("careTarget"));
        JsonObject upgraded = LiveSnapshotValidator.upgrade(original);
        assertEquals(before, original, "Migration must not mutate the actual old schema document");
        assertEquals(17, upgraded.get("version").getAsInt());
        assertTrue(upgraded.get("society").isJsonNull(), "Migration must not invent a running family experiment");
        assertTrue(upgraded.getAsJsonArray("incidents").isEmpty());
        for (var entry : upgraded.getAsJsonArray("residents")) assertTrue(entry.getAsJsonObject().get("careTarget").isJsonNull());
        assertEquals(original, asVersionSix(upgraded), "Migration changed a persisted old field");
        assertEquals(0, upgraded.getAsJsonArray("residents").get(1).getAsJsonObject().get("health").getAsInt(),
                "Migration revived an already deceased resident");
        assertEquals(original.getAsJsonArray("residents").get(0).getAsJsonObject().get("haul"), resident(upgraded).get("haul"));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(upgraded));
        resident(upgraded).getAsJsonObject("tools").addProperty("minecraft:iron_pickaxe", 1);
        assertEquals(37, resident(original).getAsJsonObject("tools").get("minecraft:iron_pickaxe").getAsInt());
    }

    @Test
    void versionSixRejectsNewFieldsTasksAndExpandedIdentityDomainBeforeUpgrade() {
        for (String field : List.of("society", "incidents")) {
            JsonObject previous = asVersionSix(valid());
            previous.add(field, valid().get(field).deepCopy());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(previous), field);
        }
        JsonObject newResidentField = asVersionSix(valid());
        resident(newResidentField).add("careTarget", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(newResidentField));
        for (String task : List.of("TAKE_CHILD_FOOD", "FEED_CHILD", "CHILD_FOLLOW", "FLEE", "TAKE_ESTATE")) {
            JsonObject previous = asVersionSix(valid());
            resident(previous).addProperty("task", task);
            resident(previous).add("target", position());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(previous), task);
        }
        for (int id : new int[]{11, 32}) {
            JsonObject previous = asVersionSix(valid());
            resident(previous).addProperty("id", "resident-" + id);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(previous));
            JsonObject current = valid();
            resident(current).addProperty("id", "resident-" + id);
            resident(current).add("resourceMemory", LiveResourceMemory.json(LiveResourceMemory.empty("resident-" + id)));
            resident(current).add("agentExperience", LiveAgentExperienceJson.json(AgentExperience.empty("resident-" + id)));
            resident(current).add("witnessMemory", LiveAgentFactsJson.json(dev.genesis.core.agent.AgentPerception.empty("resident-" + id)));
            resident(current).add("spatialMemory", LiveAgentSpatialMemoryJson.json(AgentSpatialMemory.empty("resident-" + id)));
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(current));
        }
        for (String field : new ArrayList<>(asVersionSix(valid()).keySet())) {
            JsonObject missing = asVersionSix(valid());
            missing.remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(missing), field);
        }
    }

    @Test
    void careAndEstateTasksRequireOtherRegisteredResidentsAndDeceasedEstateOwners() {
        for (String task : List.of("TAKE_CHILD_FOOD", "FEED_CHILD", "TAKE_ESTATE")) {
            JsonObject state = twoResidents();
            resident(state).addProperty("task", task);
            resident(state).add("target", position(1, 64, 0));
            resident(state).addProperty("careTarget", "resident-2");
            if (task.equals("TAKE_ESTATE")) {
                var deceased = state.getAsJsonArray("residents").get(1).getAsJsonObject();
                deceased.addProperty("health", 0); sealSpatial(deceased);
            }
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state), task);
            for (var invalidTarget : List.of(JsonNull.INSTANCE, JsonParser.parseString("\"resident-1\""),
                    JsonParser.parseString("\"resident-3\""), JsonParser.parseString("2"))) {
                JsonObject broken = state.deepCopy();
                resident(broken).add("careTarget", invalidTarget);
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(broken), task + " " + invalidTarget);
            }
            if (task.equals("TAKE_ESTATE")) {
                state.getAsJsonArray("residents").get(1).getAsJsonObject().addProperty("health", 50);
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), "Living resident cannot have an estate pickup");
            }
        }
    }

    @Test
    void incidentsRequireKnownVictimsUniqueKnownWitnessesBoundedPastTicksAndExactShape() {
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(withIncident()));
        List<Consumer<JsonObject>> malformed = List.of(
                state -> incident(state).addProperty("victim", "resident-3"),
                state -> incident(state).addProperty("attacker", 12),
                state -> incident(state).addProperty("tick", -1),
                state -> incident(state).addProperty("tick", 11),
                state -> incident(state).addProperty("tick", 1.5),
                state -> incident(state).addProperty("lethal", "false"),
                state -> incident(state).add("position", JsonNull.INSTANCE),
                state -> incident(state).getAsJsonObject("position").addProperty("x", "0"),
                state -> incident(state).getAsJsonArray("witnesses").add("resident-2"),
                state -> incident(state).getAsJsonArray("witnesses").add("resident-3"),
                state -> incident(state).add("witnesses", JsonNull.INSTANCE),
                state -> incident(state).addProperty("unexpected", true),
                state -> state.getAsJsonArray("incidents").add(JsonNull.INSTANCE),
                state -> state.add("incidents", JsonNull.INSTANCE));
        for (Consumer<JsonObject> mutation : malformed) {
            JsonObject state = withIncident();
            mutation.accept(state);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), state.toString());
        }
        for (String field : new ArrayList<>(incident(withIncident()).keySet())) {
            JsonObject state = withIncident();
            incident(state).remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), field);
        }
        JsonObject bounded = withIncident();
        for (int index = 1; index < 32; index++) bounded.getAsJsonArray("incidents").add(incident(bounded).deepCopy());
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(bounded));
        bounded.getAsJsonArray("incidents").add(incident(bounded).deepCopy());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(bounded));
    }

    @Test
    void developmentUpgradePreservesCraftingDurabilityPlansAndEveryOriginalValue() {
        JsonObject versionTwo = asVersionTwo(valid());
        versionTwo.addProperty("tick", 900);
        versionTwo.addProperty("paused", true);
        versionTwo.addProperty("developing", true);
        versionTwo.getAsJsonObject("crafted").addProperty("minecraft:oak_planks", 4);
        versionTwo.getAsJsonArray("farmPlots").add(position(2, 63, 4));
        versionTwo.getAsJsonArray("history").add("899: crafted minecraft:oak_planks");
        JsonObject person = resident(versionTwo);
        person.addProperty("task", "CRAFT");
        person.add("target", position(3, 64, 0));
        person.addProperty("recipe", "minecraft:bread");
        person.addProperty("work", 23);
        person.getAsJsonObject("tools").addProperty("minecraft:wooden_hoe", 17);
        person.getAsJsonObject("cargo").addProperty("minecraft:wheat", 3);
        JsonObject original = versionTwo.deepCopy();
        JsonObject upgraded = LiveSnapshotValidator.upgrade(versionTwo);
        assertEquals(original, versionTwo);
        assertEquals(original, asVersionTwo(upgraded));
        assertEquals(17, upgraded.get("version").getAsInt());
        assertEmptyExchange(upgraded);
        assertEmptyRelocation(upgraded);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(upgraded));
    }

    @Test
    void developmentUpgradeRejectsBrokenOldSchemaBeforeAddingExchangeDefaults() {
        for (String field : new ArrayList<>(asVersionTwo(valid()).keySet())) {
            JsonObject broken = asVersionTwo(valid());
            broken.remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(broken), field);
        }
        JsonObject mixed = asVersionTwo(valid());
        mixed.add("imported", new JsonObject());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(mixed));
        JsonObject brokenTool = asVersionTwo(valid());
        resident(brokenTool).getAsJsonObject("tools").addProperty("minecraft:wooden_hoe", 0);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(brokenTool));
        JsonObject unplanned = asVersionTwo(valid());
        unplanned.getAsJsonArray("developmentBuilt").add(position());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(unplanned));
    }

    @Test
    void exchangeAcceptsSeparateNearbyPortsZeroReservesAndIndependentTransferLedgers() {
        JsonObject state = valid();
        state.add("exchangeInput", position(16, 64, 0));
        state.add("exchangeOutput", position(0, 48, 0));
        state.getAsJsonObject("exportReserves").addProperty("minecraft:wheat_seeds", 0);
        state.getAsJsonObject("exportReserves").addProperty("minecraft:bread", Integer.MAX_VALUE);
        state.getAsJsonObject("imported").addProperty("minecraft:oak_log", 10);
        state.getAsJsonObject("exported").addProperty("minecraft:oak_log", 2);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        assertEquals(state, LiveSnapshotValidator.upgrade(state));
        state.add("exchangeInput", JsonNull.INSTANCE);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        state.add("exchangeOutput", JsonNull.INSTANCE);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
    }

    @Test
    void exchangeRejectsStockpileOverlapDuplicatePortsDistanceAndHorizontalBounds() {
        for (String field : List.of("exchangeInput", "exchangeOutput")) {
            invalid(state -> state.add(field, position()));
            invalid(state -> state.add(field, position(17, 64, 0)));
            invalid(state -> state.add(field, position(12, 64, 12)));
            invalid(state -> state.add(field, position(Integer.MIN_VALUE, 64, 0)));
            invalid(state -> state.add(field, position(0, Integer.MAX_VALUE, 0)));
            invalid(state -> {
                state.add("stockpile", position(29_999_999, 64, 0));
                state.add(field, position(30_000_000, 64, 0));
            });
            invalid(state -> {
                state.add("stockpile", position(-30_000_000, 64, 0));
                state.add(field, position(-30_000_001, 64, 0));
            });
        }
        invalid(state -> {
            state.add("exchangeInput", position(1, 64, 0));
            state.add("exchangeOutput", position(1, 64, 0));
        });
        JsonObject customHeight = valid();
        customHeight.add("stockpile", position(0, 400, 0));
        customHeight.add("exchangeInput", position(1, 400, 0));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(customHeight));
    }

    @Test
    void exchangeRejectsUnsupportedOrMalformedReservesAndNonpositiveTransferCounts() {
        invalid(state -> state.getAsJsonObject("exportReserves").addProperty("minecraft:diamond", 0));
        invalid(state -> state.getAsJsonObject("exportReserves").addProperty("bread", 0));
        invalid(state -> state.getAsJsonObject("exportReserves").addProperty("minecraft:bread", -1));
        invalid(state -> state.getAsJsonObject("exportReserves").addProperty("minecraft:bread", "1"));
        invalid(state -> state.getAsJsonObject("exportReserves").addProperty("minecraft:bread", 0.5));
        invalid(state -> state.add("exportReserves", JsonNull.INSTANCE));
        for (String field : List.of("imported", "exported")) {
            invalid(state -> state.add(field, JsonNull.INSTANCE));
            invalid(state -> state.getAsJsonObject(field).addProperty("minecraft:oak_log", 0));
            invalid(state -> state.getAsJsonObject(field).addProperty("minecraft:oak_log", -1));
            invalid(state -> state.getAsJsonObject(field).addProperty("minecraft:oak_log", "1"));
            invalid(state -> state.getAsJsonObject(field).addProperty("oak_log", 1));
        }
    }

    @Test
    void woodenToolsHaveExactBoundedDurabilityAndKnownIdentifiers() {
        JsonObject state = valid();
        resident(state).getAsJsonObject("tools").addProperty("minecraft:wooden_hoe", 59);
        resident(state).getAsJsonObject("tools").addProperty("minecraft:wooden_axe", 1);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        for (int uses : new int[]{-1, 0, 60}) {
            invalid(value -> resident(value).getAsJsonObject("tools").addProperty("minecraft:wooden_hoe", uses));
        }
        invalid(value -> resident(value).getAsJsonObject("tools").addProperty("minecraft:diamond_hoe", 1));
        invalid(value -> resident(value).getAsJsonObject("tools").addProperty("minecraft:wooden_axe", 1.5));
        invalid(value -> resident(value).add("tools", JsonNull.INSTANCE));
    }

    @Test
    void craftingAndPlantingRequireTaskSpecificCanonicalMetadata() {
        JsonObject state = valid();
        JsonObject person = resident(state);
        person.addProperty("task", "CRAFT");
        person.add("target", position());
        person.addProperty("recipe", "minecraft:bread");
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        person.addProperty("recipe", "bread");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        person.addProperty("recipe", "minecraft:diamond_axe");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        person.add("recipe", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        person.addProperty("task", "PLANT_WHEAT");
        person.addProperty("material", "minecraft:wheat_seeds");
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        person.addProperty("material", "minecraft:oak_sapling");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        invalid(value -> resident(value).addProperty("recipe", "minecraft:bread"));
        invalid(value -> resident(value).addProperty("material", "minecraft:oak_log"));
    }

    @Test
    void developmentPlansRejectUnknownMaterialsUnplannedCompletionAndDuplicatePlots() {
        JsonObject state = valid();
        state.addProperty("developing", true);
        JsonObject cell = JsonParser.parseString("""
                {"position":{"x":4,"y":64,"z":0},"block":"minecraft:oak_planks",
                 "material":"minecraft:oak_planks","project":"WORKSHOP"}
                """).getAsJsonObject();
        state.getAsJsonArray("developmentPlan").add(cell);
        state.getAsJsonArray("developmentBuilt").add(cell.get("position").deepCopy());
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        cell.addProperty("material", "minecraft:oak_log");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        cell.addProperty("material", "minecraft:oak_planks");
        cell.addProperty("project", "MANSION");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        cell.addProperty("project", "WORKSHOP");
        state.getAsJsonArray("developmentPlan").add(cell.deepCopy());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        invalid(value -> value.getAsJsonArray("developmentBuilt").add(position()));
        invalid(value -> value.getAsJsonArray("farmPlots").add(position()));
        invalid(value -> value.getAsJsonObject("crafted").addProperty("minecraft:bread", 0));
        invalid(value -> {
            value.addProperty("developing", true);
            value.getAsJsonArray("farmPlots").add(position());
            value.getAsJsonArray("farmPlots").add(position());
        });
        invalid(value -> {
            value.addProperty("developing", true);
            for (int index = 0; index < 41; index++) {
                JsonObject plot = position();
                plot.addProperty("x", index);
                value.getAsJsonArray("farmPlots").add(plot);
            }
        });
    }

    @Test
    void boundedConstructionAcceptsMaximumPlansOnSeparateTerracesAndLegacyPartialPlans() {
        JsonObject state = valid();
        state.add("stockpile", position(0, 400, 0)); state.add("origin", position(0, 400, 0));
        resident(state).addProperty("y", 400);
        JsonArray shelter = new JsonArray();
        for (int house = 0; house < 8; house++) {
            int originX = -24 + 6 * house, originY = 400 + house % 3;
            for (int x = -1; x <= 1; x++) {
                for (int y = 0; y <= 1; y++) shelter.add(position(originX + x, originY + y, 9));
                for (int z = 0; z <= 1; z++) shelter.add(position(originX + x, originY + 2, 8 + z));
            }
        }
        state.add("shelterBlocks", shelter);
        state.addProperty("developing", true);
        for (Blueprint.Type type : Blueprint.Type.values()) {
            int originX = type == Blueprint.Type.WORKSHOP ? -12 : 0;
            int originY = type == Blueprint.Type.WORKSHOP ? 412 : 400;
            for (var part : Blueprint.of(type).placements()) {
                var cell = buildCell(originX + part.x(), originY + part.y(), part.z());
                cell.addProperty("project", type.name()); cell.addProperty("block", part.blockId()); cell.addProperty("material", part.itemId());
                state.getAsJsonArray("developmentPlan").add(cell);
            }
        }
        assertEquals(96, shelter.size()); assertEquals(28, state.getAsJsonArray("developmentPlan").size());
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        for (JsonObject previous : List.of(asLegacy(state), asVersionTwo(state), asVersionThree(state), asVersionFive(state), asVersionSix(state))) {
            JsonObject original = previous.deepCopy();
            JsonObject upgraded = assertDoesNotThrow(() -> LiveSnapshotValidator.upgrade(previous));
            assertEquals(original, previous, "Bounds checking mutated a legacy snapshot");
            assertEquals(shelter, upgraded.get("shelterBlocks"));
        }
        assertDoesNotThrow(() -> LiveSnapshotValidator.upgrade(legacy()), "A one-cell legacy fixture must remain readable");
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(relocating()), "Partial relocation fixtures must remain readable");
    }

    @Test
    void constructionCellCapsRejectOversizeBeforeDecodingEntries() {
        for (String field : List.of("shelterBlocks", "built", "developmentPlan", "developmentBuilt")) {
            JsonObject state = valid(); state.addProperty("developing", true);
            int limit = field.startsWith("development") ? 28 : 96;
            var oversized = new JsonArray();
            for (int index = 0; index <= limit; index++) oversized.add(JsonNull.INSTANCE);
            state.add(field, oversized);
            var failure = assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            assertTrue(failure.getMessage().contains("exceeds " + limit), failure.getMessage());
        }
        for (String field : List.of("shelterBlocks", "developmentPlan")) {
            JsonObject state = relocating(); state.addProperty("developing", true);
            int limit = field.equals("shelterBlocks") ? 96 : 28;
            var oversized = new JsonArray();
            for (int index = 0; index <= limit; index++) oversized.add(JsonNull.INSTANCE);
            state.getAsJsonObject("relocation").add(field, oversized);
            var failure = assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            assertTrue(failure.getMessage().contains("exceeds " + limit), failure.getMessage());
        }
    }

    @Test
    void scatteredBuildingGeometryAndIntegerWraparoundAreRejectedWithoutMutation() {
        for (String axis : List.of("x", "y", "z")) {
            for (boolean moving : List.of(false, true)) {
                JsonObject state = moving ? relocating() : valid();
                JsonObject plan = moving ? state.getAsJsonObject("relocation") : state;
                JsonObject first = plan.getAsJsonArray("shelterBlocks").get(0).getAsJsonObject();
                JsonObject distant = first.deepCopy(); distant.addProperty(axis, first.get(axis).getAsInt() + 3);
                plan.getAsJsonArray("shelterBlocks").add(distant);
                JsonObject original = state.deepCopy();
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
                assertEquals(original, state);
            }
            JsonObject overflow = valid();
            var first = position(); var second = position();
            first.addProperty(axis, Integer.MIN_VALUE); second.addProperty(axis, Integer.MAX_VALUE);
            var plan = new JsonArray(); plan.add(first); plan.add(second); overflow.add("shelterBlocks", plan);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(overflow));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(asLegacy(overflow)));
        }
        for (int x : new int[]{-30_000_001, 30_000_000}) {
            JsonObject outside = valid(); outside.add("shelterBlocks", new JsonArray());
            outside.getAsJsonArray("shelterBlocks").add(position(x, 64, 0));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(outside));
        }
    }

    @Test
    void developmentProjectsHaveIndependentSmallVolumesAndBlueprintCellLimits() {
        for (Blueprint.Type type : Blueprint.Type.values()) {
            JsonObject state = valid(); state.addProperty("developing", true);
            int limit = Blueprint.of(type).placements().size();
            for (int index = 0; index <= limit; index++) {
                var cell = buildCell(index % 3, 64 + index / 3 % 3, index / 9);
                cell.addProperty("project", type.name()); state.getAsJsonArray("developmentPlan").add(cell);
            }
            var failure = assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            assertTrue(failure.getMessage().contains("blueprint cell count"), failure.getMessage());
        }
        for (boolean moving : List.of(false, true)) {
            JsonObject state = moving ? relocating() : valid(); state.addProperty("developing", true);
            JsonObject plan = moving ? state.getAsJsonObject("relocation") : state;
            plan.getAsJsonArray("developmentPlan").add(buildCell(22, 64, 4));
            plan.getAsJsonArray("developmentPlan").add(buildCell(26, 64, 4));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        }
    }

    @Test
    void versionThreeUpgradePreservesEveryLedgerPlanAndResidentValueWithoutStartingRelocation() {
        JsonObject previous = asVersionThree(valid());
        previous.addProperty("tick", 12_345);
        previous.addProperty("paused", true);
        previous.addProperty("developing", true);
        previous.add("exchangeInput", position(2, 64, 0));
        previous.add("exchangeOutput", position(0, 64, 3));
        previous.getAsJsonObject("exportReserves").addProperty("minecraft:oak_log", 17);
        previous.getAsJsonObject("initialItems").addProperty("minecraft:oak_log", 12);
        previous.getAsJsonObject("imported").addProperty("minecraft:oak_log", 11);
        previous.getAsJsonObject("exported").addProperty("minecraft:bread", 3);
        previous.getAsJsonObject("crafted").addProperty("minecraft:bread", 3);
        previous.getAsJsonArray("farmPlots").add(position(4, 63, 7));
        previous.getAsJsonArray("developmentPlan").add(buildCell(4, 64, 2));
        previous.getAsJsonArray("developmentBuilt").add(position(4, 64, 2));
        previous.getAsJsonArray("history").add("12344: repaired workshop");
        resident(previous).addProperty("task", "DEPOSIT");
        resident(previous).add("target", position());
        resident(previous).addProperty("work", 6);
        resident(previous).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 4);
        resident(previous).getAsJsonObject("tools").addProperty("minecraft:wooden_axe", 13);
        JsonObject original = previous.deepCopy();
        JsonObject upgraded = LiveSnapshotValidator.upgrade(previous);
        assertEquals(original, previous);
        assertEquals(original, asVersionThree(upgraded));
        assertEquals(17, upgraded.get("version").getAsInt());
        assertEmptyRelocation(upgraded);
        upgraded.getAsJsonObject("origin").addProperty("x", 17);
        assertEquals(0, upgraded.getAsJsonObject("stockpile").get("x").getAsInt());
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(upgraded));
    }

    @Test
    void versionThreeUpgradeRejectsMissingCoercedOrFutureFieldsBeforeApplyingDefaults() {
        for (String field : new ArrayList<>(asVersionThree(valid()).keySet())) {
            JsonObject malformed = asVersionThree(valid());
            malformed.remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(malformed), field);
        }
        JsonObject futureField = asVersionThree(valid());
        futureField.add("origin", position());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(futureField));
        JsonObject futureResident = asVersionThree(valid());
        resident(futureResident).add("haul", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(futureResident));
        JsonObject futureTask = asVersionThree(valid());
        resident(futureTask).addProperty("task", "HAUL_TAKE");
        resident(futureTask).add("target", position());
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(futureTask));
        JsonObject coerced = asVersionThree(valid());
        coerced.addProperty("version", "3");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(coerced));
    }

    @Test
    void relocationPreservesIndependentOriginPlansAndExactHaulPayloadAcrossCopies() {
        JsonObject state = relocating();
        state.add("origin", position(-30, 64, 0));
        state.addProperty("unusableTicks", 400);
        state.getAsJsonArray("retiredBlocks").add(position(-24, 66, 3));
        state.getAsJsonObject("relocation").addProperty("phase", "HAUL");
        resident(state).addProperty("task", "HAUL_DEPOSIT");
        resident(state).add("target", position(16, 64, 0));
        resident(state).addProperty("haul", "{Items:[{Slot:0b,id:\"minecraft:wooden_axe\",count:1,components:{\"minecraft:damage\":21}}]}");
        JsonObject copy = LiveSnapshotValidator.upgrade(state);
        assertEquals(state, copy);
        copy.getAsJsonObject("relocation").getAsJsonArray("shelterBlocks").get(0).getAsJsonObject().addProperty("y", 70);
        assertEquals(64, state.getAsJsonObject("relocation").getAsJsonArray("shelterBlocks").get(0)
                .getAsJsonObject().get("y").getAsInt());
        for (String task : List.of("IDLE", "EAT", "DRINK", "REST")) {
            resident(state).addProperty("task", task);
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        }
    }

    @Test
    void relocationRejectsMalformedPhasesPositionsPlansAndRetiredBlocks() {
        JsonObject reference = relocating().getAsJsonObject("relocation");
        for (String field : new ArrayList<>(reference.keySet())) {
            invalidRelocation(state -> state.getAsJsonObject("relocation").remove(field));
        }
        invalidRelocation(state -> state.getAsJsonObject("relocation").addProperty("unknown", true));
        invalidRelocation(state -> state.getAsJsonObject("relocation").addProperty("phase", "DONE"));
        invalidRelocation(state -> state.getAsJsonObject("relocation").add("phase", JsonNull.INSTANCE));
        invalid(state -> state.add("origin", JsonNull.INSTANCE));
        for (String value : List.of("-1", "0.5", "\"1\"", "2147483648")) {
            invalid(state -> state.add("unusableTicks", JsonParser.parseString(value)));
        }
        invalid(state -> state.add("retiredBlocks", JsonNull.INSTANCE));
        invalid(state -> {
            state.getAsJsonArray("retiredBlocks").add(position());
            state.getAsJsonArray("retiredBlocks").add(position());
        });
        for (JsonObject target : List.of(position(), position(11, 64, 0), position(25, 64, 0),
                position(20, 64, 20), position(16, 77, 0), position(Integer.MIN_VALUE, 64, 0))) {
            invalidRelocation(state -> state.getAsJsonObject("relocation").add("target", target));
        }
        for (JsonObject workbench : List.of(position(16, 64, 0), position(41, 64, 0), position(20, 64, 0))) {
            invalidRelocation(state -> state.getAsJsonObject("relocation").add("workbench", workbench));
        }
        invalidRelocation(state -> state.getAsJsonObject("relocation").getAsJsonArray("shelterBlocks").remove(0));
        invalidRelocation(state -> state.getAsJsonObject("relocation").getAsJsonArray("shelterBlocks").add(position(20, 64, 0)));
        invalidRelocation(state -> state.getAsJsonObject("relocation").getAsJsonArray("shelterBlocks").add(position(16, 64, 0)));
        invalidRelocation(state -> state.getAsJsonObject("relocation").getAsJsonArray("developmentPlan").add(buildCell(22, 64, 4)));
        invalidRelocation(state -> {
            state.addProperty("developing", true);
            JsonObject brokenCell = buildCell(22, 64, 4);
            brokenCell.addProperty("material", "minecraft:diamond");
            state.getAsJsonObject("relocation").getAsJsonArray("developmentPlan").add(brokenCell);
        });
        invalidRelocation(state -> {
            state.addProperty("developing", true);
            state.getAsJsonObject("relocation").getAsJsonArray("developmentPlan").add(buildCell(20, 64, 0));
        });
        invalidRelocation(state -> {
            state.addProperty("developing", true);
            for (int index = 0; index < 41; index++) {
                state.getAsJsonObject("relocation").getAsJsonArray("farmPlots").add(position(index, 63, 5));
            }
        });
    }

    @Test
    void relocationTasksRequireActivePhaseAndConstructionMetadata() {
        for (String task : List.of("TAKE_MOVE_BUILD", "PLACE_MOVE_BUILD", "HAUL_TAKE", "HAUL_DEPOSIT", "ARRIVE")) {
            invalid(state -> {
                resident(state).addProperty("task", task);
                resident(state).add("target", position());
            });
        }
        JsonObject state = relocating();
        JsonObject person = resident(state);
        person.addProperty("task", "TAKE_MOVE_BUILD");
        person.add("target", position());
        person.addProperty("material", "minecraft:barrel");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        person.add("destination", position(16, 64, 0));
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        person.addProperty("task", "PLACE_MOVE_BUILD");
        person.add("destination", JsonNull.INSTANCE);
        person.addProperty("material", "minecraft:crafting_table");
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        person.addProperty("material", "minecraft:oak_log");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        person.add("material", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        for (String task : List.of("HAUL_TAKE", "HAUL_DEPOSIT", "ARRIVE")) {
            person.addProperty("task", task);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            state.getAsJsonObject("relocation").addProperty("phase", "HAUL");
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
            state.getAsJsonObject("relocation").addProperty("phase", "PREPARE");
        }
    }

    @Test
    void haulRequiresHaulingPhaseAndBoundedNonblankStringPayload() {
        invalid(state -> resident(state).addProperty("haul", "{Items:[]}"));
        invalidRelocation(state -> resident(state).addProperty("haul", "{Items:[]}"));
        for (String payload : List.of("", "  \n\t", "x".repeat(1_048_577), "я".repeat(524_289))) {
            invalidRelocation(state -> {
                state.getAsJsonObject("relocation").addProperty("phase", "HAUL");
                resident(state).addProperty("haul", payload);
            });
        }
        invalidRelocation(state -> {
            state.getAsJsonObject("relocation").addProperty("phase", "HAUL");
            resident(state).add("haul", new JsonObject());
        });
    }

    private static void invalidRelocation(Consumer<JsonObject> mutation) {
        JsonObject state = relocating();
        mutation.accept(state);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
    }

    private static JsonObject relocating() {
        JsonObject state = valid();
        state.add("relocation", JsonParser.parseString("""
                {"target":{"x":16,"y":64,"z":0},"workbench":{"x":18,"y":64,"z":3},"phase":"PREPARE",
                 "shelterBlocks":[{"x":20,"y":64,"z":0}],"developmentPlan":[],"farmPlots":[]}
                """));
        return state;
    }

    private static JsonObject buildCell(int x, int y, int z) {
        JsonObject cell = new JsonObject();
        cell.add("position", position(x, y, z));
        cell.addProperty("block", "minecraft:oak_planks");
        cell.addProperty("material", "minecraft:oak_planks");
        cell.addProperty("project", "WORKSHOP");
        return cell;
    }

    private static void invalid(Consumer<JsonObject> mutation) {
        JsonObject state = valid();
        mutation.accept(state);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), state.toString());
    }

    private static JsonObject resident(JsonObject state) {
        return state.getAsJsonArray("residents").get(0).getAsJsonObject();
    }

    private static JsonObject position() {
        return JsonParser.parseString("{\"x\":0,\"y\":64,\"z\":0}").getAsJsonObject();
    }

    private static JsonObject position(int x, int y, int z) {
        JsonObject position = new JsonObject();
        position.addProperty("x", x);
        position.addProperty("y", y);
        position.addProperty("z", z);
        return position;
    }

    private static void assertEmptyExchange(JsonObject state) {
        for (String field : List.of("imported", "exported", "exportReserves")) {
            assertTrue(state.getAsJsonObject(field).isEmpty(), field);
        }
        assertTrue(state.get("exchangeInput").isJsonNull());
        assertTrue(state.get("exchangeOutput").isJsonNull());
    }

    private static void assertEmptyRelocation(JsonObject state) {
        assertEquals(state.get("stockpile"), state.get("origin"));
        assertTrue(state.get("relocation").isJsonNull());
        assertEquals(0, state.get("unusableTicks").getAsInt());
        assertTrue(state.getAsJsonArray("retiredBlocks").isEmpty());
        for (var person : state.getAsJsonArray("residents")) assertTrue(person.getAsJsonObject().get("haul").isJsonNull());
    }

    private static JsonObject valid() {
        return JsonParser.parseString("""
                {
                  "version":17,"personalLearningEnabled":false,"controller":"BASELINE","controllerId":"baseline","agentBlocks":[],
                  "needs":{"version":1,"profile":"LEGACY"},"dimension":"minecraft:overworld","stockpile":{"x":0,"y":64,"z":0},
                  "autonomousDevelopment":false,"lastDevelopmentPlanTick":0,
                  "quarryCenter":null,"sawmill":null,"smelter":null,"mechanicalPlan":null,
                  "origin":{"x":0,"y":64,"z":0},"relocation":null,"unusableTicks":0,"retiredBlocks":[],
                  "tick":0,"paused":false,"society":null,"incidents":[],
                  "residents":[{"id":"resident-1","x":0.5,"y":64,"z":0.5,"hunger":20,"thirst":15,
                    "fatigue":0,"health":100,"task":"IDLE","target":null,"destination":null,
                    "work":0,"stalled":0,"cargo":{},"lastDecision":"Arrived","tools":{},"recipe":null,"material":null,"haul":null,"careTarget":null,
                    "resourceMemory":{"ownerId":"resident-1","lastTick":0,"sightings":[]},
                    "agentExperience":{"ownerId":"resident-1","episodes":[]},
                    "witnessMemory":{"ownerId":"resident-1","nextSequence":1,"events":[]},
                    "environmentalBurden":{"version":1,"load":0},"personalLearning":null,
                    "spatialMemory":{"version":1,"ownerId":"resident-1","lastProcessedSequence":0,"dead":false,"cells":[]},
                    "agentSequence":0,"decisionSource":"BASELINE","actionResult":"NONE","agentCount":0}],
                  "shelterBlocks":[{"x":0,"y":64,"z":0}],"built":[],"replantSites":[],
                  "initialItems":{},"produced":{},"consumed":{},"history":[],
                  "developing":false,"farmPlots":[],"developmentPlan":[],"developmentBuilt":[],"crafted":{},
                  "imported":{},"exported":{},"exchangeInput":null,"exchangeOutput":null,"exportReserves":{}
                }
                """).getAsJsonObject();
    }

    @Test
    void versionFourMigrationPreservesInterruptedRelocationAndAddsNoIndustry() {
        JsonObject original = asVersionFive(relocating());
        original.remove("quarryCenter"); original.remove("sawmill");
        original.addProperty("version", 4);
        JsonObject upgraded = LiveSnapshotValidator.upgrade(original);
        assertEquals(17, upgraded.get("version").getAsInt());
        assertTrue(upgraded.get("quarryCenter").isJsonNull());
        assertTrue(upgraded.get("sawmill").isJsonNull());
        assertTrue(upgraded.get("smelter").isJsonNull());
        JsonObject restoredDomain = asVersionFive(upgraded);
        restoredDomain.remove("quarryCenter"); restoredDomain.remove("sawmill"); restoredDomain.addProperty("version", 4);
        assertEquals(original, restoredDomain);
    }

    @Test
    void engineeringSitesAndTasksRequireValidConfiguration() {
        invalid(state -> state.add("quarryCenter", position(25, 64, 0)));
        invalid(state -> state.add("sawmill", position(1, 77, 0)));
        invalid(state -> state.add("quarryCenter", position()));
        invalid(state -> {
            resident(state).addProperty("task", "MINE"); resident(state).add("target", position(3, 64, 0));
            resident(state).getAsJsonObject("tools").addProperty("minecraft:wooden_pickaxe", 59);
        });
        JsonObject state = valid();
        state.add("quarryCenter", position(3, 64, 0));
        state.addProperty("developing", true);
        resident(state).addProperty("task", "MINE"); resident(state).add("target", position(3, 64, 0));
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        resident(state).getAsJsonObject("tools").addProperty("minecraft:wooden_pickaxe", 58);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        invalid(snapshot -> {
            resident(snapshot).addProperty("task", "CRAFT"); resident(snapshot).add("target", position(4, 64, 0));
            resident(snapshot).addProperty("recipe", "genesis:sawn_planks");
        });
    }

    @Test
    void versionFiveMigrationPreservesIndustryWorkAndRelocationWithoutStartingSmelting() {
        for (String task : List.of("MINE", "CRAFT", "HAUL_DEPOSIT")) {
            JsonObject original = asVersionFive(relocating());
            original.addProperty("developing", true);
            original.addProperty("tick", 17_234);
            original.addProperty("paused", true);
            original.add("quarryCenter", position(6, 64, 0));
            original.add("sawmill", position(-6, 64, 0));
            original.add("exchangeInput", position(0, 64, 5));
            original.add("exchangeOutput", position(0, 64, -5));
            original.getAsJsonObject("initialItems").addProperty("minecraft:oak_log", 42);
            original.getAsJsonObject("produced").addProperty("minecraft:coal", 5);
            original.getAsJsonObject("crafted").addProperty("minecraft:oak_planks", 6);
            original.getAsJsonObject("consumed").addProperty("minecraft:oak_log", 1);
            original.getAsJsonObject("imported").addProperty("minecraft:bread", 8);
            original.getAsJsonObject("exported").addProperty("minecraft:coal", 2);
            original.getAsJsonObject("exportReserves").addProperty("minecraft:oak_log", 12);
            original.getAsJsonArray("farmPlots").add(position(4, 63, 4));
            original.getAsJsonArray("developmentPlan").add(buildCell(4, 64, 2));
            original.getAsJsonArray("developmentBuilt").add(position(4, 64, 2));
            original.getAsJsonArray("retiredBlocks").add(position(-20, 64, 1));
            original.getAsJsonArray("history").add("17233: interrupted " + task);
            JsonObject worker = resident(original);
            worker.addProperty("task", task);
            worker.addProperty("work", 19);
            worker.addProperty("stalled", 3);
            worker.getAsJsonObject("tools").addProperty("minecraft:wooden_pickaxe", 37);
            worker.getAsJsonObject("cargo").addProperty("minecraft:oak_log", 1);
            if (task.equals("MINE")) {
                original.add("relocation", JsonNull.INSTANCE);
                worker.add("target", position(6, 64, 0));
            } else if (task.equals("CRAFT")) {
                original.add("relocation", JsonNull.INSTANCE);
                worker.add("target", position(-6, 64, 0));
                worker.addProperty("recipe", "genesis:sawn_planks");
            } else {
                original.getAsJsonObject("relocation").addProperty("phase", "HAUL");
                worker.add("target", position(16, 64, 0));
                worker.addProperty("haul", "{Items:[{Slot:0b,id:\"minecraft:coal\",count:3}]}");
            }
            JsonObject before = original.deepCopy();
            JsonObject upgraded = LiveSnapshotValidator.upgrade(original);
            assertEquals(before, original, "Migration mutated its input for " + task);
            assertEquals(17, upgraded.get("version").getAsInt());
            assertTrue(upgraded.get("smelter").isJsonNull());
            assertEquals(original, asVersionFive(upgraded), "Migration changed a preexisting field for " + task);
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(upgraded));
            upgraded.getAsJsonObject("quarryCenter").addProperty("x", 7);
            assertEquals(6, original.getAsJsonObject("quarryCenter").get("x").getAsInt());
        }
        for (JsonObject old : List.of(legacy(), asVersionTwo(valid()), asVersionThree(valid()), asVersionFive(valid()))) {
            assertTrue(LiveSnapshotValidator.upgrade(old).get("smelter").isJsonNull());
        }
    }

    @Test
    void versionFiveRejectsMalformedOrFutureFieldsTasksToolsAndRecipesBeforeUpgrade() {
        for (String field : new ArrayList<>(asVersionFive(valid()).keySet())) {
            JsonObject malformed = asVersionFive(valid());
            malformed.remove(field);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(malformed), field);
        }
        JsonObject futureField = asVersionFive(valid());
        futureField.add("smelter", JsonNull.INSTANCE);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(futureField));
        JsonObject coercedVersion = asVersionFive(valid());
        coercedVersion.addProperty("version", "5");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(coercedVersion));
        for (String task : List.of("TAKE_TOOL", "TAKE_FURNACE", "PLACE_FURNACE")) {
            JsonObject futureTask = asVersionFive(valid());
            resident(futureTask).addProperty("task", task);
            resident(futureTask).add("target", position());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(futureTask));
        }
        for (String item : List.of("minecraft:stone_pickaxe", "minecraft:iron_axe")) {
            JsonObject futureTool = asVersionFive(valid());
            resident(futureTool).getAsJsonObject("tools").addProperty(item, 1);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(futureTool));
        }
        for (String recipe : List.of("minecraft:stone_pickaxe", "minecraft:furnace", "genesis:smelt_iron_1")) {
            JsonObject futureRecipe = asVersionFive(valid());
            resident(futureRecipe).addProperty("task", "CRAFT");
            resident(futureRecipe).add("target", position());
            resident(futureRecipe).addProperty("recipe", recipe);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.upgrade(futureRecipe));
        }
    }

    @Test
    void allToolTiersHaveExactDurabilityAndOnlyOneEquippedToolPerKind() {
        for (var tier : Map.of("wooden", 59, "stone", 131, "iron", 250).entrySet()) {
            for (String kind : List.of("pickaxe", "axe", "hoe")) {
                String item = "minecraft:" + tier.getKey() + "_" + kind;
                for (int remaining : new int[]{1, tier.getValue()}) {
                    JsonObject state = valid();
                    resident(state).getAsJsonObject("tools").addProperty(item, remaining);
                    assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state), item + " " + remaining);
                }
                for (int remaining : new int[]{0, tier.getValue() + 1}) {
                    invalid(state -> resident(state).getAsJsonObject("tools").addProperty(item, remaining));
                }
                invalid(state -> resident(state).getAsJsonObject("tools").addProperty(item, "1"));
                invalid(state -> resident(state).getAsJsonObject("tools").addProperty(item, 1.5));
            }
        }
        for (String kind : List.of("pickaxe", "axe", "hoe")) {
            invalid(state -> {
                resident(state).getAsJsonObject("tools").addProperty("minecraft:wooden_" + kind, 1);
                resident(state).getAsJsonObject("tools").addProperty("minecraft:stone_" + kind, 1);
            });
        }
        JsonObject mixed = valid();
        resident(mixed).getAsJsonObject("tools").addProperty("minecraft:iron_pickaxe", 250);
        resident(mixed).getAsJsonObject("tools").addProperty("minecraft:stone_axe", 131);
        resident(mixed).getAsJsonObject("tools").addProperty("minecraft:wooden_hoe", 59);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(mixed));
    }

    @Test
    void takeToolRequiresCanonicalSelectedToolAtStockpileAndPreservesLegacyTasks() {
        for (String item : List.of("minecraft:wooden_pickaxe", "minecraft:stone_axe", "minecraft:iron_hoe")) {
            JsonObject state = valid();
            JsonObject worker = resident(state);
            worker.addProperty("task", "TAKE_TOOL");
            worker.add("target", position());
            worker.addProperty("material", item);
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
            worker.add("material", JsonNull.INSTANCE);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            worker.addProperty("material", item);
            worker.add("destination", position(2, 64, 0));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            worker.add("destination", JsonNull.INSTANCE);
            worker.add("target", position(2, 64, 0));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        }
        for (String item : List.of("stone_pickaxe", "minecraft:diamond_pickaxe", "minecraft:oak_log")) {
            invalid(state -> {
                resident(state).addProperty("task", "TAKE_TOOL");
                resident(state).add("target", position());
                resident(state).addProperty("material", item);
            });
        }
        for (String task : List.of("TAKE_HOE", "TAKE_AXE", "TAKE_PICKAXE")) {
            JsonObject state = valid();
            state.addProperty("developing", true);
            state.add("quarryCenter", position(3, 64, 0));
            resident(state).addProperty("task", task);
            resident(state).add("target", position());
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state), task);
            assertDoesNotThrow(() -> LiveSnapshotValidator.upgrade(asVersionFive(state)), task);
            resident(state).addProperty("material", "minecraft:wooden_axe");
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), task);
        }
    }

    @Test
    void miningAcceptsEachPickaxeTierButNotOtherKindsOrAnUnconfiguredQuarry() {
        for (String item : List.of("minecraft:wooden_pickaxe", "minecraft:stone_pickaxe", "minecraft:iron_pickaxe")) {
            JsonObject state = valid();
            state.addProperty("developing", true);
            state.add("quarryCenter", position(3, 64, 0));
            resident(state).addProperty("task", "MINE");
            resident(state).add("target", position(3, 64, 0));
            resident(state).getAsJsonObject("tools").addProperty(item, 1);
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
            state.add("quarryCenter", JsonNull.INSTANCE);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            state.add("quarryCenter", position(3, 64, 0));
            resident(state).getAsJsonObject("tools").remove(item);
            resident(state).getAsJsonObject("tools").addProperty("minecraft:iron_axe", 250);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        }
    }

    @Test
    void smelterRequiresDevelopmentBoundedCoordinatesAndNoInfrastructureOverlap() {
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(smelting()));
        JsonObject disabled = smelting();
        disabled.addProperty("developing", false);
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(disabled));
        for (JsonObject site : List.of(position(), position(25, 64, 0), position(20, 64, 20), position(1, 77, 0),
                position(Integer.MIN_VALUE, 64, 0), position(1, Integer.MAX_VALUE, 0))) {
            JsonObject state = smelting();
            state.add("smelter", site);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
        }
        for (String field : List.of("quarryCenter", "sawmill", "exchangeInput", "exchangeOutput")) {
            JsonObject state = smelting();
            state.add(field, state.get("smelter").deepCopy());
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), field);
        }
        for (String field : List.of("shelterBlocks", "farmPlots", "developmentPlan")) {
            JsonObject state = smelting();
            state.getAsJsonArray(field).add(field.equals("developmentPlan") ? buildCell(6, 64, 3) : position(6, 64, 3));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), field);
        }
        for (JsonObject site : List.of(position(24, 64, 0), position(1, 76, 0), position(1, 52, 0))) {
            JsonObject state = smelting();
            state.add("smelter", site);
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
        }
        JsonObject malformed = smelting();
        malformed.getAsJsonObject("smelter").addProperty("x", "6");
        assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(malformed));
    }

    @Test
    void furnaceConstructionRequiresConfiguredDestinationAndNoRecipeOrMaterialMetadata() {
        for (String task : List.of("TAKE_FURNACE", "PLACE_FURNACE")) {
            JsonObject state = smelting();
            JsonObject worker = resident(state);
            worker.addProperty("task", task);
            worker.add("target", task.equals("TAKE_FURNACE") ? position() : state.get("smelter").deepCopy());
            if (task.equals("TAKE_FURNACE")) worker.add("destination", state.get("smelter").deepCopy());
            else worker.getAsJsonObject("cargo").addProperty("minecraft:furnace", 1);
            assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state));
            JsonObject reference = state.deepCopy();
            state.add("smelter", JsonNull.INSTANCE);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state));
            for (String field : List.of("recipe", "material")) {
                JsonObject malformed = reference.deepCopy();
                resident(malformed).addProperty(field, "minecraft:furnace");
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(malformed), field);
            }
            JsonObject wrongTarget = reference.deepCopy();
            resident(wrongTarget).add("target", position(3, 64, 0));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(wrongTarget));
            JsonObject wrongDestination = reference.deepCopy();
            resident(wrongDestination).add("destination", position(3, 64, 0));
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(wrongDestination));
            if (task.equals("TAKE_FURNACE")) {
                JsonObject missingDestination = reference.deepCopy();
                resident(missingDestination).add("destination", JsonNull.INSTANCE);
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(missingDestination));
            }
        }
        JsonObject cancelled = valid();
        resident(cancelled).getAsJsonObject("cargo").addProperty("minecraft:furnace", 1);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(cancelled));
    }

    @Test
    void smeltingBatchesRequireConfiguredSmelterAndCanonicalRecipeIds() {
        assertEquals(32, SmeltingCatalog.recipes().size());
        for (String recipe : SmeltingCatalog.recipes().keySet()) {
            for (String task : List.of("TAKE_RECIPE", "CRAFT")) {
                JsonObject state = smelting();
                JsonObject worker = resident(state);
                worker.addProperty("task", task);
                worker.addProperty("recipe", recipe);
                worker.add("target", task.equals("TAKE_RECIPE") ? position() : state.get("smelter").deepCopy());
                assertDoesNotThrow(() -> LiveSnapshotValidator.validate(state), recipe + " " + task);
                state.add("smelter", JsonNull.INSTANCE);
                assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), recipe);
            }
        }
        for (String recipe : List.of("genesis:smelt_iron_0", "genesis:smelt_iron_9", "genesis:smelt_iron_01",
                "genesis:smelt_diamond_1", "smelt_iron_1", "minecraft:smelt_iron_1")) {
            JsonObject state = smelting();
            resident(state).addProperty("task", "CRAFT");
            resident(state).add("target", state.get("smelter").deepCopy());
            resident(state).addProperty("recipe", recipe);
            assertThrows(IllegalArgumentException.class, () -> LiveSnapshotValidator.validate(state), recipe);
        }
        JsonObject cancelled = valid();
        resident(cancelled).getAsJsonObject("cargo").addProperty("minecraft:raw_iron", 8);
        resident(cancelled).getAsJsonObject("cargo").addProperty("minecraft:coal", 1);
        assertDoesNotThrow(() -> LiveSnapshotValidator.validate(cancelled));
    }

    private static JsonObject smelting() {
        JsonObject state = valid();
        state.addProperty("developing", true);
        state.add("smelter", position(6, 64, 3));
        return state;
    }

    private static JsonObject versionSixFixture() throws IOException {
        try (var input = LiveSnapshotValidatorTest.class.getResourceAsStream("live-v6-hauler.json")) {
            if (input == null) throw new IOException("Missing genuine version-six migration fixture");
            return JsonParser.parseString(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static JsonObject twoResidents() {
        JsonObject state = valid();
        JsonObject second = resident(state).deepCopy();
        second.addProperty("id", "resident-2");
        second.add("resourceMemory", LiveResourceMemory.json(LiveResourceMemory.empty("resident-2")));
        second.add("agentExperience", LiveAgentExperienceJson.json(AgentExperience.empty("resident-2")));
        second.add("witnessMemory", LiveAgentFactsJson.json(dev.genesis.core.agent.AgentPerception.empty("resident-2")));
        second.addProperty("x", 1.5);
        second.add("spatialMemory", LiveAgentSpatialMemoryJson.json(AgentSpatialMemory.empty("resident-2")));
        state.getAsJsonArray("residents").add(second);
        return state;
    }

    private static JsonObject withIncident() {
        JsonObject state = twoResidents();
        state.addProperty("tick", 10);
        state.getAsJsonArray("incidents").add(JsonParser.parseString("""
                {"victim":"resident-1","attacker":"player:observed-test-attacker",
                 "position":{"x":0,"y":64,"z":0},"tick":9,"lethal":false,"witnesses":["resident-2"]}
                """));
        return state;
    }

    private static JsonObject incident(JsonObject state) {
        return state.getAsJsonArray("incidents").get(0).getAsJsonObject();
    }

    private static JsonObject legacy() {
        return asLegacy(valid());
    }

    private static JsonObject asLegacy(JsonObject input) {
        JsonObject result = asVersionTwo(input);
        result.addProperty("version", 1);
        for (String field : List.of("developing", "farmPlots", "developmentPlan", "developmentBuilt", "crafted")) result.remove(field);
        for (var entry : result.getAsJsonArray("residents")) {
            for (String field : List.of("tools", "recipe", "material")) entry.getAsJsonObject().remove(field);
        }
        return result;
    }

    private static JsonObject asVersionTwo(JsonObject input) {
        JsonObject result = asVersionThree(input);
        result.addProperty("version", 2);
        for (String field : List.of("imported", "exported", "exchangeInput", "exchangeOutput", "exportReserves")) {
            result.remove(field);
        }
        return result;
    }

    private static JsonObject asVersionThree(JsonObject input) {
        JsonObject result = asVersionFive(input);
        result.remove("quarryCenter"); result.remove("sawmill");
        result.addProperty("version", 3);
        for (String field : List.of("origin", "relocation", "unusableTicks", "retiredBlocks")) result.remove(field);
        for (var person : result.getAsJsonArray("residents")) person.getAsJsonObject().remove("haul");
        return result;
    }

    private static JsonObject asVersionFive(JsonObject input) {
        JsonObject result = asVersionSix(input);
        result.remove("smelter");
        result.addProperty("version", 5);
        return result;
    }

    private static JsonObject asVersionSix(JsonObject input) {
        JsonObject result = asVersionSeven(input);
        result.addProperty("version", 6);
        result.remove("society");
        result.remove("incidents");
        for (var entry : result.getAsJsonArray("residents")) entry.getAsJsonObject().remove("careTarget");
        return result;
    }

    private static JsonObject asVersionSeven(JsonObject input) {
        JsonObject result = asVersionEight(input);
        result.addProperty("version", 7);
        result.remove("needs");
        return result;
    }

    private static JsonObject asVersionEight(JsonObject input) {
        JsonObject result = asVersionNine(input);
        result.addProperty("version", 8);
        result.remove("autonomousDevelopment");
        result.remove("lastDevelopmentPlanTick");
        for (var entry : result.getAsJsonArray("residents")) entry.getAsJsonObject().remove("resourceMemory");
        return result;
    }
    private static JsonObject asVersionNine(JsonObject input) {
        JsonObject result = asVersionTen(input);
        result.addProperty("version", 9);
        result.remove("mechanicalPlan");
        return result;
    }

    private static JsonObject asVersionTen(JsonObject input) {
        JsonObject result = asVersionEleven(input);
        result.addProperty("version", 10);
        result.remove("controller"); result.remove("controllerId");
        for (var entry : result.getAsJsonArray("residents")) {
            JsonObject resident = entry.getAsJsonObject();
            resident.remove("agentSequence"); resident.remove("decisionSource"); resident.remove("actionResult");
        }
        return result;
    }

    private static JsonObject asVersionEleven(JsonObject input) {
        JsonObject result = asVersionTwelve(input); result.addProperty("version", 11); result.remove("agentBlocks");
        for (var entry : result.getAsJsonArray("residents")) entry.getAsJsonObject().remove("agentCount");
        return result;
    }

    private static JsonObject asVersionTwelve(JsonObject input) {
        JsonObject result = asVersionThirteen(input); result.addProperty("version", 12);
        for (var entry : result.getAsJsonArray("residents")) entry.getAsJsonObject().remove("agentExperience");
        return result;
    }

}
