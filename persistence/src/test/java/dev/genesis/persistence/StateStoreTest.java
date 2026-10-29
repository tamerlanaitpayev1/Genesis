package dev.genesis.persistence;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.Simulation;
import dev.genesis.core.WorldState;
import dev.genesis.core.WorldState.AgentState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class StateStoreTest {
    @TempDir Path directory;

    @AfterEach
    void removeTemporaryFiles() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void resumedSimulationExactlyMatchesContinuousRunIncludingHistoryAndAccounting() throws IOException {
        Simulation continuous = Simulation.create(42, 10);
        continuous.advance(3600);

        Simulation split = Simulation.create(42, 10);
        split.advance(137);
        Path file = directory.resolve("nested/checkpoint.json");
        StateStore.save(file, split.state());
        assertEquals(split.state(), StateStore.load(file));

        Simulation resumed = Simulation.restore(StateStore.load(file));
        resumed.advance(3463);
        assertEquals(continuous.state(), resumed.state());
    }

    @Test
    void utf8NamesRoundTripWithoutEscapingOrDataLoss() throws IOException {
        WorldState original = Simulation.create(19, 10).state();
        List<AgentState> agents = new ArrayList<>(original.agents());
        AgentState first = agents.getFirst();
        agents.set(0, new AgentState(first.id(), "Тамерлан — Алия 🌿", first.position(), first.hunger(),
                first.thirst(), first.fatigue(), first.health(), first.task(), first.targetId(),
                first.taskProgress(), first.stalledTicks(), first.carrying(), first.decisions(), first.lastDecision()));
        WorldState renamed = copy(original, original.tick(), agents);
        Path file = directory.resolve("поселение.json");
        StateStore.save(file, renamed);
        assertTrue(Files.readString(file, StandardCharsets.UTF_8).contains("Тамерлан — Алия 🌿"));
        assertEquals(renamed, StateStore.load(file));
    }

    @Test
    void malformedAndTruncatedJsonAreRejectedWithoutChangingTheFile() throws IOException {
        for (String content : List.of("", "{", "{\"schemaVersion\":1,\"state\":", "null", "[]",
                "{unquoted:1}", "{/*comment*/\"schemaVersion\":1,\"state\":null}")) {
            Path file = directory.resolve("broken.json");
            Files.writeString(file, content, StandardCharsets.UTF_8);
            assertThrows(IOException.class, () -> StateStore.load(file), content);
            assertEquals(content, Files.readString(file, StandardCharsets.UTF_8));
        }
    }

    @Test
    void unsupportedOuterAndWorldSchemasAreRejected() throws IOException {
        assertInvalid(root -> root.addProperty("schemaVersion", 999));
        assertInvalid(root -> root.getAsJsonObject("state").addProperty("schemaVersion", 999));
    }

    @Test
    void duplicateAgentIdentifiersAreRejected() throws IOException {
        assertInvalid(root -> {
            var agents = root.getAsJsonObject("state").getAsJsonArray("agents");
            agents.get(1).getAsJsonObject().addProperty("id", agents.get(0).getAsJsonObject().get("id").getAsString());
        });
    }

    @Test
    void nullRequiredObjectsAndMissingFieldsAreControlledLoadFailures() throws IOException {
        assertInvalid(root -> root.add("state", JsonNull.INSTANCE));
        assertInvalid(root -> root.getAsJsonObject("state").remove("tick"));
        assertInvalid(root -> root.getAsJsonObject("state").addProperty("extra", true));
        assertInvalid(root -> root.getAsJsonObject("state").getAsJsonArray("agents")
                .get(0).getAsJsonObject().add("position", JsonNull.INSTANCE));
    }

    @Test
    void numericCoercionAndUnknownEnumsAreRejected() throws IOException {
        assertInvalid(root -> root.getAsJsonObject("state").addProperty("tick", "0"));
        assertInvalid(root -> root.getAsJsonObject("state").addProperty("tick", 0.5));
        assertInvalid(root -> root.getAsJsonObject("state").addProperty("width", 2147483648L));
        assertInvalid(root -> root.getAsJsonObject("state").getAsJsonArray("agents")
                .get(0).getAsJsonObject().addProperty("task", "UNKNOWN"));
    }

    @Test
    void duplicateJsonMembersAndTrailingDocumentsAreRejected() throws IOException {
        Path file = freshFile();
        String valid = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(file, valid.replaceFirst("\\{", "{\"schemaVersion\":1,"), StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> StateStore.load(file));
        Files.writeString(file, valid + " {}", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> StateStore.load(file));
    }

    @Test
    void invalidSaveLeavesThePreviousSnapshotIntact() throws IOException {
        Path file = freshFile();
        String original = Files.readString(file, StandardCharsets.UTF_8);
        WorldState state = StateStore.load(file);
        assertThrows(IOException.class, () -> StateStore.save(file, copy(state, -1, state.agents())));
        assertEquals(original, Files.readString(file, StandardCharsets.UTF_8));
        try (var files = Files.list(directory)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    private void assertInvalid(Consumer<JsonObject> mutation) throws IOException {
        Path file = freshFile();
        JsonObject json = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        mutation.accept(json);
        Files.writeString(file, json.toString(), StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> StateStore.load(file));
    }

    private Path freshFile() throws IOException {
        Path file = directory.resolve("world.json");
        StateStore.save(file, Simulation.create(42, 10).state());
        return file;
    }

    private static WorldState copy(WorldState state, long tick, List<AgentState> agents) {
        return new WorldState(state.schemaVersion(), state.seed(), tick, state.nextEventId(), state.width(),
                state.height(), state.blockedCells(), agents, state.settlement(), state.resourceNodes(),
                state.ledger(), state.history());
    }
}
