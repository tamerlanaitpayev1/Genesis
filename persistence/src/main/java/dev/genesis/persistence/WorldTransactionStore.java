package dev.genesis.persistence;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * A single-writer write-ahead journal for absolute world values and an authoritative logical state.
 * The caller must serialize world access (normally on the server thread). Values must describe the
 * entire mutation, e.g. a whole container inventory, rather than an increment such as "add one".
 * Only journaled mutations are recoverable. The world implementation must synchronously persist
 * all these values in {@link WorldAccess#flush()} before a checkpoint can discard the journal.
 * Atomic replacement and a forced journal file protect against process interruption; power-loss
 * durability still depends on the filesystem and the world's own persistence implementation.
 */
public final class WorldTransactionStore {
    public static final int SCHEMA_VERSION = 1;
    private static final long MAX_FILE_BYTES = 32L * 1024 * 1024;
    private static final Gson GSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

    public record Change(String key, String before, String after) {
        public Change {
            requireKey(key);
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
        }
    }

    public record PendingChange(String key, String before, List<String> allowedValues, String after) {
        public PendingChange {
            requireKey(key);
            Objects.requireNonNull(before, "before");
            Objects.requireNonNull(after, "after");
            allowedValues = List.copyOf(allowedValues);
            if (allowedValues.isEmpty() || !allowedValues.getFirst().equals(before)
                    || !allowedValues.contains(after)
                    || new HashSet<>(allowedValues).size() != allowedValues.size()) {
                throw new IllegalArgumentException("Invalid allowed values for " + key);
            }
        }
    }

    public interface WorldAccess {
        String read(String key) throws IOException;
        void write(String key, String value) throws IOException;
        void flush() throws IOException;
    }

    private final Path path;
    private JsonObject state;
    private List<PendingChange> pending;

    private WorldTransactionStore(Path path, JsonObject state, List<PendingChange> pending) {
        this.path = path;
        this.state = state.deepCopy();
        this.pending = List.copyOf(pending);
    }

    /** Creates a new journal. Existing or corrupt journals must be explicitly opened, never reset. */
    public static WorldTransactionStore create(Path path, JsonObject initialState) throws IOException {
        Path destination = destination(path);
        if (Files.exists(destination)) {
            throw new IOException("A world journal already exists: " + destination);
        }
        requireState(initialState);
        WorldTransactionStore store = new WorldTransactionStore(destination, initialState, List.of());
        store.persist(initialState, List.of());
        return store;
    }

    public static WorldTransactionStore open(Path path) throws IOException {
        Path source = destination(path);
        try {
            if (Files.size(source) > MAX_FILE_BYTES) {
                throw new IOException("World journal exceeds 32 MiB");
            }
            try (Reader input = Files.newBufferedReader(source, StandardCharsets.UTF_8);
                 JsonReader reader = new JsonReader(input)) {
                reader.setLenient(false);
                JsonElement parsed = readUnique(reader, 0);
                if (reader.peek() != JsonToken.END_DOCUMENT || !parsed.isJsonObject()) {
                    throw new IllegalArgumentException("Expected one JSON object");
                }
                JsonObject root = parsed.getAsJsonObject();
                requireFields(root, Set.of("schemaVersion", "state", "pending"));
                JsonElement version = root.get("schemaVersion");
                if (!version.isJsonPrimitive() || !version.getAsJsonPrimitive().isNumber()
                        || version.getAsBigDecimal().intValueExact() != SCHEMA_VERSION) {
                    throw new IllegalArgumentException("Unsupported world journal schema");
                }
                if (!root.get("state").isJsonObject() || !root.get("pending").isJsonArray()) {
                    throw new IllegalArgumentException("State must be an object and pending an array");
                }
                List<PendingChange> pending = new ArrayList<>();
                Set<String> keys = new HashSet<>();
                for (JsonElement item : root.getAsJsonArray("pending")) {
                    if (!item.isJsonObject()) {
                        throw new IllegalArgumentException("Pending entry must be an object");
                    }
                    JsonObject entry = item.getAsJsonObject();
                    requireFields(entry, Set.of("key", "before", "allowedValues", "after"));
                    String key = requireString(entry.get("key"));
                    if (!keys.add(key) || !entry.get("allowedValues").isJsonArray()) {
                        throw new IllegalArgumentException("Duplicate key or invalid allowed values");
                    }
                    List<String> values = new ArrayList<>();
                    for (JsonElement value : entry.getAsJsonArray("allowedValues")) {
                        values.add(requireString(value));
                    }
                    pending.add(new PendingChange(key, requireString(entry.get("before")), values,
                            requireString(entry.get("after"))));
                }
                return new WorldTransactionStore(source, root.getAsJsonObject("state"), pending);
            }
        } catch (RuntimeException | IOException exception) {
            throw new IOException("Cannot load world journal '" + source + "': " + exception.getMessage(), exception);
        }
    }

    public synchronized JsonObject state() {
        return state.deepCopy();
    }

    public synchronized List<PendingChange> pending() {
        return pending;
    }

    /**
     * Forces the new logical state and accumulated journal to disk before any world write. If an
     * application fails, the durable after-state remains authoritative; recover before continuing.
     * Multiple changes of one key in a transaction are accepted only as a contiguous value chain.
     */
    public synchronized void transact(JsonObject afterState, List<Change> changes, WorldAccess world)
            throws IOException {
        requireState(afterState);
        Objects.requireNonNull(changes, "changes");
        Objects.requireNonNull(world, "world");
        Map<String, PendingChange> merged = new LinkedHashMap<>();
        for (PendingChange change : pending) {
            merged.put(change.key(), change);
        }
        Map<String, String> firstNewValues = new LinkedHashMap<>();
        for (Change change : changes) {
            Objects.requireNonNull(change, "change");
            PendingChange previous = merged.get(change.key());
            if (previous == null) {
                firstNewValues.put(change.key(), change.before());
                LinkedHashSet<String> values = new LinkedHashSet<>();
                values.add(change.before());
                values.add(change.after());
                merged.put(change.key(), new PendingChange(change.key(), change.before(),
                        List.copyOf(values), change.after()));
            } else {
                if (!previous.after().equals(change.before())) {
                    throw new IOException("Journal conflict for " + change.key() + ": before differs from pending after");
                }
                LinkedHashSet<String> values = new LinkedHashSet<>(previous.allowedValues());
                values.add(change.after());
                merged.put(change.key(), new PendingChange(change.key(), previous.before(),
                        List.copyOf(values), change.after()));
            }
        }
        // Validate existing entries before accepting another state; never hide an outside mutation.
        validate(world, pending);
        for (Map.Entry<String, String> entry : firstNewValues.entrySet()) {
            if (!entry.getValue().equals(world.read(entry.getKey()))) {
                throw new IOException("World conflict for " + entry.getKey() + ": current value differs from before");
            }
        }
        List<PendingChange> next = List.copyOf(merged.values());
        persist(afterState, next);
        state = afterState.deepCopy();
        pending = next;
        recover(world);
    }

    /** Validates every current value before writing anything, then writes absolute final values. */
    public synchronized void recover(WorldAccess world) throws IOException {
        Objects.requireNonNull(world, "world");
        Map<String, String> current = validate(world, pending);
        for (PendingChange change : pending) {
            if (!change.after().equals(current.get(change.key()))) {
                world.write(change.key(), change.after());
            }
        }
    }

    /** A failed or incomplete world flush retains the durable journal for another recovery. */
    public synchronized void checkpoint(WorldAccess world) throws IOException {
        recover(world);
        world.flush();
        persist(state, List.of());
        pending = List.of();
    }

    /** Saves non-economic task/position metadata without discarding any outstanding world writes. */
    public synchronized void updateState(JsonObject updatedState) throws IOException {
        requireState(updatedState);
        persist(updatedState, pending);
        state = updatedState.deepCopy();
    }

    private static Map<String, String> validate(WorldAccess world, List<PendingChange> changes)
            throws IOException {
        Map<String, String> current = new LinkedHashMap<>();
        for (PendingChange change : changes) {
            String value = world.read(change.key());
            if (value == null || !change.allowedValues().contains(value)) {
                throw new IOException("World conflict for " + change.key() + ": unexpected current value");
            }
            current.put(change.key(), value);
        }
        return current;
    }

    private void persist(JsonObject savedState, List<PendingChange> savedPending) throws IOException {
        JsonObject envelope = new JsonObject();
        envelope.addProperty("schemaVersion", SCHEMA_VERSION);
        envelope.add("state", savedState);
        envelope.add("pending", GSON.toJsonTree(savedPending));
        byte[] bytes = (GSON.toJson(envelope) + "\n").getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException("World journal exceeds 32 MiB; checkpoint before adding more changes");
        }
        Files.createDirectories(path.getParent());
        Path temporary = Files.createTempFile(path.getParent(), ".genesis-world-", ".tmp");
        try {
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    output.write(buffer);
                }
                output.force(true);
            }
            // No non-atomic fallback: an unavailable atomic replacement is a controlled failure.
            replaceAtomically(temporary, path, (source, target) -> Files.move(source, target,
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
        } catch (IOException | RuntimeException exception) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanupFailure) {
                // A scanner may still hold the temp file. Preserve the actual write/move error.
                exception.addSuppressed(cleanupFailure);
            }
            throw exception;
        }
    }

    @FunctionalInterface
    interface AtomicReplacement {
        void move(Path source, Path target) throws IOException;
    }

    // Windows scanners can hold a just-written file very briefly. Only this transient lock error
    // is retried; unsupported atomic replacement and every other I/O failure remain fail-closed.
    static void replaceAtomically(Path source, Path target, AtomicReplacement replacement) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                replacement.move(source, target);
                return;
            } catch (AccessDeniedException exception) {
                if (attempt == 3) throw exception;
                try {
                    Thread.sleep(25L << attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    IOException failure = new IOException("Interrupted while replacing world journal", interrupted);
                    failure.addSuppressed(exception);
                    throw failure;
                }
            }
        }
    }

    private static Path destination(Path path) throws IOException {
        if (path == null) {
            throw new IOException("A world journal path is required");
        }
        return path.toAbsolutePath().normalize();
    }

    private static void requireState(JsonObject state) throws IOException {
        if (state == null) {
            throw new IOException("A logical state object is required");
        }
    }

    private static void requireKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("A nonblank world key is required");
        }
    }

    private static String requireString(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException("Expected a string");
        }
        return value.getAsString();
    }

    private static void requireFields(JsonObject object, Set<String> fields) {
        if (!object.keySet().equals(fields)) {
            throw new IllegalArgumentException("Missing or unexpected journal fields");
        }
    }

    // Gson's normal object parser silently replaces duplicate members, which is unsafe for a WAL.
    private static JsonElement readUnique(JsonReader reader, int depth) throws IOException {
        if (depth > 64) {
            throw new IllegalArgumentException("Journal nesting exceeds 64 levels");
        }
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                JsonObject object = new JsonObject();
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (object.has(name)) {
                        throw new IllegalArgumentException("Duplicate JSON member '" + name + "'");
                    }
                    object.add(name, readUnique(reader, depth + 1));
                }
                reader.endObject();
                yield object;
            }
            case BEGIN_ARRAY -> {
                JsonArray array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) {
                    array.add(readUnique(reader, depth + 1));
                }
                reader.endArray();
                yield array;
            }
            case STRING -> new JsonPrimitive(reader.nextString());
            case NUMBER -> JsonParser.parseString(reader.nextString());
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                yield JsonNull.INSTANCE;
            }
            default -> throw new IllegalArgumentException("Expected JSON value at " + reader.getPath());
        };
    }
}
