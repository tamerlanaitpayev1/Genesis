package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.CandidatePolicy;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.PersonalPolicyAdapter;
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
import java.util.Map;
import java.util.UUID;

/** Real packaged policy and physical outcomes. Matched direct dispatch, not an asynchronous runtime benchmark. */
public final class PersonalLearningPairedTrialGameTests implements FabricGameTest {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final String MODEL = "078cad98d16783cdd2e7714143e1a936045326c152a47cbf3daab10f43cb4c18";
    private static final String PICK = "minecraft:wooden_pickaxe";
    private static final int ARM_TICKS = 600, DECISION_INTERVAL = 10;

    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_personal_native_pair", tickLimit = 670)
    public void actualPackagedV2FrozenAndPersonalOutcomesAreRecordedWithoutAssumingBenefit(TestContext context) throws Exception {
        new Pair(context).run();
    }

    private static final class Pair implements AutoCloseable {
        static final long MAX_TRACE_BYTES = 8L * 1024 * 1024;
        final TestContext context;
        final AgentPolicy model;
        final String originalModel;
        final Path directory, trace;
        final long started = System.nanoTime();
        Arm frozen, personal;
        int calls;
        long bytes;
        long firstPumpWorldTick = -1, lastPumpWorldTick = -1;
        boolean done, closed;

        Pair(TestContext context) throws IOException {
            this.context = context;
            model = LiveLocalAgentRuntime.preferredBundledModel(); originalModel = model.encode();
            if (model.version() != 2 || !MODEL.equals(model.sha256()))
                throw new IOException("Paired trial requires the pinned actual packaged v2; no fixture/fallback weights");
            directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT)
                    .resolve("genesis-personal-paired-trials").resolve("matched-direct-" + UUID.randomUUID());
            Files.createDirectories(directory); trace = directory.resolve("events.jsonl");
            try {
                frozen = new Arm(this, "frozen", new BlockPos(12, 1, 12), false);
                personal = new Arm(this, "personal", new BlockPos(36, 1, 36), true);
                var header = row("initial-conditions");
                header.addProperty("scope", "Native Minecraft GameTest; two translated prepared arenas; exact packaged v2; direct synchronous selection/submission; not runtime-worker evidence");
                header.addProperty("limits", "600 ticks per arm;1200 colony-tick calls total;2 residents;one decision opportunity per10 ticks per arm;trace8MiB; no forced action sequence");
                header.addProperty("declaredInputsPerArm", "64 berries in barrel;one wooden pickaxe in own cargo;one coal ore;one oak log;one mature berry bush;one water block;needs8/8/8,health100;NATIVE_LONG");
                header.addProperty("limitations", "Shared TestServer clock/budget with alternating arm order; translated absolute coordinates and entity identities differ; random plant growth is disabled by TestServer; no async or FPS measurement; one finite pair cannot establish improvement or self-sufficiency");
                header.addProperty("modelIdentity", LiveLocalAgentRuntime.identity(model));
                header.addProperty("ruleHash", PersonalLearning.RULE_HASH);
                header.addProperty("runtimeWorkerUsed", false);
                header.add("frozen", frozen.summary(true)); header.add("personal", personal.summary(true)); write(header);
            } catch (IOException | RuntimeException | Error failure) { fail(failure); throw failure; }
        }

