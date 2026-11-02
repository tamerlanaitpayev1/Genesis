package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.WorldAgentProtocol.*;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.PersonalPolicyAdapter;
import dev.genesis.fabric.live.LiveGeology;
import dev.genesis.fabric.live.LiveNeeds;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.Entity;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Explicit causal executor proof: the fixture supplies MOVE; no policy or rescue decision is installed. */
public final class AgentMiningSupportRegressionGameTests implements FabricGameTest {
    private static final String ID = "resident-1", PICK = "minecraft:wooden_pickaxe", COAL = "minecraft:coal";
    private static final int INITIAL_USES = 59;

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_mining_support_proof", tickLimit = 400)
    public void fractionalSupportOverlapRefusesMiningUntilExplicitMoveThenResumesAndPaysOnce(TestContext context) throws Exception {
        var fixture = new Fixture(context);
        int[] phase = {0}; boolean[] done = {false}; Intent[] mine = {null}; long[] completedAt = {-1};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick(); balance(context, fixture);
                context.assertTrue(fixture.colony.agentDispatchAvailable(), "Proof requires loaded, entity-ticking active chunks");
                if (phase[0] == 0) {
                    var body = fixture.body(); var column = supportColumn(fixture.ore);
                    context.assertTrue(body.getBlockPos().equals(fixture.ore.up().south())
                                    && body.getBoundingBox().intersects(column)
                                    && context.getWorld().getOtherEntities(null, column, Entity::isAlive).contains(body),
                            "Fixture must overlap ore support fractionally while its integer body cell is adjacent");
                    context.assertTrue(!LiveGeology.agentMiningAvailable(context.getWorld(), body.getBlockPos(), fixture.ore, Set.of(), 0),
                            "Native geology allowed removing this resident's support");
                    var view = fixture.observe(fixture.ore); var before = fixture.person().deepCopy();
                    var result = fixture.colony.submitAgent(ID, intent(view, Kind.HARVEST, fixture.ore));
                    context.assertTrue(!result.accepted() && result.reason().equals("MINING_UNAVAILABLE"),
                            "Support-overlapping request was not refused by the existing mining guard: " + result);
                    unchangedAcceptedAndResources(context, fixture, before);
                    assertUnmined(context, fixture);
                    var moved = fixture.accept(Kind.MOVE, fixture.away);
                    context.assertTrue(moved.sequence() == before.get("agentSequence").getAsLong() + 1,
                            "Refusal consumed an accepted-action sequence");
                    phase[0] = 1;
                } else if (phase[0] == 1 && fixture.idle()) {
                    var body = fixture.body();
                    context.assertTrue(body.getBlockPos().equals(fixture.away) && !body.getBoundingBox().intersects(supportColumn(fixture.ore)),
                            "The explicitly requested native MOVE did not leave the support column");
                    context.assertTrue(LiveGeology.agentMiningAvailable(context.getWorld(), body.getBlockPos(), fixture.ore, Set.of(), 0),
                            "The same unchanged ore stayed unavailable after the body moved away");
                    assertUnmined(context, fixture);
                    mine[0] = fixture.accept(Kind.HARVEST, fixture.ore);
                    context.assertTrue(fixture.person().get("task").getAsString().equals("AGENT_MINE"), "Exact ore did not select native mining");
                    phase[0] = 2;
                } else if (phase[0] == 2 && fixture.person().get("work").getAsInt() >= 10) {
                    int paidWork = fixture.person().get("work").getAsInt();
                    long sequence = fixture.person().get("agentSequence").getAsLong();
                    assertUnmined(context, fixture);
                    fixture.reopenExact();
                    context.assertTrue(fixture.person().get("work").getAsInt() == paidWork
                                    && fixture.person().get("agentSequence").getAsLong() == sequence
                                    && fixture.person().get("task").getAsString().equals("AGENT_MINE"),
                            "Disk resume reset accepted mining or its paid work");
                    assertUnmined(context, fixture); fixture.colony.setPaused(false); phase[0] = 3;
                } else if (phase[0] == 3 && fixture.idle()) {
                    assertMinedOnce(context, fixture, mine[0].sequence());
                    var before = fixture.person().deepCopy();
                    context.assertTrue(!fixture.colony.submitAgent(ID, mine[0]).accepted(), "Completed request replayed before reopen");
                    unchangedAcceptedAndResources(context, fixture, before);
                    fixture.reopenExact();
                    assertMinedOnce(context, fixture, mine[0].sequence());
                    context.assertTrue(WorldTransactionStore.open(fixture.file).pending().isEmpty(), "Completed extraction left pending world operations");
                    fixture.colony.setPaused(false);
                    before = fixture.person().deepCopy();
                    context.assertTrue(!fixture.colony.submitAgent(ID, mine[0]).accepted(), "Completed request replayed after disk reopen");
                    unchangedAcceptedAndResources(context, fixture, before);
                    var emptyView = fixture.observe(fixture.ore);
                    var duplicate = fixture.colony.submitAgent(ID, intent(emptyView, Kind.HARVEST, fixture.ore));
                    context.assertTrue(!duplicate.accepted(), "A fresh request harvested the already removed ore");
                    unchangedAcceptedAndResources(context, fixture, before);
                    completedAt[0] = fixture.colony.agentTick(); phase[0] = 4;
                } else if (phase[0] == 4 && fixture.colony.agentTick() - completedAt[0] >= 20) {
                    assertMinedOnce(context, fixture, mine[0].sequence()); balance(context, fixture);
                    fixture.close(); done[0] = true; context.complete();
                }
            } catch (Exception failure) { done[0] = true; fixture.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; fixture.failed(failure); throw failure; }
        });
        context.runAtTick(380, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Mining support proof timed out in phase " + phase[0] + ": " + fixture.colony.status());
            fixture.failed(failure); throw failure;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_mining_support_proof", tickLimit = 100)
    public void idleMiningRefusalIsDurableDeduplicatedAndReplacedByAcceptance(TestContext context) throws Exception {
        var f = new Fixture(context);
        once(context, f, () -> {
            var view = f.observe(f.ore); var before = f.person().deepCopy();
            var request = intent(view, Kind.HARVEST, f.ore);
            context.assertTrue(!f.colony.submitAgent(ID, request).accepted(), "Unsafe ore unexpectedly accepted");
            unchangedAcceptedAndResources(context, f, before); assertUnmined(context, f);
            var next = f.observe(f.ore); assertRefusal(context, next, request, f.ore);
            byte[] published = Files.readAllBytes(f.file);
            // A real nonempty directory would reject any attempted replacement. No permission changes.
            try (var trap = new RejectCheckpointWrite(f)) {
                context.assertTrue(!f.colony.submitAgent(ID, intent(next, Kind.HARVEST, f.ore)).accepted(), "Repeated unsafe ore accepted");
            }
            context.assertTrue(Arrays.equals(published, Files.readAllBytes(f.file)), "Duplicate refusal republished or changed the durable snapshot");
            unchangedAcceptedAndResources(context, f, before);
            f.reopenExact(); f.colony.setPaused(false);
            assertRefusal(context, f.observe(f.ore), request, f.ore);
            unchangedAcceptedAndResources(context, f, before); assertUnmined(context, f);
            f.accept(Kind.MOVE, f.away);
            var accepted = f.observe(f.ore).feedback();
            context.assertTrue(accepted.status().equals("ACCEPTED") && accepted.detail().contains("selected MOVE"),
                    "Real acceptance did not replace refusal feedback");
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_mining_support_proof", tickLimit = 100)
    public void foreignStaleAndActiveTaskRequestsCannotPoisonOwnerState(TestContext context) throws Exception {
        var f = new Fixture(context, 2);
        once(context, f, () -> {
            var owned = f.observe(f.ore); var request = intent(owned, Kind.HARVEST, f.ore); var before = f.state();
            context.assertTrue(!f.colony.submitAgent("resident-2", request).accepted() && before.equals(f.state()),
                    "Foreign-owner token changed either resident's durable state");
            var forged = new Intent("not-the-issued-token", request.sequence(), Kind.HARVEST, request.target());
            context.assertTrue(f.colony.submitAgent(ID, forged).reason().equals("STALE_OBSERVATION") && before.equals(f.state()),
                    "Invalid authority wrote refusal feedback");
            context.assertTrue(f.colony.submitAgent(ID, request).reason().equals("STALE_OBSERVATION") && before.equals(f.state()),
                    "Consumed stale lease wrote refusal feedback");
            f.accept(Kind.MOVE, f.away); before = f.state();
            var active = f.observe(f.ore);
            context.assertTrue(f.colony.submitAgent(ID, intent(active, Kind.HARVEST, f.ore)).reason().equals("MINING_UNAVAILABLE")
                            && before.equals(f.state()) && f.person().get("actionResult").getAsString().equals("ACCEPTED"),
                    "A valid but rejected competing request overwrote active accepted work");
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_mining_support_proof", tickLimit = 100)
    public void validPersonalMiningRefusalRemainsOutsideFeedbackOnlyPilot(TestContext context) throws Exception {
        var f = new Fixture(context);
        double[] weights = new double[CandidatePolicyV2.FEATURES.size()];
        weights[CandidatePolicyV2.FEATURES.indexOf("harvest.bias")] = 1;
        var model = CandidatePolicyV2.fromWeights(weights); var adapter = new PersonalPolicyAdapter(model);
        f.colony.setPaused(true); f.colony.configureController("AGENT", "local-v2:" + model.sha256());
        f.colony.configurePersonalLearning(true, model); f.colony.setPaused(false);
        once(context, f, () -> {
            var view = f.observe(f.ore);
            var selection = adapter.select(view, f.colony.personalLearningState(ID).orElseThrow());
            context.assertTrue(selection.decision().intent().kind() == Kind.HARVEST, "Declared personal fixture did not select observed ore");
            var before = f.state();
            var refusal = f.colony.submitPersonalAgent(ID, selection.decision().intent(), selection.receipt());
            context.assertTrue(!refusal.accepted() && refusal.reason().equals("MINING_UNAVAILABLE") && before.equals(f.state()),
                    "Narrow receipt-null pilot changed a personal submission, private receipt or durable feedback");
            context.assertTrue(f.colony.personalLearningState(ID).orElseThrow().pending() == null,
                    "Rejected personal request invented a pending accepted learning sample");
            assertUnmined(context, f);
        });
    }

    private static void assertRefusal(TestContext context, Observation view, Intent request, BlockPos ore) {
        var feedback = view.feedback();
        String target = ore.getX() + "," + ore.getY() + "," + ore.getZ();
        context.assertTrue(feedback.source().equals("AGENT") && feedback.status().equals("REJECTED")
                        && feedback.sequence() == request.sequence() - 1 && feedback.detail().contains("HARVEST #" + request.sequence())
                        && feedback.detail().contains(target) && feedback.detail().contains("MINING_UNAVAILABLE")
                        && !feedback.detail().contains(request.token()),
                "Next observation did not truthfully distinguish rejected attempt from accepted history");
    }
    @FunctionalInterface private interface Checked { void run() throws Exception; }
    private static void once(TestContext context, Fixture f, Checked action) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { f.colony.tick(); action.run(); balance(context, f); f.close(); done[0] = true; context.complete(); }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(90, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Idle refusal proof timed out"); f.failed(failure); throw failure;
        });
    }
    private static final class RejectCheckpointWrite implements AutoCloseable {
        final Object store; final Field pathField; final Object original;
        RejectCheckpointWrite(Fixture f) throws Exception {
            Field storeField = LiveSettlement.class.getDeclaredField("store"); storeField.setAccessible(true); store = storeField.get(f.colony);
            pathField = WorldTransactionStore.class.getDeclaredField("path"); pathField.setAccessible(true); original = pathField.get(store);
            Path directory = Files.createDirectory(f.file.resolveSibling("blocked-dedup-write-" + UUID.randomUUID()));
            Files.writeString(directory.resolve("retained-marker.txt"), "Any attempted duplicate checkpoint replacement must fail here.\n");
            pathField.set(store, directory);
        }
        @Override public void close() throws Exception { pathField.set(store, original); }
    }

    private static Box supportColumn(BlockPos ore) { return new Box(ore.getX(), ore.getY() + 1, ore.getZ(), ore.getX() + 1, ore.getY() + 3, ore.getZ() + 1); }
    private static Position position(BlockPos point) { return new Position(point.getX(), point.getY(), point.getZ()); }
    private static Intent intent(Observation view, Kind kind, BlockPos target) { return new Intent(view.token(), view.nextSequence(), kind, position(target)); }
    private static long count(JsonObject state, String section, String item) { var entries = state.getAsJsonObject(section); return entries.has(item) ? entries.get(item).getAsLong() : 0; }

    private static void unchangedAcceptedAndResources(TestContext context, Fixture fixture, JsonObject before) {
        var after = fixture.person();
        for (String field : new String[]{"agentSequence", "agentExperience", "cargo", "tools", "task", "work"})
            context.assertTrue(before.get(field).equals(after.get(field)), "Rejected request changed accepted state/resource field " + field);
        // A future truthful rejection observation is allowed; it must not invent an accepted episode.
        balance(context, fixture);
    }
    private static void assertUnmined(TestContext context, Fixture fixture) {
        context.assertTrue(context.getWorld().getBlockState(fixture.ore).isOf(Blocks.COAL_ORE)
                        && count(fixture.person(), "cargo", COAL) == 0 && count(fixture.state(), "produced", COAL) == 0
                        && count(fixture.person(), "tools", PICK) == INITIAL_USES,
                "Refused or unfinished extraction removed ore, produced coal or spent durability");
    }
    private static void assertMinedOnce(TestContext context, Fixture fixture, long sequence) {
        var person = fixture.person();
        var episodes = person.getAsJsonObject("agentExperience").getAsJsonArray("episodes");
        var terminal = episodes.get(episodes.size() - 1).getAsJsonObject();
        context.assertTrue(context.getWorld().getBlockState(fixture.ore).isAir()
                        && count(person, "cargo", COAL) == 1 && count(fixture.state(), "produced", COAL) == 1
                        && count(person, "tools", PICK) == INITIAL_USES - 1
                        && person.get("agentSequence").getAsLong() == sequence
                        && terminal.get("sequence").getAsLong() == sequence && terminal.get("result").getAsString().equals("COMPLETED"),
                "Completed ore extraction/replay did not preserve exactly one coal and one tool use");
    }
    private static void balance(TestContext context, Fixture fixture) {
        var state = fixture.state(); var expected = new HashMap<String, Long>(); var actual = new HashMap<String, Long>();
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(fixture.barrel);
        context.assertTrue(barrel != null, "Declared native barrel disappeared");
        for (int slot = 0; slot < barrel.size(); slot++) {
            var stack = barrel.getStack(slot);
            if (!stack.isEmpty()) actual.merge(Registries.ITEM.getId(stack.getItem()).toString(), (long) stack.getCount(), Long::sum);
        }
        for (String source : List.of("initialItems", "produced", "crafted", "imported"))
            state.getAsJsonObject(source).entrySet().forEach(e -> expected.merge(e.getKey(), e.getValue().getAsLong(), Long::sum));
        for (String sink : List.of("consumed", "exported"))
            state.getAsJsonObject(sink).entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsLong(), Long::sum));
        for (var value : state.getAsJsonArray("residents")) {
            var person = value.getAsJsonObject();
            person.getAsJsonObject("cargo").entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsLong(), Long::sum));
            person.getAsJsonObject("tools").entrySet().forEach(e -> actual.merge(e.getKey(), 1L, Long::sum));
        }
        expected.entrySet().removeIf(e -> e.getValue() == 0); actual.entrySet().removeIf(e -> e.getValue() == 0);
        context.assertTrue(expected.equals(actual), "Native item balance differs: expected=" + expected + ", actual=" + actual);
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel, ore, away; final Path file;
        LiveSettlement colony; boolean closed;
        Fixture(TestContext context) throws IOException { this(context, 1); }
        Fixture(TestContext context, int people) throws IOException {
            this.context = context; barrel = SettlementFixture.prepare(context); ore = barrel.south(2).east(2); away = ore.south(3);
            var world = context.getWorld(); world.setBlockState(barrel, Blocks.BARREL.getDefaultState());
            world.setBlockState(ore, Blocks.COAL_ORE.getDefaultState());
            Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-mining-support-proof");
            Files.createDirectories(directory); file = directory.resolve("fractional-edge-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(world, barrel, people, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", "gametest-mining-support-proof");
                colony.configureNeeds(LiveNeeds.Profile.NATIVE_LONG); colony.close();
                var store = WorldTransactionStore.open(file); var initial = store.state();
                var person = initial.getAsJsonArray("residents").get(0).getAsJsonObject();
                person.getAsJsonObject("tools").addProperty(PICK, INITIAL_USES); initial.getAsJsonObject("initialItems").addProperty(PICK, 1);
                person.addProperty("x", ore.getX() + .4745); person.addProperty("y", (double) ore.getY() + 1); person.addProperty("z", ore.getZ() + 1.21);
                store.updateState(initial); colony = LiveSettlement.open(world.getServer(), file); colony.tick(); colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        JsonObject state() { return colony.snapshot(); }
        JsonObject person() { return state().getAsJsonArray("residents").get(0).getAsJsonObject(); }
        LiveResident body() { return colony.residents().stream().filter(body -> ID.equals(body.residentId())).findFirst().orElseThrow(); }
        boolean idle() { return person().get("task").getAsString().equals("IDLE"); }
        Observation observe(BlockPos target) {
            var result = colony.observeAgent(ID, List.of(position(target)));
            context.assertTrue(result.blocks().stream().anyMatch(block -> block.position().equals(position(target))), "Requested target was not actually visible");
            return result;
        }
        Intent accept(Kind kind, BlockPos target) throws IOException {
            var view = observe(target); var request = intent(view, kind, target); var result = colony.submitAgent(ID, request);
            context.assertTrue(result.accepted() && result.sequence() == request.sequence(), "Explicit " + kind + " failed: " + result);
            return request;
        }
        void reopenExact() throws IOException {
            colony.close(); var saved = WorldTransactionStore.open(file).state(); saved.addProperty("paused", true);
            colony = LiveSettlement.open(context.getWorld().getServer(), file);
            context.assertTrue(saved.equals(state()), "Disk reopen changed accepted work, tool durability or resource ledger");
            colony.tick();
        }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
        @Override public void close() throws IOException { if (closed) return; closed = true; colony.close(); }
    }
}
