package dev.genesis.persistence;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.SettlementDynamics;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class SettlementDynamicsStoreTest {
    @TempDir Path directory;

    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void genuineVersionThreeFamilyMigratesWithoutInventingObservationsAndNewPolicyReplaysExactly() throws IOException {
        Path checkpoint = fixture("first-pending.json");
        Path grownChild = fixture("child-adult.json");
        String untouchedCheckpoint = Files.readString(checkpoint);
        String untouchedGrownChild = Files.readString(grownChild);
        SocialState migrated = SocialStateStore.load(checkpoint);
        assertEquals(SocialState.SCHEMA_VERSION, migrated.schemaVersion());
        assertEquals(84, migrated.tick());
        assertTrue(migrated.lifecycle().config().enabled());
        assertTrue(migrated.lifecycle().plans().stream().anyMatch(plan -> plan.status() == LifecycleState.Status.PENDING));
        assertEquals(SettlementDynamics.disabled(), migrated.dynamics());
        assertTrue(migrated.residents().stream().allMatch(r -> r.careObservations().isEmpty()));
        SocialState historicalOutcome = SocialStateStore.load(grownChild);
        assertTrue(historicalOutcome.lifecycle().families().size() > 0);
        assertTrue(historicalOutcome.residents().stream().allMatch(r -> r.careObservations().isEmpty()));
        SocialSimulation resumed = SocialSimulation.restore(migrated);
        resumed.advance(80);
        Path checkpointV6 = directory.resolve("new-policy-checkpoint.json");
        SocialStateStore.save(checkpointV6, resumed.state());
        SocialSimulation diskReplay = SocialSimulation.restore(SocialStateStore.load(checkpointV6));
        resumed.advance(141); diskReplay.advance(141);
        // The archived outcome used global care knowledge. It is retained as historical data,
        // not asserted to be the outcome of the corrected observation-based care policy.
        assertEquals(resumed.state(), diskReplay.state());
        assertResourceBalance(resumed.state());
        assertEquals(SettlementDynamics.disabled(), resumed.state().dynamics());
        Path upgraded = directory.resolve("upgraded-v4.json");
        SocialStateStore.save(upgraded, resumed.state());
        assertEquals(resumed.state(), SocialStateStore.load(upgraded));
        assertEquals(untouchedCheckpoint, Files.readString(checkpoint));
        assertEquals(untouchedGrownChild, Files.readString(grownChild));
    }

    @Test
    void activeEcologyAndAutonomousFamilyClockResumeExactlyInBothResourceRegimes() throws IOException {
        for (SettlementDynamics.Regime regime : List.of(SettlementDynamics.Regime.NORMAL, SettlementDynamics.Regime.DROUGHT)) {
            SocialSimulation original = active(regime);
            SocialState checkpoint = original.state();
            assertTrue(checkpoint.dynamics().renewalCycles() > 0);
            assertTrue(checkpoint.dynamics().familyChecks() > 0);
            Path path = directory.resolve(regime + ".json");
            SocialStateStore.save(path, checkpoint);
            SocialSimulation restored = SocialSimulation.restore(SocialStateStore.load(path));
            assertEquals(checkpoint, restored.state());
            original.advance(250);
            restored.advance(250);
            assertEquals(original.state(), restored.state());
            assertResourceBalance(restored.state());
            if (regime == SettlementDynamics.Regime.NORMAL)
                assertTrue(restored.state().dynamics().foodGenerated() + restored.state().dynamics().waterGenerated() > 0);
            else
                assertTrue(restored.state().dynamics().foodLost() + restored.state().dynamics().waterLost() > 0);
        }
    }

    @Test
    void newFlowCountersCannotChangeWithoutMatchingWorldResources() throws IOException {
        for (String counter : List.of("foodGenerated", "waterGenerated", "foodLost", "waterLost")) {
            assertInvalid(root -> dynamics(root).addProperty(counter, dynamics(root).get(counter).getAsLong() + 1));
            assertInvalid(root -> dynamics(root).addProperty(counter, -1));
        }
    }

    @Test
    void settlementClockAndNestedTypesAreValidatedBeforeReturningState() throws IOException {
        assertInvalid(root -> state(root).remove("dynamics"));
        assertInvalid(root -> state(root).add("dynamics", JsonNull.INSTANCE));
        assertInvalid(root -> dynamics(root).remove("config"));
        assertInvalid(root -> dynamics(root).addProperty("startedAtTick", state(root).get("tick").getAsLong() + 1));
        assertInvalid(root -> dynamics(root).addProperty("renewalCycles", dynamics(root).get("renewalCycles").getAsLong() + 1));
        assertInvalid(root -> dynamics(root).addProperty("familyChecks", dynamics(root).get("familyChecks").getAsLong() + 1));
        assertInvalid(root -> dynamics(root).addProperty("nextFamilyCheckTick", dynamics(root).get("nextFamilyCheckTick").getAsLong() + 1));
        assertInvalid(root -> dynamics(root).addProperty("foodGenerated", "0"));
        assertInvalid(root -> dynamics(root).addProperty("waterLost", 0.5));
        assertInvalid(root -> dynamics(root).getAsJsonObject("config").addProperty("regime", "UNKNOWN_REGIME"));
        assertInvalid(root -> dynamics(root).addProperty("unexpected", true));
        assertInvalid(root -> dynamics(root).remove("autonomousPlanIds"));
    }

    @Test
    void autonomousPlanHistoryCannotPointToInventedPlansOrMissingResidents() throws IOException {
        assertInvalid(root -> dynamics(root).addProperty("autonomousPlans", dynamics(root).get("autonomousPlans").getAsLong() + 1));
        assertInvalid(root -> {
            dynamics(root).getAsJsonArray("autonomousPlanIds").add(99);
            dynamics(root).addProperty("autonomousPlans", dynamics(root).get("autonomousPlans").getAsLong() + 1);
        });
        assertInvalid(root -> {
            JsonObject encounter = new JsonObject();
            encounter.addProperty("firstId", 0);
            encounter.addProperty("secondId", 31);
            encounter.addProperty("meetings", 1);
            long observationTick = dynamics(root).get("startedAtTick").getAsLong()
                    + dynamics(root).getAsJsonObject("config").get("familyCheckIntervalTicks").getAsInt();
            encounter.addProperty("firstTick", observationTick);
            encounter.addProperty("lastTick", observationTick);
            dynamics(root).getAsJsonArray("encounters").add(encounter);
        });
    }

    @Test
    void legacyHeadersCannotIntroduceDynamicsEvenWhenTheNewStateLooksDisabled() throws IOException {
        for (String format : List.of("social-v1", "social-v2", "social-v3")) {
            String fileName = format.equals("social-v3") ? "first-pending.json" : "checkpoint.json";
            Path path = directory.resolve("smuggled-" + format + ".json");
            try (var input = getClass().getResourceAsStream("/" + format + "/" + fileName)) {
                assertNotNull(input);
                Files.write(path, input.readAllBytes());
            }
            rejectMutation(path, root -> state(root).add("dynamics", JsonNull.INSTANCE));
        }
        assertInvalid(root -> root.addProperty("schemaVersion", 3));
        assertInvalid(root -> state(root).addProperty("schemaVersion", 3));
        assertInvalid(root -> {
            root.addProperty("schemaVersion", 3);
            state(root).addProperty("schemaVersion", 3);
        });
    }

    private void assertInvalid(Consumer<JsonObject> mutation) throws IOException {
        Path path = directory.resolve("invalid-dynamics.json");
        SocialStateStore.save(path, active(SettlementDynamics.Regime.NORMAL).state());
        rejectMutation(path, mutation);
    }

    private static void rejectMutation(Path path, Consumer<JsonObject> mutation) throws IOException {
        JsonObject root = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        mutation.accept(root);
        String corrupted = root.toString();
        Files.writeString(path, corrupted);
        assertThrows(IOException.class, () -> SocialStateStore.load(path));
        assertEquals(corrupted, Files.readString(path));
    }

    private static SocialSimulation active(SettlementDynamics.Regime regime) {
        SocialSimulation simulation = SocialSimulation.create(1, 10);
        simulation.advance(37); // A nonzero origin catches accidental clock resets on load.
        simulation.configureLifecycle(new LifecycleState.Config(20, 9, 1200));
        SettlementDynamics.Config config = regime == SettlementDynamics.Regime.NORMAL
                ? SettlementDynamics.Config.normal(true) : SettlementDynamics.Config.drought(true);
        simulation.configureDynamics(config);
        simulation.advance(Math.max(config.renewalIntervalTicks(), config.familyCheckIntervalTicks()) + 3);
        return simulation;
    }

    private static void assertResourceBalance(SocialState state) {
        long foodInGround = state.patches().stream().filter(patch -> patch.resource() == SocialState.Resource.FOOD)
                .mapToLong(SocialState.Patch::remaining).sum();
        long waterInGround = state.patches().stream().filter(patch -> patch.resource() == SocialState.Resource.WATER)
                .mapToLong(SocialState.Patch::remaining).sum();
        long carriedFood = state.residents().stream().mapToLong(resident -> resident.inventory().food()).sum();
        long carriedWater = state.residents().stream().mapToLong(resident -> resident.inventory().water()).sum();
        assertEquals(state.ledger().initialFood() + state.dynamics().foodGenerated(),
                foodInGround + carriedFood + state.ledger().foodConsumed() + state.dynamics().foodLost());
        assertEquals(state.ledger().initialWater() + state.dynamics().waterGenerated(),
                waterInGround + carriedWater + state.ledger().waterConsumed() + state.dynamics().waterLost());
    }

    private Path fixture(String name) throws IOException {
        Path copy = directory.resolve(name);
        try (var input = getClass().getResourceAsStream("/social-v3/" + name)) {
            assertNotNull(input);
            Files.copy(input, copy);
        }
        return copy;
    }

    private static JsonObject state(JsonObject root) { return root.getAsJsonObject("state"); }
    private static JsonObject dynamics(JsonObject root) { return state(root).getAsJsonObject("dynamics"); }
}
