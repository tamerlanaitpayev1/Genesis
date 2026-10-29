package dev.genesis.persistence;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import dev.genesis.core.environment.EnvironmentSimulation;
import dev.genesis.core.environment.EnvironmentState;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Set;

/** Versioned regional laboratory snapshot, independent of social and Minecraft saves. */
public final class EnvironmentStateStore {
    public static final int MAX_BYTES = 1024 * 1024;
    private static final String FORMAT = "genesis-environment-laboratory";
    private static final Gson GSON = new GsonBuilder().serializeNulls().disableJdkUnsafe()
            .setPrettyPrinting().create();

    private EnvironmentStateStore() { }

    public static void save(Path path, EnvironmentState state) throws IOException {
        if (path == null || state == null) throw new IOException("Snapshot path and state are required");
        final byte[] encoded;
        try {
            EnvironmentSimulation.restore(state);
            JsonObject root = new JsonObject();
            root.addProperty("format", FORMAT);
            root.addProperty("schemaVersion", 1);
            root.add("state", GSON.toJsonTree(state));
            encoded = (GSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
            if (encoded.length > MAX_BYTES) throw new IllegalArgumentException("Snapshot exceeds 1 MiB");
        } catch (RuntimeException exception) {
            throw new IOException("Invalid environment snapshot", exception);
        }
        Path destination = path.toAbsolutePath().normalize();
        Path parent = destination.getParent();
        if (parent == null || Files.isDirectory(destination)) throw new IOException("A snapshot file is required");
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, ".genesis-environment-", ".tmp");
        try {
            Files.write(temporary, encoded);
            AtomicStateFiles.replace(temporary, destination);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    public static EnvironmentState load(Path path) throws IOException {
        if (path == null) throw new IOException("Snapshot path is required");
        try {
            byte[] bytes;
            try (var input = Files.newInputStream(path)) { bytes = input.readNBytes(MAX_BYTES + 1); }
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Snapshot exceeds 1 MiB");
            try (var reader = new JsonReader(new InputStreamReader(new ByteArrayInputStream(bytes),
                    StandardCharsets.UTF_8.newDecoder()))) {
                reader.setLenient(false);
                var parsed = StateStore.readUnique(reader, 0);
                if (!parsed.isJsonObject() || reader.peek() != JsonToken.END_DOCUMENT)
                    throw new IllegalArgumentException("Expected one snapshot object");
                var root = parsed.getAsJsonObject();
                if (!root.keySet().equals(Set.of("format", "schemaVersion", "state")))
                    throw new IllegalArgumentException("Unexpected/missing snapshot fields");
                StateStore.validateShape(root.get("format"), String.class, "format");
                StateStore.validateShape(root.get("schemaVersion"), int.class, "schemaVersion");
                if (!FORMAT.equals(root.get("format").getAsString()) || root.get("schemaVersion").getAsInt() != 1)
                    throw new IllegalArgumentException("Unsupported environment format/version");
                StateStore.validateShape(root.get("state"), EnvironmentState.class, "state");
                return EnvironmentSimulation.restore(GSON.fromJson(root.get("state"), EnvironmentState.class)).state();
            }
        } catch (RuntimeException exception) {
            throw new IOException("Invalid environment snapshot: " + exception.getMessage(), exception);
        }
    }
}
