package dev.genesis.persistence;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.persistence.WorldTransactionStore.Change;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorldTransactionStoreTest {
    @TempDir Path directory;

    @AfterEach
    void removeTemporaryFiles() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void journalIsReadableBeforeFirstWorldWriteAndContainsAuthoritativeAfterState() throws IOException {
        Path file = directory.resolve("world.json");
        WorldTransactionStore store = WorldTransactionStore.create(file, state(0, 0));
        FakeWorld world = new FakeWorld(Map.of("tree", "log")) {
            @Override public void write(String key, String value) throws IOException {
                WorldTransactionStore persisted = WorldTransactionStore.open(file);
                assertEquals(state(1, 1), persisted.state());
                assertEquals("air", persisted.pending().getFirst().after());
                throw new IOException("Crash before applying the first write");
            }
        };
        assertThrows(IOException.class,
                () -> store.transact(state(1, 1), List.of(new Change("tree", "log", "air")), world));
        assertEquals("log", world.read("tree"));
        assertEquals(state(1, 1), store.state());
        assertEquals(store.state(), WorldTransactionStore.open(file).state());
    }

    @Test
    void harvestDepositBuildRecoverFromEveryMixtureOfSavedWorldValuesWithoutDuplication() throws IOException {
        Path file = directory.resolve("world.json");
        WorldTransactionStore store = WorldTransactionStore.create(file, state(0, 0));
        FakeWorld world = new FakeWorld(Map.of("tree", "log", "chest", "0", "wall", "air"));
        store.transact(state(1, 1), List.of(new Change("tree", "log", "air")), world);
        store.transact(state(2, 0), List.of(new Change("chest", "0", "1")), world);
        store.transact(state(3, 0), List.of(new Change("chest", "1", "0"),
                new Change("wall", "air", "log")), world);
        assertEquals(3, store.pending().size());
        assertEquals(List.of("0", "1"), store.pending().get(1).allowedValues());

        // Chunk/container saves may persist different prefixes independently. Every legal mixture
        // must converge to exactly one log in the shelter and none in the tree, chest or carrier.
        for (String tree : List.of("log", "air")) {
            for (String chest : List.of("0", "1")) {
                for (String wall : List.of("air", "log")) {
                    FakeWorld restartedWorld = new FakeWorld(Map.of("tree", tree, "chest", chest, "wall", wall));
                    WorldTransactionStore reopened = WorldTransactionStore.open(file);
                    reopened.recover(restartedWorld);
                    assertEquals(Map.of("tree", "air", "chest", "0", "wall", "log"), restartedWorld.values);
                    assertEquals(state(3, 0), reopened.state());
                    int writes = restartedWorld.writes;
                    reopened.recover(restartedWorld);
                    assertEquals(writes, restartedWorld.writes, "Replaying a completed journal must be a no-op");
                }
            }
        }
    }

    @Test
    void partiallyAppliedMultiBlockTransactionCanBeRepeatedlyInterrupted() throws IOException {
        Path file = directory.resolve("world.json");
        WorldTransactionStore store = WorldTransactionStore.create(file, state(0, 0));
        FakeWorld world = new FakeWorld(Map.of("chest", "2", "wall1", "air", "wall2", "air"));
        world.failAfterWrites = 1;
        List<Change> changes = List.of(new Change("chest", "2", "0"),
                new Change("wall1", "air", "log"), new Change("wall2", "air", "log"));
        assertThrows(IOException.class, () -> store.transact(state(1, 0), changes, world));
        assertEquals("0", world.read("chest"));
        assertEquals("air", world.read("wall1"));
        world.failAfterWrites = 2;
        assertThrows(IOException.class, () -> WorldTransactionStore.open(file).recover(world));
        assertEquals("log", world.read("wall1"));
        assertEquals("air", world.read("wall2"));
        world.failAfterWrites = Integer.MAX_VALUE;
        WorldTransactionStore.open(file).recover(world);
        assertEquals(Map.of("chest", "0", "wall1", "log", "wall2", "log"), world.values);
    }

    @Test
    void unexpectedInventoryCausesConflictBeforeAnyOtherWorldWrites() throws IOException {
        Path file = directory.resolve("world.json");
        WorldTransactionStore store = WorldTransactionStore.create(file, state(0, 0));
        FakeWorld world = new FakeWorld(Map.of("wall", "air", "chest", "1"));
        store.transact(state(1, 0), List.of(new Change("wall", "air", "log"),
                new Change("chest", "1", "0")), world);
        FakeWorld restarted = new FakeWorld(Map.of("wall", "air", "chest", "player diamonds"));
        String bytes = Files.readString(file);
        IOException conflict = assertThrows(IOException.class, () -> WorldTransactionStore.open(file).recover(restarted));
        assertTrue(conflict.getMessage().contains("chest"));
        assertEquals(0, restarted.writes);
        assertEquals("player diamonds", restarted.read("chest"));
        assertEquals(bytes, Files.readString(file));
    }

    @Test
    void failedFlushRetainsJournalAndSuccessfulFlushPrecedesItsRemoval() throws IOException {
        Path file = directory.resolve("world.json");
        WorldTransactionStore store = WorldTransactionStore.create(file, state(0, 0));
        FakeWorld world = new FakeWorld(Map.of("tree", "log")) {
            @Override public void flush() throws IOException {
                assertFalse(WorldTransactionStore.open(file).pending().isEmpty());
                super.flush();
            }
        };
        store.transact(state(1, 1), List.of(new Change("tree", "log", "air")), world);
        world.failFlush = true;
        assertThrows(IOException.class, () -> store.checkpoint(world));
        assertEquals(1, store.pending().size());
        assertEquals(1, WorldTransactionStore.open(file).pending().size());
        world.failFlush = false;
        store.checkpoint(world);
        assertEquals(Map.of("tree", "air"), world.saved);
        assertTrue(store.pending().isEmpty());
        assertTrue(WorldTransactionStore.open(file).pending().isEmpty());
        assertEquals(state(1, 1), WorldTransactionStore.open(file).state());
    }

    @Test
    void unrelatedStateUpdatesAndDefensiveCopiesDoNotDiscardPendingWrites() throws IOException {
        Path file = directory.resolve("world.json");
        JsonObject initial = state(0, 0);
        WorldTransactionStore store = WorldTransactionStore.create(file, initial);
        initial.addProperty("carried", 900);
        assertEquals(0, store.state().get("carried").getAsInt());
        FakeWorld world = new FakeWorld(Map.of("tree", "log"));
        store.transact(state(1, 1), List.of(new Change("tree", "log", "air")), world);
        JsonObject updated = store.state();
        updated.addProperty("task", "walking");
        store.updateState(updated);
        updated.addProperty("carried", 900);
        store.state().addProperty("carried", 901);
        WorldTransactionStore reopened = WorldTransactionStore.open(file);
        assertEquals(1, reopened.state().get("carried").getAsInt());
        assertEquals("walking", reopened.state().get("task").getAsString());
        assertEquals(1, reopened.pending().size());
        assertThrows(UnsupportedOperationException.class, () -> store.pending().clear());
        assertThrows(UnsupportedOperationException.class, () -> store.pending().getFirst().allowedValues().clear());
    }

    @Test
    void subsequentBeforeMustMatchPendingAfterAndConflictsDoNotChangeJournal() throws IOException {
        Path file = directory.resolve("world.json");
        WorldTransactionStore store = WorldTransactionStore.create(file, state(0, 0));
        FakeWorld world = new FakeWorld(Map.of("chest", "0"));
        store.transact(state(1, 0), List.of(new Change("chest", "0", "1")), world);
        String bytes = Files.readString(file);
        assertThrows(IOException.class, () -> store.transact(state(2, 0),
                List.of(new Change("chest", "0", "2")), world));
        assertEquals(bytes, Files.readString(file));
        assertEquals(state(1, 0), store.state());
        assertEquals("1", world.read("chest"));
    }

    @Test
    void newWorldKeyMustMatchBeforeAndOutsideChangeCannotBeHiddenByTransact() throws IOException {
        Path file = directory.resolve("world.json");
        WorldTransactionStore store = WorldTransactionStore.create(file, state(0, 0));
        FakeWorld world = new FakeWorld(Map.of("tree", "stone", "chest", "0"));
        String initial = Files.readString(file);
        assertThrows(IOException.class, () -> store.transact(state(1, 1),
                List.of(new Change("tree", "log", "air")), world));
        assertEquals(initial, Files.readString(file));
        store.transact(state(1, 0), List.of(new Change("chest", "0", "1")), world);
        world.values.put("chest", "outside");
        String prior = Files.readString(file);
        assertThrows(IOException.class, () -> store.transact(state(2, 0),
                List.of(new Change("tree", "stone", "air")), world));
        assertEquals(prior, Files.readString(file));
        assertEquals("stone", world.read("tree"));
    }

    @Test
    void contiguousChangesWithinOneTransactionPreserveAllIntermediateValues() throws IOException {
        WorldTransactionStore store = WorldTransactionStore.create(directory.resolve("world.json"), state(0, 0));
        FakeWorld world = new FakeWorld(Map.of("chest", "0"));
        store.transact(state(1, 0), List.of(new Change("chest", "0", "1"),
                new Change("chest", "1", "2"), new Change("chest", "2", "0")), world);
        assertEquals(List.of("0", "1", "2"), store.pending().getFirst().allowedValues());
        assertEquals("0", store.pending().getFirst().before());
        assertEquals("0", store.pending().getFirst().after());
        assertEquals(0, world.writes);
    }

    @Test
    void malformedNullAndAmbiguousJournalsAreRejectedWithoutResetting() throws IOException {
        Path file = directory.resolve("world.json");
        for (String content : List.of("", "{", "null", "[]", "{}", "{unquoted:1}",
                "{\"schemaVersion\":1,\"state\":null,\"pending\":[]}",
                "{\"schemaVersion\":\"1\",\"state\":{},\"pending\":[]}",
                "{\"schemaVersion\":1.5,\"state\":{},\"pending\":[]}",
                "{\"schemaVersion\":2,\"state\":{},\"pending\":[]}",
                "{\"schemaVersion\":1,\"state\":{},\"pending\":null}",
                "{\"schemaVersion\":1,\"state\":{},\"state\":{},\"pending\":[]}",
                "{\"schemaVersion\":1,\"state\":{\"x\":1,\"x\":2},\"pending\":[]}",
                "{\"schemaVersion\":1,\"state\":{},\"pending\":[]} {}",
                "{/*comment*/\"schemaVersion\":1,\"state\":{},\"pending\":[]}")) {
            Files.writeString(file, content);
            assertThrows(IOException.class, () -> WorldTransactionStore.open(file), content);
            assertThrows(IOException.class, () -> WorldTransactionStore.create(file, state(0, 0)), content);
            assertEquals(content, Files.readString(file));
        }
    }

    @Test
    void malformedPendingEntriesAreRejected() throws IOException {
        Path file = directory.resolve("world.json");
        String template = "{\"schemaVersion\":1,\"state\":{},\"pending\":[%s]}";
        String valid = "{\"key\":\"tree\",\"before\":\"log\",\"allowedValues\":[\"log\",\"air\"],\"after\":\"air\"}";
        for (String entry : List.of("null", "{}", valid + "," + valid,
                valid.replace("\"tree\"", "\"\""),
                valid.replace("\"after\":\"air\"", "\"after\":null"),
                valid.replace("[\"log\",\"air\"]", "[\"log\"]"),
                valid.replace("[\"log\",\"air\"]", "[\"air\",\"log\"]"),
                valid.replace("[\"log\",\"air\"]", "[\"log\",\"air\",\"air\"]"),
                valid.replace("[\"log\",\"air\"]", "[\"log\",null,\"air\"]"))) {
            Files.writeString(file, template.formatted(entry));
            assertThrows(IOException.class, () -> WorldTransactionStore.open(file), entry);
        }
    }

    @Test
    void missingJournalAndNullStateFailClosed() throws IOException {
        Path file = directory.resolve("world.json");
        assertThrows(IOException.class, () -> WorldTransactionStore.open(file));
        assertFalse(Files.exists(file));
        assertThrows(IOException.class, () -> WorldTransactionStore.create(file, null));
        WorldTransactionStore store = WorldTransactionStore.create(file, state(0, 0));
        String original = Files.readString(file);
        assertThrows(IOException.class, () -> store.updateState(null));
        assertEquals(original, Files.readString(file));
        try (var children = Files.list(directory)) {
            assertEquals(List.of(file), children.toList());
        }
    }

    @Test
    void utf8KeysAndValuesRoundTripExactly() throws IOException {
        Path file = directory.resolve("world.json");
        JsonObject initial = JsonParser.parseString("{\"name\":\"Поселение 🌳\"}").getAsJsonObject();
        WorldTransactionStore store = WorldTransactionStore.create(file, initial);
        FakeWorld world = new FakeWorld(Map.of("дерево", "берёза"));
        store.transact(initial, List.of(new Change("дерево", "берёза", "воздух")), world);
        WorldTransactionStore reopened = WorldTransactionStore.open(file);
        assertEquals(initial, reopened.state());
        assertEquals("дерево", reopened.pending().getFirst().key());
        assertEquals("воздух", reopened.pending().getFirst().after());
    }

    @Test
    void transientWindowsReplacementLockIsRetriedWithoutDiscardingEitherFile() throws IOException {
        Path source = directory.resolve("prepared.tmp");
        Path target = directory.resolve("world.json");
        Files.writeString(source, "after");
        Files.writeString(target, "before");
        int[] attempts = {0};
        WorldTransactionStore.replaceAtomically(source, target, (from, to) -> {
            assertEquals("after", Files.readString(from));
            assertEquals("before", Files.readString(to));
            if (++attempts[0] < 3) throw new AccessDeniedException(to.toString());
            Files.move(from, to, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        });
        assertEquals(3, attempts[0]);
        assertEquals("after", Files.readString(target));
    }

    @Test
    void persistentLockAndUnsupportedAtomicMoveFailClosed() {
        Path source = directory.resolve("prepared.tmp");
        Path target = directory.resolve("world.json");
        int[] attempts = {0};
        assertThrows(AccessDeniedException.class, () -> WorldTransactionStore.replaceAtomically(source, target,
                (from, to) -> { attempts[0]++; throw new AccessDeniedException(to.toString()); }));
        assertEquals(4, attempts[0]);
        attempts[0] = 0;
        assertThrows(AtomicMoveNotSupportedException.class,
                () -> WorldTransactionStore.replaceAtomically(source, target, (from, to) -> {
                    attempts[0]++;
                    throw new AtomicMoveNotSupportedException(from.toString(), to.toString(), "unsupported");
                }));
        assertEquals(1, attempts[0]);
    }

    private static JsonObject state(int step, int carried) {
        JsonObject state = new JsonObject();
        state.addProperty("step", step);
        state.addProperty("carried", carried);
        return state;
    }

    private static class FakeWorld implements WorldTransactionStore.WorldAccess {
        final Map<String, String> values;
        Map<String, String> saved;
        int writes;
        int failAfterWrites = Integer.MAX_VALUE;
        boolean failFlush;

        FakeWorld(Map<String, String> values) {
            this.values = new LinkedHashMap<>(values);
            this.saved = Map.copyOf(values);
        }

        @Override public String read(String key) {
            return values.get(key);
        }

        @Override public void write(String key, String value) throws IOException {
            if (writes >= failAfterWrites) {
                throw new IOException("Interrupted world write");
            }
            values.put(key, value);
            writes++;
        }

        @Override public void flush() throws IOException {
            if (failFlush) {
                throw new IOException("Interrupted world save");
            }
            saved = Map.copyOf(values);
        }
    }
}
