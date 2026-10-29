package dev.genesis.persistence;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.FamilyFormation;
import dev.genesis.core.biology.GeneticsEngine;
import dev.genesis.core.biology.Genotype;
import dev.genesis.core.biology.ReproductiveHealth;
import dev.genesis.core.social.BeliefSystem;
import dev.genesis.core.social.KnowledgeBase;
import dev.genesis.core.social.PersonalMemory;
import dev.genesis.core.social.ReflectionSystem;
import dev.genesis.core.social.RelationshipGraph;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.List;

import static dev.genesis.core.social.SocialState.*;
import static org.junit.jupiter.api.Assertions.*;

class LifecycleStateStoreTest {
    @TempDir Path directory;

    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void genuineVersionTwoCheckpointContinuesToItsPreviouslySavedFinalState() throws IOException {
        Path checkpoint = copyFixture("checkpoint.json");
        Path expectedFile = copyFixture("final.json");
        String untouchedCheckpoint = Files.readString(checkpoint);
        String untouchedFinal = Files.readString(expectedFile);
        SocialState migrated = SocialStateStore.load(checkpoint);
        assertEquals(SocialState.SCHEMA_VERSION, migrated.schemaVersion());
        assertEquals(LifecycleState.disabled(), migrated.lifecycle());
        assertEquals(dev.genesis.core.social.SettlementDynamics.disabled(), migrated.dynamics());
        assertEquals(500, migrated.tick());
        JsonObject originalState = JsonParser.parseString(untouchedCheckpoint).getAsJsonObject().getAsJsonObject("state");
        for (int i = 0; i < migrated.residents().size(); i++) {
            int originalAge = originalState.getAsJsonArray("residents").get(i).getAsJsonObject()
                    .getAsJsonObject("biology").get("ageMonths").getAsInt();
            assertEquals(originalAge, migrated.residents().get(i).biology().ageMonths());
        }
        SocialSimulation resumed = SocialSimulation.restore(migrated);
        resumed.advance(500);
        assertEquals(SocialStateStore.load(expectedFile), SocialTraceTestSupport.withoutTrace(resumed.state()));
        assertEquals(LifecycleState.disabled(), resumed.state().lifecycle());
        Path upgraded = directory.resolve("upgraded.json");
        SocialStateStore.save(upgraded, resumed.state());
        assertEquals(resumed.state(), SocialStateStore.load(upgraded));
        assertEquals(untouchedCheckpoint, Files.readString(checkpoint));
        assertEquals(untouchedFinal, Files.readString(expectedFile));
    }

    @Test
    void versionThreeRequiresCompleteTypedLifecycleState() throws IOException {
        assertInvalid(root -> state(root).remove("lifecycle"));
        assertInvalid(root -> state(root).add("lifecycle", JsonNull.INSTANCE));
        assertInvalid(root -> lifecycle(root).remove("config"));
        assertInvalid(root -> lifecycle(root).addProperty("month", "0"));
        assertInvalid(root -> lifecycle(root).addProperty("month", -1));
        assertInvalid(root -> lifecycle(root).addProperty("startedAtTick", -1));
        assertInvalid(root -> lifecycle(root).addProperty("nextPlanId", 0));
        assertInvalid(root -> lifecycle(root).addProperty("extra", 1));
        assertInvalid(root -> lifecycle(root).add("plans", JsonNull.INSTANCE));
        assertInvalid(root -> lifecycle(root).addProperty("families", "[]"));
        assertInvalid(root -> lifecycle(root).addProperty("deaths", false));
    }

    @Test
    void legacyHeadersCannotSmuggleLifecycleOrDisagreeWithStateVersion() throws IOException {
        assertInvalid(root -> root.addProperty("schemaVersion", 2));
        assertInvalid(root -> state(root).addProperty("schemaVersion", 2));
        assertInvalid(root -> {
            root.addProperty("schemaVersion", 2);
            state(root).addProperty("schemaVersion", 2);
        });
        assertInvalidLegacy(root -> state(root).add("lifecycle", JsonNull.INSTANCE));
        assertInvalidLegacy("social-v1", root -> state(root).add("lifecycle", JsonNull.INSTANCE));
        assertInvalidLegacy(root -> state(root).addProperty("schemaVersion", 1));
        assertInvalidLegacy(root -> root.addProperty("schemaVersion", 1));
        assertInvalidLegacy(root -> {
            root.addProperty("schemaVersion", 3);
            state(root).addProperty("schemaVersion", 3);
        });
    }

