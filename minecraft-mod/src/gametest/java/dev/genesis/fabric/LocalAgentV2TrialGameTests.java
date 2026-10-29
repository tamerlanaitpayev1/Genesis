package dev.genesis.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.WorldAgentProtocol;
import dev.genesis.core.agent.WorldAgentProtocol.Kind;
import dev.genesis.core.agent.WorldAgentProtocol.Observation;
import dev.genesis.core.production.ToolCatalog;
import dev.genesis.fabric.live.LiveLocalAgentRuntime;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;

/** Real packaged v2 weights; finite prepared native fixtures. No action requests are scripted by these trials. */
public final class LocalAgentV2TrialGameTests implements FabricGameTest {
    private static final String PICK = "minecraft:wooden_pickaxe", COAL = "minecraft:coal", BERRY = "minecraft:sweet_berries";
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_trained_v2", tickLimit = 1700)
    public void packagedV2EquipsMinesAndDepositsThroughOrdinaryLocalSenses(TestContext context) throws Exception {
        new Trial(context, Scenario.MINING).run(1600, 1690);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_trained_v2", tickLimit = 900)
    public void packagedV2PrioritizesUrgentFoodAndWaterWhileWoodCannotMineIron(TestContext context) throws Exception {
        new Trial(context, Scenario.URGENT_TIER).run(800, 890);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_trained_v2", tickLimit = 2400)
    public void tenPackagedV2ResidentsResumeTheirOwnDiskStateWithOneWorkerPerGeneration(TestContext context) throws Exception {
        new Trial(context, Scenario.TEN_REOPEN).run(2200, 2390);
    }

    private enum Scenario { MINING, URGENT_TIER, TEN_REOPEN }
    private record DecisionEvidence(Observation observation, CandidatePolicy.Decision decision, long inferenceWallNanos) { }

    /** Transparent recorder around the exact packaged scorer. No weights, observations or chosen intents are changed. */
    private static final class RecordingPolicy implements AgentPolicy {
        final AgentPolicy actual;
        final ArrayBlockingQueue<DecisionEvidence> decisions;
        RecordingPolicy(AgentPolicy actual, ArrayBlockingQueue<DecisionEvidence> decisions) {
            this.actual = actual; this.decisions = decisions;
        }
        @Override public int version() { return actual.version(); }
        @Override public String encode() { return actual.encode(); }
        @Override public String sha256() { return actual.sha256(); }
        @Override public String semantics() { return actual.semantics(); }
        @Override public String sensorContract() { return actual.sensorContract(); }
        @Override public CandidatePolicy.Decision decide(Observation observation) {
            long started = System.nanoTime();
            var selected = actual.decide(observation);
            // One runtime job is in flight. The server drains this bounded queue without worker-side disk IO.
            if (!decisions.offer(new DecisionEvidence(observation, selected, System.nanoTime() - started)))
                throw new IllegalStateException("Native trial decision recorder exceeded its two-record bound");
            return selected;
        }
    }

    private static final class Trial implements AutoCloseable {
        private static final long MAX_TRACE_BYTES = 48L * 1024 * 1024;
        final TestContext context;
        final Scenario scenario;
        final int population;
        final BlockPos barrel, start, coal, iron;
        final Path file, trace;
        final String modelIdentity;
        final ArrayBlockingQueue<DecisionEvidence> decisions = new ArrayBlockingQueue<>(2);
        final Map<String, Long> sequences = new HashMap<>();
        final Map<String, Integer> decisionsByKind = new HashMap<>(), acceptedByKind = new HashMap<>();
        LiveSettlement colony;
        LiveLocalAgentRuntime runtime;
        boolean done, reopening, reopened, shuttingDown;
        long activeTicks, bytesWritten, lastAccepted, priorAccepted, priorRejected, priorDispatched;
        long equipAcceptedAt = -1, mineAcceptedAt = -1, minedObservedAt = -1, depositedObservedAt = -1;
        long decisionCount, maxInferenceWallNanos, observedIronWithWood, generations = 1;
        double minimumHunger = 100, minimumThirst = 100;
        String firstAccepted = "";

        Trial(TestContext context, Scenario scenario) throws IOException {
            this.context = context; this.scenario = scenario; population = scenario == Scenario.TEN_REOPEN ? 10 : 1;
            barrel = SettlementFixture.prepare(context); start = barrel.south(2);
            coal = start.east(2); iron = start.south(2);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            var inventory = inventory();
            inventory.setStack(0, new ItemStack(Items.SWEET_BERRIES, 64));
            if (population == 10) {
                inventory.setStack(1, new ItemStack(Items.SWEET_BERRIES, 64));
                for (int dz = -3; dz <= 3; dz++) {
                    context.getWorld().setBlockState(barrel.add(-2, -1, dz), Blocks.WATER.getDefaultState());
                    context.getWorld().setBlockState(barrel.add(3, 0, dz),
                            Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
                }
            } else {
                context.getWorld().setBlockState(start.west(2).down(), Blocks.WATER.getDefaultState());
                context.getWorld().setBlockState(coal, Blocks.COAL_ORE.getDefaultState());
                if (scenario == Scenario.URGENT_TIER) context.getWorld().setBlockState(iron, Blocks.IRON_ORE.getDefaultState());
            }
            Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-trained-v2-trials");
            Files.createDirectories(directory);
            String unique = scenario.name().toLowerCase(java.util.Locale.ROOT) + "-" + UUID.randomUUID();
            file = directory.resolve(unique + ".json"); trace = directory.resolve(unique + ".jsonl");
            AgentPolicy model = LiveLocalAgentRuntime.preferredBundledModel();
            if (model.version() != 2) throw new IOException("This v2 trial requires an actual packaged trained v2 artifact; no v1/fixture fallback");
            modelIdentity = LiveLocalAgentRuntime.identity(model);
            colony = LiveSettlement.create(context.getWorld(), barrel, population, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", modelIdentity);
                for (int i = 0; i < population; i++) {
                    BlockPos position = population == 1 ? start
                            : barrel.add(i % 3 - 1, 0, i < 6 ? 1 + i / 3 : -1 - (i - 6) / 3);
                    colony.residents().get(i).refreshPositionAndAngles(position.getX() + .5, position.getY(), position.getZ() + .5, 0, 0);
                }
                colony.close();
                var journal = WorldTransactionStore.open(file); var initial = journal.state();
                int index = 0;
                for (var element : initial.getAsJsonArray("residents")) {
                    var resident = element.getAsJsonObject();
                    resident.addProperty("hunger", scenario == Scenario.MINING ? 8 : scenario == Scenario.URGENT_TIER ? 94 : 65 + index % 4 * 5);
                    resident.addProperty("thirst", scenario == Scenario.MINING ? 8 : scenario == Scenario.URGENT_TIER ? 94 : 65 + index % 3 * 5);
                    resident.addProperty("fatigue", population == 1 ? 10 : 45 + index % 5 * 5);
                    if (scenario == Scenario.MINING) resident.getAsJsonObject("cargo").addProperty(PICK, 1);
                    if (scenario == Scenario.URGENT_TIER) resident.getAsJsonObject("tools").addProperty(PICK, ToolCatalog.maxUses(PICK));
                    index++;
                }
                // The one supplied tool is a declared initial item, never claimed as learned crafting or mining.
                if (population == 1) initial.getAsJsonObject("initialItems").addProperty(PICK, 1);
                journal.updateState(initial);
                colony = LiveSettlement.open(context.getWorld().getServer(), file); colony.tick();
                runtime = new LiveLocalAgentRuntime(colony, new RecordingPolicy(model, decisions));
                var header = new JsonObject();
                header.addProperty("phase", "initial-conditions");
                header.addProperty("evidence", "Actual Minecraft GameTest; exact packaged trained v2 policy; ordinary runtime sensors; no scripted intents");
                header.addProperty("limitations", "Finite prepared map and initial needs/items; not self-sufficiency, novel generalization, emergent society or learned safety constraints");
                header.addProperty("scenario", scenario.name()); header.addProperty("population", population);
                header.addProperty("modelIdentity", modelIdentity); header.addProperty("modelHash", model.sha256());
                header.addProperty("modelVersion", model.version()); header.addProperty("algorithmSemantics", model.semantics());
                header.addProperty("sensorContract", model.sensorContract()); header.addProperty("catalogHash", CandidatePolicyV2.CATALOG_SHA256);
                header.addProperty("fixtureTool", scenario == Scenario.MINING ? "Declared paid input in own cargo; model must choose EQUIP"
                        : scenario == Scenario.URGENT_TIER ? "Declared initial equipped wood pickaxe; iron restriction is an affordance mask" : "No supplied tools");
                header.add("initialState", colony.snapshot()); header.add("initialNativeInventory", JSON.toJsonTree(inventoryCounts()));
                if (population == 1) header.add("coalOreFixture", JSON.toJsonTree(position(coal)));
                if (scenario == Scenario.URGENT_TIER) header.add("ironOreFixture", JSON.toJsonTree(position(iron)));
                write(header); inspect(); colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }

        void run(int duration, int timeout) {
            context.runAtEveryTick(() -> {
                if (done) return;
                try {
                    if (shuttingDown) {
                        runtime.tick(); drainDecisions();
                        if (runtime.computationExited() && runtime.workerTerminated()) {
                            sample("completed-with-worker-exit-proof", true); done = true; context.complete();
                        }
                        return;
                    }
                    if (reopening) {
                        runtime.tick(); drainDecisions();
                        if (!runtime.computationExited() || !runtime.workerTerminated()) return;
                        sample("old-worker-terminated-before-reopen", false);
                        priorAccepted += runtime.diagnostics().get("accepted").getAsLong();
                        priorRejected += runtime.diagnostics().get("rejected").getAsLong();
                        priorDispatched += runtime.diagnostics().get("dispatched").getAsLong();
                        colony.close(); var saved = WorldTransactionStore.open(file).state(); saved.addProperty("paused", true);
                        colony = LiveSettlement.open(context.getWorld().getServer(), file);
                        context.assertTrue(saved.equals(colony.snapshot()), "Disk reopening changed personal identity, memory, equipment, task or ledger");
                        context.assertTrue(colony.agentPaused(), "Reopened trained colony started itself without explicit resume");
                        colony.tick();
                        AgentPolicy selected = LiveLocalAgentRuntime.bundledModelForIdentity(colony.controllerId());
                        context.assertTrue(selected.version() == 2 && LiveLocalAgentRuntime.identity(selected).equals(modelIdentity),
                                "Saved v2 identity was silently switched to another model/family");
                        runtime = new LiveLocalAgentRuntime(colony, new RecordingPolicy(selected, decisions));
                        generations++; lastAccepted = 0; reopened = true; reopening = false;
                        sample("disk-reopened-paused-exact-model", true); colony.setPaused(false); return;
                    }
                    colony.tick(); runtime.tick(); drainDecisions(); activeTicks++;
                    var diagnostics = runtime.diagnostics();
                    context.assertTrue(diagnostics.get("queueSize").getAsInt() <= 1, "Actual model work queue grew beyond one job");
                    long accepted = diagnostics.get("accepted").getAsLong();
                    if (accepted != lastAccepted || activeTicks % 10 == 0) inspect();
                    lastAccepted = accepted;
                    if (activeTicks % 50 == 0) sample("running", false);
                    if (scenario == Scenario.TEN_REOPEN && !reopened && activeTicks >= duration / 2) {
                        sample("before-disk-reopen", true); colony.setPaused(true); runtime.close(); reopening = true; return;
                    }
                    if (activeTicks < duration) return;
                    inspect(); sample("finite-horizon-evaluation", true); verify();
                    colony.setPaused(true); runtime.close(); colony.close(); shuttingDown = true;
                } catch (Exception failure) { done = true; failed(failure); throw new RuntimeException(failure); }
                catch (Error failure) { done = true; failed(failure); throw failure; }
            });
            context.runAtTick(timeout, () -> {
                if (done) return;
                done = true; var failure = new IllegalStateException("Actual v2 native trial exceeded bounded ticks: " + runtime.status());
                failed(failure); throw failure;
            });
        }

        private void drainDecisions() throws IOException {
            DecisionEvidence evidence;
            while ((evidence = decisions.poll()) != null) {
                Observation view = evidence.observation(); var selected = evidence.decision();
                context.assertTrue(view.blocks().size() <= 64 && selected.candidateCount() <= 128
                                && selected.modelHash().equals(modelIdentity.substring("local-v2:".length())),
                        "Recorded actual inference exceeded bounds or changed model identity");
                decisionCount++; maxInferenceWallNanos = Math.max(maxInferenceWallNanos, evidence.inferenceWallNanos());
                decisionsByKind.merge(selected.intent().kind().name(), 1, Integer::sum);
                if (scenario == Scenario.URGENT_TIER && view.equipment().known()
                        && view.equipment().remainingUses().containsKey(PICK)
                        && view.blocks().stream().anyMatch(cell -> cell.position().equals(position(iron)) && cell.blockId().equals("minecraft:iron_ore")))
                    observedIronWithWood++;
                var observation = JSON.toJsonTree(view).getAsJsonObject(); observation.remove("token");
                var decision = JSON.toJsonTree(selected).getAsJsonObject(); decision.getAsJsonObject("intent").remove("token");
                var row = base("actual-policy-decision"); row.addProperty("inferenceWallNanos", evidence.inferenceWallNanos());
                row.add("observationWithoutAuthorityToken", observation); row.add("decisionWithoutAuthorityToken", decision);
                row.add("runtimeAtDrain", runtime.diagnostics()); write(row);
                if (scenario == Scenario.URGENT_TIER) context.assertTrue(
                        !(selected.intent().kind() == Kind.HARVEST && position(iron).equals(selected.intent().target())),
                        "Wood-tier model proposed mining the visible iron block; candidate/physical tier contract violated");
            }
        }

        private void inspect() throws IOException {
            var state = colony.snapshot(); assertBalance(state);
            for (var element : state.getAsJsonArray("residents")) {
                var resident = element.getAsJsonObject(); String id = resident.get("id").getAsString();
                minimumHunger = Math.min(minimumHunger, resident.get("hunger").getAsDouble());
                minimumThirst = Math.min(minimumThirst, resident.get("thirst").getAsDouble());
                long sequence = resident.get("agentSequence").getAsLong();
                if (sequence <= sequences.getOrDefault(id, 0L)) continue;
                sequences.put(id, sequence);
                var episodes = resident.getAsJsonObject("agentExperience").getAsJsonArray("episodes");
                var episode = episodes.get(episodes.size() - 1).getAsJsonObject();
                String kind = episode.getAsJsonObject("action").get("kind").getAsString();
                acceptedByKind.merge(kind, 1, Integer::sum);
                if (firstAccepted.isEmpty()) firstAccepted = kind;
                if (kind.equals("EQUIP") && equipAcceptedAt < 0) equipAcceptedAt = activeTicks;
                if (resident.get("task").getAsString().equals("AGENT_MINE") && mineAcceptedAt < 0) mineAcceptedAt = activeTicks;
                var accepted = base("accepted-model-action"); accepted.add("episode", episode.deepCopy());
                accepted.add("bodyAndLedger", compact(state)); write(accepted);
            }
            if (count(state, "produced", COAL) > 0 && minedObservedAt < 0) minedObservedAt = activeTicks;
            if (inventoryCounts().getOrDefault(COAL, 0) > 0 && depositedObservedAt < 0) depositedObservedAt = activeTicks;
        }

        private void verify() {
            var state = colony.snapshot(); assertBalance(state);
            context.assertTrue(state.getAsJsonArray("residents").size() == population, "Trained trial changed population identities");
            for (var element : state.getAsJsonArray("residents")) {
                var resident = element.getAsJsonObject();
                context.assertTrue(resident.get("health").getAsDouble() > 0, "Finite fixture lost " + resident.get("id"));
                context.assertTrue(resident.get("agentSequence").getAsLong() > 0
                                && resident.getAsJsonObject("agentExperience").get("ownerId").equals(resident.get("id")),
                        "A resident received no actual learned decision or another person's experience");
            }
            context.assertTrue(decisionCount > 0 && priorAccepted + runtime.diagnostics().get("accepted").getAsLong() > 0,
                    "Packaged v2 produced no accepted native decision");
            if (scenario == Scenario.MINING) {
                context.assertTrue(equipAcceptedAt >= 0 && mineAcceptedAt > equipAcceptedAt
                                && minedObservedAt >= mineAcceptedAt && depositedObservedAt >= minedObservedAt,
                        "Finite learned mining cycle incomplete: " + metrics()
                                + "; retaining coal without DEPOSIT is a reported policy failure, never forced by this trial");
                var resident = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                context.assertTrue(context.getWorld().getBlockState(coal).isAir() && count(state, "produced", COAL) == 1
                                && inventoryCounts().getOrDefault(COAL, 0) == 1 && count(resident, "cargo", COAL) == 0
                                && count(resident, "cargo", PICK) == 0 && count(resident, "tools", PICK) == ToolCatalog.maxUses(PICK) - 1
                                && count(state, "consumed", PICK) == 0 && count(state, "crafted", PICK) == 0,
                        "Real model's completed cycle did not retain exactly one mined coal and one unit of tool wear");
            } else if (scenario == Scenario.URGENT_TIER) {
                context.assertTrue(firstAccepted.equals("EAT") || firstAccepted.equals("DRINK"),
                        "Actual urgent policy chose " + firstAccepted + " before either urgent food/water action");
                context.assertTrue(minimumHunger < 70 && minimumThirst < 70 && count(state, "consumed", BERRY) > 0,
                        "Actual policy did not relieve both urgent bodily needs using real food/water");
                context.assertTrue(observedIronWithWood > 0 && context.getWorld().getBlockState(iron).isOf(Blocks.IRON_ORE)
                                && count(state, "produced", "minecraft:raw_iron") == 0,
                        "Wood-tier iron restriction was violated or never physically observed in the fixture");
            } else {
                context.assertTrue(reopened && generations == 2 && priorAccepted > 0
                                && runtime.diagnostics().get("accepted").getAsLong() > 0 && count(state, "consumed", BERRY) > 0,
                        "Ten-resident trial omitted actual learned behavior on either side of disk reopen");
            }
        }

        private JsonObject metrics() {
            var metrics = new JsonObject();
            metrics.addProperty("activeTicks", activeTicks); metrics.addProperty("runtimeGenerations", generations);
            metrics.addProperty("decisionCount", decisionCount); metrics.addProperty("maxInferenceWallNanos", maxInferenceWallNanos);
            metrics.addProperty("accepted", priorAccepted + runtime.diagnostics().get("accepted").getAsLong());
            metrics.addProperty("rejected", priorRejected + runtime.diagnostics().get("rejected").getAsLong());
            metrics.addProperty("dispatched", priorDispatched + runtime.diagnostics().get("dispatched").getAsLong());
            metrics.addProperty("firstAcceptedAction", firstAccepted); metrics.addProperty("equipAcceptedAt", equipAcceptedAt);
            metrics.addProperty("mineAcceptedAt", mineAcceptedAt); metrics.addProperty("minedFirstObservedAt", minedObservedAt);
            metrics.addProperty("nativeDepositFirstObservedAt", depositedObservedAt);
            metrics.addProperty("requestedMiningCycleComplete", equipAcceptedAt >= 0 && mineAcceptedAt > equipAcceptedAt
                    && minedObservedAt >= mineAcceptedAt && depositedObservedAt >= minedObservedAt);
            metrics.addProperty("minimumObservedHunger", minimumHunger); metrics.addProperty("minimumObservedThirst", minimumThirst);
            metrics.addProperty("ironObservedWithWoodPick", observedIronWithWood); metrics.addProperty("diskReopened", reopened);
            metrics.add("decisionsByKind", JSON.toJsonTree(decisionsByKind)); metrics.add("acceptedByKind", JSON.toJsonTree(acceptedByKind));
            return metrics;
        }
        private JsonObject base(String phase) {
            var row = new JsonObject(); row.addProperty("phase", phase); row.addProperty("modelIdentity", modelIdentity);
            row.addProperty("worldTick", context.getWorld().getTime()); row.addProperty("activeTicks", activeTicks);
            row.addProperty("runtimeGeneration", generations); return row;
        }
        private void sample(String phase, boolean fullState) throws IOException {
            var row = base(phase); row.add("metrics", metrics()); row.add("runtime", runtime.diagnostics());
            var state = colony.snapshot(); row.add(fullState ? "state" : "bodyAndLedger", fullState ? state : compact(state)); write(row);
        }
        private JsonObject compact(JsonObject state) {
            var result = new JsonObject();
            for (String field : List.of("tick", "paused", "controller", "controllerId", "initialItems", "produced", "crafted", "consumed", "imported", "exported"))
                if (state.has(field)) result.add(field, state.get(field).deepCopy());
            var residents = new com.google.gson.JsonArray();
            for (var element : state.getAsJsonArray("residents")) {
                var original = element.getAsJsonObject(); var resident = new JsonObject();
                for (String field : List.of("id", "agentSequence", "task", "work", "actionResult", "health", "hunger", "thirst", "fatigue", "x", "y", "z", "cargo", "tools"))
                    resident.add(field, original.get(field).deepCopy());
                residents.add(resident);
            }
            result.add("residents", residents); result.add("nativeInventory", JSON.toJsonTree(inventoryCounts())); return result;
        }
        private void write(JsonObject row) throws IOException {
            byte[] bytes = (row + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytesWritten + bytes.length > MAX_TRACE_BYTES) throw new IOException("Native trial trace exceeded 48 MiB bound; evidence retained, trial stopped");
            Files.write(trace, bytes, bytesWritten == 0 ? new StandardOpenOption[]{StandardOpenOption.CREATE_NEW}
                    : new StandardOpenOption[]{StandardOpenOption.APPEND}); bytesWritten += bytes.length;
        }
        private BarrelBlockEntity inventory() { return (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel); }
        private Map<String, Integer> inventoryCounts() {
            var result = new HashMap<String, Integer>(); var inventory = inventory();
            for (int slot = 0; slot < inventory.size(); slot++) {
                var stack = inventory.getStack(slot);
                if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
            }
            return result;
        }
        private void assertBalance(JsonObject state) {
            var expected = new HashMap<String, Integer>(); var actual = inventoryCounts();
            for (String source : List.of("initialItems", "produced", "crafted", "imported"))
                state.getAsJsonObject(source).entrySet().forEach(e -> expected.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
            for (String sink : List.of("consumed", "exported"))
                state.getAsJsonObject(sink).entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
            for (var element : state.getAsJsonArray("residents")) {
                var resident = element.getAsJsonObject();
                resident.getAsJsonObject("cargo").entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
                resident.getAsJsonObject("tools").entrySet().forEach(e -> actual.merge(e.getKey(), 1, Integer::sum));
            }
            actual.entrySet().removeIf(e -> e.getValue() == 0); expected.entrySet().removeIf(e -> e.getValue() == 0);
            context.assertTrue(expected.equals(actual), "Actual native item ledger drifted: " + expected + " versus " + actual);
        }
        private void failed(Throwable failure) {
            try { if (runtime != null && Files.exists(trace)) { drainDecisions(); sample("failed: " + failure.getMessage(), true); } }
            catch (Exception | AssertionError outputFailure) { failure.addSuppressed(outputFailure); }
            try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            try { if (runtime != null && Files.exists(trace)) sample("failure-stop-requested", false); }
            catch (Exception | AssertionError outputFailure) { failure.addSuppressed(outputFailure); }
        }
        @Override public void close() throws IOException {
            if (runtime != null) runtime.close();
            if (colony != null) colony.close();
        }
    }

    private static int count(JsonObject state, String field, String item) {
        var map = state.getAsJsonObject(field); return map.has(item) ? map.get(item).getAsInt() : 0;
    }
    private static WorldAgentProtocol.Position position(BlockPos pos) {
        return new WorldAgentProtocol.Position(pos.getX(), pos.getY(), pos.getZ());
    }
}
