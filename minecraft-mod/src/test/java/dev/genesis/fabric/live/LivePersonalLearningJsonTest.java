package dev.genesis.fabric.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.agent.AgentEquipment;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.PersonalPolicyAdapter;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

/** Hand-weighted pure codec fixtures only; no Minecraft execution or trained-model learning claim. */
class LivePersonalLearningJsonTest {
    private static final String ID = "resident-1";
    private static final Position HOME = new Position(0, 64, 0);
    private static final Needs NEEDS = new Needs(20, 20, 20, 100);
    private static final AgentEquipment.Snapshot EQUIPMENT = AgentEquipment.observed(Map.of());

    private record Fixture(PersonalLearning.State fresh, PersonalLearning.State pending, AgentExperience.State accepted) { }
    private record Saved(PersonalLearning.State personalLearning) { }

    private static Fixture fixture(boolean second) {
        AgentPolicy base = second ? CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()])
                : CandidatePolicy.fromWeights(new double[CandidatePolicy.FEATURES.size()]);
        var adapter = new PersonalPolicyAdapter(base); var fresh = adapter.fresh(ID, 0); var memory = AgentExperience.empty(ID);
        var view = new Observation("codec-fixture-lease", ID, 0, 1, HOME, NEEDS, Map.of(), List.of(), "IDLE",
                new Feedback("AGENT", 0, "NONE", "explicit codec fixture"), memory, EQUIPMENT);
        var selected = adapter.select(view, fresh);
        var accepted = AgentExperience.begin(memory, view, selected.decision().intent(), adapter.contract().controllerId(), body(1, 100));
        return new Fixture(fresh, PersonalLearning.accept(fresh, selected.receipt(), accepted), accepted);
    }

    private static AgentExperience.Body body(long tick, double health) {
        return new AgentExperience.Body(tick, HOME, new Needs(20, 20, 20, health), Map.of(), EQUIPMENT);
    }
    private static JsonObject json(PersonalLearning.State state) { return LivePersonalLearningJson.json(state).getAsJsonObject(); }
    private static JsonObject receipt(JsonObject value) { return value.getAsJsonObject("pending").getAsJsonObject("receipt"); }
    private static JsonObject acceptedBody(JsonObject value) { return value.getAsJsonObject("pending").getAsJsonObject("acceptedBody"); }
    private static JsonObject observedBody(JsonObject value) { return receipt(value).getAsJsonObject("observedBody"); }

    @Test void explicitNullStaysDisabledAndMissingOrNonObjectsFail() {
        assertSame(JsonNull.INSTANCE, LivePersonalLearningJson.json(null));
        assertNull(LivePersonalLearningJson.read(JsonNull.INSTANCE));
        assertNull(LivePersonalLearningJson.read(JsonNull.INSTANCE, ID, 0, 0, true, AgentExperience.empty(ID)));
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(null));
        for (String invalid : List.of("false", "1", "\"disabled\"", "[]", "{}"))
            assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(JsonParser.parseString(invalid)));
    }

    @Test void registeredAdapterPreservesTheVersionInTypedSnapshotFields() {
        var gson = new com.google.gson.GsonBuilder().serializeNulls()
                .registerTypeAdapter(PersonalLearning.State.class, new LivePersonalLearningJson.Adapter()).create();
        var state = fixture(true).pending(); var saved = new Saved(state);
        JsonObject value = gson.toJsonTree(saved).getAsJsonObject();
        assertEquals(json(state), value.get("personalLearning"));
        assertEquals(saved, gson.fromJson(value, Saved.class));
        assertEquals(new Saved(null), gson.fromJson(gson.toJson(new Saved(null)), Saved.class));
        value.getAsJsonObject("personalLearning").addProperty("unexpected", true);
        assertThrows(RuntimeException.class, () -> gson.fromJson(value, Saved.class));
    }

    @Test void bothFamiliesFreshPendingAndResolvedStatesRoundTripExactly() {
        for (boolean second : List.of(false, true)) {
            var f = fixture(second);
            var finished = AgentExperience.finish(f.accepted(), 1, body(20, 100), "COMPLETED");
            var learned = PersonalLearning.apply(f.pending(), PersonalLearning.propose(f.pending(), finished)).state();
            for (var state : List.of(f.fresh(), f.pending(), learned)) {
                JsonObject source = json(state), before = source.deepCopy();
                var restored = LivePersonalLearningJson.read(source, ID, 20, 1, false, state == f.pending() ? f.accepted() : finished);
                assertEquals(state, restored); assertEquals(state.sha256(), restored.sha256());
                assertEquals(before, source); assertEquals(source, json(restored));
                assertEquals(1, source.get("version").getAsInt());
            }
            assertEquals(1, learned.updates()); assertNull(learned.pending());
        }
    }

    @Test void unknownRulesRemainReadableFrozenAndCanBecomePermanentlyDead() {
        var f = fixture(true); var known = f.pending().contract();
        var unknown = new PersonalLearning.Contract(known.modelVersion(), known.baseHash(), known.featureHash(), known.featureCount(), "a".repeat(64));
        var changed = withContract(f.pending(), unknown);
        var restored = LivePersonalLearningJson.read(json(changed), ID, 20, 1, false, f.accepted());
        assertEquals(changed, restored); assertEquals(changed.sha256(), restored.sha256());
        assertFalse(PersonalLearning.compatible(restored.contract()));
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.fresh(ID, unknown, 1));
        var completed = AgentExperience.finish(f.accepted(), 1, body(20, 100), "COMPLETED");
        assertThrows(IllegalArgumentException.class, () -> PersonalLearning.propose(restored, completed));
        var dead = PersonalLearning.terminate(restored);
        var died = AgentExperience.finish(f.accepted(), 1, body(20, 0), "DIED");
        var decodedDead = LivePersonalLearningJson.read(json(dead), ID, 20, 1, true, died);
        assertEquals(dead, decodedDead); assertEquals(dead.sha256(), decodedDead.sha256());
        assertSame(decodedDead, PersonalLearning.terminate(decodedDead));
        assertEquals(restored.residual(), decodedDead.residual()); assertEquals(restored.pending(), decodedDead.pending());
    }

    @Test void unknownFamilyFeaturesAndBaseArePreservedWithoutClaimingArtifactCompatibility() {
        var f = fixture(false); var c = f.fresh().contract();
        for (var contract : List.of(
                new PersonalLearning.Contract(16, c.baseHash(), c.featureHash(), c.featureCount(), c.ruleHash()),
                new PersonalLearning.Contract(c.modelVersion(), c.baseHash(), "b".repeat(64), c.featureCount(), c.ruleHash()),
                new PersonalLearning.Contract(c.modelVersion(), "c".repeat(64), c.featureHash(), c.featureCount(), c.ruleHash()))) {
            var saved = withContract(f.fresh(), contract);
            assertEquals(saved, LivePersonalLearningJson.read(json(saved), ID, 0, 0, false, AgentExperience.empty(ID)));
            assertNotEquals(c, contract);
        }
        // executable semantics alone are deliberately insufficient to identify the actual attached weights.
        assertTrue(PersonalLearning.compatible(new PersonalLearning.Contract(c.modelVersion(), "c".repeat(64), c.featureHash(), c.featureCount(), c.ruleHash())));
    }

    @Test void everyFixedObjectRejectsMissingAndAdditionalFieldsAndAuthorityTokens() {
        JsonObject valid = json(fixture(true).pending());
        for (int index = 0; index < fixedObjects(valid).size(); index++) {
            int at = index;
            for (String field : new ArrayList<>(fixedObjects(valid).get(index).keySet()))
                invalid(value -> fixedObjects(value).get(at).remove(field));
            invalid(value -> fixedObjects(value).get(at).addProperty("unexpected", true));
        }
        invalid(value -> receipt(value).addProperty("token", "must-not-survive"));
        invalid(value -> receipt(value).getAsJsonObject("action").addProperty("token", "old-lease"));
        invalid(value -> value.add("pending", new JsonArray()));
        invalid(value -> value.add("contract", JsonNull.INSTANCE));
        invalid(value -> receipt(value).add("observedBody", JsonNull.INSTANCE));
    }

    @Test void integerCoercionsFractionsOverflowAndUnsupportedVersionsFail() {
        for (String wrong : List.of("\"1\"", "true", "1.5", "-1", "9223372036854775808")) {
            invalid(value -> value.add("revision", JsonParser.parseString(wrong)));
            invalid(value -> receipt(value).add("sequence", JsonParser.parseString(wrong)));
            invalid(value -> acceptedBody(value).add("tick", JsonParser.parseString(wrong)));
        }
        for (String wrong : List.of("\"1\"", "true", "1.5", "0", "2", "2147483648"))
            invalid(value -> value.add("version", JsonParser.parseString(wrong)));
        invalid(value -> value.getAsJsonObject("contract").addProperty("featureCount", PersonalLearning.MAX_FEATURES + 1));
        invalid(value -> value.getAsJsonObject("contract").addProperty("modelVersion", 17));
        invalid(value -> value.addProperty("updates", 10001));
        invalid(value -> value.addProperty("status", "UNKNOWN"));
        invalid(value -> value.addProperty("lastUpdateHash", "A".repeat(64)));
        invalid(value -> value.getAsJsonObject("contract").addProperty("baseHash", "f".repeat(65)));
    }

    @Test void vectorAndScoreBoundsRejectCoercionNanInfinityAndTotalInfluenceOverflow() {
        for (String wrong : List.of("\"0\"", "false", "1e400", "2")) {
            invalid(value -> value.getAsJsonArray("residual").set(0, JsonParser.parseString(wrong)));
            invalid(value -> receipt(value).getAsJsonArray("features").set(0, JsonParser.parseString(wrong)));
        }
        invalid(value -> value.getAsJsonArray("residual").set(0, new com.google.gson.JsonPrimitive(Double.NaN)));
        invalid(value -> receipt(value).addProperty("baseScore", Double.NEGATIVE_INFINITY));
        invalid(value -> receipt(value).addProperty("baseScore", "0"));
        invalid(value -> receipt(value).addProperty("baseScore", 1_000_000_001d));
        invalid(value -> value.getAsJsonArray("residual").remove(0));
        invalid(value -> receipt(value).getAsJsonArray("features").add(0));
        invalid(value -> { value.getAsJsonArray("residual").set(0, new com.google.gson.JsonPrimitive(.1));
            value.getAsJsonArray("residual").set(1, new com.google.gson.JsonPrimitive(.1)); });
        invalid(value -> value.getAsJsonArray("residual").set(0, JsonNull.INSTANCE));
    }

    @Test void bodyEquipmentAndActionUseExistingStrictParsers() {
        invalid(value -> observedBody(value).getAsJsonObject("needs").addProperty("health", "100"));
        invalid(value -> observedBody(value).getAsJsonObject("needs").addProperty("thirst", 101));
        invalid(value -> acceptedBody(value).getAsJsonObject("position").addProperty("y", 2048));
        invalid(value -> acceptedBody(value).getAsJsonObject("position").addProperty("x", 0.5));
        invalid(value -> observedBody(value).getAsJsonObject("cargo").addProperty("minecraft:oak_log", 0));
        invalid(value -> observedBody(value).getAsJsonObject("cargo").addProperty("minecraft:oak_log", "1"));
        invalid(value -> observedBody(value).getAsJsonObject("equipment").addProperty("known", "true"));
        invalid(value -> observedBody(value).getAsJsonObject("equipment").getAsJsonObject("remainingUses").addProperty("minecraft:wooden_hoe", 60));
        invalid(value -> receipt(value).getAsJsonObject("action").addProperty("kind", "SPAWN_ITEMS"));
        invalid(value -> receipt(value).getAsJsonObject("action").addProperty("count", 1));
    }

    @Test void contextRejectsOtherLivesFutureEvidenceAndMissingOrChangedAcceptedEpisode() {
        var f = fixture(true); var value = json(f.pending());
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(value, "resident-2", 20, 1, false, f.accepted()));
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(value, ID, 0, 1, false, f.accepted()));
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(value, ID, 20, 0, false, f.accepted()));
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(value, ID, 20, 1, false, AgentExperience.empty(ID)));
        invalid(v -> receipt(v).addProperty("ownerId", "resident-2"));
        invalid(v -> receipt(v).addProperty("expectedRevision", 1));
        invalid(v -> receipt(v).getAsJsonObject("contract").addProperty("baseHash", "d".repeat(64)));
        invalid(v -> observedBody(v).getAsJsonObject("needs").addProperty("hunger", 21));
        invalid(v -> acceptedBody(v).getAsJsonObject("needs").addProperty("fatigue", 21));
        var e = f.accepted().episodes().getFirst();
        var otherController = new AgentExperience.State(ID, List.of(new AgentExperience.Episode(e.sequence(), "external", e.before(), e.action(), e.accepted(), e.after(), e.result())));
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(value, ID, 20, 1, false, otherController));
    }

    @Test void deadPendingIsRetainedButCannotMasqueradeAsLivingOrUnfinished() {
        var f = fixture(true); var dead = PersonalLearning.terminate(f.pending());
        var died = AgentExperience.finish(f.accepted(), 1, body(20, 0), "DIED");
        assertEquals(dead, LivePersonalLearningJson.read(json(dead), ID, 20, 1, true, died));
        // Economic after-state may already record COMPLETED before the native death callback overlays the same write.
        var completedBeforeDeath = AgentExperience.finish(f.accepted(), 1, body(20, 100), "COMPLETED");
        assertEquals(dead, LivePersonalLearningJson.read(json(dead), ID, 20, 1, true, completedBeforeDeath));
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(json(dead), ID, 20, 1, false, died));
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(json(f.pending()), ID, 20, 1, true, died));
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(json(dead), ID, 20, 1, true, f.accepted()));
        var deadFresh = PersonalLearning.terminate(f.fresh());
        assertEquals(deadFresh, LivePersonalLearningJson.read(json(deadFresh), ID, 0, 0, true, AgentExperience.empty(ID)));
    }

    @Test void retainedCancelledEpisodeRemainsValidAfterAnOperatorAddsAnotherEpisode() {
        var f = fixture(true); var cancelled = AgentExperience.finish(f.accepted(), 1, body(5, 100), "CANCELLED");
        var view = new Observation("later-operator-lease", ID, 6, 2, HOME, NEEDS, Map.of(), List.of(), "IDLE",
                new Feedback("AGENT", 1, "CANCELLED", "operator fixture"), cancelled, EQUIPMENT);
        var later = AgentExperience.begin(cancelled, view, new Intent(view.token(), 2, Kind.WAIT, null),
                f.pending().contract().controllerId(), body(6, 100));
        assertEquals(f.pending(), LivePersonalLearningJson.read(json(f.pending()), ID, 6, 2, false, later));
        assertEquals(PersonalLearning.Disposition.SKIPPED_CANCELLED, PersonalLearning.propose(f.pending(), later).disposition());
    }

    @Test void parsedVectorsAreImmutableAndSourceMutationCannotAlterSavedState() {
        var f = fixture(true); var value = json(f.pending()); var restored = LivePersonalLearningJson.read(value);
        String hash = restored.sha256();
        assertThrows(UnsupportedOperationException.class, () -> restored.residual().set(0, .1));
        assertThrows(UnsupportedOperationException.class, () -> restored.pending().receipt().features().set(0, .1));
        value.getAsJsonArray("residual").set(0, new com.google.gson.JsonPrimitive(.1));
        receipt(value).getAsJsonArray("features").set(0, new com.google.gson.JsonPrimitive(.5));
        assertEquals(hash, restored.sha256()); assertEquals(f.pending(), restored);
    }

    private static PersonalLearning.State withContract(PersonalLearning.State state, PersonalLearning.Contract contract) {
        PersonalLearning.Pending pending = null;
        if (state.pending() != null) {
            var r = state.pending().receipt();
            pending = new PersonalLearning.Pending(new PersonalLearning.Receipt(r.ownerId(), contract, r.expectedRevision(), r.sequence(),
                    r.observedBody(), r.action(), r.features(), r.baseScore()), state.pending().acceptedBody());
        }
        return new PersonalLearning.State(state.ownerId(), contract, state.revision(), state.lastResolvedSequence(), state.updates(),
                state.status(), state.residual(), pending, state.lastUpdateHash());
    }

    private static List<JsonObject> fixedObjects(JsonObject value) {
        var result = new ArrayList<JsonObject>(List.of(value, value.getAsJsonObject("contract"), value.getAsJsonObject("pending"),
                receipt(value), receipt(value).getAsJsonObject("contract"), receipt(value).getAsJsonObject("action")));
        for (var body : List.of(observedBody(value), acceptedBody(value))) {
            result.add(body); result.add(body.getAsJsonObject("position")); result.add(body.getAsJsonObject("needs")); result.add(body.getAsJsonObject("equipment"));
        }
        return result;
    }
    private static void invalid(Consumer<JsonObject> edit) {
        var f = fixture(true); var value = json(f.pending()); edit.accept(value);
        assertThrows(IllegalArgumentException.class, () -> LivePersonalLearningJson.read(value, ID, 20, 1, false, f.accepted()));
    }
}
