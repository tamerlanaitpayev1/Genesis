package dev.genesis.fabric.live;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonNull;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentFood;
import dev.genesis.core.agent.AgentSpatialMemory;
import dev.genesis.core.agent.AgentPerception;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.biology.EnvironmentalBurden;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.production.Blueprint;
import dev.genesis.core.production.SmeltingCatalog;
import dev.genesis.core.production.ToolCatalog;
import dev.genesis.core.exchange.StockpileExchange;

import java.util.HashSet;
import java.util.EnumMap;
import java.util.Set;
import java.nio.charset.StandardCharsets;

/** Checks the exact saved shape before Gson can coerce values or fill absent fields with defaults. */
public final class LiveSnapshotValidator {
    // Current generators produce at most eight 12-cell shelters and one of each
    // development blueprint. Partial legacy plans remain readable within these bounds.
    private static final int MAX_SHELTER_CELLS = 96;
    private static final int MAX_DEVELOPMENT_CELLS = 28;
    private static final Set<String> V1_STATE_FIELDS = Set.of("version", "dimension", "stockpile", "tick", "paused",
            "residents", "shelterBlocks", "built", "replantSites", "initialItems", "produced", "consumed", "history");
    private static final Set<String> V2_STATE_FIELDS = extended(V1_STATE_FIELDS, "developing", "farmPlots",
            "developmentPlan", "developmentBuilt", "crafted");
    private static final Set<String> V3_STATE_FIELDS = extended(V2_STATE_FIELDS, "imported", "exported",
            "exchangeInput", "exchangeOutput", "exportReserves");
    private static final Set<String> V4_STATE_FIELDS = extended(V3_STATE_FIELDS, "origin", "relocation",
            "unusableTicks", "retiredBlocks");
    private static final Set<String> V5_STATE_FIELDS = extended(V4_STATE_FIELDS, "quarryCenter", "sawmill");
    private static final Set<String> V6_STATE_FIELDS = extended(V5_STATE_FIELDS, "smelter");
    private static final Set<String> V7_STATE_FIELDS = extended(V6_STATE_FIELDS, "society", "incidents");
    private static final Set<String> V8_STATE_FIELDS = extended(V7_STATE_FIELDS, "needs");
    private static final Set<String> V9_STATE_FIELDS = extended(V8_STATE_FIELDS, "autonomousDevelopment", "lastDevelopmentPlanTick");
    private static final Set<String> V10_STATE_FIELDS = extended(V9_STATE_FIELDS, "mechanicalPlan");
    private static final Set<String> V11_STATE_FIELDS = extended(V10_STATE_FIELDS, "controller", "controllerId");
    private static final Set<String> V12_STATE_FIELDS = extended(V11_STATE_FIELDS, "agentBlocks");
    private static final Set<String> V15_STATE_FIELDS = V12_STATE_FIELDS;
    private static final Set<String> STATE_FIELDS = extended(V15_STATE_FIELDS, "personalLearningEnabled");
    private static final Set<String> V1_RESIDENT_FIELDS = Set.of("id", "x", "y", "z", "hunger", "thirst", "fatigue",
            "health", "task", "target", "destination", "work", "stalled", "cargo", "lastDecision");
    private static final Set<String> V3_RESIDENT_FIELDS = extended(V1_RESIDENT_FIELDS, "tools", "recipe", "material");
    private static final Set<String> V6_RESIDENT_FIELDS = extended(V3_RESIDENT_FIELDS, "haul");
    private static final Set<String> V8_RESIDENT_FIELDS = extended(V6_RESIDENT_FIELDS, "careTarget");
    private static final Set<String> V10_RESIDENT_FIELDS = extended(V8_RESIDENT_FIELDS, "resourceMemory");
    private static final Set<String> V11_RESIDENT_FIELDS = extended(V10_RESIDENT_FIELDS, "agentSequence", "decisionSource", "actionResult");
    private static final Set<String> V12_RESIDENT_FIELDS = extended(V11_RESIDENT_FIELDS, "agentCount");
    private static final Set<String> V13_RESIDENT_FIELDS = extended(V12_RESIDENT_FIELDS, "agentExperience");
    private static final Set<String> V15_RESIDENT_FIELDS = extended(V13_RESIDENT_FIELDS, "witnessMemory", "environmentalBurden");
    private static final Set<String> V16_RESIDENT_FIELDS = extended(V15_RESIDENT_FIELDS, "personalLearning");
    private static final Set<String> RESIDENT_FIELDS = extended(V16_RESIDENT_FIELDS, "spatialMemory");
    private static final Set<String> V1_TASKS = Set.of("IDLE", "WOOD", "BERRIES", "LEAVES", "DEPOSIT", "TAKE_LOG",
            "TAKE_SAPLING", "BUILD", "PLANT", "EAT", "DRINK", "REST");
    private static final Set<String> V3_TASKS = extended(V1_TASKS, "TAKE_RECIPE", "CRAFT", "TAKE_HOE", "TAKE_AXE",
            "TAKE_BUILD", "BUILD_EXTRA", "TAKE_SEED", "PLANT_WHEAT", "TILL", "WHEAT", "SEEDS");
    private static final Set<String> RELOCATION_TASKS = Set.of("TAKE_MOVE_BUILD", "PLACE_MOVE_BUILD",
            "HAUL_TAKE", "HAUL_DEPOSIT", "ARRIVE");
    private static final Set<String> V4_TASKS = extended(V3_TASKS, RELOCATION_TASKS.toArray(String[]::new));
    private static final Set<String> V5_TASKS = extended(V4_TASKS, "TAKE_PICKAXE", "MINE");
    private static final Set<String> V6_TASKS = extended(V5_TASKS, "TAKE_TOOL", "TAKE_FURNACE", "PLACE_FURNACE");
    private static final Set<String> V7_TASKS = extended(V6_TASKS, "TAKE_CHILD_FOOD", "FEED_CHILD", "CHILD_FOLLOW", "FLEE", "TAKE_ESTATE");
    private static final Set<String> V9_TASKS = extended(V7_TASKS, "TAKE_BERRY", "PLANT_BERRY");
    private static final Set<String> V10_TASKS = extended(V9_TASKS, "TAKE_MECHANICAL", "PLACE_MECHANICAL", "TAKE_AID_FOOD", "FEED_ADULT");
    private static final Set<String> V11_TASKS = extended(V10_TASKS, "AGENT_MOVE");
    private static final Set<String> V12_TASKS = extended(V11_TASKS, "AGENT_WITHDRAW", "AGENT_CRAFT", "AGENT_PLACE");
    private static final Set<String> V14_TASKS = extended(V12_TASKS, "AGENT_EQUIP", "AGENT_MINE");
    private static final Set<String> V15_TASKS = extended(V14_TASKS, "AGENT_TILL", "AGENT_PLANT");
    private static final Set<String> TASKS = extended(V15_TASKS, "AGENT_EAT_CARRIED");
    private static final Set<String> V15_ACTIONS = Set.of("WAIT", "CANCEL", "MOVE", "HARVEST", "DRINK", "EAT",
            "DEPOSIT", "REST", "WITHDRAW", "CRAFT", "PLACE", "EQUIP", "TILL");
    private static final Set<String> AGENT_PLANTS = Set.of("minecraft:wheat_seeds", "minecraft:sweet_berries", "minecraft:oak_sapling");
    private static final Set<String> AGENT_BLOCKS = Set.of("minecraft:oak_log", "minecraft:oak_planks", "minecraft:crafting_table");
    // Freeze the old schema's domain even when the current production catalog grows.
    private static final Set<String> V5_TOOLS = Set.of(ProductionCatalog.WOODEN_HOE,
            ProductionCatalog.WOODEN_AXE, ProductionCatalog.WOODEN_PICKAXE);
    private static final Set<String> V5_RECIPES = Set.of(ProductionCatalog.OAK_PLANKS, ProductionCatalog.STICK,
            ProductionCatalog.CRAFTING_TABLE, ProductionCatalog.OAK_SLAB, ProductionCatalog.BARREL,
            ProductionCatalog.WOODEN_HOE, ProductionCatalog.WOODEN_AXE, ProductionCatalog.WOODEN_PICKAXE,
            ProductionCatalog.BREAD, ProductionCatalog.SAWN_PLANKS);
    private static final Set<String> V9_RECIPES = legacyRecipes();

