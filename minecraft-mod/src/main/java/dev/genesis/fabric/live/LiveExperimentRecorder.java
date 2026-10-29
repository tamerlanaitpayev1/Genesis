package dev.genesis.fabric.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Opt-in observations of an actual physical colony. Never advances or fabricates its world. */
public final class LiveExperimentRecorder {
    public static final long MAX_BYTES = 32L * 1024 * 1024;
    private static final int MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024;
    private static final long FINAL_RESERVE = 128 * 1024;
    private final Path directory;
    private final long firstTick, duration, started, wallLimit, byteLimit;
    private final LongSupplier clock;
    private final Supplier<JsonObject> observerContext;
    private long bytes, lastSnapshotTick, lastTick, lastEventTick, samples, events;
    private int snapshots;
    private boolean historyComplete = true;
    private boolean observerContextComplete = true;
    private long observerSamples;
    private String outcome = "RUNNING";
    private List<String> history;

    public static LiveExperimentRecorder start(Path root, String name, int minutes, long worldSeed,
                                                JsonObject initial) throws IOException {
        return new LiveExperimentRecorder(root, name, minutes, worldSeed, initial, System::nanoTime, MAX_BYTES);
    }

    public static LiveExperimentRecorder start(Path root, String name, int minutes, long worldSeed,
                                                JsonObject initial, Supplier<JsonObject> observerContext) throws IOException {
        return new LiveExperimentRecorder(root, name, minutes, worldSeed, initial, System::nanoTime, MAX_BYTES, observerContext);
    }

    LiveExperimentRecorder(Path root, String name, int minutes, long worldSeed, JsonObject initial,
                           LongSupplier clock, long byteLimit) throws IOException {
        this(root, name, minutes, worldSeed, initial, clock, byteLimit, LiveExperimentRecorder::unknownObserverContext);
    }

    LiveExperimentRecorder(Path root, String name, int minutes, long worldSeed, JsonObject initial,
                           LongSupplier clock, long byteLimit, Supplier<JsonObject> observerContext) throws IOException {
        if (name == null || !name.matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,47}") || minutes < 1 || minutes > 60)
            throw new IllegalArgumentException("Use a new name (letters, digits, _ or -; max 48) and 1..60 minutes");
        if (byteLimit < 256 * 1024 || byteLimit > MAX_BYTES) throw new IllegalArgumentException("Invalid recording budget");
        this.clock = clock; this.byteLimit = byteLimit;
        this.observerContext = java.util.Objects.requireNonNull(observerContext);
        JsonObject initialObserverContext = captureObserverContext();
        firstTick = initial.get("tick").getAsLong(); lastTick = firstTick; lastEventTick = firstTick;
        duration = minutes * 1200L;
        // A paused/unloaded world cannot leave an experiment running without a bound.
        wallLimit = (minutes * 120L + 60) * 1_000_000_000L;
        started = clock.getAsLong();
        Files.createDirectories(root);
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Experiment root must be a real directory");
        directory = root.resolve(name);
        Files.createDirectory(directory); // Never overwrite a previous run, even an interrupted one.
        history = history(initial);
        var metadata = new JsonObject();
        metadata.addProperty("formatVersion", 1);
        metadata.addProperty("kind", "physical Minecraft observations; not a headless replay or gameplay video");
        metadata.addProperty("startedUtc", Instant.now().toString());
        metadata.addProperty("worldSeed", worldSeed);
        metadata.add("dimension", initial.get("dimension"));
        metadata.addProperty("firstTick", firstTick);
        metadata.addProperty("requestedActiveTicks", duration);
        metadata.addProperty("wallTimeLimitSeconds", wallLimit / 1_000_000_000L);
        metadata.addProperty("maxBytes", byteLimit);
        metadata.addProperty("sampleIntervalServerTicks", 20);
        metadata.addProperty("snapshotIntervalActiveTicks", 1200);
        metadata.addProperty("simulation", describeInitialController(initial));
        metadata.add("initialNeeds", initial.get("needs"));
        metadata.add("initialObserverContext", initialObserverContext);
        metadata.addProperty("observerContextScope", "Sampled player proximity and world settings; not proof that all resource chunks receive random ticks.");
        writeNew("metadata.json", metadata.toString());
        writeNew("metrics.csv", "tick,elapsed_wall_seconds,alive,registered,children,mean_health,mean_hunger,mean_thirst,mean_fatigue,placed_shelter_records,placed_development_records,paused,heap_sample_bytes\n");
        writeNew("events.ndjson", "");
        writeNew("observer-context.ndjson", "");
        if (!snapshot(initial)) finish("SNAPSHOT_SIZE_LIMIT", initial);
        else record(initial);
    }

    public Path directory() { return directory; }
    public boolean running() { return outcome.equals("RUNNING"); }
    public String status() {
        return outcome + " | active ticks=" + (lastTick - firstTick) + "/" + duration
                + " | samples=" + samples + " | events=" + events + " | " + directory;
    }

