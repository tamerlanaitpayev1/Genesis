package dev.genesis.persistence;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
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

class DecisionTraceStoreTest {
    @TempDir Path directory;
    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void actualRecordedChoicesContinueExactlyAfterADiskCheckpoint() throws IOException {
        SocialSimulation whole = SocialSimulation.create(19, 10);
        whole.advance(150);
        Path checkpoint = directory.resolve("checkpoint.json");
        SocialStateStore.save(checkpoint, whole.state());
        var loaded = SocialStateStore.load(checkpoint);
        assertEquals(whole.state(), loaded);
        assertTrue(loaded.residents().stream().allMatch(r -> r.decisionTrace().entries().size() == DecisionTrace.CAPACITY));
        SocialSimulation resumed = SocialSimulation.restore(loaded);
        whole.advance(90); resumed.advance(90);
        assertEquals(whole.state(), resumed.state());
    }

    @Test
    void versionFourMigrationStartsEmptyAndPreservesBehaviorWithoutInventingThePast() throws IOException {
        SocialSimulation original = SocialSimulation.create(19, 10, Condition.ABUNDANT, true,
                ForagingPolicy.LEGACY_WANTED_ONLY);
        original.advance(150);
        Path path = directory.resolve("legacy-v4.json");
        SocialStateStore.save(path, original.state());
        JsonObject root = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        root.addProperty("schemaVersion", 4);
        var state = root.getAsJsonObject("state");
        state.addProperty("schemaVersion", 4);
        state.remove("foragingPolicy");
        state.getAsJsonArray("residents").forEach(r -> {
            r.getAsJsonObject().remove("decisionTrace");
            r.getAsJsonObject().remove("careObservations");
        });
        String legacy = root.toString();
        Files.writeString(path, legacy);
        SocialState migrated = SocialStateStore.load(path);
        assertEquals(SocialState.SCHEMA_VERSION, migrated.schemaVersion());
        assertEquals(SocialTraceTestSupport.withoutTrace(original.state()), migrated);
        assertTrue(migrated.residents().stream().allMatch(r -> r.decisionTrace().equals(DecisionTrace.empty())));
        SocialSimulation resumed = SocialSimulation.restore(migrated);
        original.advance(1); resumed.advance(1);
        assertEquals(SocialTraceTestSupport.withoutTrace(original.state()), SocialTraceTestSupport.withoutTrace(resumed.state()));
        assertTrue(resumed.state().residents().stream().allMatch(r -> r.decisionTrace().entries().stream().allMatch(e -> e.tick() == 151)));
        assertEquals(legacy, Files.readString(path));
    }

    @Test
    void malformedTraceTypesCursorsReferencesAndChoiceEvidenceAreRejected() throws IOException {
        invalid(root -> person(root).remove("decisionTrace"));
        invalid(root -> person(root).add("decisionTrace", JsonNull.INSTANCE));
        invalid(root -> trace(root).addProperty("nextSequence", "2"));
        invalid(root -> trace(root).addProperty("nextSequence", 999));
        invalid(root -> first(root).addProperty("sequence", 0));
        invalid(root -> first(root).addProperty("tick", 999999));
        invalid(root -> first(root).addProperty("action", "INVENTED_ACTION"));
        invalid(root -> first(root).addProperty("reason", "OWN_THIRST"));
        invalid(root -> first(root).addProperty("targetResidentId", 31));
        invalid(root -> first(root).addProperty("targetPatchId", 31));
        invalid(root -> first(root).addProperty("proposalId", 999999));
        invalid(root -> first(root).getAsJsonObject("context").addProperty("cooperationBelief", 1e300));
        invalid(root -> first(root).getAsJsonObject("context").addProperty("knownPatchCount", 33));
        invalid(root -> first(root).getAsJsonObject("context").getAsJsonObject("needs").addProperty("health", 0));
        invalid(root -> first(root).getAsJsonObject("context").addProperty("extra", 1));
        invalid(root -> {
            root.addProperty("schemaVersion", 4);
            root.getAsJsonObject("state").addProperty("schemaVersion", 4);
        });
    }

    @Test
    void recordedEmptyInventoryCannotClaimFullCapacityOrCompletedReserve() throws IOException {
        SocialSimulation simulation = fixture(List.of(Inventory.EMPTY), false);
        simulation.tick();
        assertEquals(DecisionTrace.Action.EXPLORE,
                simulation.state().residents().getFirst().decisionTrace().entries().getFirst().action());
        for (String reason : List.of("CARRY_CAPACITY_REACHED", "RESERVE_SATISFIED")) {
            rejectMutation(simulation.state(), "empty-" + reason,
                    root -> first(root).addProperty("reason", reason));
        }
    }

