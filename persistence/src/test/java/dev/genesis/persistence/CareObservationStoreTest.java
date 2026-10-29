package dev.genesis.persistence;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.biology.BiologicalProfile;
import dev.genesis.core.biology.FamilyFormation;
import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.*;
import dev.genesis.core.social.power.AutonomySystem;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import static dev.genesis.core.social.SocialState.*;
import static org.junit.jupiter.api.Assertions.*;

class CareObservationStoreTest {
    @TempDir Path directory;
    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void directCareEvidenceAndContinuationSurviveARealDiskCheckpoint() throws IOException {
        SocialSimulation original = family();
        original.advance(8);
        SocialState before = original.state();
        assertFalse(before.residents().getFirst().careObservations().isEmpty());
        assertTrue(before.residents().getFirst().decisionTrace().entries().stream()
                .anyMatch(entry -> !entry.context().careEvidence().isEmpty()));
        Path file = directory.resolve("care-v6.json");
        SocialStateStore.save(file, before);
        String untouched = Files.readString(file);
        SocialState loaded = SocialStateStore.load(file);
        assertEquals(before, loaded);
        SocialSimulation restored = SocialSimulation.restore(loaded);
        original.advance(90); restored.advance(90);
        assertEquals(original.state(), restored.state());
        assertEquals(untouched, Files.readString(file));
    }

    @Test
    void genuineVersionFiveRecordedChoicesMigrateWithoutInventingCareContacts() throws IOException {
        Path file = directory.resolve("archived-v5.json");
        // Byte-for-byte archive: runs/validation/social-compact-20261022/artifacts/disk-smoke/
        // corruption-base-valid-schema5.json; captured before the care-observation change.
        try (var input = getClass().getResourceAsStream("/social-v5/recorded-decisions.json")) {
            assertNotNull(input);
            Files.copy(input, file);
        }
        String original = Files.readString(file);
        JsonObject oldTree = JsonParser.parseString(original).getAsJsonObject();
        assertEquals(5, oldTree.get("schemaVersion").getAsInt());
        SocialState migrated = SocialStateStore.load(file);
        assertEquals(SocialState.SCHEMA_VERSION, migrated.schemaVersion());
        assertEquals(ForagingPolicy.LEGACY_WANTED_ONLY, migrated.foragingPolicy());
        assertTrue(migrated.residents().stream().allMatch(r -> r.careObservations().isEmpty()));
        assertTrue(migrated.residents().stream().allMatch(r -> !r.decisionTrace().entries().isEmpty()));
        assertTrue(migrated.residents().stream().flatMap(r -> r.decisionTrace().entries().stream())
                .allMatch(e -> e.context().careEvidence().isEmpty()));
        Path updated = directory.resolve("migrated-v6.json");
        SocialStateStore.save(updated, migrated);
        JsonObject projected = JsonParser.parseString(Files.readString(updated)).getAsJsonObject();
        projectToV5(projected);
        assertEquals(oldTree, projected, "Every preexisting field must remain unchanged");
        assertEquals(original, Files.readString(file));
        SocialSimulation one = SocialSimulation.restore(migrated);
        SocialSimulation two = SocialSimulation.restore(SocialStateStore.load(updated));
        one.advance(70); two.advance(70);
        assertEquals(one.state(), two.state());
    }

    @Test
    void generatedLegacyCareHistoryRemainsHistoryWithoutBecomingPersonalObservation() throws IOException {
        SocialSimulation simulation = family();
        simulation.advance(8);
        Path file = directory.resolve("generated-v5-care.json");
        SocialStateStore.save(file, simulation.state());
        JsonObject tree = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        projectToV5(tree); // Explicit synthetic compatibility fixture, not an archived experiment.
        Files.writeString(file, tree.toString());
        String original = Files.readString(file);
        SocialState migrated = SocialStateStore.load(file);
        assertTrue(migrated.residents().getFirst().careObservations().isEmpty());
        assertTrue(migrated.residents().getFirst().decisionTrace().entries().stream()
                .anyMatch(e -> e.reason() == DecisionTrace.Reason.DEPENDENT_NEEDS_RESOURCE));
        assertTrue(migrated.residents().getFirst().decisionTrace().entries().stream()
                .allMatch(e -> e.context().careEvidence().isEmpty()));
        assertEquals(original, Files.readString(file));
    }

