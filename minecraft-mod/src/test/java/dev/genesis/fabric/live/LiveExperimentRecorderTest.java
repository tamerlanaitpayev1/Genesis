package dev.genesis.fabric.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class LiveExperimentRecorderTest {
    @TempDir Path root;

    @Test void recordsActualNeedsProfileWithItsTickWithoutInventingMissingLegacyContext() throws Exception {
        var initial = state(42, true);
        var needs = new LiveNeeds.Config(1, LiveNeeds.Profile.NATIVE_LONG).json();
        initial.add("needs", needs);
        var recorder = recorder("needs", initial, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        recorder.finish("STOPPED_BY_OPERATOR", initial);
        assertEquals(needs, read(recorder.directory().resolve("metadata.json")).get("initialNeeds"));
        assertEquals(needs, summary(recorder).get("finalNeeds"));
        for (String line : Files.readAllLines(recorder.directory().resolve("observer-context.ndjson"))) {
            var sample = JsonParser.parseString(line).getAsJsonObject();
            assertEquals(42, sample.get("observedAtTick").getAsLong());
            assertEquals(needs, sample.get("needs"));
        }
        var absent = recorder("needs-unknown", state(1, true), new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        absent.finish("STOPPED_BY_OPERATOR", state(1, true));
        assertTrue(read(absent.directory().resolve("metadata.json")).get("initialNeeds").isJsonNull());
        assertTrue(summary(absent).get("finalNeeds").isJsonNull());
    }

    @Test void recordsOnlyNewActualHistoryAndFinalEventsBeforeTheNextPoll() throws Exception {
        var initial = state(42, true, "0: pre-experiment", "40: ate berry");
        var original = initial.deepCopy();
        var recorder = recorder("events", initial, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        recorder.record(state(44, true, "40: ate berry", "44: harvested wood", "44: harvested wood"));
        recorder.record(state(44, true, "40: ate berry", "44: harvested wood", "44: harvested wood"));
        recorder.finish("STOPPED_BY_OPERATOR", state(45, true, "44: harvested wood", "44: harvested wood", "45: deposited wood"));
        var lines = Files.readAllLines(recorder.directory().resolve("events.ndjson"));
        assertEquals(3, lines.size());
        assertTrue(lines.get(2).contains("45: deposited wood"));
        assertEquals(3, summary(recorder).get("recordedEvents").getAsInt());
        assertTrue(summary(recorder).get("historyCompleteSinceStart").getAsBoolean());
        assertEquals(original, initial, "Recording must not edit the colony state");
    }

    @Test void pausedWorldReachesWallLimitWithoutInventingActiveTime() throws Exception {
        var clock = new AtomicLong(); var state = state(500, true, "0: founded");
        var recorder = recorder("paused", state, clock, LiveExperimentRecorder.MAX_BYTES);
        clock.set(180_000_000_000L);
        recorder.record(state);
        assertFalse(recorder.running());
        assertEquals("WALL_TIME_LIMIT", summary(recorder).get("outcome").getAsString());
        assertEquals(0, summary(recorder).get("activeTicks").getAsInt());
    }

    @Test void extinctionIsDifferentFromReachingDurationAndSameTickFinalStateIsSaved() throws Exception {
        var first = state(0, true, "0: founded");
        var recorder = recorder("death", first, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        var death = state(0, false, "0: founded", "0: died");
        recorder.record(death);
        assertEquals("EXTINCT", summary(recorder).get("outcome").getAsString());
        assertEquals(death, read(recorder.directory().resolve("snapshot-0001.json")));
        var duration = recorder("duration", first, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        duration.record(state(1200, true, "0: founded"));
        assertEquals("DURATION_REACHED", summary(duration).get("outcome").getAsString());
    }

    @Test void lossOfRollingHistoryIsExplicitAndIsNotInventedContinuity() throws Exception {
        var recorder = recorder("gap", state(0, true, "0: before"), new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        recorder.record(state(100, true, "99: unknown intervening history"));
        recorder.finish("STOPPED_BY_OPERATOR", state(100, true, "99: unknown intervening history"));
        assertFalse(summary(recorder).get("historyCompleteSinceStart").getAsBoolean());
        assertTrue(Files.readString(recorder.directory().resolve("events.ndjson")).contains("HISTORY_GAP"));
    }

    @Test void durationReportsTheObservedPauseStateWithoutInventingTheLaterControllerPause() throws Exception {
        var initial = state(0, true, "0: founded");
        initial.addProperty("paused", false);
        var recorder = recorder("duration-observation", initial, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        var completed = state(1200, true, "0: founded");
        completed.addProperty("paused", false);
        recorder.record(completed);
        var result = summary(recorder);
        assertEquals("DURATION_REACHED", result.get("outcome").getAsString());
        assertFalse(result.get("pausedAtFinalObservation").getAsBoolean());
        assertTrue(result.get("finalObservationScope").getAsString().contains("before any later controller pause"));
        assertFalse(completed.get("paused").getAsBoolean(), "The recorder must not perform the controller's pause");
        int finalIndex = result.get("snapshots").getAsInt() - 1;
        var saved = read(recorder.directory().resolve(String.format(java.util.Locale.ROOT, "snapshot-%04d.json", finalIndex)));
        assertEquals(completed, saved);
    }

    @Test void sizeLimitKeepsPartialEvidenceAndDoesNotDuplicateAnUnwrittenBatch() throws Exception {
        var recorder = recorder("size", state(0, true, "0: before"), new AtomicLong(), 256 * 1024);
        recorder.record(state(1, true, "0: before", "1: " + "x".repeat(140_000)));
        assertFalse(recorder.running());
        assertEquals("SIZE_LIMIT", summary(recorder).get("outcome").getAsString());
        assertFalse(summary(recorder).get("historyCompleteSinceStart").getAsBoolean());
        assertEquals("", Files.readString(recorder.directory().resolve("events.ndjson")));
        try (var files = Files.list(recorder.directory())) {
            assertTrue(files.mapToLong(path -> { try { return Files.size(path); } catch (Exception e) { throw new RuntimeException(e); } }).sum() <= 256 * 1024);
        }
    }

    @Test void oversizedInitialTickZeroNeverClaimsItCapturedAFinalSnapshot() throws Exception {
        var first = state(0, true, "0: " + "x".repeat(150_000));
        var recorder = recorder("initial-size", first, new AtomicLong(), 256 * 1024);
        assertFalse(recorder.running());
        assertFalse(summary(recorder).get("finalSnapshotCaptured").getAsBoolean());
        assertEquals(0, summary(recorder).get("snapshots").getAsInt());
    }

    @Test void directoryNamesCannotEscapeOrOverwriteAnEarlierExperiment() throws Exception {
        var first = state(0, true, "0: founded");
        var recorder = recorder("kept", first, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        byte[] metadata = Files.readAllBytes(recorder.directory().resolve("metadata.json"));
        assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> recorder("kept", first, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES));
        for (String name : new String[]{"../escape", "a/b", "a\\b", ".", "", "a".repeat(49)})
            assertThrows(IllegalArgumentException.class, () -> recorder(name, first, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES));
        assertArrayEquals(metadata, Files.readAllBytes(recorder.directory().resolve("metadata.json")));
    }

    @Test void terminalReasonCannotLeaveARunningRecorderWithAnAlreadyWrittenSummary() throws Exception {
        var state = state(0, true, "0: founded");
        var recorder = recorder("terminal", state, new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        assertThrows(IllegalArgumentException.class, () -> recorder.finish("RUNNING", state));
        assertThrows(IllegalArgumentException.class, () -> recorder.finish(null, state));
        assertTrue(recorder.running());
        assertFalse(Files.exists(recorder.directory().resolve("summary.json")));
        recorder.finish("STOPPED_BY_OPERATOR", state);
        assertFalse(recorder.running());
    }

    @Test void observerContextRecordsInitialModeChangesAndSameTickFinalObservationWithoutAliasing() throws Exception {
        var observer = new AtomicReference<>(observer(1, 0, 0));
        var recorder = new LiveExperimentRecorder(root, "observers", 1, 123, state(0, true),
                () -> 0, LiveExperimentRecorder.MAX_BYTES, observer::get);
        observer.get().addProperty("nearbySpectatorPlayers", 0);
        observer.get().addProperty("nearbyNonSpectatorPlayers", 1);
        observer.get().addProperty("nonSpectatorPlayersInDimension", 1);
        recorder.record(state(20, true));
        // The player moved away while the colony stayed paused: a global player is
        // distinct from a nearby observer and the final context must be sampled anew.
        observer.set(observer(0, 0, 1));
        recorder.finish("STOPPED_BY_OPERATOR", state(20, true));
        var initial = read(recorder.directory().resolve("metadata.json")).getAsJsonObject("initialObserverContext");
        assertEquals(1, initial.get("nearbySpectatorPlayers").getAsInt());
        assertEquals(0, initial.get("nearbyNonSpectatorPlayers").getAsInt());
        var result = summary(recorder); var last = result.getAsJsonObject("finalObserverContext");
        assertEquals(1, last.get("nonSpectatorPlayersInDimension").getAsInt());
        assertEquals(0, last.get("nearbyNonSpectatorPlayers").getAsInt());
        assertFalse(last.get("resourceChunkRandomTicksMeasured").getAsBoolean());
        var lines = Files.readAllLines(recorder.directory().resolve("observer-context.ndjson"));
        assertEquals(3, lines.size());
        assertEquals(1, JsonParser.parseString(lines.get(1)).getAsJsonObject().getAsJsonObject("context").get("nearbyNonSpectatorPlayers").getAsInt());
        var finalLine = JsonParser.parseString(lines.getLast()).getAsJsonObject();
        assertEquals("FINAL", finalLine.get("phase").getAsString());
        assertEquals(20, finalLine.get("observedAtTick").getAsInt());
        assertEquals(3, result.get("observerContextSamples").getAsInt());
        assertTrue(result.get("observerContextSamplesComplete").getAsBoolean());
    }

    @Test void recordsEntityTickEligibilitySeparatelyWithoutInventingItForLegacyContexts() throws Exception {
        var observation = observer(0, 0, 1);
        observation.addProperty("stockpileChunkLoaded", true);
        observation.addProperty("stockpileBlockTickTicketEligible", false);
        observation.addProperty("stockpileEntityTicking", false);
        var recorder = new LiveExperimentRecorder(root, "entity-ticks", 1, 123, state(0, true),
                () -> 0, LiveExperimentRecorder.MAX_BYTES, () -> observation);
        observation.addProperty("stockpileBlockTickTicketEligible", true);
        observation.addProperty("stockpileEntityTicking", true);
        recorder.record(state(20, true));
        recorder.finish("STOPPED_BY_OPERATOR", state(20, true));
        var initial = read(recorder.directory().resolve("metadata.json")).getAsJsonObject("initialObserverContext");
        assertTrue(initial.get("stockpileChunkLoaded").getAsBoolean());
        assertFalse(initial.get("stockpileBlockTickTicketEligible").getAsBoolean());
        assertFalse(initial.get("stockpileEntityTicking").getAsBoolean());
        var lines = Files.readAllLines(recorder.directory().resolve("observer-context.ndjson"));
        assertFalse(JsonParser.parseString(lines.getFirst()).getAsJsonObject().getAsJsonObject("context").get("stockpileEntityTicking").getAsBoolean());
        assertTrue(JsonParser.parseString(lines.get(1)).getAsJsonObject().getAsJsonObject("context").get("stockpileEntityTicking").getAsBoolean());
        assertTrue(summary(recorder).getAsJsonObject("finalObserverContext").get("stockpileEntityTicking").getAsBoolean());

        var legacy = new LiveExperimentRecorder(root, "entity-ticks-unknown", 1, 123, state(0, true),
                () -> 0, LiveExperimentRecorder.MAX_BYTES, () -> observer(0, 0, 1));
        legacy.finish("STOPPED_BY_OPERATOR", state(0, true));
        assertFalse(read(legacy.directory().resolve("metadata.json")).getAsJsonObject("initialObserverContext").has("stockpileEntityTicking"));
        assertFalse(summary(legacy).getAsJsonObject("finalObserverContext").has("stockpileEntityTicking"));
        for (String line : Files.readAllLines(legacy.directory().resolve("observer-context.ndjson"))) {
            assertFalse(JsonParser.parseString(line).getAsJsonObject().getAsJsonObject("context").has("stockpileEntityTicking"));
        }
    }

    @Test void absentObserverSourceIsExplicitlyUnknownAndOversizedContextIsRejectedBeforeCreatingRun() throws Exception {
        var recorder = recorder("unknown-observers", state(0, true), new AtomicLong(), LiveExperimentRecorder.MAX_BYTES);
        assertFalse(read(recorder.directory().resolve("metadata.json")).getAsJsonObject("initialObserverContext").get("observed").getAsBoolean());
        var tooLarge = observer(1, 0, 0); tooLarge.addProperty("unbounded", "x".repeat(4096));
        assertThrows(java.io.IOException.class, () -> new LiveExperimentRecorder(root, "oversized-observers", 1, 123,
                state(0, true), () -> 0, LiveExperimentRecorder.MAX_BYTES, () -> tooLarge));
        assertFalse(Files.exists(root.resolve("oversized-observers")));
    }

    @Test void observerSamplesShareTheExistingDiskBudgetAndRetainAFinalContextAtSizeStop() throws Exception {
        var context = observer(1, 0, 0); context.addProperty("notes", "x".repeat(3700));
        var recorder = new LiveExperimentRecorder(root, "context-limit", 1, 123, state(0, true),
                () -> 0, 256 * 1024, () -> context);
        for (int attempt = 0; attempt < 100 && recorder.running(); attempt++) recorder.record(state(0, true));
        assertFalse(recorder.running());
        var result = summary(recorder);
        assertEquals("SIZE_LIMIT", result.get("outcome").getAsString());
        assertFalse(result.get("observerContextSamplesComplete").getAsBoolean());
        assertEquals(context, result.getAsJsonObject("finalObserverContext"));
        try (var files = Files.list(recorder.directory())) {
            assertTrue(files.mapToLong(path -> { try { return Files.size(path); } catch (Exception e) { throw new RuntimeException(e); } }).sum() <= 256 * 1024);
        }
    }

    private static JsonObject observer(int spectators, int nearbyNonSpectators, int dimensionNonSpectators) {
        var context = new JsonObject(); context.addProperty("observed", true);
        context.addProperty("nearbySpectatorPlayers", spectators);
        context.addProperty("nearbyNonSpectatorPlayers", nearbyNonSpectators);
        context.addProperty("nonSpectatorPlayersInDimension", dimensionNonSpectators);
        context.addProperty("resourceChunkRandomTicksMeasured", false);
        return context;
    }

    private LiveExperimentRecorder recorder(String name, JsonObject state, AtomicLong clock, long limit) throws Exception {
        return new LiveExperimentRecorder(root, name, 1, 123, state, clock::get, limit);
    }
    private static JsonObject summary(LiveExperimentRecorder recorder) throws Exception { return read(recorder.directory().resolve("summary.json")); }
    private static JsonObject read(Path path) throws Exception { return JsonParser.parseString(Files.readString(path)).getAsJsonObject(); }
    private static JsonObject state(long tick, boolean alive, String... history) {
        var state = new JsonObject(); state.addProperty("tick", tick); state.addProperty("paused", true);
        state.addProperty("dimension", "minecraft:overworld");
        var residents = new JsonArray(); var resident = new JsonObject();
        resident.addProperty("health", alive ? 100 : 0); resident.addProperty("hunger", 10);
        resident.addProperty("thirst", 20); resident.addProperty("fatigue", 30); residents.add(resident);
        state.add("residents", residents); state.add("built", new JsonArray()); state.add("developmentBuilt", new JsonArray());
        var society = new JsonObject(); var people = new JsonArray(); var person = new JsonObject();
        person.addProperty("alive", alive); var biology = new JsonObject(); biology.addProperty("ageMonths", 240);
        person.add("biology", biology); people.add(person); society.add("people", people); state.add("society", society);
        var entries = new JsonArray(); for (String entry : history) entries.add(entry); state.add("history", entries);
        return state;
    }
}