        void run() {
            // A final-task callback returning normally completes GameTest immediately. This is polling.
            context.runAtEveryTick(() -> {
                if (done) return;
                try {
                    long worldTick = context.getWorld().getTime();
                    if (calls == 0) firstPumpWorldTick = worldTick;
                    else context.assertTrue(worldTick > lastPumpWorldTick, "Paired callback ran twice without a native world tick");
                    lastPumpWorldTick = worldTick;
                    calls++;
                    // Both receive the same physical tick and decision opportunities. Alternate shared-budget priority.
                    if ((calls & 1) == 0) { frozen.pump(); personal.pump(); }
                    else { personal.pump(); frozen.pump(); }
                    if (calls % 100 == 0) {
                        var sample = row("sample"); sample.add("frozen", frozen.summary(false));
                        sample.add("personal", personal.summary(false)); write(sample);
                    }
                    if (calls < ARM_TICKS) return;
                    var summary = row("duration-reached-before-mechanism-checks"); summary.add("frozen", frozen.summary(true));
                    summary.add("personal", personal.summary(true)); summary.addProperty("improvementClaim", false);
                    summary.addProperty("comparisonScope", "Descriptive finite pair with matched direct decision opportunities; no assertion that personal mode is better");
                    write(summary); writeNew(directory.resolve("summary.json"), summary);
                    // Write measured outcomes before checking the mechanism, including a zero-update or no-benefit result.
                    context.assertTrue(calls == ARM_TICKS && frozen.pumpCalls == ARM_TICKS && personal.pumpCalls == ARM_TICKS,
                            "Paired observation did not execute all 600 callbacks and 1200 physical colony tick calls");
                    context.assertTrue(lastPumpWorldTick - firstPumpWorldTick >= ARM_TICKS - 1,
                            "Paired observation did not span 600 distinct native world ticks");
                    frozen.verify(); personal.verify();
                    context.assertTrue(originalModel.equals(model.encode()), "Trial changed the frozen base weights");
                    context.assertTrue(personal.colony.personalLearningState(personal.id).orElseThrow().updates() > 0,
                            "No real own personal update occurred; retained outcomes do not demonstrate learning execution");
                    close();
                    var verification = row("mechanism-checks-passed-and-colonies-closed");
                    verification.addProperty("mechanismVerified", true); verification.addProperty("modelHash", MODEL);
                    verification.addProperty("ruleHash", PersonalLearning.RULE_HASH);
                    verification.addProperty("frozenPumpCalls", frozen.pumpCalls); verification.addProperty("personalPumpCalls", personal.pumpCalls);
                    verification.addProperty("improvementClaim", false); writeNew(directory.resolve("verification.json"), verification);
                    // An XML PASS is insufficient: completion also requires the expected final evidence to exist on disk.
                    verifySavedEvidence("summary.json", summary); verifySavedEvidence("verification.json", verification);
                    context.assertTrue(bytes > 0 && Files.size(trace) == bytes && !Files.exists(directory.resolve("failure.json")),
                            "Paired final evidence is missing, incomplete, or records a failure");
                    done = true; context.complete();
                } catch (Exception failure) { done = true; fail(failure); throw new RuntimeException(failure); }
                catch (Error failure) { done = true; fail(failure); throw failure; }
            });
            context.runAtTick(650, () -> {
                if (done) return;
                done = true; var failure = new IllegalStateException("Paired native fixture exceeded its bounded duration");
                fail(failure); throw failure;
            });
        }

        JsonObject row(String phase) {
            var row = new JsonObject(); row.addProperty("phase", phase); row.addProperty("pairTickCalls", calls);
            row.addProperty("worldTime", context.getWorld().getTime());
            row.addProperty("firstPumpWorldTick", firstPumpWorldTick); row.addProperty("lastPumpWorldTick", lastPumpWorldTick);
            row.addProperty("elapsedPumpWorldTicks", calls == 0 ? 0 : lastPumpWorldTick - firstPumpWorldTick);
            row.addProperty("elapsedWallSeconds", (System.nanoTime() - started) / 1_000_000_000.0); return row;
        }
        void verifySavedEvidence(String name, JsonObject expected) throws IOException {
            JsonObject saved = JSON.fromJson(Files.readString(directory.resolve(name), StandardCharsets.UTF_8), JsonObject.class);
            context.assertTrue(expected.equals(saved), "Paired persisted evidence differs from the measured result: " + name);
        }
        void write(JsonObject row) throws IOException {
            byte[] value = (row + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes + value.length > MAX_TRACE_BYTES) throw new IOException("Paired trace reached its8MiB bound; prior evidence retained");
            Files.write(trace, value, bytes == 0 ? new StandardOpenOption[]{StandardOpenOption.CREATE_NEW}
                    : new StandardOpenOption[]{StandardOpenOption.APPEND}); bytes += value.length;
        }
        void fail(Throwable failure) {
            try {
                var error = row("failed"); String message = String.valueOf(failure.getMessage());
                error.addProperty("type", failure.getClass().getName()); error.addProperty("message", message.substring(0, Math.min(1024, message.length())));
                writeNew(directory.resolve("failure.json"), error);
            } catch (Exception outputFailure) { failure.addSuppressed(outputFailure); }
            try { close(); } catch (Exception closeFailure) { failure.addSuppressed(closeFailure); }
        }
        @Override public void close() throws IOException {
            if (closed) return;
            IOException failure = null;
            for (Arm arm : new Arm[]{frozen, personal}) if (arm != null) {
                try { arm.colony.close(); }
                catch (IOException error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
            }
            if (failure != null) throw failure;
            closed = true;
        }
    }