    /** Called at most once per 20 server ticks, including while the colony clock is stopped. */
    public void record(JsonObject state) throws IOException {
        if (!running()) return;
        long tick = state.get("tick").getAsLong();
        if (tick < lastTick) throw new IOException("Colony clock moved backwards while recording");
        if (bytes >= byteLimit - FINAL_RESERVE) { finish("SIZE_LIMIT", state); return; }
        if (!observeContext(state, "SAMPLE", captureObserverContext())) { finish("SIZE_LIMIT", state); return; }
        if (!observeHistory(state)) { finish("SIZE_LIMIT", state); return; }
        lastTick = tick;
        JsonArray residents = state.getAsJsonArray("residents");
        int alive = 0, children = 0; double health = 0, hunger = 0, thirst = 0, fatigue = 0;
        for (var element : residents) {
            JsonObject resident = element.getAsJsonObject();
            if (resident.get("health").getAsDouble() <= 0) continue;
            alive++; health += resident.get("health").getAsDouble(); hunger += resident.get("hunger").getAsDouble();
            thirst += resident.get("thirst").getAsDouble(); fatigue += resident.get("fatigue").getAsDouble();
        }
        for (var element : state.getAsJsonObject("society").getAsJsonArray("people")) {
            var person = element.getAsJsonObject();
            if (person.get("alive").getAsBoolean() && person.getAsJsonObject("biology").get("ageMonths").getAsInt()
                    < dev.genesis.core.biology.BiologicalProfile.ADULT_AGE_MONTHS)
                children++;
        }
        double divisor = Math.max(1, alive);
        long heap = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        String row = tick + "," + elapsed() + "," + alive + "," + residents.size() + "," + children + ","
                + health / divisor + "," + hunger / divisor + "," + thirst / divisor + "," + fatigue / divisor + ","
                + state.getAsJsonArray("built").size() + "," + state.getAsJsonArray("developmentBuilt").size() + ","
                + state.get("paused").getAsBoolean() + "," + heap + "\n";
        if (!append("metrics.csv", row)) { finish("SIZE_LIMIT", state); return; }
        samples++;
        if (tick - lastSnapshotTick >= 1200 && !snapshot(state)) { finish("SIZE_LIMIT", state); return; }
        if (alive == 0) finish("EXTINCT", state);
        else if (tick - firstTick >= duration) finish("DURATION_REACHED", state);
        else if (clock.getAsLong() - started >= wallLimit) finish("WALL_TIME_LIMIT", state);
    }

    /** World shutdown is explicitly INTERRUPTED, never silently resumed or labeled complete. */
    public void finish(String reason, JsonObject state) throws IOException {
        if (reason == null || !reason.matches("[A-Z][A-Z_]{0,63}") || reason.equals("RUNNING"))
            throw new IllegalArgumentException("A terminal recording outcome is required");
        if (!running()) return;
        outcome = reason;
        JsonObject finalObserverContext = captureObserverContext();
        observeContext(state, "FINAL", finalObserverContext);
        if (!observeHistory(state)) historyComplete = false;
        lastTick = state.get("tick").getAsLong();
        // Death, pause and operator actions can change state without advancing the colony clock.
        boolean finalSnapshot = snapshot(state);
        var result = new JsonObject();
        result.addProperty("formatVersion", 1); result.addProperty("outcome", outcome);
        result.addProperty("firstTick", firstTick); result.addProperty("lastTick", lastTick);
        result.addProperty("activeTicks", lastTick - firstTick); result.addProperty("elapsedWallSeconds", elapsed());
        result.addProperty("samples", samples); result.addProperty("recordedEvents", events);
        result.addProperty("historyCompleteSinceStart", historyComplete);
        result.addProperty("lastEventSampleTick", lastEventTick);
        result.addProperty("snapshots", snapshots); result.addProperty("finalSnapshotCaptured", finalSnapshot);
        result.addProperty("pausedAtFinalObservation", state.get("paused").getAsBoolean());
        result.addProperty("finalObservationScope", "Colony state at recording completion, before any later controller pause or world save; not a Minecraft chunk save.");
        result.addProperty("bytesBeforeSummary", bytes);
        result.addProperty("heapSamplesAreNotPeakProcessMemory", true);
        result.addProperty("snapshotStateIsNotMinecraftChunkSave", true);
        result.add("finalObserverContext", finalObserverContext);
        result.add("finalNeeds", state.get("needs"));
        result.addProperty("observerContextSamples", observerSamples);
        result.addProperty("observerContextSamplesComplete", observerContextComplete);
        writeNew("summary.json", result.toString());
    }

    private double elapsed() { return Math.max(0, clock.getAsLong() - started) / 1_000_000_000d; }

