package dev.genesis.persistence;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.*;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import static dev.genesis.core.social.SocialState.*;
import static org.junit.jupiter.api.Assertions.*;

class ForagingPolicyStoreTest {
    @TempDir Path directory;
    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void bothPoliciesContinueExactlyAfterRealDiskSaveLoadAtTheFallbackDecision() throws IOException {
        for (ForagingPolicy policy : ForagingPolicy.values()) {
            SocialSimulation continuous = fixture(policy);
            Path file = directory.resolve(policy + ".json");
            SocialStateStore.save(file, continuous.state());
            String untouched = Files.readString(file);
            JsonObject stored = JsonParser.parseString(untouched).getAsJsonObject();
            assertEquals(7, stored.get("schemaVersion").getAsInt());
            assertEquals(policy.name(), stored.getAsJsonObject("state").get("foragingPolicy").getAsString());
            SocialSimulation replay = SocialSimulation.restore(SocialStateStore.load(file));
            continuous.tick(); replay.tick();
            assertEquals(continuous.state(), replay.state());
            assertEquals(policy == ForagingPolicy.KNOWN_RESERVE_V1 ? 2 : 0,
                    replay.state().residents().getFirst().inventory().food());
            continuous.advance(80); replay.advance(80);
            assertEquals(continuous.state(), replay.state());
            assertEquals(policy, replay.state().foragingPolicy());
            assertEquals(untouched, Files.readString(file));
        }
    }

    @Test
    void syntheticVersionSixMigrationRetainsLegacyFutureAndNeverRewritesInput() throws IOException {
        // Generated compatibility fixture, not an archived experimental observation.
        SocialSimulation legacyControl = fixture(ForagingPolicy.LEGACY_WANTED_ONLY);
        Path old = directory.resolve("synthetic-v6.json");
        SocialStateStore.save(old, legacyControl.state());
        JsonObject tree = read(old);
        tree.addProperty("schemaVersion", 6);
        tree.getAsJsonObject("state").addProperty("schemaVersion", 6);
        tree.getAsJsonObject("state").remove("foragingPolicy");
        Files.writeString(old, tree.toString());
        String untouched = Files.readString(old);
        SocialState loaded = SocialStateStore.load(old);
        assertEquals(legacyControl.state(), loaded);
        assertEquals(ForagingPolicy.LEGACY_WANTED_ONLY, loaded.foragingPolicy());
        SocialSimulation migrated = SocialSimulation.restore(loaded);
        legacyControl.tick(); migrated.tick();
        assertEquals(DecisionTrace.Action.EXPLORE,
                migrated.state().residents().getFirst().decisionTrace().entries().getLast().action());
        assertEquals(legacyControl.state(), migrated.state());
        Path upgraded = directory.resolve("upgraded-v7.json");
        SocialStateStore.save(upgraded, migrated.state());
        SocialSimulation diskReplay = SocialSimulation.restore(SocialStateStore.load(upgraded));
        legacyControl.advance(80); migrated.advance(80); diskReplay.advance(80);
        assertEquals(legacyControl.state(), migrated.state());
        assertEquals(migrated.state(), diskReplay.state());
        assertEquals(untouched, Files.readString(old));
    }

    @Test
    void missingUnknownNullAndWrongTypeCurrentPoliciesAreRejectedWithoutRepair() throws IOException {
        List<Consumer<JsonObject>> mutations = List.of(
                state -> state.remove("foragingPolicy"),
                state -> state.add("foragingPolicy", JsonNull.INSTANCE),
                state -> state.addProperty("foragingPolicy", "KNOWN_RESERVE_V2"),
                state -> state.addProperty("foragingPolicy", "known_reserve_v1"),
                state -> state.addProperty("foragingPolicy", 1),
                state -> state.addProperty("foragingPolicy", true),
                state -> state.add("foragingPolicy", new JsonObject()),
                state -> state.addProperty("foragingPolicyOverride", "KNOWN_RESERVE_V1"));
        for (int i = 0; i < mutations.size(); i++) {
            Path file = directory.resolve("invalid-policy-" + i + ".json");
            SocialStateStore.save(file, fixture(ForagingPolicy.KNOWN_RESERVE_V1).state());
            JsonObject tree = read(file);
            mutations.get(i).accept(tree.getAsJsonObject("state"));
            rejectUnchanged(file, tree);
        }
    }

