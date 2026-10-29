package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonSerializer;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.PersonalLearning;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.lang.reflect.Type;

/** Strict saved shapes only. A readable contract does not authorize its model, selection or learning. */
public final class LivePersonalLearningJson {
    public static final int VERSION = 1;
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final Set<String> FIELDS = Set.of("version", "ownerId", "contract", "revision", "lastResolvedSequence",
            "updates", "status", "residual", "pending", "lastUpdateHash");
    private static final Set<String> CONTRACT = Set.of("modelVersion", "baseHash", "featureHash", "featureCount", "ruleHash");
    private static final Set<String> RECEIPT = Set.of("ownerId", "contract", "expectedRevision", "sequence",
            "observedBody", "action", "features", "baseScore");

    private LivePersonalLearningJson() { }

    /** Register on the native snapshot Gson; contextual owner/life checks still belong to its validator. */
    public static final class Adapter implements JsonSerializer<PersonalLearning.State>, JsonDeserializer<PersonalLearning.State> {
        @Override public JsonElement serialize(PersonalLearning.State state, Type type, com.google.gson.JsonSerializationContext context) {
            return json(state);
        }
        @Override public PersonalLearning.State deserialize(JsonElement value, Type type, com.google.gson.JsonDeserializationContext context) {
            return read(value);
        }
    }

    /** null means never enabled/migrated disabled, not permission to discard an existing saved state. */
    public static JsonElement json(PersonalLearning.State state) {
        if (state == null) return JsonNull.INSTANCE;
        JsonObject value = JSON.toJsonTree(state).getAsJsonObject();
        value.addProperty("version", VERSION);
        return value;
    }

    /** Preserve shape-valid incompatible contracts. Runtime must compare the complete verified adapter contract. */
    public static PersonalLearning.State read(JsonElement input) {
        if (input == null) throw invalid("missing explicit personalLearning field");
        if (input.isJsonNull()) return null;
        JsonObject value = object(input, FIELDS);
        integer(value.get("version"), VERSION, VERSION);
        var contract = contract(value.get("contract"));
        PersonalLearning.Status status;
        try { status = PersonalLearning.Status.valueOf(string(value.get("status"), 16)); }
        catch (IllegalArgumentException invalidStatus) { throw invalid("unknown personal status"); }
        var pending = value.get("pending").isJsonNull() ? null : pending(value.get("pending"));
        return new PersonalLearning.State(string(value.get("ownerId"), 64), contract,
                integer(value.get("revision"), 0, Long.MAX_VALUE),
                integer(value.get("lastResolvedSequence"), 0, Long.MAX_VALUE - 1),
                (int) integer(value.get("updates"), 0, PersonalLearning.MAX_UPDATES), status,
                vector(value.get("residual"), contract.featureCount(), PersonalLearning.MAX_L1 + 1e-12),
                pending, string(value.get("lastUpdateHash"), 64));
    }

    public static PersonalLearning.State read(JsonElement input, String ownerId, long tick, long sequence,
                                               boolean dead, AgentExperience.State memory) {
        var state = read(input);
        validate(state, ownerId, tick, sequence, dead, memory);
        return state;
    }

    /** Cross-check saved personal evidence against its own physical life; no compatibility or gradient work. */
    public static void validate(PersonalLearning.State state, String ownerId, long tick, long sequence,
                                boolean dead, AgentExperience.State memory) {
        if (state == null) return;
        require(tick >= 0 && sequence >= 0 && sequence < Long.MAX_VALUE, "invalid world clock/sequence");
        require(state.ownerId().equals(ownerId), "personal state belongs to another resident");
        require(state.lastResolvedSequence() <= sequence, "resolved sequence is in the future");
        require((state.status() == PersonalLearning.Status.DEAD) == dead, "personal and physical terminal states differ");
        if (memory == null) throw invalid("missing own physical experience");
        AgentExperience.validate(memory, ownerId, tick, sequence);
        if (!memory.episodes().isEmpty()) {
            var latest = memory.episodes().getLast();
            boolean latestDeath = "DIED".equals(latest.result()) || latest.after() != null && latest.after().needs().health() == 0;
            require(dead || !latestDeath, "living personal state has terminal own memory");
            require(!dead || !"ACCEPTED".equals(latest.result()), "dead life retains an unfinished physical episode");
        }
        if (state.pending() == null) return;
        var pending = state.pending(); var receipt = pending.receipt();
        require(receipt.sequence() <= sequence && receipt.observedBody().tick() <= tick && pending.acceptedBody().tick() <= tick,
                "pending receipt/body is from the future");
        var episode = memory.episodes().stream().filter(entry -> entry.sequence() == receipt.sequence()).findFirst()
                .orElseThrow(() -> invalid("exact pending personal episode is missing"));
        require(episode.controllerId().equals(state.contract().controllerId()) && episode.action().equals(receipt.action())
                        && episode.before().body().equals(receipt.observedBody()) && episode.accepted().equals(pending.acceptedBody()),
                "pending receipt differs from accepted own physical evidence");
        boolean deathOutcome = "DIED".equals(episode.result()) || episode.after() != null && episode.after().needs().health() == 0;
        require(dead || !deathOutcome, "living personal state references death");
        require(!dead || !"ACCEPTED".equals(episode.result()), "dead life retains an unfinished physical episode");
    }

