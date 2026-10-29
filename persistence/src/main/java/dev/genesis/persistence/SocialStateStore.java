package dev.genesis.persistence;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.SettlementDynamics;
import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.power.AutonomySystem;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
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
import java.util.Map;
import java.util.Set;

/** Separate, bounded format for the social laboratory; never a Minecraft or legacy world save. */
public final class SocialStateStore {
    public static final int SCHEMA_VERSION = 7;
    public static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final String FORMAT = "genesis-social-experiment";
    // Whitespace in large bounded histories must not consume the 4 MiB data budget.
    // The strict loader still accepts existing pretty-printed snapshots unchanged.
    private static final Gson GSON = new GsonBuilder().serializeNulls().disableHtmlEscaping()
            .disableJdkUnsafe().create();

    private SocialStateStore() { }

    /** Validate and encode completely before touching the destination. */
    public static void save(Path path, SocialState state) throws IOException {
        if (path == null || state == null) throw new IOException("A social snapshot path and state are required");
        final byte[] encoded;
        try {
            SocialSimulation.restore(state);
            JsonObject envelope = new JsonObject();
            envelope.addProperty("format", FORMAT);
            envelope.addProperty("schemaVersion", SCHEMA_VERSION);
            envelope.add("state", GSON.toJsonTree(state));
            encoded = (GSON.toJson(envelope) + "\n").getBytes(StandardCharsets.UTF_8);
            if (encoded.length > MAX_BYTES) throw new IllegalArgumentException("Social snapshot exceeds 4 MiB");
        } catch (RuntimeException exception) {
            throw new IOException("Refusing an invalid social snapshot: " + exception.getMessage(), exception);
        }
        Path destination = path.toAbsolutePath().normalize();
        Files.createDirectories(destination.getParent());
        Path temporary = Files.createTempFile(destination.getParent(), ".genesis-social-", ".tmp");
        try {
            Files.write(temporary, encoded);
            AtomicStateFiles.replace(temporary, destination);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Reject ambiguous, oversized, incomplete and inconsistent inputs before returning any state. */
    public static SocialState load(Path path) throws IOException {
        if (path == null) throw new IOException("A social snapshot path is required");
        try {
            // readNBytes also caps a file that grows after a size check, including pipes/special files.
            final byte[] bytes;
            try (var input = Files.newInputStream(path)) {
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Social snapshot exceeds 4 MiB");
            try (JsonReader reader = new JsonReader(new InputStreamReader(
                    new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder()))) {
                reader.setLenient(false);
                JsonElement parsed = StateStore.readUnique(reader, 0);
                if (reader.peek() != JsonToken.END_DOCUMENT || !parsed.isJsonObject()) {
                    throw new IllegalArgumentException("Expected one social snapshot object");
                }
                JsonObject envelope = parsed.getAsJsonObject();
                if (!envelope.keySet().equals(Set.of("format", "schemaVersion", "state"))) {
                    throw new IllegalArgumentException("Snapshot requires exactly format, schemaVersion and state");
                }
                StateStore.validateShape(envelope.get("format"), String.class, "format");
                StateStore.validateShape(envelope.get("schemaVersion"), int.class, "schemaVersion");
                int version = envelope.get("schemaVersion").getAsInt();
                if (!FORMAT.equals(envelope.get("format").getAsString())
                        || version < 1 || version > SCHEMA_VERSION) {
                    throw new IllegalArgumentException("Unsupported social snapshot format or schema version");
                }
                if (version == 1) migrateVersionOne(envelope);
                if (envelope.get("schemaVersion").getAsInt() == 2) migrateVersionTwo(envelope);
                if (envelope.get("schemaVersion").getAsInt() == 3) migrateVersionThree(envelope);
                if (envelope.get("schemaVersion").getAsInt() == 4) migrateVersionFour(envelope);
                if (envelope.get("schemaVersion").getAsInt() == 5) migrateVersionFive(envelope);
                if (envelope.get("schemaVersion").getAsInt() == 6) migrateVersionSix(envelope);
                validateShape(envelope.get("state"), SocialState.class, "state");
                SocialState state = GSON.fromJson(envelope.get("state"), SocialState.class);
                if (state.schemaVersion() != SCHEMA_VERSION)
                    throw new IllegalArgumentException("Envelope/state versions disagree");
                return SocialSimulation.restore(state).state();
            }
        } catch (RuntimeException exception) {
            throw new IOException("Invalid social snapshot '" + path + "': " + exception.getMessage(), exception);
        }
    }

    /** Adds unknown biography and neutral autonomy without inventing age, history or consent. */
    private static void migrateVersionOne(JsonObject envelope) {
        JsonElement stateNode = envelope.get("state");
        if (stateNode == null || !stateNode.isJsonObject()) throw new IllegalArgumentException("Missing legacy state");
        JsonObject state = stateNode.getAsJsonObject();
        StateStore.validateShape(state.get("schemaVersion"), int.class, "state.schemaVersion");
        if (state.get("schemaVersion").getAsInt() != 1)
            throw new IllegalArgumentException("Legacy envelope/state versions disagree");
        if (!state.has("residents") || !state.get("residents").isJsonArray()
                || !state.has("metrics") || !state.get("metrics").isJsonObject())
            throw new IllegalArgumentException("Invalid legacy residents/metrics");
        for (JsonElement element : state.getAsJsonArray("residents")) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Invalid legacy resident");
            JsonObject resident = element.getAsJsonObject();
            if (resident.has("biology") || resident.has("autonomy") || resident.has("lastDecision"))
                throw new IllegalArgumentException("Version 1 cannot contain version 2 resident fields");
            resident.add("biology", GSON.toJsonTree(BiologicalProfile.unspecified()));
            resident.add("autonomy", GSON.toJsonTree(AutonomySystem.Context.neutral()));
            resident.add("lastDecision", GSON.toJsonTree(AutonomySystem.Decision.none()));
        }
        JsonObject metrics = state.getAsJsonObject("metrics");
        if (metrics.has("pressuredTransfers"))
            throw new IllegalArgumentException("Version 1 cannot contain version 2 metrics");
        rejectVersionTwoEvents(state);
        metrics.addProperty("pressuredTransfers", 0);
        state.addProperty("schemaVersion", 2);
        envelope.addProperty("schemaVersion", 2);
    }

    /** Legacy experiments keep their previous clock, ages and population until explicitly enabled. */
    private static void migrateVersionTwo(JsonObject envelope) {
        JsonElement stateNode = envelope.get("state");
        if (stateNode == null || !stateNode.isJsonObject()) throw new IllegalArgumentException("Missing version 2 state");
        JsonObject state = stateNode.getAsJsonObject();
        StateStore.validateShape(state.get("schemaVersion"), int.class, "state.schemaVersion");
        if (state.get("schemaVersion").getAsInt() != 2)
            throw new IllegalArgumentException("Version 2 envelope/state versions disagree");
        if (state.has("lifecycle"))
            throw new IllegalArgumentException("Legacy snapshots cannot contain version 3 lifecycle state");
        state.add("lifecycle", GSON.toJsonTree(LifecycleState.disabled()));
        state.addProperty("schemaVersion", 3);
        envelope.addProperty("schemaVersion", 3);
    }

    /** Preserve existing finite resources and explicit family plans; never backfill ecological flows. */
    private static void migrateVersionThree(JsonObject envelope) {
        JsonElement stateNode = envelope.get("state");
        if (stateNode == null || !stateNode.isJsonObject()) throw new IllegalArgumentException("Missing version 3 state");
        JsonObject state = stateNode.getAsJsonObject();
        StateStore.validateShape(state.get("schemaVersion"), int.class, "state.schemaVersion");
        if (state.get("schemaVersion").getAsInt() != 3)
            throw new IllegalArgumentException("Version 3 envelope/state versions disagree");
        if (state.has("dynamics"))
            throw new IllegalArgumentException("Legacy snapshots cannot contain version 4 settlement dynamics");
        state.add("dynamics", GSON.toJsonTree(SettlementDynamics.disabled()));
        state.addProperty("schemaVersion", 4);
        envelope.addProperty("schemaVersion", 4);
    }

    /** Older snapshots contain no recorded action history; never infer decisions after the fact. */
    private static void migrateVersionFour(JsonObject envelope) {
        JsonElement stateNode = envelope.get("state");
        if (stateNode == null || !stateNode.isJsonObject()) throw new IllegalArgumentException("Missing version 4 state");
        JsonObject state = stateNode.getAsJsonObject();
        StateStore.validateShape(state.get("schemaVersion"), int.class, "state.schemaVersion");
        if (state.get("schemaVersion").getAsInt() != 4)
            throw new IllegalArgumentException("Version 4 envelope/state versions disagree");
        if (!state.has("residents") || !state.get("residents").isJsonArray())
            throw new IllegalArgumentException("Missing legacy residents");
        for (JsonElement element : state.getAsJsonArray("residents")) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Invalid legacy resident");
            JsonObject resident = element.getAsJsonObject();
            if (resident.has("decisionTrace"))
                throw new IllegalArgumentException("Legacy snapshots cannot contain version 5 decision traces");
            resident.add("decisionTrace", GSON.toJsonTree(DecisionTrace.empty()));
        }
        state.addProperty("schemaVersion", 5);
        envelope.addProperty("schemaVersion", 5);
    }

    /** Old global care decisions are retained as history, never converted into invented sightings. */
    private static void migrateVersionFive(JsonObject envelope) {
        JsonElement stateNode = envelope.get("state");
        if (stateNode == null || !stateNode.isJsonObject()) throw new IllegalArgumentException("Missing version 5 state");
        JsonObject state = stateNode.getAsJsonObject();
        StateStore.validateShape(state.get("schemaVersion"), int.class, "state.schemaVersion");
        if (state.get("schemaVersion").getAsInt() != 5)
            throw new IllegalArgumentException("Version 5 envelope/state versions disagree");
        if (!state.has("residents") || !state.get("residents").isJsonArray())
            throw new IllegalArgumentException("Missing version 5 residents");
        for (JsonElement element : state.getAsJsonArray("residents")) {
            if (!element.isJsonObject()) throw new IllegalArgumentException("Invalid version 5 resident");
            JsonObject resident = element.getAsJsonObject();
            if (resident.has("careObservations"))
                throw new IllegalArgumentException("Legacy snapshots cannot contain version 6 care observations");
            resident.add("careObservations", new com.google.gson.JsonArray());
            JsonElement traceNode = resident.get("decisionTrace");
            if (traceNode == null || !traceNode.isJsonObject()
                    || !traceNode.getAsJsonObject().has("entries")
                    || !traceNode.getAsJsonObject().get("entries").isJsonArray())
                throw new IllegalArgumentException("Missing version 5 decision trace");
            for (JsonElement entry : traceNode.getAsJsonObject().getAsJsonArray("entries")) {
                if (!entry.isJsonObject() || !entry.getAsJsonObject().has("context")
                        || !entry.getAsJsonObject().get("context").isJsonObject())
                    throw new IllegalArgumentException("Invalid version 5 decision context");
                JsonObject context = entry.getAsJsonObject().getAsJsonObject("context");
                if (context.has("careEvidence"))
                    throw new IllegalArgumentException("Legacy snapshots cannot contain version 6 care evidence");
                if ("CHECK_DEPENDENT".equals(entry.getAsJsonObject().has("action")
                        ? entry.getAsJsonObject().get("action").getAsString() : "")
                        || "DEPENDENT_OBSERVATION_STALE".equals(entry.getAsJsonObject().has("reason")
                        ? entry.getAsJsonObject().get("reason").getAsString() : ""))
                    throw new IllegalArgumentException("Legacy snapshots cannot contain version 6 care checks");
                context.add("careEvidence", new com.google.gson.JsonArray());
            }
        }
        state.addProperty("schemaVersion", 6);
        envelope.addProperty("schemaVersion", 6);
    }

    /** Older snapshots retain their recorded execution rules; migration never opts them into new foraging. */
    private static void migrateVersionSix(JsonObject envelope) {
        JsonElement stateNode = envelope.get("state");
        if (stateNode == null || !stateNode.isJsonObject()) throw new IllegalArgumentException("Missing version 6 state");
        JsonObject state = stateNode.getAsJsonObject();
        StateStore.validateShape(state.get("schemaVersion"), int.class, "state.schemaVersion");
        if (state.get("schemaVersion").getAsInt() != 6)
            throw new IllegalArgumentException("Version 6 envelope/state versions disagree");
        if (state.has("foragingPolicy"))
            throw new IllegalArgumentException("Legacy snapshots cannot contain version 7 foraging policy");
        state.addProperty("foragingPolicy", SocialState.ForagingPolicy.LEGACY_WANTED_ONLY.name());
        state.addProperty("schemaVersion", 7);
        envelope.addProperty("schemaVersion", 7);
    }

    private static void rejectVersionTwoEvents(JsonElement node) {
        if (node.isJsonArray()) {
            node.getAsJsonArray().forEach(SocialStateStore::rejectVersionTwoEvents);
        } else if (node.isJsonObject()) {
            var object = node.getAsJsonObject();
            if (object.has("kind") && object.get("kind").isJsonPrimitive()
                    && "PRESSURED_TRANSFER".equals(object.get("kind").getAsString()))
                throw new IllegalArgumentException("Version 1 cannot contain pressured transfer events");
            object.entrySet().forEach(entry -> rejectVersionTwoEvents(entry.getValue()));
        }
    }

    // The social records additionally contain integer/enum keyed maps. Legacy shape rules stay intact.
    private static void validateShape(JsonElement value, Type type, String path) {
        if (value == null || value.isJsonNull()) throw new IllegalArgumentException("Missing or null field " + path);
        if (type instanceof ParameterizedType generic) {
            if (generic.getRawType() == List.class) {
                if (!value.isJsonArray()) throw new IllegalArgumentException(path + " must be an array");
                int index = 0;
                for (JsonElement item : value.getAsJsonArray()) {
                    validateShape(item, generic.getActualTypeArguments()[0], path + "[" + index++ + "]");
                }
                return;
            }
            if (generic.getRawType() == Map.class) {
                if (!value.isJsonObject()) throw new IllegalArgumentException(path + " must be a map");
                Type keyType = generic.getActualTypeArguments()[0];
                for (var entry : value.getAsJsonObject().entrySet()) {
                    validateMapKey(entry.getKey(), keyType, path);
                    validateShape(entry.getValue(), generic.getActualTypeArguments()[1], path + "." + entry.getKey());
                }
                return;
            }
        }
        if (type instanceof Class<?> target && target.isRecord()) {
            if (!value.isJsonObject()) throw new IllegalArgumentException(path + " must be an object");
            JsonObject object = value.getAsJsonObject();
            Set<String> expected = new HashSet<>();
            for (RecordComponent component : target.getRecordComponents()) {
                expected.add(component.getName());
                validateShape(object.get(component.getName()), component.getGenericType(), path + "." + component.getName());
            }
            if (!object.keySet().equals(expected)) throw new IllegalArgumentException("Unexpected field in " + path);
            return;
        }
        Type primitive = type == Integer.class ? int.class : type == Long.class ? long.class
                : type == Double.class ? double.class : type == Boolean.class ? boolean.class : type;
        StateStore.validateShape(value, primitive, path);
    }

    private static void validateMapKey(String key, Type type, String path) {
        if (type == Integer.class) {
            try {
                if (!Integer.toString(Integer.parseInt(key)).equals(key)) throw new NumberFormatException();
            } catch (NumberFormatException exception) {
                throw new IllegalArgumentException("Noncanonical integer map key in " + path);
            }
        } else if (type instanceof Class<?> keyClass && keyClass.isEnum()) {
            if (Arrays.stream(keyClass.getEnumConstants()).noneMatch(v -> ((Enum<?>) v).name().equals(key))) {
                throw new IllegalArgumentException("Unknown enum map key in " + path);
            }
        } else {
            throw new IllegalArgumentException("Unsupported map key type in " + path);
        }
    }
}