    @Test
    void activeFamilyPlanAndPartialMonthResumeExactlyAndBirthCannotReplay() throws IOException {
        SocialSimulation original = pendingFamily();
        original.advance(7);
        assertEquals(0, original.state().lifecycle().month());
        assertEquals(1, original.state().lifecycle().plans().size());
        Path file = directory.resolve("pending-family.json");
        SocialStateStore.save(file, original.state());
        SocialState saved = SocialStateStore.load(file);
        assertEquals(original.state(), saved);
        SocialSimulation restored = SocialSimulation.restore(saved);
        assertEquals("DUPLICATE", restored.submitFamily(familyProposal()).name());
        assertEquals(saved, restored.state());
        original.advance(20);
        restored.advance(20);
        assertEquals(original.state(), restored.state());
        assertEquals(3, restored.state().residents().size());
        assertEquals(1, restored.state().lifecycle().families().size());
        assertEquals(2, restored.state().lifecycle().month());
        SocialState completed = restored.state();
        SocialStateStore.save(file, completed);
        SocialSimulation afterBirth = SocialSimulation.restore(SocialStateStore.load(file));
        assertEquals("DUPLICATE", afterBirth.submitFamily(familyProposal()).name());
        assertEquals(completed, afterBirth.state());
    }

    @Test
    void familyWithdrawalAfterRestoreCancelsFutureBirth() throws IOException {
        SocialSimulation original = pendingFamily();
        original.advance(7);
        Path file = directory.resolve("withdrawal.json");
        SocialStateStore.save(file, original.state());
        SocialSimulation restored = SocialSimulation.restore(SocialStateStore.load(file));
        restored.revokeFamily(1, 0);
        restored.advance(20);
        assertEquals(2, restored.state().residents().size());
        assertTrue(restored.state().lifecycle().families().isEmpty());
        SocialStateStore.save(file, restored.state());
        SocialSimulation terminal = SocialSimulation.restore(SocialStateStore.load(file));
        assertEquals("DUPLICATE", terminal.submitFamily(familyProposal()).name());
        assertEquals(restored.state(), terminal.state());
    }

    @Test
    void pendingFamilyStateRejectsForgedClockReferencesAndIncompleteAgreements() throws IOException {
        assertInvalidPending(root -> lifecycle(root).addProperty("month", 1));
        assertInvalidPending(root -> lifecycle(root).addProperty("startedAtTick", 8));
        assertInvalidPending(root -> lifecycle(root).addProperty("nextPlanId", 1));
        assertInvalidPending(root -> plan(root).addProperty("status", "UNKNOWN_STATUS"));
        assertInvalidPending(root -> plan(root).addProperty("childId", 31));
        assertInvalidPending(root -> plan(root).addProperty("createdMonth", 1));
        assertInvalidPending(root -> plan(root).getAsJsonObject("proposal").addProperty("ovaId", 31));
        assertInvalidPending(root -> plan(root).getAsJsonObject("proposal").getAsJsonArray("agreements").remove(0));
        assertInvalidPending(root -> plan(root).getAsJsonObject("proposal").getAsJsonArray("agreements").get(0)
                .getAsJsonObject().getAsJsonObject("consent").addProperty("agreed", false));
        assertInvalidPending(root -> {
            state(root).addProperty("tick", 20);
            lifecycle(root).addProperty("month", 2);
        });
    }

    @Test
    void completedBirthRequiresMatchingHistoryAgeAndCaregivers() throws IOException {
        assertInvalidBorn(root -> family(root).addProperty("gestationalId", 1));
        assertInvalidBorn(root -> family(root).addProperty("birthMonth", 1));
        assertInvalidBorn(root -> family(root).add("geneticContributorIds", JsonParser.parseString("[1,0]")));
        assertInvalidBorn(root -> plan(root).addProperty("resolvedMonth", 1));
        assertInvalidBorn(root -> state(root).getAsJsonArray("residents").get(2).getAsJsonObject()
                .getAsJsonObject("biology").addProperty("ageMonths", 1));
        assertInvalidBorn(root -> family(root).getAsJsonArray("caregiverIds").remove(0));
        assertInvalidBorn(root -> family(root).addProperty("adopted", true));
        assertInvalidBorn(root -> plan(root).getAsJsonObject("proposal").getAsJsonArray("agreements").get(0)
                .getAsJsonObject().getAsJsonObject("consent").addProperty("underPressure", true));
    }

    private void assertInvalid(Consumer<JsonObject> mutation) throws IOException {
        Path file = directory.resolve("invalid-v3.json");
        SocialStateStore.save(file, SocialSimulation.create(41, 2).state());
        rejectMutation(file, mutation);
    }

