package dev.genesis.persistence;

import com.google.gson.JsonElement;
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

class SocialDecisionStoreTest {
    @TempDir Path directory;

    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test
    void pressureAndMixedMotivesRoundTripWithoutReplayingTransfersOrRewritingPastContext() throws IOException {
        for (boolean economicallyWilling : List.of(false, true)) {
            SocialSimulation original = pressured(economicallyWilling);
            SocialState committed = original.state();
            assertEquals(economicallyWilling, committed.residents().get(1).lastDecision().economicallyWilling());
            original.configureAutonomy(1, AutonomySystem.Context.neutral());
            SocialState snapshot = original.state();
            Path file = directory.resolve("decision-" + economicallyWilling + ".json");
            SocialStateStore.save(file, snapshot);
            SocialState loaded = SocialStateStore.load(file);
            assertEquals(snapshot, loaded);
            assertEquals(AutonomySystem.Context.neutral(), loaded.residents().get(1).autonomy());
            assertEquals(0.9, loaded.residents().get(1).lastDecision().contextAtDecision().perceivedThreat());
            SocialSimulation restored = SocialSimulation.restore(loaded);
            assertEquals(SocialInteraction.Outcome.DUPLICATE, restored.interact(proposal(economicallyWilling)));
            assertEquals(snapshot, restored.state());
            original.advance(5);
            restored.advance(5);
            assertEquals(original.state(), restored.state());
            assertEquals(0, restored.state().residents().get(0).relationships().get(1).gratitude());
            assertEquals(0, restored.state().residents().get(1).relationships().get(0).trust());
        }
    }

    @Test
    void recordedPressureCannotBeReclassifiedAsGiftInCountersWhileKeepingTotalOperations() throws IOException {
        assertInvalid(root -> {
            JsonObject metrics = state(root).getAsJsonObject("metrics");
            metrics.addProperty("pressuredTransfers", 0);
            metrics.addProperty("gifts", 1);
        });
        // Even if the short global event ring has been discarded, retained memories still count.
        assertInvalid(root -> {
            state(root).getAsJsonArray("events").remove(1);
            JsonObject metrics = state(root).getAsJsonObject("metrics");
            metrics.addProperty("pressuredTransfers", 0);
            metrics.addProperty("gifts", 1);
        });
    }

    @Test
    void pressureEventRequiresCounterpartAndNonzeroTransferInEveryRetainedCopy() throws IOException {
        assertInvalid(root -> mutatePressureEvents(root, event -> event.addProperty("target", -1)));
        assertInvalid(root -> mutatePressureEvents(root, event -> {
            event.addProperty("food", 0);
            event.addProperty("water", 0);
        }));
        // Editing only one copy cannot silently change a resident's account of the same event.
        assertInvalid(root -> state(root).getAsJsonArray("events").get(1).getAsJsonObject().addProperty("food", 2));
    }

    @Test
    void savedDecisionRequiresExistingParticipantsPastTimeAndProcessedOperation() throws IOException {
        assertInvalid(root -> decision(root).addProperty("proposalId", 2));
        assertInvalid(root -> decision(root).addProperty("tick", 1));
        assertInvalid(root -> decision(root).addProperty("counterpartId", 1));
        assertInvalid(root -> decision(root).getAsJsonObject("contextAtDecision").addProperty("sourceId", 31));
        assertInvalid(root -> decision(root).getAsJsonObject("contextAtDecision").addProperty("sourceId", 1));
        assertInvalid(root -> recipient(root).getAsJsonObject("autonomy").addProperty("sourceId", 31));
        assertInvalid(root -> decision(root).remove("contextAtDecision"));
        assertInvalid(root -> decision(root).addProperty("reason", "NOT_A_REASON"));
    }

    @Test
    void forgedVoluntaryLabelCannotHideCapturedPressureOrImpossibleEmptyDecision() throws IOException {
        assertInvalid(root -> {
            JsonObject decision = decision(root);
            decision.addProperty("choice", "VOLUNTARY");
            decision.addProperty("reason", "BENEFICIAL_EXCHANGE");
            decision.addProperty("economicallyWilling", true);
        });
        assertInvalid(root -> {
            JsonObject decision = decision(root);
            decision.addProperty("choice", "NONE");
            decision.addProperty("reason", "NONE");
        });
    }