    private static PersonalLearning.Contract contract(JsonElement input) {
        JsonObject value = object(input, CONTRACT);
        return new PersonalLearning.Contract((int) integer(value.get("modelVersion"), 1, 16),
                string(value.get("baseHash"), 64), string(value.get("featureHash"), 64),
                (int) integer(value.get("featureCount"), 1, PersonalLearning.MAX_FEATURES), string(value.get("ruleHash"), 64));
    }

    private static PersonalLearning.Pending pending(JsonElement input) {
        JsonObject value = object(input, Set.of("receipt", "acceptedBody"));
        return new PersonalLearning.Pending(receipt(value.get("receipt")), LiveAgentExperienceJson.readCurrentBody(value.get("acceptedBody")));
    }

    private static PersonalLearning.Receipt receipt(JsonElement input) {
        JsonObject value = object(input, RECEIPT);
        var contract = contract(value.get("contract"));
        return new PersonalLearning.Receipt(string(value.get("ownerId"), 64), contract,
                integer(value.get("expectedRevision"), 0, Long.MAX_VALUE - 1),
                integer(value.get("sequence"), 1, Long.MAX_VALUE - 1),
                LiveAgentExperienceJson.readCurrentBody(value.get("observedBody")),
                LiveAgentExperienceJson.readCurrentAction(value.get("action")),
                vector(value.get("features"), contract.featureCount(), 1), decimal(value.get("baseScore"), 1_000_000_000));
    }

    private static List<Double> vector(JsonElement input, int length, double bound) {
        if (input == null || !input.isJsonArray()) throw invalid("expected a feature vector");
        JsonArray values = input.getAsJsonArray();
        if (length < 1 || length > PersonalLearning.MAX_FEATURES || values.size() != length)
            throw invalid("feature vector length differs from bounded contract");
        var result = new ArrayList<Double>(length);
        for (JsonElement value : values) result.add(decimal(value, bound));
        return result;
    }

    private static JsonObject object(JsonElement input, Set<String> fields) {
        if (input == null || !input.isJsonObject() || input.getAsJsonObject().size() != fields.size()
                || !input.getAsJsonObject().keySet().equals(fields)) throw invalid("missing or unexpected fields");
        return input.getAsJsonObject();
    }

    private static String string(JsonElement value, int maximum) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw invalid("expected a string");
        String text = value.getAsString();
        if (text.length() > maximum) throw invalid("string exceeds its bound");
        return text;
    }

    private static JsonPrimitive number(JsonElement value) {
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw invalid("expected a number");
        JsonPrimitive number = value.getAsJsonPrimitive();
        if (number.getAsString().length() > 64) throw invalid("numeric token exceeds its bound");
        return number;
    }

    private static long integer(JsonElement value, long minimum, long maximum) {
        try {
            long result = number(value).getAsBigDecimal().longValueExact();
            if (result < minimum || result > maximum) throw invalid("integer outside bounds");
            return result;
        } catch (ArithmeticException | NumberFormatException invalidNumber) {
            throw new IllegalArgumentException("Invalid personal learning: expected an exact integer", invalidNumber);
        }
    }

    private static double decimal(JsonElement value, double bound) {
        double result = number(value).getAsDouble();
        if (!Double.isFinite(result) || Math.abs(result) > bound) throw invalid("invalid bounded finite number");
        return result;
    }

    private static void require(boolean condition, String detail) { if (!condition) throw invalid(detail); }
    private static IllegalArgumentException invalid(String detail) { return new IllegalArgumentException("Invalid personal learning: " + detail); }
}