    private void assertInvalidLegacy(Consumer<JsonObject> mutation) throws IOException {
        assertInvalidLegacy("social-v2", mutation);
    }

    private void assertInvalidLegacy(String format, Consumer<JsonObject> mutation) throws IOException {
        Path file = directory.resolve("invalid-" + format + ".json");
        try (var resource = getClass().getResourceAsStream("/" + format + "/checkpoint.json")) {
            assertNotNull(resource);
            Files.write(file, resource.readAllBytes());
        }
        rejectMutation(file, mutation);
    }

    private void assertInvalidPending(Consumer<JsonObject> mutation) throws IOException {
        Path file = directory.resolve("invalid-pending.json");
        SocialSimulation simulation = pendingFamily();
        simulation.advance(7);
        SocialStateStore.save(file, simulation.state());
        rejectMutation(file, mutation);
    }

    private void assertInvalidBorn(Consumer<JsonObject> mutation) throws IOException {
        Path file = directory.resolve("invalid-birth.json");
        SocialSimulation simulation = pendingFamily();
        simulation.advance(27);
        assertEquals(3, simulation.state().residents().size());
        SocialStateStore.save(file, simulation.state());
        rejectMutation(file, mutation);
    }

    private static LifecycleState.Proposal familyProposal() {
        var consent = new FamilyFormation.Consent(true, true, true, false, true);
        return new LifecycleState.Proposal(1, FamilyFormation.Route.BIOLOGICAL, List.of(0, 1),
                0, 1, 0, -1, List.of(new LifecycleState.Agreement(0, consent),
                new LifecycleState.Agreement(1, consent)));
    }

    private static SocialSimulation pendingFamily() {
        var female = new BiologicalProfile(300, BiologicalProfile.SexDevelopment.FEMALE,
                new BiologicalProfile.ReproductiveCapabilities(true, false, true),
                BiologicalProfile.SexualOrientation.BISEXUAL, ReproductiveHealth.unaffected(),
                GeneticsEngine.seeded(17, Genotype.Chromosomes.XX));
        var male = new BiologicalProfile(300, BiologicalProfile.SexDevelopment.MALE,
                new BiologicalProfile.ReproductiveCapabilities(false, true, false),
                BiologicalProfile.SexualOrientation.BISEXUAL, ReproductiveHealth.unaffected(),
                GeneticsEngine.seeded(19, Genotype.Chromosomes.XY));
        var residents = List.of(parent(0, female), parent(1, male));
        SocialSimulation simulation = SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION,
                42, 0, 42, 9, 1, Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, new Position(0, 0), 92),
                        new Patch(1, Resource.WATER, new Position(15, 15), 92)),
                new Ledger(100, 100, 8, 8, 0, 0), new Metrics(0, 8, 0, 0, 0, 0, 0, 0, 0), List.of()));
        simulation.configureLifecycle(new LifecycleState.Config(10, 2, 1200));
        assertEquals("QUEUED", simulation.submitFamily(familyProposal()).name());
        return simulation;
    }

    private static Resident parent(int id, BiologicalProfile biology) {
        return new Resident(id, new Position(7, 7 + id), 0.2, 0.2, 0.1, 1, new Inventory(4, 4),
                PersonalMemory.empty(id), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                ReflectionSystem.empty(), List.of(), 100, "FIXTURE", biology,
                AutonomySystem.Context.neutral(), AutonomySystem.Decision.none());
    }

    private static void rejectMutation(Path file, Consumer<JsonObject> mutation) throws IOException {
        JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        mutation.accept(root);
        String corrupted = root.toString();
        Files.writeString(file, corrupted, StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> SocialStateStore.load(file));
        assertEquals(corrupted, Files.readString(file));
    }

    private Path copyFixture(String name) throws IOException {
        Path copy = directory.resolve(name);
        try (var resource = getClass().getResourceAsStream("/social-v2/" + name)) {
            assertNotNull(resource);
            Files.copy(resource, copy);
        }
        return copy;
    }

    private static JsonObject state(JsonObject root) { return root.getAsJsonObject("state"); }
    private static JsonObject lifecycle(JsonObject root) { return state(root).getAsJsonObject("lifecycle"); }
    private static JsonObject plan(JsonObject root) { return lifecycle(root).getAsJsonArray("plans").get(0).getAsJsonObject(); }
    private static JsonObject family(JsonObject root) { return lifecycle(root).getAsJsonArray("families").get(0).getAsJsonObject(); }
}