    private LiveSnapshotValidator() { }

    public static void validate(JsonObject state) {
        validateSchema(state, 18);
    }

    /** Validates the original schema before adding defaults; never mutates the caller's document. */
    public static JsonObject upgrade(JsonObject state) {
        if (state == null) fail("state", "expected an object");
        int version = (int) integer(state.get("version"), "version", 1, 18);
        validateSchema(state, version, true);
        JsonObject upgraded = state.deepCopy();
        if (version == 1) {
            upgraded.addProperty("version", 2);
            upgraded.addProperty("developing", false);
            upgraded.add("farmPlots", new JsonArray());
            upgraded.add("developmentPlan", new JsonArray());
            upgraded.add("developmentBuilt", new JsonArray());
            upgraded.add("crafted", new JsonObject());
            for (JsonElement entry : upgraded.getAsJsonArray("residents")) {
                JsonObject resident = entry.getAsJsonObject();
                resident.add("tools", new JsonObject());
                resident.add("recipe", JsonNull.INSTANCE);
                resident.add("material", JsonNull.INSTANCE);
            }
        }
        if (version <= 2) {
            upgraded.addProperty("version", 3);
            upgraded.add("imported", new JsonObject());
            upgraded.add("exported", new JsonObject());
            upgraded.add("exchangeInput", JsonNull.INSTANCE);
            upgraded.add("exchangeOutput", JsonNull.INSTANCE);
            upgraded.add("exportReserves", new JsonObject());
        }
        if (version <= 3) {
            upgraded.addProperty("version", 4);
            upgraded.add("origin", upgraded.get("stockpile").deepCopy());
            upgraded.add("relocation", JsonNull.INSTANCE);
            upgraded.addProperty("unusableTicks", 0);
            upgraded.add("retiredBlocks", new JsonArray());
            for (JsonElement entry : upgraded.getAsJsonArray("residents")) {
                entry.getAsJsonObject().add("haul", JsonNull.INSTANCE);
            }
        }
        if (version <= 4) {
            upgraded.addProperty("version", 5);
            upgraded.add("quarryCenter", JsonNull.INSTANCE);
            upgraded.add("sawmill", JsonNull.INSTANCE);
        }
        if (version <= 5) {
            upgraded.addProperty("version", 6);
            upgraded.add("smelter", JsonNull.INSTANCE);
        }
        if (version <= 6) {
            upgraded.addProperty("version", 7);
            upgraded.add("society", JsonNull.INSTANCE);
            upgraded.add("incidents", new JsonArray());
            for (JsonElement entry : upgraded.getAsJsonArray("residents"))
                entry.getAsJsonObject().add("careTarget", JsonNull.INSTANCE);
        }
        if (version <= 7) {
            upgraded.addProperty("version", 8);
            upgraded.add("needs", LiveNeeds.Config.legacy().json());
        }
        if (version <= 8) {
            upgraded.addProperty("version", 9);
            // An old operator-designated quarry must never become autonomous during migration.
            upgraded.addProperty("autonomousDevelopment", false);
            upgraded.addProperty("lastDevelopmentPlanTick", 0);
            for (JsonElement entry : upgraded.getAsJsonArray("residents")) {
                JsonObject resident = entry.getAsJsonObject();
                resident.add("resourceMemory", LiveResourceMemory.json(LiveResourceMemory.empty(resident.get("id").getAsString())));
            }
        }
        if (version <= 9) {
            upgraded.addProperty("version", 10);
            // A designated/pre-existing sawmill does not imply that the colony paid for its construction.
            upgraded.add("mechanicalPlan", JsonNull.INSTANCE);
        }
        if (version <= 10) {
            upgraded.addProperty("version", 11);
            // Existing settlements retain their rule controller and interrupted paid work.
            upgraded.addProperty("controller", "BASELINE");
            upgraded.addProperty("controllerId", "baseline");
            for (JsonElement entry : upgraded.getAsJsonArray("residents")) {
                JsonObject resident = entry.getAsJsonObject();
                resident.addProperty("agentSequence", 0);
                resident.addProperty("decisionSource", "BASELINE");
                resident.addProperty("actionResult", "NONE");
            }
        }
        if (version <= 11) {
            upgraded.addProperty("version", 12);
            upgraded.add("agentBlocks", new JsonArray());
            for (JsonElement entry : upgraded.getAsJsonArray("residents"))
                entry.getAsJsonObject().addProperty("agentCount", 0);
        }
        if (version <= 12) {
            upgraded.addProperty("version", 13);
            // Earlier states have no observation/outcome evidence to reconstruct honestly.
            for (JsonElement entry : upgraded.getAsJsonArray("residents")) {
                JsonObject resident = entry.getAsJsonObject();
                resident.add("agentExperience", LiveAgentExperienceJson.json(AgentExperience.empty(resident.get("id").getAsString())));
            }
        }
        if (version <= 13) {
            upgraded.addProperty("version", 14);
            for (JsonElement entry : upgraded.getAsJsonArray("residents")) {
                var resident = entry.getAsJsonObject();
                String owner = resident.get("id").getAsString();
                resident.add("agentExperience", LiveAgentExperienceJson.upgrade13(resident.getAsJsonObject("agentExperience"),
                        owner, upgraded.get("tick").getAsLong(), resident.get("agentSequence").getAsLong()));
                resident.add("witnessMemory", LiveAgentFactsJson.json(AgentPerception.empty(owner)));
                resident.add("environmentalBurden", LiveAgentFactsJson.json(EnvironmentalBurden.State.clear()));
            }
        }
        // Same persisted fields, but a new explicit farming task/action domain. Old14 was checked above first.
        if (version <= 14) upgraded.addProperty("version", 15);
        if (version <= 15) {
            upgraded.addProperty("version", 16);
            upgraded.addProperty("personalLearningEnabled", false);
            for (JsonElement entry : upgraded.getAsJsonArray("residents"))
                entry.getAsJsonObject().add("personalLearning", JsonNull.INSTANCE);
        }
        if (version <= 16) {
            upgraded.addProperty("version", 17);
            for (JsonElement entry : upgraded.getAsJsonArray("residents")) {
                JsonObject resident = entry.getAsJsonObject();
                resident.add("spatialMemory", LiveAgentSpatialMemoryJson.migrate(resident, upgraded.get("tick").getAsLong()));
            }
        }
        // Schema18 adds only an explicit carried-food action/task domain; old17 was checked first.
        if (version <= 17) upgraded.addProperty("version", 18);
        // An authoritative saved death must close new memory before typed loading can spawn a body.
        // This is one-way repair only; owner, clocks, counters and all old shapes were checked above.
        for (JsonElement entry : upgraded.getAsJsonArray("residents")) {
            JsonObject resident = entry.getAsJsonObject();
            if (recordedDeath(upgraded, resident)) resident.add("spatialMemory", LiveAgentSpatialMemoryJson.json(
                    AgentSpatialMemory.terminate(LiveAgentSpatialMemoryJson.read(resident.get("spatialMemory")))));
        }
        validate(upgraded);
        return upgraded;
    }

    private static void validateSchema(JsonObject state, int version) {
        validateSchema(state, version, false);
    }

    private static boolean recordedDeath(JsonObject state, JsonObject resident) {
        if (resident.get("health").getAsDouble() == 0) return true;
        if (state.get("society").isJsonNull()) return false;
        for (JsonElement entry : state.getAsJsonObject("society").getAsJsonArray("people")) {
            JsonObject person = entry.getAsJsonObject();
            if (person.get("id").getAsString().equals(resident.get("id").getAsString())) return !person.get("alive").getAsBoolean();
        }
        throw new IllegalArgumentException("Resident has no validated biography");
    }