    /** Classify only the declared initial executor mode; an ID string is not proof of an attached model. */
    private static String describeInitialController(JsonObject initial) {
        String mode = metadataIdentifier(initial, "controller");
        String identity = metadataIdentifier(initial, "controllerId");
        String recordedIdentity = "; recorded controllerId=" + (identity == null ? "not recorded" : identity);
        if ("BASELINE".equals(mode)) return "LiveSettlement physical world; initial BASELINE rule controller" + recordedIdentity;
        if ("AGENT".equals(mode)) return "LiveSettlement physical executor; initial AGENT controller" + recordedIdentity
                + "; runtime attachment and policy implementation are not established by this metadata";
        return "LiveSettlement physical world; initial controller unavailable or unrecognized; policy not inferred" + recordedIdentity;
    }

    private static String metadataIdentifier(JsonObject state, String key) {
        var value = state.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return null;
        String text = value.getAsString();
        // Same printable identifier bound as the current live snapshot. Legacy/malformed
        // metadata stays unknown; do not invent a mode or reflect unbounded free text.
        return text.length() <= 96 && text.matches("[A-Za-z0-9_.:-]+") ? text : null;
    }

    private JsonObject captureObserverContext() throws IOException {
        JsonObject context = observerContext.get();
        if (context == null) throw new IOException("Observer context source returned null");
        if (context.toString().getBytes(StandardCharsets.UTF_8).length > 4096)
            throw new IOException("Observer context exceeds its 4 KiB bound");
        return context.deepCopy();
    }

    private boolean observeContext(JsonObject state, String phase, JsonObject context) throws IOException {
        var observation = new JsonObject();
        observation.addProperty("observedAtTick", state.get("tick").getAsLong());
        observation.addProperty("elapsedWallSeconds", elapsed()); observation.addProperty("phase", phase);
        observation.add("context", context);
        observation.add("needs", state.get("needs"));
        if (!append("observer-context.ndjson", observation + "\n")) { observerContextComplete = false; return false; }
        observerSamples++; return true;
    }

    private static JsonObject unknownObserverContext() {
        var context = new JsonObject(); context.addProperty("observed", false);
        context.addProperty("scope", "Observer context was not supplied; player presence and random ticking are unknown.");
        return context;
    }
    private boolean observeHistory(JsonObject state) throws IOException {
        long tick = state.get("tick").getAsLong();
        List<String> current = history(state);
        int overlap = overlap(history, current);
        StringBuilder lines = new StringBuilder();
        if (overlap == 0 && !history.isEmpty() && !current.isEmpty()) {
            historyComplete = false;
            var gap = new JsonObject(); gap.addProperty("kind", "HISTORY_GAP"); gap.addProperty("observedAtTick", tick);
            lines.append(gap).append('\n');
        }
        for (int i = overlap; i < current.size(); i++) {
            var event = new JsonObject(); event.addProperty("kind", "COLONY_HISTORY");
            event.addProperty("observedAtTick", tick); event.addProperty("entry", current.get(i));
            lines.append(event).append('\n');
        }
        // Append a complete sample or none; a size stop cannot duplicate its partially emitted tail.
        if (!lines.isEmpty() && !append("events.ndjson", lines.toString())) return false;
        events += current.size() - overlap;
        history = current; lastEventTick = tick;
        return true;
    }
    private boolean snapshot(JsonObject state) throws IOException {
        byte[] data = state.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_SNAPSHOT_BYTES || bytes + data.length > byteLimit - FINAL_RESERVE) return false;
        Files.write(directory.resolve(String.format(java.util.Locale.ROOT, "snapshot-%04d.json", snapshots)), data,
                StandardOpenOption.CREATE_NEW);
        snapshots++; bytes += data.length; lastSnapshotTick = state.get("tick").getAsLong();
        return true;
    }
    private boolean append(String name, String value) throws IOException {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        if (bytes + data.length > byteLimit - FINAL_RESERVE) return false;
        Files.write(directory.resolve(name), data, StandardOpenOption.APPEND);
        bytes += data.length; return true;
    }
    private void writeNew(String name, String value) throws IOException {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        if (bytes + data.length > byteLimit) throw new IOException("Recording byte limit reached");
        Files.write(directory.resolve(name), data, StandardOpenOption.CREATE_NEW); bytes += data.length;
    }
    private static List<String> history(JsonObject state) {
        List<String> result = new ArrayList<>();
        state.getAsJsonArray("history").forEach(entry -> result.add(entry.getAsString()));
        return result;
    }
    static int overlap(List<String> previous, List<String> current) {
        // The rolling history retains its suffix. Repeated identical entries remain distinct events.
        for (int count = Math.min(previous.size(), current.size()); count > 0; count--) {
            if (previous.subList(previous.size() - count, previous.size()).equals(current.subList(0, count))) return count;
        }
        return 0;
    }
}