    @Test
    void invalidProvenanceReferencesTimesBoundsAndUnexpectedFieldsAreRejected() throws IOException {
        invalid(root -> person(root).remove("careObservations"));
        invalid(root -> observation(root).addProperty("dependentId", 0));
        invalid(root -> observation(root).addProperty("dependentId", 31));
        invalid(root -> observation(root).addProperty("observedAt", 999));
        invalid(root -> observation(root).addProperty("hunger", 2));
        invalid(root -> observation(root).addProperty("alive", "true"));
        invalid(root -> observation(root).getAsJsonObject("observerPosition").addProperty("x", 15));
        invalid(root -> observation(root).addProperty("unexpected", true));
        invalid(root -> person(root).getAsJsonArray("careObservations").add(observation(root).deepCopy()));
        invalid(root -> evidenceEntry(root).getAsJsonObject("context").remove("careEvidence"));
        invalid(root -> evidenceEntry(root).getAsJsonObject("context").getAsJsonArray("careEvidence")
                .get(0).getAsJsonObject().addProperty("observedAt", 999));
        invalid(root -> {
            root.addProperty("schemaVersion", 5);
            root.getAsJsonObject("state").addProperty("schemaVersion", 5);
        });
    }

    private void invalid(Consumer<JsonObject> mutation) throws IOException {
        SocialSimulation simulation = family();
        simulation.advance(8);
        Path file = directory.resolve("invalid-care.json");
        SocialStateStore.save(file, simulation.state());
        JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        mutation.accept(root);
        String corrupted = root.toString();
        Files.writeString(file, corrupted);
        assertThrows(IOException.class, () -> SocialStateStore.load(file));
        assertEquals(corrupted, Files.readString(file));
    }

    private static void projectToV5(JsonObject root) {
        root.addProperty("schemaVersion", 5);
        root.getAsJsonObject("state").addProperty("schemaVersion", 5);
        root.getAsJsonObject("state").remove("foragingPolicy");
        for (var element : root.getAsJsonObject("state").getAsJsonArray("residents")) {
            var person = element.getAsJsonObject();
            person.remove("careObservations");
            person.getAsJsonObject("decisionTrace").getAsJsonArray("entries")
                    .forEach(e -> e.getAsJsonObject().getAsJsonObject("context").remove("careEvidence"));
        }
    }

    private static JsonObject person(JsonObject root) {
        return root.getAsJsonObject("state").getAsJsonArray("residents").get(0).getAsJsonObject();
    }
    private static JsonObject observation(JsonObject root) {
        return person(root).getAsJsonArray("careObservations").get(0).getAsJsonObject();
    }
    private static JsonObject evidenceEntry(JsonObject root) {
        for (var entry : person(root).getAsJsonObject("decisionTrace").getAsJsonArray("entries")) {
            var object = entry.getAsJsonObject();
            if (!object.getAsJsonObject("context").getAsJsonArray("careEvidence").isEmpty()) return object;
        }
        throw new AssertionError("Expected a genuinely recorded care decision");
    }

    private static SocialSimulation family() {
        List<Resident> people = new ArrayList<>();
        for (int id = 0; id < 2; id++) {
            BiologicalProfile profile = BiologicalProfile.seededAdult(42, id);
            if (id == 1) profile = new BiologicalProfile(100, profile.sexDevelopment(), profile.reproductiveCapabilities(),
                    profile.sexualOrientation(), profile.reproductiveHealth(), profile.genotype());
            people.add(new Resident(id, new Position(1, id), id == 0 ? .2 : .6, id == 0 ? .2 : .6,
                    id == 0 ? .9 : .1, 1, id == 0 ? new Inventory(4, 4) : Inventory.EMPTY,
                    PersonalMemory.empty(id), KnowledgeBase.empty(), RelationshipGraph.empty(), BeliefSystem.empty(),
                    ReflectionSystem.empty(), List.of(), 100, "FIXTURE", profile, AutonomySystem.Context.neutral(),
                    AutonomySystem.Decision.none()));
        }
        var simulation = SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, 42, 0, 42, 5, 1,
                Condition.ABUNDANT, true, people,
                List.of(new Patch(0, Resource.FOOD, new Position(14, 14), 96),
                        new Patch(1, Resource.WATER, new Position(14, 15), 96)),
                new Ledger(100, 100, 4, 4, 0, 0), new Metrics(0, 4, 0, 0, 0, 0, 0, 0, 0), List.of()));
        simulation.configureLifecycle(new LifecycleState.Config(1000, 2, 1200));
        var free = new FamilyFormation.Consent(true, true, true, false, true);
        assertEquals(LifecycleState.Submission.ADOPTED, simulation.submitFamily(new LifecycleState.Proposal(1,
                FamilyFormation.Route.ADOPTION, List.of(0), -1, -1, -1, 1,
                List.of(new LifecycleState.Agreement(0, free)))));
        return simulation;
    }
}