    private static void validateSchema(JsonObject state, int version, boolean forLoad) {
        object(state, version == 1 ? V1_STATE_FIELDS : version == 2 ? V2_STATE_FIELDS
                : version == 3 ? V3_STATE_FIELDS : version == 4 ? V4_STATE_FIELDS
                : version == 5 ? V5_STATE_FIELDS : version == 6 ? V6_STATE_FIELDS
                : version == 7 ? V7_STATE_FIELDS : version == 8 ? V8_STATE_FIELDS
                : version == 9 ? V9_STATE_FIELDS : version == 10 ? V10_STATE_FIELDS
                : version == 11 ? V11_STATE_FIELDS : version <= 15 ? V15_STATE_FIELDS : STATE_FIELDS, "state");
        integer(state.get("version"), "version", version, version);
        if (version >= 11) {
            if (!Set.of("BASELINE", "AGENT").contains(string(state.get("controller"), "controller")))
                fail("controller", "unknown resident controller");
            String controllerId = string(state.get("controllerId"), "controllerId");
            if (controllerId.length() > 96 || !controllerId.matches("[A-Za-z0-9_.:-]+"))
                fail("controllerId", "expected a bounded printable controller identifier");
        }
        if (version >= 12) agentBlocks(state);
        boolean learningEnabled = false;
        if (version >= 16) {
            primitive(state.get("personalLearningEnabled"), "personalLearningEnabled", Kind.BOOLEAN);
            learningEnabled = state.get("personalLearningEnabled").getAsBoolean();
            if (learningEnabled && (!"AGENT".equals(state.get("controller").getAsString())
                    || !state.get("controllerId").getAsString().matches("local-v(?:[1-9]|1[0-6]):[0-9a-f]{64}")))
                fail("personalLearningEnabled", "requires AGENT with a canonical recorded local model identity");
        }
        if (version >= 8) {
            JsonObject needs = object(state.get("needs"), Set.of("version", "profile"), "needs");
            integer(needs.get("version"), "needs.version", LiveNeeds.VERSION, LiveNeeds.VERSION);
            String profile = string(needs.get("profile"), "needs.profile");
            if (!Set.of("LEGACY", "NATIVE_LONG").contains(profile)) fail("needs.profile", "unknown physical needs profile");
        }
        identifier(state.get("dimension"), "dimension");
        position(state.get("stockpile"), "stockpile", false);
        integer(state.get("tick"), "tick", 0, Long.MAX_VALUE);
        primitive(state.get("paused"), "paused", Kind.BOOLEAN);
        if (version >= 9) {
            primitive(state.get("autonomousDevelopment"), "autonomousDevelopment", Kind.BOOLEAN);
            integer(state.get("lastDevelopmentPlanTick"), "lastDevelopmentPlanTick", 0, state.get("tick").getAsLong());
            if (state.get("autonomousDevelopment").getAsBoolean() && !state.get("developing").getAsBoolean())
                fail("autonomousDevelopment", "requires an established development plan");
        }
        JsonArray residents = array(state.get("residents"), "residents");
        if (residents.isEmpty() || residents.size() > (version >= 7 ? 32 : 10)) fail("residents", "resident limit exceeded");
        Set<String> ids = new HashSet<>();
        PersonalLearning.Contract recordedLearningContract = null;
        for (int index = 0; index < residents.size(); index++) {
            String path = "residents[" + index + "]";
            JsonObject resident = object(residents.get(index), version == 1 ? V1_RESIDENT_FIELDS
                    : version <= 3 ? V3_RESIDENT_FIELDS : version <= 6 ? V6_RESIDENT_FIELDS
                    : version <= 8 ? V8_RESIDENT_FIELDS : version <= 10 ? V10_RESIDENT_FIELDS
                    : version == 11 ? V11_RESIDENT_FIELDS : version == 12 ? V12_RESIDENT_FIELDS
                    : version == 13 ? V13_RESIDENT_FIELDS : version <= 15 ? V15_RESIDENT_FIELDS
                    : version == 16 ? V16_RESIDENT_FIELDS : RESIDENT_FIELDS, path);
            String id = string(resident.get("id"), path + ".id");
            if (!id.matches(version >= 7 ? "resident-(?:[1-9]|[12][0-9]|3[0-2])" : "resident-(?:[1-9]|10)")
                    || !ids.add(id)) fail(path + ".id", "invalid or duplicate ID");
            if (version >= 9) {
                if (!resident.get("resourceMemory").isJsonObject()) fail(path + ".resourceMemory", "expected a memory object");
                LiveResourceMemory.validateJson(resident.getAsJsonObject("resourceMemory"), id, state.get("tick").getAsLong());
            }
            if (version >= 11) {
                integer(resident.get("agentSequence"), path + ".agentSequence", 0, Long.MAX_VALUE - 1);
                if (!Set.of("BASELINE", "AGENT", "OPERATOR").contains(string(resident.get("decisionSource"), path + ".decisionSource")))
                    fail(path + ".decisionSource", "unknown decision source");
                if (!Set.of("NONE", "ACCEPTED", "COMPLETED", "CANCELLED", "REJECTED").contains(string(resident.get("actionResult"), path + ".actionResult")))
                    fail(path + ".actionResult", "unknown action result");
            }
            AgentExperience.State ownExperience = null;
            if (version >= 13) {
                if (!resident.get("agentExperience").isJsonObject()) fail(path + ".agentExperience", "expected a memory object");
                if (version == 13) LiveAgentExperienceJson.upgrade13(resident.getAsJsonObject("agentExperience"), id,
                        state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong());
                else if (version == 14) LiveAgentExperienceJson.validate14(resident.getAsJsonObject("agentExperience"), id,
                        state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong());
                else {
                    ownExperience = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"), id,
                            state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong());
                    if (version <= 17 && ownExperience.episodes().stream().anyMatch(episode -> !V15_ACTIONS.contains(episode.action().kind().name())))
                        fail(path + ".agentExperience", "action absent from frozen schema15..17 domain");
                }
            }
            if (version >= 14) {
                LiveAgentFactsJson.witness(resident.get("witnessMemory"), id, state.get("tick").getAsLong());
                LiveAgentFactsJson.burden(resident.get("environmentalBurden"));
            }
            for (String coordinate : Set.of("x", "y", "z")) {
                decimal(resident.get(coordinate), path + "." + coordinate, -Double.MAX_VALUE, Double.MAX_VALUE);
            }
            for (String need : Set.of("hunger", "thirst", "fatigue", "health")) {
                decimal(resident.get(need), path + "." + need, 0, 100);
            }
            if (version >= 16) {
                boolean dead = resident.get("health").getAsDouble() == 0;
                var personal = LivePersonalLearningJson.read(resident.get("personalLearning"), id,
                        state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong(), dead, ownExperience);
                if (version <= 17 && personal != null && (personal.contract().featureCount() > 256
                        || personal.pending() != null && !V15_ACTIONS.contains(personal.pending().receipt().action().kind().name())))
                    fail(path + ".personalLearning", "personal evidence exceeds frozen schema16..17 domain");
                if (learningEnabled && !dead) {
                    if (personal == null) fail(path + ".personalLearning", "enabled living resident requires its own recorded state");
                    if (!personal.contract().controllerId().equals(state.get("controllerId").getAsString()))
                        fail(path + ".personalLearning", "recorded personal base differs from colony controller");
                    if (recordedLearningContract != null && !recordedLearningContract.equals(personal.contract()))
                        fail(path + ".personalLearning", "enabled living residents disagree on the recorded full base contract");
                    recordedLearningContract = personal.contract();
                }
                // Shape-valid old contracts remain readable. Runtime alone authorizes a currently verified base.
            }
            String task = string(resident.get("task"), path + ".task");
            if (!(version == 1 ? V1_TASKS : version <= 3 ? V3_TASKS : version == 4 ? V4_TASKS
                    : version == 5 ? V5_TASKS : version == 6 ? V6_TASKS : version == 7 ? V7_TASKS
                    : version <= 9 ? V9_TASKS : version == 10 ? V10_TASKS
                    : version == 11 ? V11_TASKS : version <= 13 ? V12_TASKS : version == 14 ? V14_TASKS
                    : version <= 17 ? V15_TASKS : TASKS).contains(task)) fail(path + ".task", "unknown task");
            position(resident.get("target"), path + ".target", true);
            position(resident.get("destination"), path + ".destination", true);
            if (!task.equals("IDLE") && resident.get("target").isJsonNull()) {
                fail(path + ".target", "active task requires a target");
            }
            integer(resident.get("work"), path + ".work", 0, Integer.MAX_VALUE);
            integer(resident.get("stalled"), path + ".stalled", 0, Integer.MAX_VALUE);
            items(resident.get("cargo"), path + ".cargo");
            if (task.equals("TAKE_BERRY")) {
                if (resident.get("destination").isJsonNull()) fail(path + ".destination", "berry pickup requires its planting site");
                if (!resident.getAsJsonObject("cargo").isEmpty()) fail(path + ".cargo", "berry pickup requires empty hands");
                if (!resident.get("target").equals(state.get("stockpile"))) fail(path + ".target", "berry pickup must use the stockpile");
            } else if (task.equals("PLANT_BERRY")) {
                JsonObject cargo = resident.getAsJsonObject("cargo");
                if (cargo.size() != 1 || !cargo.has("minecraft:sweet_berries") || cargo.get("minecraft:sweet_berries").getAsInt() != 1)
                    fail(path + ".cargo", "berry planting requires exactly one paid berry");
                if (!resident.get("destination").isJsonNull()) fail(path + ".destination", "berry planting already targets its site");
            }
            string(resident.get("lastDecision"), path + ".lastDecision");
            if (version >= 2) residentDevelopment(resident, path, task, version);
            if (version >= 12) agentOperation(state, resident, path, task);
            if (version >= 4) residentRelocation(resident, state.get("relocation"), path, task);
            if (version >= 7 && !resident.get("careTarget").isJsonNull()) string(resident.get("careTarget"), path + ".careTarget");
        }
        if (version >= 7) {
            for (JsonElement entry : residents) {
                var person = entry.getAsJsonObject();
                var target = person.get("careTarget");
                if (!target.isJsonNull() && (!ids.contains(target.getAsString()) || target.getAsString().equals(person.get("id").getAsString())))
                    fail("careTarget", "expected another registered resident");
                if (Set.of("TAKE_CHILD_FOOD", "FEED_CHILD", "TAKE_ESTATE").contains(person.get("task").getAsString()) && target.isJsonNull())
                    fail("careTarget", "care or recovery task needs a recipient");
                if (person.get("task").getAsString().equals("TAKE_ESTATE")) {
                    for (JsonElement candidate : residents) {
                        var deceased = candidate.getAsJsonObject();
                        if (deceased.get("id").getAsString().equals(target.getAsString())
                                && deceased.get("health").getAsDouble() > 0) fail("careTarget", "estate must belong to a deceased resident");
                    }
                }
                if (version >= 10 && Set.of("TAKE_AID_FOOD", "FEED_ADULT").contains(person.get("task").getAsString())) {
                    // A recipient may die while paused or between native ticks. Preserve paid cargo so
                    // normal task cancellation can return it on reopening, as with child care.
                    if (target.isJsonNull()) fail("careTarget", "adult aid requires another registered resident");
                    JsonObject cargo = person.getAsJsonObject("cargo");
                    if (person.get("task").getAsString().equals("TAKE_AID_FOOD")) {
                        if (!cargo.isEmpty()) fail("resident.cargo", "aid pickup requires empty cargo");
                    } else if (cargo.size() != 1 || cargo.entrySet().stream().anyMatch(item ->
                            !Set.of("minecraft:bread", "minecraft:apple", "minecraft:sweet_berries").contains(item.getKey())
                                    || item.getValue().getAsInt() != 1)) {
                        fail("resident.cargo", "adult feeding requires exactly one paid edible item");
                    }
                }
            }
            if (!state.get("society").isJsonNull() && !state.get("society").isJsonObject())
                fail("society", "expected an object or null");
            if (!state.get("society").isJsonNull())
                LiveSociety.validateJson(state.getAsJsonObject("society"), ids, state.get("tick").getAsLong());
            if (version >= 17) for (JsonElement entry : state.getAsJsonArray("residents")) {
                JsonObject resident = entry.getAsJsonObject();
                var memory = LiveAgentSpatialMemoryJson.read(resident.get("spatialMemory"));
                String owner = resident.get("id").getAsString();
                long tick = state.get("tick").getAsLong(), sequence = resident.get("agentSequence").getAsLong();
                AgentSpatialMemory.validate(memory, owner, tick, sequence);
                boolean dead = recordedDeath(state, resident);
                if (!forLoad || !dead) LiveAgentSpatialMemoryJson.validate(memory, owner, tick, sequence, dead);
            }
            JsonArray incidents = array(state.get("incidents"), "incidents");
            if (incidents.size() > 32) fail("incidents", "too many incidents");
            for (JsonElement entry : incidents) {
                var incident = object(entry, Set.of("victim", "attacker", "position", "tick", "lethal", "witnesses"), "incident");
                if (!ids.contains(string(incident.get("victim"), "incident.victim"))) fail("incident.victim", "unknown resident");
                string(incident.get("attacker"), "incident.attacker");
                position(incident.get("position"), "incident.position", false);
                integer(incident.get("tick"), "incident.tick", 0, state.get("tick").getAsLong());
                primitive(incident.get("lethal"), "incident.lethal", Kind.BOOLEAN);
                var witnesses = array(incident.get("witnesses"), "incident.witnesses");
                Set<String> unique = new HashSet<>();
                if (witnesses.size() > 32) fail("incident.witnesses", "too many witnesses");
                for (var witness : witnesses) {
                    String id = string(witness, "incident.witness");
                    if (!ids.contains(id) || !unique.add(id)) fail("incident.witness", "unknown or duplicate witness");
                }
            }
        }
        Set<Position> shelter = shelterPlan(state.get("shelterBlocks"), "shelterBlocks");
        Set<Position> built = boundedPositions(state.get("built"), "built", MAX_SHELTER_CELLS);
        if (!shelter.containsAll(built)) fail("built", "contains a block outside the shelter plan");
        positions(state.get("replantSites"), "replantSites");
        items(state.get("initialItems"), "initialItems");
        items(state.get("produced"), "produced");
        items(state.get("consumed"), "consumed");
        JsonArray history = array(state.get("history"), "history");
        if (history.size() > 2000) fail("history", "exceeds 2000 entries");
        for (int index = 0; index < history.size(); index++) string(history.get(index), "history[" + index + "]");
        if (version >= 2) development(state);
        if (version >= 3) exchange(state);
        if (version >= 4) relocation(state);
        if (version >= 5) engineering(state, version);
        if (version >= 10) mechanical(state);
    }

    /** Persisted geometry and task ownership only: physical blocks/protection are rechecked during placement. */
    private static void agentBlocks(JsonObject state) {
        JsonArray blocks = array(state.get("agentBlocks"), "agentBlocks");
        if (blocks.size() > 256) fail("agentBlocks", "exceeds 256 paid block records");
        Set<Position> positions = new HashSet<>();
        for (int index = 0; index < blocks.size(); index++) {
            String path = "agentBlocks[" + index + "]";
            JsonObject block = object(blocks.get(index), Set.of("position", "block"), path);
            Position pos = position(block.get("position"), path + ".position", false);
            if (pos.x < -30_000_000 || pos.x >= 30_000_000 || pos.z < -30_000_000 || pos.z >= 30_000_000
                    || pos.y < -2048 || pos.y > 2047) fail(path + ".position", "outside agent world coordinate bounds");
            if (!positions.add(pos)) fail(path + ".position", "duplicate paid block position");
            if (!AGENT_BLOCKS.contains(string(block.get("block"), path + ".block")))
                fail(path + ".block", "unsupported agent construction block");
        }
    }

    private static void agentOperation(JsonObject state, JsonObject resident, String path, String task) {
        boolean withdraw = task.equals("AGENT_WITHDRAW"), craft = task.equals("AGENT_CRAFT"), place = task.equals("AGENT_PLACE"),
                equip = task.equals("AGENT_EQUIP"), mine = task.equals("AGENT_MINE"),
                till = task.equals("AGENT_TILL"), plant = task.equals("AGENT_PLANT"), eatCarried = task.equals("AGENT_EAT_CARRIED");
        integer(resident.get("agentCount"), path + ".agentCount", withdraw || craft || place || equip || plant || eatCarried ? 1 : 0,
                withdraw ? 64 : craft || place || equip || plant || eatCarried ? 1 : 0);
        if (!(withdraw || craft || place || equip || mine || till || plant || eatCarried)) return;
        if (!state.get("controller").getAsString().equals("AGENT"))
            fail("controller", "explicit agent operation requires the agent controller");
        if (!resident.get("decisionSource").getAsString().equals("AGENT"))
            fail(path + ".decisionSource", "explicit agent operation requires agent provenance");
        if (withdraw) {
            if (!position(resident.get("target"), path + ".target", false).equals(position(state.get("stockpile"), "stockpile", false)))
                fail(path + ".target", "agent withdrawal must target the managed stockpile");
            if (!StockpileExchange.supportedItems().contains(resident.get("material").getAsString()))
                fail(path + ".material", "unsupported withdrawal item");
        }
        if (craft) {
            String recipe = resident.get("recipe").getAsString();
            if (recipe.equals(ProductionCatalog.SAWN_PLANKS) || SmeltingCatalog.find(recipe).isPresent())
                fail(path + ".recipe", "agent crafting supports manual and workbench recipes only");
        }
        if (place && !AGENT_BLOCKS.contains(resident.get("material").getAsString()))
            fail(path + ".material", "unsupported agent placement material");
        if (eatCarried) {
            String material = resident.get("material").getAsString();
            if (!AgentFood.supported(material) || !resident.getAsJsonObject("cargo").has(material)
                    || resident.getAsJsonObject("cargo").get(material).getAsInt() < 1
                    || !resident.get("destination").isJsonNull())
                fail(path + ".material", "carried eating requires one own supported food and no destination");
            var memory = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"),
                    resident.get("id").getAsString(), state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong());
            if (memory.episodes().isEmpty()) fail(path + ".agentExperience", "carried eating requires its accepted own action");
            var episode = memory.episodes().getLast(); var action = episode.action();
            if (!episode.result().equals("ACCEPTED") || !resident.get("actionResult").getAsString().equals("ACCEPTED")
                    || !episode.controllerId().equals(state.get("controllerId").getAsString())
                    || episode.sequence() != resident.get("agentSequence").getAsLong()
                    || action.kind() != dev.genesis.core.agent.WorldAgentProtocol.Kind.EAT_CARRIED
                    || action.target() != null || !action.resourceId().equals(material) || action.count() != 1
                    || episode.before().body().cargo().getOrDefault(material, 0) < 1
                    || episode.accepted().cargo().getOrDefault(material, 0) < 1)
                fail(path + ".agentExperience", "carried eating contradicts its accepted own food observation");
        }
        if (till || plant) {
            Position target = position(resident.get("target"), path + ".target", false);
            Position companion = position(resident.get("destination"), path + ".destination", false);
            if (target.y < -2048 || target.y > 2047 || companion.y < -2048 || companion.y > 2047
                    || companion.x != target.x || companion.z != target.z || companion.y != target.y + (till ? 1 : -1))
                fail(path + ".destination", "farming requires its exact adjacent observed support/air pair");
            String material = plant ? resident.get("material").getAsString() : "";
            if (plant && (!AGENT_PLANTS.contains(material) || !resident.getAsJsonObject("cargo").has(material)
                    || resident.getAsJsonObject("cargo").get(material).getAsInt() < 1))
                fail(path + ".material", "explicit planting requires its own supported plant item");
            if (till && resident.getAsJsonObject("tools").keySet().stream()
                    .noneMatch(item -> ToolCatalog.require(item).kind() == ToolCatalog.Kind.HOE))
                fail(path + ".tools", "explicit tilling requires an equipped hoe");
            var memory = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"),
                    resident.get("id").getAsString(), state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong());
            if (memory.episodes().isEmpty()) fail(path + ".agentExperience", "farming requires its accepted observed action");
            var episode = memory.episodes().getLast(); var action = episode.action();
            if (!episode.result().equals("ACCEPTED") || !resident.get("actionResult").getAsString().equals("ACCEPTED")
                    || !episode.controllerId().equals(state.get("controllerId").getAsString())
                    || episode.sequence() != resident.get("agentSequence").getAsLong()
                    || !action.kind().name().equals(till ? "TILL" : "PLACE") || !action.resourceId().equals(material)
                    || action.target() == null || action.target().x() != target.x || action.target().y() != target.y || action.target().z() != target.z
                    || episode.before().blocks().stream().noneMatch(cell -> cell.position().x() == companion.x
                    && cell.position().y() == companion.y && cell.position().z() == companion.z))
                fail(path + ".agentExperience", "farming task contradicts its accepted local observation");
        }
    }

    private static void mechanical(JsonObject state) {
        JsonElement value = state.get("mechanicalPlan");
        JsonObject plan = value.isJsonNull() ? null : object(value,
                Set.of("machine", "shaft", "water", "axis", "machinePaid", "shaftPaid"), "mechanicalPlan");
        Position machine = null, shaft = null;
        if (plan != null) {
            if (!state.get("developing").getAsBoolean()) fail("mechanicalPlan", "requires development");
            machine = position(plan.get("machine"), "mechanicalPlan.machine", false);
            shaft = position(plan.get("shaft"), "mechanicalPlan.shaft", false);
            Position water = position(plan.get("water"), "mechanicalPlan.water", false);
            String axis = string(plan.get("axis"), "mechanicalPlan.axis");
            if (!Set.of("X", "Z").contains(axis)) fail("mechanicalPlan.axis", "expected a horizontal axis");
            primitive(plan.get("machinePaid"), "mechanicalPlan.machinePaid", Kind.BOOLEAN);
            primitive(plan.get("shaftPaid"), "mechanicalPlan.shaftPaid", Kind.BOOLEAN);
            long dx = (long) shaft.x - machine.x, dz = (long) shaft.z - machine.z;
            if (machine.y != shaft.y || machine.y != water.y || Math.abs(dx) + Math.abs(dz) != 1
                    || axis.equals("X") && dx == 0 || axis.equals("Z") && dz == 0
                    || (long) water.x != (long) machine.x - dx || (long) water.z != (long) machine.z - dz)
                fail("mechanicalPlan", "expected adjacent coaxial water-machine-shaft at one height");
            if (!machine.equals(position(state.get("sawmill"), "sawmill", true)))
                fail("mechanicalPlan.machine", "must equal the configured sawmill");
            Position stockpile = position(state.get("stockpile"), "stockpile", false);
            Set<Position> protectedCells = mechanicalExclusions(state);
            for (Position cell : new Position[]{machine, shaft, water}) {
                long x = (long) cell.x - stockpile.x, y = (long) cell.y - stockpile.y, z = (long) cell.z - stockpile.z;
                if (cell.x < -30_000_000 || cell.x >= 30_000_000 || cell.z < -30_000_000 || cell.z >= 30_000_000
                        || Math.abs(x) > 24 || Math.abs(y) > 12 || Math.abs(z) > 24 || x * x + y * y + z * z > 24 * 24)
                    fail("mechanicalPlan", "all three cells must be within 24 blocks of stockpile and 12 vertically");
                if (protectedCells.contains(cell)) fail("mechanicalPlan", "overlaps protected infrastructure, including its water cell");
            }
        }
        for (var entry : state.getAsJsonArray("residents")) {
            var resident = entry.getAsJsonObject();
            String task = resident.get("task").getAsString();
            if (!Set.of("TAKE_MECHANICAL", "PLACE_MECHANICAL").contains(task)) continue;
            if (plan == null) fail("resident.task", "mechanical construction requires a plan");
            String material = string(resident.get("material"), "resident.material");
            Position site = material.equals("minecraft:stonecutter") ? machine : material.equals("minecraft:oak_log") ? shaft : null;
            if (site == null) fail("resident.material", "mechanical part requires a stonecutter or oak log");
            if (task.equals("TAKE_MECHANICAL")) {
                if (!resident.get("target").equals(state.get("stockpile"))) fail("resident.target", "mechanical pickup must target stockpile");
                if (!site.equals(position(resident.get("destination"), "resident.destination", true))) fail("resident.destination", "mechanical pickup has the wrong part destination");
                if (!resident.getAsJsonObject("cargo").isEmpty()) fail("resident.cargo", "mechanical pickup requires empty cargo");
            } else {
                if (!site.equals(position(resident.get("target"), "resident.target", false))) fail("resident.target", "mechanical placement has the wrong part target");
                if (!resident.get("destination").isJsonNull()) fail("resident.destination", "mechanical placement already targets its part");
                JsonObject cargo = resident.getAsJsonObject("cargo");
                if (cargo.size() != 1 || !cargo.has(material) || cargo.get(material).getAsInt() != 1)
                    fail("resident.cargo", "mechanical placement requires exactly one paid material");
            }
        }
    }

    private static Set<Position> mechanicalExclusions(JsonObject state) {
        var result = new HashSet<Position>();
        for (String key : Set.of("stockpile", "exchangeInput", "exchangeOutput", "quarryCenter", "smelter"))
            result.add(position(state.get(key), key, true));
        for (String key : Set.of("shelterBlocks", "retiredBlocks")) result.addAll(positions(state.get(key), key));
        for (var entry : state.getAsJsonArray("developmentPlan")) result.add(position(entry.getAsJsonObject().get("position"), "developmentPlan.position", false));
        addFarmCells(result, state.get("farmPlots"), "farmPlots");
        if (!state.get("relocation").isJsonNull()) {
            var moving = state.getAsJsonObject("relocation");
            result.add(position(moving.get("target"), "relocation.target", false));
            result.add(position(moving.get("workbench"), "relocation.workbench", false));
            result.addAll(positions(moving.get("shelterBlocks"), "relocation.shelterBlocks"));
            for (var entry : moving.getAsJsonArray("developmentPlan")) result.add(position(entry.getAsJsonObject().get("position"), "relocation.developmentPlan.position", false));
            addFarmCells(result, moving.get("farmPlots"), "relocation.farmPlots");
        }
        return result;
    }

    private static void addFarmCells(Set<Position> target, JsonElement value, String path) {
        for (Position soil : positions(value, path)) { target.add(soil); target.add(new Position(soil.x, soil.y + 1, soil.z)); }
    }

    private static Set<String> legacyRecipes() {
        var result = new HashSet<>(V5_RECIPES);
        result.addAll(Set.of(ProductionCatalog.STONE_HOE, ProductionCatalog.STONE_AXE, ProductionCatalog.STONE_PICKAXE,
                ProductionCatalog.IRON_HOE, ProductionCatalog.IRON_AXE, ProductionCatalog.IRON_PICKAXE, ProductionCatalog.FURNACE));
        // These four families already existed in schema6..9; do not import future catalog families here.
        for (String family : Set.of("iron", "copper", "gold", "stone"))
            for (int size = 1; size <= 8; size++) result.add("genesis:smelt_" + family + "_" + size);
        return Set.copyOf(result);
    }

    private static void engineering(JsonObject state, int version) {
        Position stockpile = position(state.get("stockpile"), "stockpile", false);
        Set<Position> occupied = new HashSet<>(positions(state.get("shelterBlocks"), "shelterBlocks"));
        for (JsonElement entry : state.getAsJsonArray("developmentPlan")) {
            occupied.add(position(entry.getAsJsonObject().get("position"), "developmentPlan.position", false));
        }
        if (occupied.size() > 4096) fail("state", "structural plan exceeds 4096 cells");
        occupied.addAll(positions(state.get("farmPlots"), "farmPlots"));
        occupied.add(position(state.get("exchangeInput"), "exchangeInput", true));
        occupied.add(position(state.get("exchangeOutput"), "exchangeOutput", true));
        if (!state.get("quarryCenter").isJsonNull() && !state.get("developing").getAsBoolean()) {
            fail("quarryCenter", "mining requires development");
        }
        if (version >= 6 && !state.get("smelter").isJsonNull() && !state.get("developing").getAsBoolean()) {
            fail("smelter", "smelting requires development");
        }
        for (String field : version >= 6 ? Set.of("quarryCenter", "sawmill", "smelter") : Set.of("quarryCenter", "sawmill")) {
            Position site = position(state.get(field), field, true);
            if (site == null) continue;
            if (occupied.contains(site)) fail(field, "engineering site overlaps planned infrastructure");
            long dx = (long) site.x - stockpile.x, dy = (long) site.y - stockpile.y, dz = (long) site.z - stockpile.z;
            if (Math.abs(dx) > 24 || Math.abs(dy) > 12 || Math.abs(dz) > 24
                    || dx * dx + dy * dy + dz * dz > 24 * 24 || site.equals(stockpile)) {
                fail(field, "site must be within 24 blocks of stockpile, at most 12 vertically");
            }
            if (field.equals("smelter") && (site.equals(position(state.get("quarryCenter"), "quarryCenter", true))
                    || site.equals(position(state.get("sawmill"), "sawmill", true)))) {
                fail(field, "smelter must be separate from quarry and sawmill");
            }
        }
        for (JsonElement entry : state.getAsJsonArray("residents")) {
            JsonObject resident = entry.getAsJsonObject();
            String task = resident.get("task").getAsString();
            if (Set.of("MINE", "TAKE_PICKAXE").contains(task) && state.get("quarryCenter").isJsonNull()) {
                fail("resident.task", "mining requires a configured quarry");
            }
            if (task.equals("MINE") && (version < 6
                    ? !resident.getAsJsonObject("tools").has(ProductionCatalog.WOODEN_PICKAXE)
                    : resident.getAsJsonObject("tools").keySet().stream().noneMatch(item -> ToolCatalog.pickaxeTier(item).isPresent()))) {
                fail("resident.tools", "mining requires a pickaxe");
            }
            if (!resident.get("recipe").isJsonNull()
                    && resident.get("recipe").getAsString().equals(ProductionCatalog.SAWN_PLANKS)
                    && state.get("sawmill").isJsonNull()) fail("resident.recipe", "sawing requires a configured sawmill");
            if (version >= 6) residentIndustry(resident, state, task);
        }
    }

    private static void residentIndustry(JsonObject resident, JsonObject state, String task) {
        Position smelter = position(state.get("smelter"), "smelter", true);
        if (task.equals("TAKE_TOOL")) {
            if (!position(state.get("stockpile"), "stockpile", false)
                    .equals(position(resident.get("target"), "resident.target", false))) {
                fail("resident.target", "tool pickup must target the stockpile");
            }
            if (!resident.get("destination").isJsonNull()) fail("resident.destination", "tool pickup has no destination");
        }
        if (!resident.get("recipe").isJsonNull()
                && SmeltingCatalog.find(resident.get("recipe").getAsString()).isPresent() && smelter == null) {
            fail("resident.recipe", "smelting requires a configured smelter");
        }
        if (Set.of("TAKE_FURNACE", "PLACE_FURNACE").contains(task)) {
            if (smelter == null) fail("resident.task", "furnace construction requires a configured smelter");
            if (task.equals("TAKE_FURNACE")) {
                if (!position(state.get("stockpile"), "stockpile", false)
                        .equals(position(resident.get("target"), "resident.target", false))) {
                    fail("resident.target", "furnace pickup must target the stockpile");
                }
                if (!smelter.equals(position(resident.get("destination"), "resident.destination", true))) {
                    fail("resident.destination", "furnace construction must target the configured smelter");
                }
            } else {
                if (!smelter.equals(position(resident.get("target"), "resident.target", false))) {
                    fail("resident.target", "furnace placement must target the configured smelter");
                }
                if (!resident.get("destination").isJsonNull()) fail("resident.destination", "furnace placement has no destination");
            }
        }
    }

    private static void exchange(JsonObject state) {
        items(state.get("imported"), "imported");
        items(state.get("exported"), "exported");
        Position stockpile = position(state.get("stockpile"), "stockpile", false);
        Position input = exchangePosition(state.get("exchangeInput"), "exchangeInput", stockpile);
        Position output = exchangePosition(state.get("exchangeOutput"), "exchangeOutput", stockpile);
        if (input != null && input.equals(output)) fail("exchangeOutput", "input and output must be different containers");
        JsonElement reserves = state.get("exportReserves");
        if (reserves == null || !reserves.isJsonObject()) fail("exportReserves", "expected an item reserve object");
        for (var reserve : reserves.getAsJsonObject().entrySet()) {
            if (!StockpileExchange.supportedItems().contains(reserve.getKey())) {
                fail("exportReserves", "unsupported exchange item");
            }
            integer(reserve.getValue(), "exportReserves." + reserve.getKey(), 0, Integer.MAX_VALUE);
        }
    }

    private static Position exchangePosition(JsonElement value, String path, Position stockpile) {
        Position port = position(value, path, true);
        if (port == null) return null;
        if (port.x < -30_000_000 || port.x >= 30_000_000 || port.z < -30_000_000 || port.z >= 30_000_000) {
            fail(path, "outside horizontal world bounds");
        }
        if (port.equals(stockpile)) fail(path, "exchange container cannot be the managed stockpile");
        long dx = (long) port.x - stockpile.x;
        long dy = (long) port.y - stockpile.y;
        long dz = (long) port.z - stockpile.z;
        if (Math.abs(dx) > 16 || Math.abs(dy) > 16 || Math.abs(dz) > 16
                || dx * dx + dy * dy + dz * dz > 16 * 16) {
            fail(path, "exchange container must be within 16 blocks of stockpile");
        }
        return port;
    }

    private static void residentDevelopment(JsonObject resident, String path, String task, int version) {
        JsonElement tools = resident.get("tools");
        if (!tools.isJsonObject()) fail(path + ".tools", "expected a tool durability object");
        Set<ToolCatalog.Kind> kinds = new HashSet<>();
        for (var tool : tools.getAsJsonObject().entrySet()) {
            if (!(version >= 6 ? ToolCatalog.supportedItems() : V5_TOOLS).contains(tool.getKey())) {
                fail(path + ".tools", "unsupported tool");
            }
            integer(tool.getValue(), path + ".tools." + tool.getKey(), 1,
                    version >= 6 ? ToolCatalog.maxUses(tool.getKey()) : ProductionCatalog.WOODEN_TOOL_MAX_USES);
            if (version >= 6 && !kinds.add(ToolCatalog.find(tool.getKey()).orElseThrow().kind())) {
                fail(path + ".tools", "at most one equipped tool per kind");
            }
        }
        boolean needsRecipe = Set.of("TAKE_RECIPE", "CRAFT", "AGENT_CRAFT").contains(task);
        JsonElement recipe = resident.get("recipe");
        if (recipe.isJsonNull()) {
            if (needsRecipe) fail(path + ".recipe", "crafting task requires a recipe");
        } else {
            if (!needsRecipe || !(version >= 10 ? ProductionCatalog.recipes().keySet() : version >= 6 ? V9_RECIPES : V5_RECIPES)
                    .contains(string(recipe, path + ".recipe"))) {
                fail(path + ".recipe", "unexpected or unknown recipe");
            }
        }
        boolean needsMaterial = Set.of("TAKE_BUILD", "BUILD_EXTRA", "TAKE_SEED", "PLANT_WHEAT",
                "TAKE_MOVE_BUILD", "PLACE_MOVE_BUILD", "TAKE_TOOL", "TAKE_MECHANICAL", "PLACE_MECHANICAL",
                "AGENT_WITHDRAW", "AGENT_PLACE", "AGENT_PLANT", "AGENT_EQUIP", "AGENT_EAT_CARRIED").contains(task);
        JsonElement material = resident.get("material");
        if (material.isJsonNull()) {
            if (needsMaterial) fail(path + ".material", "task requires a material");
        } else {
            if (!needsMaterial) fail(path + ".material", "unexpected material");
            identifier(material, path + ".material");
            if (Set.of("TAKE_TOOL", "AGENT_EQUIP").contains(task) && !ToolCatalog.supportedItems().contains(material.getAsString())) {
                fail(path + ".material", "tool pickup requires a supported tool identifier");
            }
            if (Set.of("TAKE_SEED", "PLANT_WHEAT").contains(task)
                    && !material.getAsString().equals(ProductionCatalog.WHEAT_SEEDS)) {
                fail(path + ".material", "wheat planting requires wheat seeds");
            }
            if (Set.of("TAKE_MOVE_BUILD", "PLACE_MOVE_BUILD").contains(task)
                    && !Set.of(ProductionCatalog.BARREL, ProductionCatalog.CRAFTING_TABLE).contains(material.getAsString())) {
                fail(path + ".material", "relocation construction requires a barrel or crafting table");
            }
        }
    }

    private static void residentRelocation(JsonObject resident, JsonElement relocation, String path, String task) {
        boolean relocating = relocation != null && relocation.isJsonObject();
        if (RELOCATION_TASKS.contains(task) && !relocating) {
            fail(path + ".task", "relocation task requires an active relocation");
        }
        if (task.equals("TAKE_MOVE_BUILD") && resident.get("destination").isJsonNull()) {
            fail(path + ".destination", "relocation construction requires its destination");
        }
        JsonElement haul = resident.get("haul");
        if (!haul.isJsonNull()) {
            String payload = string(haul, path + ".haul");
            if (payload.isBlank() || payload.getBytes(StandardCharsets.UTF_8).length > 1_048_576) {
                fail(path + ".haul", "expected nonblank stack data of at most 1 MiB");
            }
            if (!relocating || !string(relocation.getAsJsonObject().get("phase"), "relocation.phase").equals("HAUL")) {
                fail(path + ".haul", "carried relocation stack requires the HAUL phase");
            }
        }
        if (Set.of("HAUL_TAKE", "HAUL_DEPOSIT", "ARRIVE").contains(task)
                && !string(relocation.getAsJsonObject().get("phase"), "relocation.phase").equals("HAUL")) {
            fail(path + ".task", "moving residents and supplies requires the HAUL phase");
        }
    }

    private static void relocation(JsonObject state) {
        position(state.get("origin"), "origin", false);
        integer(state.get("unusableTicks"), "unusableTicks", 0, Integer.MAX_VALUE);
        positions(state.get("retiredBlocks"), "retiredBlocks");
        JsonElement value = state.get("relocation");
        if (value.isJsonNull()) return;
        JsonObject moving = object(value, Set.of("target", "workbench", "phase", "shelterBlocks",
                "developmentPlan", "farmPlots"), "relocation");
        Position source = position(state.get("stockpile"), "stockpile", false);
        Position target = position(moving.get("target"), "relocation.target", false);
        if (target.x < -30_000_000 || target.x >= 30_000_000 || target.z < -30_000_000 || target.z >= 30_000_000) {
            fail("relocation.target", "outside horizontal world bounds");
        }
        long dx = (long) target.x - source.x;
        long dy = (long) target.y - source.y;
        long dz = (long) target.z - source.z;
        if (Math.abs(dx) > 24 || Math.abs(dz) > 24 || Math.abs(dy) > 12
                || dx * dx + dz * dz < 12 * 12 || dx * dx + dz * dz > 24 * 24) {
            fail("relocation.target", "expected a site 12..24 horizontal blocks away and within 12 vertical blocks");
        }
        Position workbench = position(moving.get("workbench"), "relocation.workbench", false);
        dx = (long) workbench.x - target.x;
        dy = (long) workbench.y - target.y;
        dz = (long) workbench.z - target.z;
        if (workbench.equals(target) || Math.abs(dx) > 24 || Math.abs(dy) > 24 || Math.abs(dz) > 24
                || dx * dx + dy * dy + dz * dz > 24 * 24) {
            fail("relocation.workbench", "expected a separate workbench within 24 blocks of the new stockpile");
        }
        String phase = string(moving.get("phase"), "relocation.phase");
        if (!Set.of("PREPARE", "HAUL").contains(phase)) fail("relocation.phase", "unknown phase");
        Set<Position> shelters = shelterPlan(moving.get("shelterBlocks"), "relocation.shelterBlocks");
        if (shelters.isEmpty()) fail("relocation.shelterBlocks", "new site requires shelter plans");
        Set<Position> planned = developmentPlan(moving.get("developmentPlan"), "relocation.developmentPlan");
        Set<Position> plots = positions(moving.get("farmPlots"), "relocation.farmPlots");
        if (plots.size() > 40) fail("relocation.farmPlots", "exceeds 40 plots");
        if (!state.get("developing").getAsBoolean() && (!plots.isEmpty() || !planned.isEmpty())) {
            fail("relocation", "disabled development cannot have plots or development plans");
        }
        Set<Position> occupied = new HashSet<>(shelters);
        for (Position cell : planned) {
            if (!occupied.add(cell)) fail("relocation.developmentPlan", "overlaps a shelter block");
        }
        if (occupied.contains(target) || occupied.contains(workbench) || plots.contains(target) || plots.contains(workbench)) {
            fail("relocation", "stockpile and temporary workbench must be separate from planned cells");
        }
    }

    private static void development(JsonObject state) {
        primitive(state.get("developing"), "developing", Kind.BOOLEAN);
        Set<Position> plots = positions(state.get("farmPlots"), "farmPlots");
        if (plots.size() > 40) fail("farmPlots", "exceeds 40 plots");
        Set<Position> planned = developmentPlan(state.get("developmentPlan"), "developmentPlan");
        Set<Position> built = boundedPositions(state.get("developmentBuilt"), "developmentBuilt", MAX_DEVELOPMENT_CELLS);
        if (!planned.containsAll(built)) fail("developmentBuilt", "contains an unplanned block");
        if (!state.get("developing").getAsBoolean() && (!plots.isEmpty() || !planned.isEmpty() || !built.isEmpty())) {
            fail("developing", "disabled development cannot have plots or construction plans");
        }
        items(state.get("crafted"), "crafted");
    }

    private static Set<Position> developmentPlan(JsonElement value, String prefix) {
        JsonArray plan = array(value, prefix);
        if (plan.size() > MAX_DEVELOPMENT_CELLS) fail(prefix, "exceeds 28 construction cells");
        Set<Position> planned = new HashSet<>();
        var counts = new EnumMap<Blueprint.Type, Integer>(Blueprint.Type.class);
        var extents = new EnumMap<Blueprint.Type, PlanExtent>(Blueprint.Type.class);
        for (int index = 0; index < plan.size(); index++) {
            String path = prefix + "[" + index + "]";
            JsonObject cell = object(plan.get(index), Set.of("position", "block", "material", "project"), path);
            Position position = position(cell.get("position"), path + ".position", false);
            if (!planned.add(position)) {
                fail(path, "duplicate construction position");
            }
            identifier(cell.get("block"), path + ".block");
            identifier(cell.get("material"), path + ".material");
            String project = string(cell.get("project"), path + ".project");
            Blueprint.Type type;
            try {
                type = Blueprint.Type.valueOf(project);
            } catch (IllegalArgumentException exception) {
                throw new IllegalArgumentException("Invalid live snapshot " + path + ".project: unknown project", exception);
            }
            if (counts.merge(type, 1, Integer::sum) > Blueprint.of(type).placements().size())
                fail(prefix, "exceeds the " + type + " blueprint cell count");
            extents.computeIfAbsent(type, ignored -> new PlanExtent()).include(position, path + ".position");
            String block = cell.get("block").getAsString();
            String material = cell.get("material").getAsString();
            if (Blueprint.of(type).placements().stream().noneMatch(placement ->
                    placement.blockId().equals(block) && placement.itemId().equals(material))) {
                fail(path, "block/material pair is not part of this blueprint");
            }
        }
        return planned;
    }

    private static Set<Position> shelterPlan(JsonElement value, String path) {
        Set<Position> planned = boundedPositions(value, path, MAX_SHELTER_CELLS);
        JsonArray plan = value.getAsJsonArray();
        PlanExtent extent = new PlanExtent();
        for (int index = 0; index < plan.size(); index++) {
            if (index % 12 == 0) extent = new PlanExtent();
            extent.include(position(plan.get(index), path + "[" + index + "]", false), path + "[" + index + "]");
        }
        return planned;
    }

    private static Set<Position> boundedPositions(JsonElement value, String path, int limit) {
        if (array(value, path).size() > limit) fail(path, "exceeds " + limit + " cells");
        return positions(value, path);
    }

    /** A construction entity query must never union scattered cells into an enormous box. */
    private static final class PlanExtent {
        private int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
        private int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;

        private void include(Position position, String path) {
            if (position.x < -30_000_000 || position.x >= 30_000_000
                    || position.z < -30_000_000 || position.z >= 30_000_000)
                fail(path, "construction cell outside horizontal world bounds");
            minX = Math.min(minX, position.x); maxX = Math.max(maxX, position.x);
            minY = Math.min(minY, position.y); maxY = Math.max(maxY, position.y);
            minZ = Math.min(minZ, position.z); maxZ = Math.max(maxZ, position.z);
            // Cast before subtracting: malicious opposite int extremes must not wrap.
            if ((long) maxX - minX > 2 || (long) maxY - minY > 2 || (long) maxZ - minZ > 2)
                fail(path, "one building must fit within a 3-by-3-by-3 volume");
        }
    }

    private static Set<String> extended(Set<String> existing, String... additions) {
        Set<String> result = new HashSet<>(existing);
        result.addAll(Set.of(additions));
        return Set.copyOf(result);
    }

    private static Set<Position> positions(JsonElement value, String path) {
        JsonArray array = array(value, path);
        Set<Position> positions = new HashSet<>();
        for (int index = 0; index < array.size(); index++) {
            if (!positions.add(position(array.get(index), path + "[" + index + "]", false))) {
                fail(path, "duplicate position");
            }
        }
        return positions;
    }

    private static Position position(JsonElement value, String path, boolean nullable) {
        if (nullable && value != null && value.isJsonNull()) return null;
        JsonObject object = object(value, Set.of("x", "y", "z"), path);
        return new Position((int) integer(object.get("x"), path + ".x", Integer.MIN_VALUE, Integer.MAX_VALUE),
                // Vanilla Box(BlockPos) adds one as an int before converting to double.
                // MAX_VALUE would wrap and turn a single cell into a 4-billion-block query.
                (int) integer(object.get("y"), path + ".y", Integer.MIN_VALUE, Integer.MAX_VALUE - 1),
                (int) integer(object.get("z"), path + ".z", Integer.MIN_VALUE, Integer.MAX_VALUE));
    }

    private static void items(JsonElement value, String path) {
        if (value == null || !value.isJsonObject()) fail(path, "expected an item count object");
        for (var entry : value.getAsJsonObject().entrySet()) {
            if (!entry.getKey().matches("[a-z0-9_.-]+:[a-z0-9/._-]+")) fail(path, "invalid item identifier");
            integer(entry.getValue(), path + "." + entry.getKey(), 1, Integer.MAX_VALUE);
        }
    }

    private static JsonObject object(JsonElement value, Set<String> fields, String path) {
        if (value == null || !value.isJsonObject()) fail(path, "expected an object");
        JsonObject object = value.getAsJsonObject();
        if (!object.keySet().equals(fields)) fail(path, "missing or unexpected fields");
        return object;
    }

    private static JsonArray array(JsonElement value, String path) {
        if (value == null || !value.isJsonArray()) fail(path, "expected an array");
        return value.getAsJsonArray();
    }

    private static String string(JsonElement value, String path) {
        return primitive(value, path, Kind.STRING).getAsString();
    }

    private static void identifier(JsonElement value, String path) {
        if (!string(value, path).matches("[a-z0-9_.-]+:[a-z0-9/._-]+")) fail(path, "invalid identifier");
    }

    private static long integer(JsonElement value, String path, long minimum, long maximum) {
        JsonPrimitive number = primitive(value, path, Kind.NUMBER);
        try {
            long result = number.getAsBigDecimal().longValueExact();
            if (result < minimum || result > maximum) fail(path, "integer out of range");
            return result;
        } catch (ArithmeticException | NumberFormatException exception) {
            throw new IllegalArgumentException("Invalid live snapshot " + path + ": expected an exact integer", exception);
        }
    }

    private static void decimal(JsonElement value, String path, double minimum, double maximum) {
        double number = primitive(value, path, Kind.NUMBER).getAsDouble();
        if (!Double.isFinite(number) || number < minimum || number > maximum) fail(path, "number out of range");
    }

    private static JsonPrimitive primitive(JsonElement value, String path, Kind kind) {
        if (value == null || !value.isJsonPrimitive()) fail(path, "expected " + kind.name().toLowerCase());
        JsonPrimitive primitive = value.getAsJsonPrimitive();
        if (!(switch (kind) {
            case STRING -> primitive.isString();
            case NUMBER -> primitive.isNumber();
            case BOOLEAN -> primitive.isBoolean();
        })) fail(path, "expected " + kind.name().toLowerCase());
        return primitive;
    }

    private static void fail(String path, String reason) {
        throw new IllegalArgumentException("Invalid live snapshot " + path + ": " + reason);
    }

    private enum Kind { STRING, NUMBER, BOOLEAN }
    private record Position(int x, int y, int z) { }
}
