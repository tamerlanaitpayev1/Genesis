package dev.genesis.persistence;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class SocialStateStoreTest {
    @TempDir Path directory;

    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void realCheckpointPreservesFutureExactlyInAllExperimentalConditions() throws IOException {
        for (var condition : SocialState.Condition.values()) {
            for (boolean memory : List.of(true, false)) {
                SocialSimulation whole = SocialSimulation.create(81, 10, condition, memory);
                whole.advance(480);
                SocialSimulation part = SocialSimulation.create(81, 10, condition, memory);
                part.advance(137);
                Path snapshot = directory.resolve("nested/" + condition + "-" + memory + ".json");
                SocialStateStore.save(snapshot, part.state());
                assertEquals(part.state(), SocialStateStore.load(snapshot));
                SocialSimulation resumed = SocialSimulation.restore(SocialStateStore.load(snapshot));
                resumed.advance(343);
                assertEquals(whole.state(), resumed.state());
            }
        }
    }

    @Test
    void exactFieldsTypesVersionsAndConservationAreRequired() throws IOException {
        assertInvalid(root -> root.addProperty("format", "genesis"));
        assertInvalid(root -> root.addProperty("schemaVersion", 99));
        assertInvalid(root -> root.addProperty("schemaVersion", "1"));
        assertInvalid(root -> root.addProperty("extra", 3));
        assertInvalid(root -> root.remove("state"));
        assertInvalid(root -> root.add("state", JsonNull.INSTANCE));
        assertInvalid(root -> state(root).remove("tick"));
        assertInvalid(root -> state(root).addProperty("extra", true));
        assertInvalid(root -> state(root).addProperty("schemaVersion", 99));
        assertInvalid(root -> state(root).addProperty("condition", "UNKNOWN"));
        assertInvalid(root -> state(root).addProperty("memoryEnabled", "true"));
        assertInvalid(root -> state(root).addProperty("tick", "0"));
        assertInvalid(root -> state(root).addProperty("tick", 0.5));
        assertInvalid(root -> state(root).getAsJsonObject("ledger").addProperty("initialFood", 1));
        assertInvalid(root -> resident(root).addProperty("health", 1e300));
        assertInvalid(root -> resident(root).addProperty("health", "NaN"));
        assertInvalid(root -> resident(root).getAsJsonObject("position").addProperty("x", 2147483648L));
        assertInvalid(root -> resident(root).addProperty("id", 1));
        assertInvalid(root -> resident(root).getAsJsonObject("memory").addProperty("ownerId", 1));
    }

    @Test
    void duplicateMembersMalformedUtf8TruncationTrailingValuesAndDepthAreRejected() throws IOException {
        Path valid = directory.resolve("original.json");
        SocialStateStore.save(valid, SocialSimulation.create(1, 10).state());
        String original = Files.readString(valid);
        String duplicateVersion = original.replaceFirst("\"schemaVersion\"\\s*:\\s*" + SocialState.SCHEMA_VERSION,
                "\"schemaVersion\":" + SocialState.SCHEMA_VERSION + ",\"schemaVersion\":" + SocialState.SCHEMA_VERSION);
        String duplicateTick = original.replaceFirst("\"tick\"\\s*:\\s*0", "\"tick\":0,\"tick\":0");
        assertNotEquals(original, duplicateVersion, "The corruption fixture must actually duplicate the version field");
        assertNotEquals(original, duplicateTick, "The corruption fixture must actually duplicate the tick field");
        for (String text : List.of("", "{", "null", "[]", original + "{}", original.substring(0, original.length() / 2),
                duplicateVersion, duplicateTick,
                "{\"x\":" + "[".repeat(66) + "0" + "]".repeat(66) + "}",
                "{unquoted:1}", "{/*comment*/\"format\":\"genesis-social-experiment\"}")) {
            Path path = directory.resolve("broken.json");
            Files.writeString(path, text);
            assertThrows(IOException.class, () -> SocialStateStore.load(path), text.substring(0, Math.min(80, text.length())));
            assertEquals(text, Files.readString(path));
        }
        Path invalidUtf8 = directory.resolve("bad-utf8.json");
        Files.write(invalidUtf8, new byte[]{'{', '"', (byte) 0xc3, (byte) 0x28, '"', ':', '0', '}'});
        assertThrows(IOException.class, () -> SocialStateStore.load(invalidUtf8));
    }

    @Test
    void canonicalMapKeysAndFiniteNestedValuesAreRequired() throws IOException {
        JsonObject relation = JsonParser.parseString("{\"trust\":0.5,\"gratitude\":0.0,\"updatedAt\":0}").getAsJsonObject();
        assertInvalid(root -> resident(root).getAsJsonObject("relationships").getAsJsonObject("relationships").add("01", relation));
        assertInvalid(root -> resident(root).getAsJsonObject("relationships").getAsJsonObject("relationships").add("2147483648", relation));
        assertInvalid(root -> resident(root).getAsJsonObject("beliefs").getAsJsonObject("beliefs").add("UNKNOWN",
                JsonParser.parseString("{\"positiveEvidence\":1,\"negativeEvidence\":1,\"updatedAt\":0}")));
        assertInvalid(root -> resident(root).getAsJsonObject("relationships").getAsJsonObject("relationships").add("1",
                JsonParser.parseString("{\"trust\":1e9999,\"gratitude\":0,\"updatedAt\":0}")));
    }

    @Test
    void localReferencesAndFutureClaimsAreRejected() throws IOException {
        assertInvalid(root -> resident(root).getAsJsonObject("relationships").getAsJsonObject("relationships").add("31",
                JsonParser.parseString("{\"trust\":0.5,\"gratitude\":0,\"updatedAt\":0}")));
        assertInvalid(root -> resident(root).getAsJsonObject("relationships").getAsJsonObject("relationships").add("1",
                JsonParser.parseString("{\"trust\":0.5,\"gratitude\":0,\"updatedAt\":100000}")));
        assertInvalid(root -> resident(root).getAsJsonArray("knownPatches").add(JsonParser.parseString(
                "{\"patchId\":31,\"resource\":\"FOOD\",\"position\":{\"x\":0,\"z\":0},\"lastAmount\":1,\"observedAt\":0}")));
        assertInvalid(root -> resident(root).getAsJsonObject("reflection").addProperty("lastSequence", 999999));
    }

    @Test
    void oversizedSnapshotsAndWrongLaboratoryFormatCannotLoad() throws IOException {
        Path path = directory.resolve("large.json");
        Files.writeString(path, " ".repeat(SocialStateStore.MAX_BYTES + 1), StandardCharsets.UTF_8);
        IOException oversized = assertThrows(IOException.class, () -> SocialStateStore.load(path));
        assertTrue(oversized.getMessage().contains("4 MiB"));
        StateStore.save(path, dev.genesis.core.Simulation.create(1, 10).state());
        assertThrows(IOException.class, () -> SocialStateStore.load(path));
        assertThrows(IOException.class, () -> SocialStateStore.load(null));
        assertThrows(IOException.class, () -> SocialStateStore.save(null, SocialSimulation.create(1, 10).state()));
        assertThrows(IOException.class, () -> SocialStateStore.save(path, null));
    }

    @Test
    void genuineVersionOneFixturesMigrateWithoutInventingAgeOrChangingExistingBehavior() throws Exception {
        Path old = copyFixture("checkpoint.json");
        String untouched = Files.readString(old);
        var migrated = SocialStateStore.load(old);
        assertEquals(SocialState.SCHEMA_VERSION, migrated.schemaVersion());
        assertEquals(SocialState.ForagingPolicy.LEGACY_WANTED_ONLY, migrated.foragingPolicy());
        assertTrue(migrated.residents().stream().allMatch(v -> v.decisionTrace().entries().isEmpty()));
        assertEquals(dev.genesis.core.biology.LifecycleState.disabled(), migrated.lifecycle());
        assertEquals(dev.genesis.core.social.SettlementDynamics.disabled(), migrated.dynamics());
        assertTrue(migrated.residents().stream().allMatch(v -> v.biology().ageMonths() == -1 && !v.biology().isAdult()));
        assertTrue(migrated.residents().stream().allMatch(v -> v.lastDecision().choice()
                == dev.genesis.core.social.power.AutonomySystem.Choice.NONE));
        var resumed = SocialSimulation.restore(migrated);
        resumed.advance(1);
        Path updated = directory.resolve("updated.json");
        SocialStateStore.save(updated, resumed.state());
        assertEquals(resumed.state(), SocialStateStore.load(updated));
        JsonObject generated = JsonParser.parseString(Files.readString(updated)).getAsJsonObject();
        generated.addProperty("schemaVersion", 1);
        state(generated).addProperty("schemaVersion", 1);
        state(generated).remove("lifecycle");
        state(generated).remove("dynamics");
        state(generated).remove("foragingPolicy");
        state(generated).getAsJsonObject("metrics").remove("pressuredTransfers");
        for (var element : state(generated).getAsJsonArray("residents")) {
            var person = element.getAsJsonObject();
            person.remove("biology"); person.remove("autonomy"); person.remove("lastDecision");
            person.remove("decisionTrace");
            person.remove("careObservations");
        }
        JsonObject expected = JsonParser.parseString(Files.readString(copyFixture("after-one-step.json"))).getAsJsonObject();
        assertEquals(expected, generated);
        assertEquals(untouched, Files.readString(old));
    }

    @Test
    void versionTwoBiographyAndDecisionReferencesAreStrict() throws IOException {
        assertInvalid(root -> resident(root).remove("biology"));
        assertInvalid(root -> resident(root).getAsJsonObject("biology").addProperty("ageMonths", -2));
        assertInvalid(root -> resident(root).getAsJsonObject("biology").addProperty("sexualOrientation", "UNKNOWN_ENUM"));
        assertInvalid(root -> resident(root).getAsJsonObject("autonomy").addProperty("sourceId", 31));
        assertInvalid(root -> resident(root).getAsJsonObject("autonomy").addProperty("sourceId", 0));
        assertInvalid(root -> resident(root).getAsJsonObject("lastDecision").addProperty("choice", "UNKNOWN_ENUM"));
        assertInvalid(root -> root.addProperty("schemaVersion", 1)); // New fields cannot masquerade as legacy.
    }

    @Test
    void corruptedLegacySnapshotsAreRejectedAndNeverRewritten() throws Exception {
        Path old = copyFixture("checkpoint.json");
        var root = JsonParser.parseString(Files.readString(old)).getAsJsonObject();
        resident(root).add("biology", JsonNull.INSTANCE);
        String invalid = root.toString();
        Files.writeString(old, invalid);
        assertThrows(IOException.class, () -> SocialStateStore.load(old));
        assertEquals(invalid, Files.readString(old));
    }

    private Path copyFixture(String name) throws IOException {
        Path copy = directory.resolve(name);
        try (var resource = getClass().getResourceAsStream("/social-v1/" + name)) {
            assertNotNull(resource);
            Files.copy(resource, copy);
        }
        return copy;
    }

    private void assertInvalid(Consumer<JsonObject> mutation) throws IOException {
        Path path = directory.resolve("mutated.json");
        SocialStateStore.save(path, SocialSimulation.create(1, 10).state());
        JsonObject root = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        mutation.accept(root);
        String malformed = root.toString();
        Files.writeString(path, malformed);
        assertThrows(IOException.class, () -> SocialStateStore.load(path), malformed);
        assertEquals(malformed, Files.readString(path)); // Rejected input is never repaired or overwritten.
    }

    private static JsonObject state(JsonObject root) { return root.getAsJsonObject("state"); }
    private static JsonObject resident(JsonObject root) { return state(root).getAsJsonArray("residents").get(0).getAsJsonObject(); }
}