    @Test
    void capturedResponseCannotInventPressureSupportOrContradictItsLatestAppraisal() throws IOException {
        SocialState original = responded("ordinary").state();
        rejectMutation(original, "invented-pressure", root -> {
            response(root).addProperty("action", "COMPLY_UNDER_PRESSURE");
            response(root).addProperty("reason", "PRESSURE_PRESENT");
        });
        rejectMutation(original, "invented-support", root -> {
            response(root).addProperty("action", "SEEK_SUPPORT");
            response(root).addProperty("reason", "ASKING_FOR_SUPPORT");
        });
        rejectMutation(original, "contradicting-reason",
                root -> response(root).addProperty("reason", "ACCEPTING_HELP"));
        rejectMutation(original, "contradicting-context", root -> response(root)
                .getAsJsonObject("context").getAsJsonObject("autonomy").addProperty("independence", .9));
        rejectMutation(original, "contradicting-choice", root -> {
            response(root).addProperty("action", "REFUSE_PROPOSAL");
            response(root).addProperty("reason", "NO_SURPLUS");
        });
    }

    @Test
    void actualResponsesKeepTheirHistoricalContextAfterTheInterventionChanges() throws IOException {
        for (String mode : List.of("ordinary", "mixed-pressure", "overridden-pressure", "support", "help", "trusted")) {
            SocialSimulation simulation = responded(mode);
            var historical = simulation.state().residents().get(1).decisionTrace();
            var expectedAction = switch (mode) {
                case "mixed-pressure", "overridden-pressure" -> DecisionTrace.Action.COMPLY_UNDER_PRESSURE;
                case "support" -> DecisionTrace.Action.SEEK_SUPPORT;
                default -> DecisionTrace.Action.ACCEPT_PROPOSAL;
            };
            assertEquals(expectedAction, historical.entries().getFirst().action(), mode);
            if (mode.equals("help")) assertEquals(DecisionTrace.Reason.ACCEPTING_HELP, historical.entries().getFirst().reason());
            if (mode.equals("trusted")) assertEquals(DecisionTrace.Reason.TRUSTED_REQUEST, historical.entries().getFirst().reason());
            simulation.configureAutonomy(1, AutonomySystem.Context.neutral());
            SocialState snapshot = simulation.state();
            Path file = directory.resolve("historical-" + mode + ".json");
            SocialStateStore.save(file, snapshot);
            SocialState loaded = SocialStateStore.load(file);
            assertEquals(snapshot, loaded, mode);
            assertEquals(historical, loaded.residents().get(1).decisionTrace());
            SocialSimulation resumed = SocialSimulation.restore(loaded);
            simulation.advance(5); resumed.advance(5);
            assertEquals(simulation.state(), resumed.state(), mode);
        }
    }

    @Test
    void latestAppraisalDoesNotRequireItsResponseToRemainInTheBoundedTail() throws IOException {
        SocialSimulation simulation = responded("ordinary");
        simulation.advance(40); // No new initiative before the fixture's social cooldown of 100.
        SocialState state = simulation.state();
        var recipient = state.residents().get(1);
        assertEquals(1, recipient.lastDecision().proposalId());
        assertEquals(DecisionTrace.CAPACITY, recipient.decisionTrace().entries().size());
        assertTrue(recipient.decisionTrace().entries().stream().noneMatch(entry -> entry.proposalId() == 1));
        Path file = directory.resolve("evicted-response.json");
        SocialStateStore.save(file, state);
        assertEquals(state, SocialStateStore.load(file));
    }

    @Test
    void infeasibleResponseDoesNotInventItsMissingPriorEconomicPreference() throws IOException {
        SocialSimulation simulation = fixture(List.of(Inventory.EMPTY, new Inventory(2, 0)), false);
        assertEquals(SocialInteraction.Outcome.REFUSED, simulation.interact(new SocialInteraction.Proposal(
                1, 0, 1, Inventory.EMPTY, new Inventory(1, 0))));
        for (boolean willing : List.of(false, true)) {
            Path file = directory.resolve("infeasible-" + willing + ".json");
            SocialStateStore.save(file, simulation.state());
            JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            // Exercise both valid representations of INFEASIBLE explicitly; the current
            // runtime rejects infeasible proposals before appraisal and did not emit these.
            response(root).addProperty("reason", "INFEASIBLE");
            var decision = recipient(root).getAsJsonObject("lastDecision");
            decision.addProperty("reason", "INFEASIBLE");
            decision.addProperty("economicallyWilling", willing);
            Files.writeString(file, root.toString());
            var loaded = SocialStateStore.load(file);
            assertEquals(willing, loaded.residents().get(1).lastDecision().economicallyWilling());
            Path roundTrip = directory.resolve("infeasible-roundtrip-" + willing + ".json");
            SocialStateStore.save(roundTrip, loaded);
            assertEquals(loaded, SocialStateStore.load(roundTrip));
        }
    }

