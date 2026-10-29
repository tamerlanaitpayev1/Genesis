package dev.genesis.fabric.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Recorder-file tests with synthetic snapshots; no Minecraft execution or model attachment is asserted. */
class LiveExperimentControllerMetadataTest {
    @TempDir Path root;

    @Test void baselineReportsTheDeclaredRuleControllerWithoutChangingTheRecorderSchema() throws Exception {
        var initial = state(); initial.addProperty("controller", "BASELINE"); initial.addProperty("controllerId", "baseline");
        var recorder = recorder("baseline", initial);
        var metadata = metadata(recorder);
        assertEquals("LiveSettlement physical world; initial BASELINE rule controller; recorded controllerId=baseline",
                metadata.get("simulation").getAsString());
        assertEquals(1, metadata.get("formatVersion").getAsInt());
        assertEquals("physical Minecraft observations; not a headless replay or gameplay video", metadata.get("kind").getAsString());
        assertEquals(Set.of("formatVersion", "kind", "startedUtc", "worldSeed", "dimension", "firstTick",
                "requestedActiveTicks", "wallTimeLimitSeconds", "maxBytes", "sampleIntervalServerTicks",
                "snapshotIntervalActiveTicks", "simulation", "initialNeeds", "initialObserverContext", "observerContextScope"), metadata.keySet());
        assertEquals(initial, read(recorder.directory().resolve("snapshot-0000.json")));
        recorder.finish("STOPPED_BY_OPERATOR", initial);
    }

    @Test void everyAgentIdentityDescribesOnlyThePhysicalExecutorAndRecordedId() throws Exception {
        int index = 0;
        for (String identity : List.of("external-agent", "local-v2:" + "a".repeat(64), "local-v999:unverified", "baseline")) {
            var initial = state(); initial.addProperty("controller", "AGENT"); initial.addProperty("controllerId", identity);
            var recorder = recorder("agent-" + index++, initial);
            String description = metadata(recorder).get("simulation").getAsString();
            assertTrue(description.contains("physical executor; initial AGENT controller"));
            assertTrue(description.contains("recorded controllerId=" + identity));
            assertTrue(description.contains("runtime attachment and policy implementation are not established"));
            assertFalse(description.contains("BASELINE rule"));
            assertFalse(description.contains("trained model attached"));
            assertFalse(description.contains("cooperative rule policy"));
            recorder.finish("STOPPED_BY_OPERATOR", initial);
        }
    }

    @Test void absentNullMalformedAndUnknownModesDoNotInventABaselineOrLocalPolicy() throws Exception {
        int index = 0;
        for (String mode : new String[]{null, "", "FUTURE", "AGENT\n", "local-v2"}) {
            var initial = state();
            if (mode != null) initial.addProperty("controller", mode);
            initial.addProperty("controllerId", "local-v2:" + "b".repeat(64));
            var recorder = recorder("unknown-" + index++, initial);
            String description = metadata(recorder).get("simulation").getAsString();
            assertTrue(description.contains("controller unavailable or unrecognized; policy not inferred"));
            assertFalse(description.contains("initial AGENT controller"));
            assertFalse(description.contains("initial BASELINE rule"));
            recorder.finish("STOPPED_BY_OPERATOR", initial);
        }
        for (var mode : List.of(JsonNull.INSTANCE, JsonParser.parseString("13"), new JsonObject())) {
            var initial = state(); initial.add("controller", mode);
            var recorder = recorder("malformed-" + index++, initial);
            assertTrue(metadata(recorder).get("simulation").getAsString().contains("policy not inferred"));
            recorder.finish("STOPPED_BY_OPERATOR", initial);
        }
    }

    @Test void missingOrInvalidIdentityIsUnknownWithoutReclassifyingAnExplicitAgentMode() throws Exception {
        int index = 0;
        for (String identity : new String[]{null, "", "x".repeat(97), "line\nbreak"}) {
            var initial = state(); initial.addProperty("controller", "AGENT");
            if (identity != null) initial.addProperty("controllerId", identity);
            var recorder = recorder("missing-id-" + index++, initial);
            String description = metadata(recorder).get("simulation").getAsString();
            assertTrue(description.contains("initial AGENT controller; recorded controllerId=not recorded"));
            assertTrue(description.contains("runtime attachment and policy implementation are not established"));
            recorder.finish("STOPPED_BY_OPERATOR", initial);
        }
        var initial = state(); initial.addProperty("controller", "AGENT"); initial.addProperty("controllerId", "x".repeat(96));
        var recorder = recorder("bounded-id", initial);
        assertTrue(metadata(recorder).get("simulation").getAsString().contains("recorded controllerId=" + "x".repeat(96)));
        recorder.finish("STOPPED_BY_OPERATOR", initial);
    }

    @Test void initialControllerMetadataAndExistingFilesAreNeverRewrittenByLaterState() throws Exception {
        var initial = state(); initial.addProperty("controller", "BASELINE"); initial.addProperty("controllerId", "baseline");
        var recorder = recorder("history", initial);
        Path metadataPath = recorder.directory().resolve("metadata.json");
        byte[] before = Files.readAllBytes(metadataPath);
        initial.addProperty("controller", "AGENT"); initial.addProperty("controllerId", "external-agent");
        recorder.record(initial); recorder.finish("STOPPED_BY_OPERATOR", initial);
        assertArrayEquals(before, Files.readAllBytes(metadataPath));
        assertEquals("BASELINE", read(recorder.directory().resolve("snapshot-0000.json")).get("controller").getAsString());
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> recorder("history", initial));
        assertArrayEquals(before, Files.readAllBytes(metadataPath));
        var summary = read(recorder.directory().resolve("summary.json"));
        try (var files = Files.list(recorder.directory())) {
            long bytes = files.filter(path -> !path.getFileName().toString().equals("summary.json"))
                    .mapToLong(path -> { try { return Files.size(path); } catch (Exception failure) { throw new RuntimeException(failure); } }).sum();
            assertEquals(bytes, summary.get("bytesBeforeSummary").getAsLong());
        }
    }

    private LiveExperimentRecorder recorder(String name, JsonObject initial) throws Exception {
        return new LiveExperimentRecorder(root, name, 1, 123, initial, () -> 0, LiveExperimentRecorder.MAX_BYTES);
    }
    private static JsonObject metadata(LiveExperimentRecorder recorder) throws Exception { return read(recorder.directory().resolve("metadata.json")); }
    private static JsonObject read(Path path) throws Exception { return JsonParser.parseString(Files.readString(path)).getAsJsonObject(); }
    private static JsonObject state() {
        var state = new JsonObject(); state.addProperty("tick", 0); state.addProperty("paused", true);
        state.addProperty("dimension", "minecraft:overworld");
        var resident = new JsonObject(); resident.addProperty("health", 100); resident.addProperty("hunger", 10);
        resident.addProperty("thirst", 20); resident.addProperty("fatigue", 30);
        var residents = new JsonArray(); residents.add(resident); state.add("residents", residents);
        state.add("built", new JsonArray()); state.add("developmentBuilt", new JsonArray()); state.add("history", new JsonArray());
        var biology = new JsonObject(); biology.addProperty("ageMonths", 240);
        var person = new JsonObject(); person.addProperty("alive", true); person.add("biology", biology);
        var people = new JsonArray(); people.add(person); var society = new JsonObject(); society.add("people", people);
        state.add("society", society);
        return state;
    }
}