    @Test
    void versionOneCannotSmugglePressureEventsThroughMigration() throws IOException {
        assertInvalid(root -> {
            root.addProperty("schemaVersion", 1);
            state(root).addProperty("schemaVersion", 1);
            state(root).remove("lifecycle");
            state(root).remove("dynamics");
            state(root).getAsJsonObject("metrics").remove("pressuredTransfers");
            for (JsonElement item : state(root).getAsJsonArray("residents")) {
                JsonObject resident = item.getAsJsonObject();
                resident.remove("biology");
                resident.remove("autonomy");
                resident.remove("lastDecision");
            }
        });
    }

    private void assertInvalid(Consumer<JsonObject> mutate) throws IOException {
        Path path = directory.resolve("invalid.json");
        SocialStateStore.save(path, pressured(false).state());
        JsonObject root = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
        mutate.accept(root);
        String malformed = root.toString();
        Files.writeString(path, malformed);
        assertThrows(IOException.class, () -> SocialStateStore.load(path));
        assertEquals(malformed, Files.readString(path));
    }

    private static JsonObject state(JsonObject root) { return root.getAsJsonObject("state"); }
    private static JsonObject recipient(JsonObject root) {
        return state(root).getAsJsonArray("residents").get(1).getAsJsonObject();
    }
    private static JsonObject decision(JsonObject root) { return recipient(root).getAsJsonObject("lastDecision"); }

    private static void mutatePressureEvents(JsonElement node, Consumer<JsonObject> mutate) {
        if (node.isJsonArray()) {
            node.getAsJsonArray().forEach(child -> mutatePressureEvents(child, mutate));
        } else if (node.isJsonObject()) {
            JsonObject object = node.getAsJsonObject();
            if (object.has("kind") && "PRESSURED_TRANSFER".equals(object.get("kind").getAsString())) mutate.accept(object);
            object.entrySet().forEach(entry -> mutatePressureEvents(entry.getValue(), mutate));
        }
    }

    private static SocialInteraction.Proposal proposal(boolean barter) {
        return new SocialInteraction.Proposal(1, 0, 1, barter ? new Inventory(1, 0) : Inventory.EMPTY,
                barter ? new Inventory(0, 1) : new Inventory(1, 0));
    }

    private static SocialSimulation pressured(boolean barter) {
        List<Inventory> inventories = barter ? List.of(new Inventory(5, 0), new Inventory(0, 5))
                : List.of(Inventory.EMPTY, new Inventory(2, 0));
        List<Resident> residents = new ArrayList<>();
        int food = 0, water = 0;
        for (int i = 0; i < inventories.size(); i++) {
            Inventory inventory = inventories.get(i);
            food += inventory.food();
            water += inventory.water();
            residents.add(new Resident(i, new Position(7, 7 + i), 0.2, 0.2, 0.1, 1, inventory,
                    PersonalMemory.empty(i), KnowledgeBase.empty(), RelationshipGraph.empty(),
                    BeliefSystem.empty(), ReflectionSystem.empty(), List.of(), 100, "FIXTURE"));
        }
        long gathers = (food + water + 1) / 2;
        SocialSimulation simulation = SocialSimulation.restore(new SocialState(SocialState.SCHEMA_VERSION,
                42, 0, 42, gathers + 1, 1, Condition.ABUNDANT, true, residents,
                List.of(new Patch(0, Resource.FOOD, new Position(0, 0), 100 - food),
                        new Patch(1, Resource.WATER, new Position(15, 15), 100 - water)),
                new Ledger(100, 100, food, water, 0, 0),
                new Metrics(0, gathers, 0, 0, 0, 0, 0, 0, 0), List.of()));
        simulation.configureAutonomy(1, new AutonomySystem.Context(0, 0.5, 0.5, 0.9, 0.9, 0, 0.5, 0.5));
        assertEquals(SocialInteraction.Outcome.ACCEPTED, simulation.interact(proposal(barter)));
        return simulation;
    }
}