    private static final class Arm {
        final Pair pair;
        final String name, id;
        final boolean learning;
        final BlockPos barrel;
        final PersonalPolicyAdapter adapter;
        final Map<String, Integer> selected = new HashMap<>(), accepted = new HashMap<>();
        LiveSettlement colony;
        long rejected, learned, lastResolvedEpisode, pumpCalls;
        long completedMoves, movesOutsideTarget, movesWithinSameCell;

        Arm(Pair pair, String name, BlockPos localBarrel, boolean learning) throws IOException {
            this.pair = pair; this.name = name; this.learning = learning;
            adapter = new PersonalPolicyAdapter(pair.model);
            prepareArena(pair.context, localBarrel);
            barrel = pair.context.getAbsolutePos(localBarrel);
            var world = pair.context.getWorld(); var start = barrel.south(2);
            world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
            ((BarrelBlockEntity) world.getBlockEntity(barrel)).setStack(0, new ItemStack(Items.SWEET_BERRIES, 64));
            world.setBlockState(start.east(2), Blocks.COAL_ORE.getDefaultState());
            world.setBlockState(start.north(4), Blocks.OAK_LOG.getDefaultState());
            world.setBlockState(start.south(2), Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
            world.setBlockState(start.west(2).down(), Blocks.WATER.getDefaultState());
            Path file = pair.directory.resolve(name + "-colony.json");
            colony = LiveSettlement.create(world, barrel, 1, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", LiveLocalAgentRuntime.identity(pair.model));
                colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG);
                id = colony.agentResidentIds().getFirst();
                var entity = colony.residents().getFirst(); entity.refreshPositionAndAngles(start.getX() + .5, start.getY(), start.getZ() + .5, 0, 0);
                colony.close();
                var journal = WorldTransactionStore.open(file); var state = journal.state();
                var resident = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                resident.addProperty("hunger", 8); resident.addProperty("thirst", 8); resident.addProperty("fatigue", 8); resident.addProperty("health", 100);
                resident.getAsJsonObject("cargo").addProperty(PICK, 1);
                state.getAsJsonObject("initialItems").addProperty(PICK, 1);
                journal.updateState(state); // Declared matched initial input, before either measured trial starts.
                colony = LiveSettlement.open(world.getServer(), file); colony.tick();
                if (learning) colony.configurePersonalLearning(true, pair.model);
                colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) {
                try { colony.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        void pump() throws IOException {
            colony.tick();
            pumpCalls++;
            var state = colony.snapshot(); var resident = state.getAsJsonArray("residents").get(0).getAsJsonObject();
            checkBalance(state);
            AgentExperience.State memory = LiveAgentExperienceJson.read(resident.getAsJsonObject("agentExperience"), id,
                    state.get("tick").getAsLong(), resident.get("agentSequence").getAsLong());
            recordCompleted(memory);
            if (!colony.agentIdle(id)) return;
            if (learning) {
                var own = colony.personalLearningState(id).orElseThrow();
                if (own.pending() != null) {
                    var exact = memory.episodes().stream().filter(e -> e.sequence() == own.pending().receipt().sequence()).findFirst().orElseThrow();
                    if ("ACCEPTED".equals(exact.result())) return;
                    var proposal = PersonalLearning.propose(own, memory);
                    var applied = colony.applyPersonalLearningUpdate(id, proposal);
                    pair.context.assertTrue(applied == PersonalLearning.ApplyStatus.APPLIED, "Fresh native own update failed: " + applied);
                    learned++;
                    var row = pair.row("own-update"); row.addProperty("arm", name); row.addProperty("owner", id);
                    row.addProperty("sourceStateHash", own.sha256()); row.addProperty("receiptHash", proposal.receiptHash());
                    row.addProperty("updateHash", proposal.sha256()); row.addProperty("disposition", proposal.disposition().name());
                    row.addProperty("reward", proposal.reward()); row.addProperty("resultStateHash", colony.personalLearningState(id).orElseThrow().sha256());
                    pair.write(row);
                }
            }
            if (pair.calls % DECISION_INTERVAL != 0) return;
            var entity = colony.residents().stream().filter(e -> id.equals(e.residentId())).findFirst().orElseThrow();
            var view = colony.observeAgent(id, LiveLocalAgentRuntime.sensorTargets(entity.getBlockPos()));
            CandidatePolicy.Decision decision;
            dev.genesis.core.agent.WorldAgentProtocol.Submission submission;
            PersonalLearning.Receipt receipt = null;
            if (learning) {
                var choice = adapter.select(view, colony.personalLearningState(id).orElseThrow()); decision = choice.decision(); receipt = choice.receipt();
                submission = colony.submitPersonalAgent(id, decision.intent(), receipt);
            } else {
                decision = pair.model.decide(view); submission = colony.submitAgent(id, decision.intent());
            }
            pair.context.assertTrue(MODEL.equals(decision.modelHash()) && view.blocks().size() <= 64 && decision.candidateCount() <= 128,
                    "Actual paired selection changed model or observation/candidate bounds");
            selected.merge(decision.intent().kind().name(), 1, Integer::sum);
            if (submission.accepted()) accepted.merge(decision.intent().kind().name(), 1, Integer::sum); else rejected++;
            var row = pair.row("actual-selection"); row.addProperty("arm", name);
            var observation = JSON.toJsonTree(view).getAsJsonObject(); observation.remove("token");
            var chosen = JSON.toJsonTree(decision).getAsJsonObject(); chosen.getAsJsonObject("intent").remove("token");
            row.add("observationWithoutAuthority", observation); row.add("decisionWithoutAuthority", chosen); row.add("submission", JSON.toJsonTree(submission));
            if (receipt != null) { row.addProperty("receiptHash", receipt.sha256()); row.addProperty("baseScore", receipt.baseScore()); }
            pair.write(row);
        }

        void recordCompleted(AgentExperience.State memory) throws IOException {
            for (var episode : memory.episodes()) if (episode.sequence() > lastResolvedEpisode && !"ACCEPTED".equals(episode.result())) {
                lastResolvedEpisode = episode.sequence();
                if (episode.action().kind() == dev.genesis.core.agent.WorldAgentProtocol.Kind.MOVE && "COMPLETED".equals(episode.result())) {
                    completedMoves++;
                    if (!episode.action().target().equals(episode.after().position())) movesOutsideTarget++;
                    if (episode.before().body().position().equals(episode.after().position())) movesWithinSameCell++;
                }
                var row = pair.row("actual-outcome"); row.addProperty("arm", name); row.add("episode", JSON.toJsonTree(episode)); pair.write(row);
            }
        }
        JsonObject summary(boolean includeSnapshot) {
            var state = colony.snapshot(); var result = new JsonObject(); result.addProperty("arm", name);
            result.addProperty("physicalPumpCalls", pumpCalls);
            result.addProperty("learningEnabled", learning); result.addProperty("tick", state.get("tick").getAsLong());
            result.add("selected", JSON.toJsonTree(selected)); result.add("accepted", JSON.toJsonTree(accepted));
            result.addProperty("rejected", rejected); result.addProperty("appliedUpdatesIncludingSkips", learned);
            result.addProperty("completedMoves", completedMoves); result.addProperty("completedMoveOutsideTarget", movesOutsideTarget);
            result.addProperty("completedMoveStayedInSameCell", movesWithinSameCell);
            result.add("nativeInventory", JSON.toJsonTree(inventoryCounts()));
            for (String field : new String[]{"initialItems", "produced", "consumed", "crafted", "imported", "exported"}) result.add(field, state.get(field).deepCopy());
            var resident = state.getAsJsonArray("residents").get(0).getAsJsonObject();
            for (String field : new String[]{"health", "hunger", "thirst", "fatigue", "cargo", "tools", "personalLearning"}) result.add(field, resident.get(field).deepCopy());
            colony.personalLearningState(id).ifPresent(own -> {
                result.addProperty("privateStateHash", own.sha256());
                result.addProperty("personalResidualL1", own.residual().stream().mapToDouble(Math::abs).sum());
            });
            if (includeSnapshot) result.add("snapshot", state); return result;
        }
        void verify() {
            var state = colony.snapshot(); checkBalance(state);
            pair.context.assertTrue(!accepted.isEmpty(), "Arm produced no accepted actual model action: " + name);
            pair.context.assertTrue(LiveLocalAgentRuntime.identity(pair.model).equals(state.get("controllerId").getAsString()), "Controller identity changed");
            pair.context.assertTrue(learning == colony.personalLearningEnabled(), "Learning mode changed during trial");
            if (!learning) pair.context.assertTrue(colony.personalLearningState(id).isEmpty(), "Frozen arm acquired personal state");
        }
        Map<String, Integer> inventoryCounts() {
            var result = new HashMap<String, Integer>();
            var inventory = (BarrelBlockEntity) pair.context.getWorld().getBlockEntity(barrel);
            if (inventory == null) throw new IllegalStateException("Declared barrel disappeared");
            for (int slot = 0; slot < inventory.size(); slot++) {
                var stack = inventory.getStack(slot);
                if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
            }
            return result;
        }
        void checkBalance(JsonObject state) {
            var expected = new HashMap<String, Integer>(); var actual = inventoryCounts();
            for (String source : new String[]{"initialItems", "produced", "crafted", "imported"})
                state.getAsJsonObject(source).entrySet().forEach(e -> expected.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
            for (String sink : new String[]{"consumed", "exported"})
                state.getAsJsonObject(sink).entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
            for (var entry : state.getAsJsonArray("residents")) {
                var resident = entry.getAsJsonObject();
                resident.getAsJsonObject("cargo").entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
                resident.getAsJsonObject("tools").entrySet().forEach(e -> actual.merge(e.getKey(), 1, Integer::sum));
            }
            actual.entrySet().removeIf(e -> e.getValue() == 0); expected.entrySet().removeIf(e -> e.getValue() == 0);
            pair.context.assertTrue(expected.equals(actual), "Native item imbalance in " + name + ": " + expected + " versus " + actual);
        }
    }

    private static void prepareArena(TestContext context, BlockPos centre) {
        for (int dx = -8; dx <= 8; dx++) for (int dz = -8; dz <= 8; dz++) {
            context.setBlockState(centre.add(dx, -1, dz), Blocks.DIRT);
            boolean edge = Math.abs(dx) == 8 || Math.abs(dz) == 8;
            for (int dy = 0; dy < 3; dy++) context.setBlockState(centre.add(dx, dy, dz), edge ? Blocks.BEDROCK : Blocks.AIR);
        }
    }
    private static void writeNew(Path file, JsonObject value) throws IOException {
        Files.writeString(file, value.toString() + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
    }
}