    private void rejectMutation(SocialState state, String name, Consumer<JsonObject> mutation) throws IOException {
        Path file = directory.resolve(name + ".json");
        SocialStateStore.save(file, state);
        JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        mutation.accept(root);
        String corrupted = root.toString();
        Files.writeString(file, corrupted);
        assertThrows(IOException.class, () -> SocialStateStore.load(file));
        assertEquals(corrupted, Files.readString(file));
    }

    private static SocialSimulation responded(String mode) {
        boolean request = mode.equals("overridden-pressure") || mode.equals("support") || mode.equals("trusted");
        SocialSimulation simulation = fixture(request
                ? List.of(Inventory.EMPTY, mode.equals("trusted") ? new Inventory(5, 5) : new Inventory(2, 0))
                : List.of(new Inventory(5, 0), new Inventory(0, 5)), mode.equals("trusted"));
        if (!mode.equals("ordinary")) {
            var context = mode.equals("trusted")
                    ? new AutonomySystem.Context(0, .5, .5, 0, 0, .5, .9, .5)
                    : new AutonomySystem.Context(0, .5, .5, 1, 1, mode.equals("support") ? .8 : 0, .5, .5);
            simulation.configureAutonomy(1, context);
        }
        var proposal = new SocialInteraction.Proposal(1, 0, 1,
                request ? Inventory.EMPTY : new Inventory(1, 0),
                mode.equals("help") ? Inventory.EMPTY : request ? new Inventory(1, 0) : new Inventory(0, 1));
        assertEquals(mode.equals("support") ? SocialInteraction.Outcome.REFUSED : SocialInteraction.Outcome.ACCEPTED,
                simulation.interact(proposal), mode);
        return simulation;
    }

    private static SocialSimulation fixture(List<Inventory> inventories, boolean lowCooperation) {
        List<Resident> residents = new ArrayList<>();
        int food = 0, water = 0;
        for (int id = 0; id < inventories.size(); id++) {
            var inventory = inventories.get(id);
            food += inventory.food(); water += inventory.water();
            var beliefs = lowCooperation && id == 1
                    ? BeliefSystem.empty().observe(BeliefSystem.Topic.COOPERATION, -1, 0) : BeliefSystem.empty();
            residents.add(new Resident(id, new Position(0, id), .2, .2, .1, 1, inventory,
                    PersonalMemory.empty(id), KnowledgeBase.empty(), RelationshipGraph.empty(), beliefs,
                    ReflectionSystem.empty(), List.of(), 100, "FIXTURE"));
        }
        long gathers = (food + water + 1) / 2;
        return SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION, 42, 0, 42, gathers + 1, 1,
                Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, new Position(15, 15), 100 - food),
                        new Patch(1, Resource.WATER, new Position(14, 15), 100 - water)),
                new Ledger(100, 100, food, water, 0, 0),
                new Metrics(0, gathers, 0, 0, 0, 0, 0, 0, 0), List.of()));
    }

    private static JsonObject recipient(JsonObject root) {
        return root.getAsJsonObject("state").getAsJsonArray("residents").get(1).getAsJsonObject();
    }
    private static JsonObject response(JsonObject root) {
        return recipient(root).getAsJsonObject("decisionTrace").getAsJsonArray("entries").get(0).getAsJsonObject();
    }

    private void invalid(Consumer<JsonObject> mutation) throws IOException {
        SocialSimulation simulation = SocialSimulation.create(19, 10);
        simulation.tick(); // First choices cannot consume anything: all starting inventories are empty.
        Path path = directory.resolve("invalid.json");
        SocialStateStore.save(path, simulation.state());
        JsonObject root = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        mutation.accept(root);
        String corrupted = root.toString();
        Files.writeString(path, corrupted);
        assertThrows(IOException.class, () -> SocialStateStore.load(path));
        assertEquals(corrupted, Files.readString(path));
    }
    private static JsonObject person(JsonObject root) { return root.getAsJsonObject("state").getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static JsonObject trace(JsonObject root) { return person(root).getAsJsonObject("decisionTrace"); }
    private static JsonObject first(JsonObject root) { return trace(root).getAsJsonArray("entries").get(0).getAsJsonObject(); }
}