    @Test
    void versionSixCannotSmuggleANewPolicyEvenIfItClaimsLegacyOrNull() throws IOException {
        for (String policy : List.of("LEGACY_WANTED_ONLY", "KNOWN_RESERVE_V1", "null")) {
            Path file = directory.resolve("smuggled-" + policy + ".json");
            SocialStateStore.save(file, fixture(ForagingPolicy.LEGACY_WANTED_ONLY).state());
            JsonObject tree = read(file);
            tree.addProperty("schemaVersion", 6);
            JsonObject state = tree.getAsJsonObject("state");
            state.addProperty("schemaVersion", 6);
            if (policy.equals("null")) state.add("foragingPolicy", JsonNull.INSTANCE);
            else state.addProperty("foragingPolicy", policy);
            rejectUnchanged(file, tree);
        }
    }

    @Test
    void genuineOlderSchemasMigrateToLegacyAndCannotCarryInjectedNewPolicy() throws IOException {
        for (String resource : List.of("/social-v1/checkpoint.json", "/social-v2/checkpoint.json",
                "/social-v3/first-pending.json", "/social-v5/recorded-decisions.json")) {
            Path file = directory.resolve(resource.substring(1).replace('/', '-'));
            try (var input = getClass().getResourceAsStream(resource)) {
                assertNotNull(input);
                Files.copy(input, file);
            }
            byte[] untouched = Files.readAllBytes(file);
            assertEquals(ForagingPolicy.LEGACY_WANTED_ONLY, SocialStateStore.load(file).foragingPolicy());
            assertArrayEquals(untouched, Files.readAllBytes(file));
            JsonObject tree = read(file);
            tree.getAsJsonObject("state").addProperty("foragingPolicy", "KNOWN_RESERVE_V1");
            rejectUnchanged(file, tree);
        }
    }

    @Test
    void policyMigrationRejectsMismatchedEnvelopeAndStateVersions() throws IOException {
        for (boolean changeEnvelope : List.of(false, true)) {
            Path file = directory.resolve("mismatch-" + changeEnvelope + ".json");
            SocialStateStore.save(file, fixture(ForagingPolicy.LEGACY_WANTED_ONLY).state());
            JsonObject tree = read(file);
            if (changeEnvelope) tree.addProperty("schemaVersion", 6);
            else tree.getAsJsonObject("state").addProperty("schemaVersion", 6);
            tree.getAsJsonObject("state").remove("foragingPolicy");
            rejectUnchanged(file, tree);
        }
    }

    private static JsonObject read(Path file) throws IOException {
        return JsonParser.parseString(Files.readString(file)).getAsJsonObject();
    }

    private static void rejectUnchanged(Path file, JsonObject tree) throws IOException {
        String invalid = tree.toString();
        Files.writeString(file, invalid);
        assertThrows(IOException.class, () -> SocialStateStore.load(file));
        assertEquals(invalid, Files.readString(file));
    }

    private static SocialSimulation fixture(ForagingPolicy policy) {
        Resident resident = new Resident(0, new Position(5, 5), .2, .2, .1, 1, Inventory.EMPTY,
                PersonalMemory.empty(0), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                ReflectionSystem.empty(), List.of(), 100, "FIXTURE", BiologicalProfile.seededAdult(42, 0),
                AutonomySystem.Context.neutral(), AutonomySystem.Decision.none());
        return SocialSimulation.restore(new SocialState(SCHEMA_VERSION, 42, 0, 42, 1, 1,
                Condition.ABUNDANT, true, List.of(resident),
                List.of(new Patch(0, Resource.FOOD, new Position(5, 5), 100),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100)),
                new Ledger(100, 100, 0, 0, 0, 0), new Metrics(0, 0, 0, 0, 0, 0, 0, 0, 0),
                List.of(), LifecycleState.disabled(), SettlementDynamics.disabled(), policy));
    }
}
