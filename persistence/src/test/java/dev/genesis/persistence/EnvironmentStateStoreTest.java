package dev.genesis.persistence;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.environment.EnvironmentSimulation;
import dev.genesis.core.environment.EnvironmentState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class EnvironmentStateStoreTest {
    @TempDir Path directory;
    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test void realCheckpointPreservesClimateAndResidentHistoryInBothConditions() throws IOException {
        for (var condition : EnvironmentState.Condition.values()) {
            var whole = EnvironmentSimulation.create(42, condition);
            whole.advance(400);
            var part = EnvironmentSimulation.create(42, condition);
            part.advance(137);
            Path path = directory.resolve(condition + "/checkpoint.json");
            EnvironmentStateStore.save(path, part.state());
            assertEquals(part.state(), EnvironmentStateStore.load(path));
            var restored = EnvironmentSimulation.restore(EnvironmentStateStore.load(path));
            restored.advance(263);
            assertEquals(whole.state(), restored.state());
        }
    }

    @Test void rejectsCorruptionInsteadOfSilentlyChangingAccounting() throws IOException {
        List<Consumer<JsonObject>> mutations = List.of(
                root -> root.addProperty("schemaVersion", 99),
                root -> root.addProperty("format", "genesis-social-experiment"),
                root -> root.remove("state"),
                root -> root.getAsJsonObject("state").addProperty("tick", "0"),
                root -> root.getAsJsonObject("state").addProperty("extra", true),
                root -> root.getAsJsonObject("state").getAsJsonObject("ledger").addProperty("initialWater", 0),
                root -> root.getAsJsonObject("state").getAsJsonArray("residents").get(0)
                        .getAsJsonObject().addProperty("regionId", 99),
                root -> root.getAsJsonObject("state").getAsJsonArray("residents").get(0)
                        .getAsJsonObject().addProperty("health", 1e300));
        for (var mutation : mutations) {
            Path path = directory.resolve("bad.json");
            EnvironmentStateStore.save(path, EnvironmentSimulation.create(1, EnvironmentState.Condition.NORMAL).state());
            var root = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
            mutation.accept(root);
            String invalid = root.toString();
            Files.writeString(path, invalid);
            assertThrows(IOException.class, () -> EnvironmentStateStore.load(path));
            assertEquals(invalid, Files.readString(path));
        }
    }

    @Test void rejectsAmbiguousUtf8DuplicateKeysDepthAndSizeBeforeReturningState() throws IOException {
        Path path = directory.resolve("bad.json");
        for (String text : List.of("null", "{}", "{", "{\"format\":\"a\",\"format\":\"b\"}",
                "[".repeat(70) + "0" + "]".repeat(70), " ".repeat(EnvironmentStateStore.MAX_BYTES + 1))) {
            Files.writeString(path, text);
            assertThrows(IOException.class, () -> EnvironmentStateStore.load(path));
        }
        Files.write(path, new byte[] { '{', '"', (byte) 0xc3, (byte) 0x28, '"', ':', '1', '}' });
        assertThrows(IOException.class, () -> EnvironmentStateStore.load(path));
        EnvironmentStateStore.save(path, EnvironmentSimulation.create(1, EnvironmentState.Condition.DRY).state());
        String original = Files.readString(path);
        Files.writeString(path, original + "{}");
        assertThrows(IOException.class, () -> EnvironmentStateStore.load(path));
    }

    @Test void invalidSaveDoesNotOverwriteExistingFile() throws IOException {
        Path path = directory.resolve("preserved.txt");
        Files.writeString(path, "existing data");
        assertThrows(IOException.class, () -> EnvironmentStateStore.save(path, null));
        assertEquals("existing data", Files.readString(path));
        assertThrows(IOException.class, () -> EnvironmentStateStore.save(directory,
                EnvironmentSimulation.create(1, EnvironmentState.Condition.NORMAL).state()));
        assertThrows(IOException.class, () -> EnvironmentStateStore.load(null));
    }
}
