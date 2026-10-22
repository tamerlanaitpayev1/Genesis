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
import dev.genesis.core.Simulation;
import dev.genesis.core.WorldState;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Versioned UTF-8 snapshots. Failed loads never create or overwrite a world. */
public final class StateStore {
    public static final int SCHEMA_VERSION = 1;

    private static final Gson GSON = new GsonBuilder()
            .serializeNulls()
            .disableHtmlEscaping()
            .disableJdkUnsafe()
            .setPrettyPrinting()
            .create();

    private StateStore() { }

    /** Validate before writing, then replace the destination from a temporary file beside it. */
    public static void save(Path path, WorldState state) throws IOException {
        if (path == null || state == null) {
            throw new IOException("A snapshot path and world state are required");
        }
        try {
            Simulation.restore(state);
        } catch (RuntimeException exception) {
            throw new IOException("Refusing to save an invalid world: " + exception.getMessage(), exception);
        }
        JsonObject envelope = new JsonObject();
        envelope.addProperty("schemaVersion", SCHEMA_VERSION);
        envelope.add("state", GSON.toJsonTree(state));

        Path destination = path.toAbsolutePath().normalize();
        Path parent = destination.getParent();
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, ".genesis-", ".tmp");
        try {
            Files.writeString(temporary, GSON.toJson(envelope) + System.lineSeparator(), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                // Some file systems do not support atomic rename. Still only replace a complete file.
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Reject malformed, incomplete, unsupported, or inconsistent snapshots with a useful error. */
    public static WorldState load(Path path) throws IOException {
        if (path == null) {
            throw new IOException("A snapshot path is required");
        }
        try (Reader input = Files.newBufferedReader(path, StandardCharsets.UTF_8);
             JsonReader reader = new JsonReader(input)) {
            reader.setLenient(false);
            JsonElement parsed = readUnique(reader, 0);
            if (reader.peek() != JsonToken.END_DOCUMENT) {
                throw new IllegalArgumentException("Unexpected content after the snapshot");
            }
            if (!parsed.isJsonObject()) {
                throw new IllegalArgumentException("Snapshot must be a JSON object");
            }
            JsonObject envelope = parsed.getAsJsonObject();
            if (!envelope.keySet().equals(Set.of("schemaVersion", "state"))) {
                throw new IllegalArgumentException("Snapshot requires exactly schemaVersion and state");
            }
            validateShape(envelope.get("schemaVersion"), int.class, "schemaVersion");
            int version = envelope.get("schemaVersion").getAsInt();
            if (version != SCHEMA_VERSION) {
                throw new IllegalArgumentException("Unsupported snapshot schema version " + version
                        + " (expected " + SCHEMA_VERSION + ")");
            }
            validateShape(envelope.get("state"), WorldState.class, "state");
            WorldState state = GSON.fromJson(envelope.get("state"), WorldState.class);
            return Simulation.restore(state).state();
        } catch (RuntimeException exception) {
            throw new IOException("Invalid Genesis snapshot '" + path + "': " + exception.getMessage(), exception);
        } catch (IOException exception) {
            throw new IOException("Cannot load Genesis snapshot '" + path + "': " + exception.getMessage(), exception);
        }
    }

    // JsonObject alone overwrites duplicate members. Parse explicitly so ambiguous snapshots fail.
    private static JsonElement readUnique(JsonReader reader, int depth) throws IOException {
        if (depth > 64) {
            throw new IllegalArgumentException("Snapshot nesting exceeds 64 levels");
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
            // Preserve the numeric token (including -0.0); shape validation checks its exact range.
            case NUMBER -> JsonParser.parseString(reader.nextString());
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                yield JsonNull.INSTANCE;
            }
            default -> throw new IllegalArgumentException("Expected JSON value at " + reader.getPath());
        };
    }

    // Gson normally coerces strings/numbers and defaults missing primitives. Snapshots must be exact.
    private static void validateShape(JsonElement value, Type type, String path) {
        if (value == null) {
            throw new IllegalArgumentException("Missing required field " + path);
        }
        if (type instanceof ParameterizedType generic && generic.getRawType() == List.class) {
            if (!value.isJsonArray()) {
                throw new IllegalArgumentException(path + " must be an array");
            }
            int index = 0;
            for (JsonElement item : value.getAsJsonArray()) {
                validateShape(item, generic.getActualTypeArguments()[0], path + "[" + index++ + "]");
            }
            return;
        }
        if (!(type instanceof Class<?> target)) {
            throw new IllegalArgumentException("Unsupported snapshot type at " + path);
        }
        if (value.isJsonNull()) {
            if (target.isPrimitive()) {
                throw new IllegalArgumentException(path + " cannot be null");
            }
            // Nullable record members (such as construction) are validated by the core.
            return;
        }
        if (target.isRecord()) {
            if (!value.isJsonObject()) {
                throw new IllegalArgumentException(path + " must be an object");
            }
            JsonObject object = value.getAsJsonObject();
            Set<String> expected = new HashSet<>();
            for (RecordComponent component : target.getRecordComponents()) {
                expected.add(component.getName());
                validateShape(object.get(component.getName()), component.getGenericType(),
                        path + "." + component.getName());
            }
            if (!object.keySet().equals(expected)) {
                throw new IllegalArgumentException("Unexpected field in " + path);
            }
            return;
        }
        if (!value.isJsonPrimitive()) {
            throw new IllegalArgumentException(path + " must be a primitive value");
        }
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (target == String.class || target.isEnum()) {
            if (!primitive.isString()) {
                throw new IllegalArgumentException(path + " must be a string");
            }
            if (target.isEnum() && Arrays.stream(target.getEnumConstants())
                    .noneMatch(constant -> ((Enum<?>) constant).name().equals(primitive.getAsString()))) {
                throw new IllegalArgumentException("Unknown enum value at " + path);
            }
        } else if (target == boolean.class) {
            if (!primitive.isBoolean()) {
                throw new IllegalArgumentException(path + " must be boolean");
            }
        } else if (target == int.class || target == long.class || target == double.class) {
            if (!primitive.isNumber()) {
                throw new IllegalArgumentException(path + " must be numeric");
            }
            try {
                if (target == int.class) {
                    primitive.getAsBigDecimal().intValueExact();
                } else if (target == long.class) {
                    primitive.getAsBigDecimal().longValueExact();
                } else if (!Double.isFinite(primitive.getAsDouble())) {
                    throw new ArithmeticException("nonfinite double");
                }
            } catch (ArithmeticException exception) {
                throw new IllegalArgumentException("Invalid numeric value at " + path, exception);
            }
        } else {
            throw new IllegalArgumentException("Unsupported snapshot type at " + path);
        }
    }
}
