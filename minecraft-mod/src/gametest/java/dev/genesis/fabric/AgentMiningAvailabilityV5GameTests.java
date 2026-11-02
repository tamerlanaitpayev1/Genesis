package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.WorldAgentProtocol.*;
import dev.genesis.core.agent.CandidatePolicyV4;
import dev.genesis.core.agent.CandidatePolicyV5;
import dev.genesis.core.agent.AgentMiningAvailability;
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
import java.util.Arrays;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** V5 sensing/admission mechanism proof; MOVE is supplied by the fixture, never an autonomous survival claim. */
public final class AgentMiningAvailabilityV5GameTests implements FabricGameTest {
    private static final String ID = "resident-1", PICK = "minecraft:wooden_pickaxe", COAL = "minecraft:coal";
    private static final int INITIAL_USES = 59;

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_mining_availability_v5", tickLimit = 400)
    public void fractionalSupportIsFilteredOnlyInV5AndMoveAwayReenablesExactMiningWithDiskResume(TestContext context) throws Exception {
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
                    context.assertTrue(AgentMiningAvailability.status(view.blocks().getFirst()) == AgentMiningAvailability.Status.UNAVAILABLE,
                            "V5 omitted fractional native support obstruction");
                    context.assertTrue(offersV4(view, fixture.ore) && !offersV5(view, fixture.ore),
                            "V5 failed to filter only the unsafe ore, or changed frozen V4 candidates");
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
                    var available = fixture.observe(fixture.ore);
                    context.assertTrue(AgentMiningAvailability.status(available.blocks().getFirst()) == AgentMiningAvailability.Status.AVAILABLE
                                    && offersV5(available, fixture.ore), "Native movement did not re-enable the same ore in the new view");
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

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_mining_availability_v5", tickLimit = 100)
    public void visibleBudgetIsEightUnknownIsRetainedAndSensingDoesNotChangeWorldOrLoadChunks(TestContext context) throws Exception {
        var f = new Fixture(context);
        once(context, f, () -> {
            var world = context.getWorld(); var cells = new ArrayList<Position>();
            BlockPos center = f.body().getBlockPos().down(2);
            for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++) {
                BlockPos at = center.add(x, 0, z); world.setBlockState(at, Blocks.COAL_ORE.getDefaultState()); cells.add(position(at));
            }
            BlockPos hidden = center.west(4); world.setBlockState(hidden, Blocks.COAL_ORE.getDefaultState());
            BlockPos remote = center.add(40000, 0, 0); cells.add(position(remote));
            context.assertTrue(!world.isChunkLoaded(remote), "Remote sentinel unexpectedly loaded before sensing");
            var before = f.state(); byte[] disk = Files.readAllBytes(f.file);
            var bodyPos = f.body().getPos(); var box = f.body().getBoundingBox();
            int loaded = world.getChunkManager().getLoadedChunkCount();
            var oldView = f.colony.observeAgent(ID, cells); var view = f.colony.observeAgentV5(ID, cells);
            context.assertTrue(oldView.blocks().stream().noneMatch(c -> c.properties().containsKey(AgentMiningAvailability.PROPERTY)),
                    "Legacy observation entry point acquired new V5 facts");
            context.assertTrue(oldView.blocks().stream().map(SeenBlock::position).toList().equals(view.blocks().stream().map(SeenBlock::position).toList()),
                    "V5 sensing added, removed or reordered native visible targets");
            long minerals = view.blocks().stream().filter(AgentMiningAvailability::target).count();
            context.assertTrue(minerals > 8, "Budget fixture must expose more than eight real mining targets: " + minerals);
            context.assertTrue(view.blocks().stream().filter(c -> AgentMiningAvailability.status(c) != AgentMiningAvailability.Status.UNKNOWN).count() == 8
                            && view.blocks().stream().filter(AgentMiningAvailability::target).filter(c -> AgentMiningAvailability.status(c) == AgentMiningAvailability.Status.UNKNOWN).count() == minerals - 8,
                    "Native V5 probing exceeded eight or silently rejected unprobed targets");
            context.assertTrue(view.blocks().stream().noneMatch(c -> c.position().equals(position(hidden)) || c.position().equals(position(remote))),
                    "Sensing leaked an unrequested or unloaded ore");
            context.assertTrue(!world.isChunkLoaded(remote) && world.getChunkManager().getLoadedChunkCount() == loaded
                            && before.equals(f.state()) && Arrays.equals(disk, Files.readAllBytes(f.file))
                            && f.body().getPos().equals(bodyPos) && f.body().getBoundingBox().equals(box),
                    "Capability probing mutated durable/body state or loaded a chunk");
            for (Position p : cells) if (!p.equals(position(remote)))
                context.assertTrue(world.getBlockState(new BlockPos(p.x(), p.y(), p.z())).isOf(Blocks.COAL_ORE), "Probe changed an ore block");
            context.assertTrue(count(f.person(), "tools", PICK) == INITIAL_USES && count(f.person(), "cargo", COAL) == 0
                            && count(f.state(), "produced", COAL) == 0, "Probe rolled/paid mining yield or tool wear");
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_mining_availability_v5", tickLimit = 100)
    public void dynamicSawmillExclusionsRemainUnknownWithoutPretendingToHaveCheckedThem(TestContext context) throws Exception {
        var f = new Fixture(context);
        f.colony.setPaused(true); f.colony.close();
        var store = WorldTransactionStore.open(f.file); var initial = store.state();
        var sawmill = new JsonObject(); BlockPos at = f.barrel.north(8);
        sawmill.addProperty("x", at.getX()); sawmill.addProperty("y", at.getY()); sawmill.addProperty("z", at.getZ()); initial.add("sawmill", sawmill);
        store.updateState(initial); f.colony = LiveSettlement.open(context.getWorld().getServer(), f.file); f.colony.tick(); f.colony.setPaused(false);
        once(context, f, () -> {
            var before = f.state(); var view = f.observe(f.ore);
            context.assertTrue(AgentMiningAvailability.status(view.blocks().getFirst()) == AgentMiningAvailability.Status.UNKNOWN
                            && offersV5(view, f.ore) && before.equals(f.state()),
                    "Dynamic footprint was treated as known safe/unsafe or sensing changed the colony");
            assertUnmined(context, f);
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_mining_availability_v5", tickLimit = 100)
    public void availableSnapshotNeverOverridesLaterNativeSupportRevalidation(TestContext context) throws Exception {
        var f = new Fixture(context);
        once(context, f, () -> {
            var body = f.body(); var edge = body.getPos();
            body.refreshPositionAndAngles(f.away.getX() + .5, f.away.getY(), f.away.getZ() + .5, body.getYaw(), body.getPitch());
            var view = f.observe(f.ore);
            context.assertTrue(AgentMiningAvailability.status(view.blocks().getFirst()) == AgentMiningAvailability.Status.AVAILABLE,
                    "Safe pose did not produce a currently available ore");
            body.refreshPositionAndAngles(edge.x, edge.y, edge.z, body.getYaw(), body.getPitch());
            var before = f.person().deepCopy(); var result = f.colony.submitAgent(ID, intent(view, Kind.HARVEST, f.ore));
            context.assertTrue(!result.accepted() && result.reason().equals("MINING_UNAVAILABLE"), "Snapshot fact bypassed changed native safety");
            unchangedAcceptedAndResources(context, f, before); assertUnmined(context, f);
        });
    }
    private static boolean offersV4(Observation view, BlockPos ore) {
        return CandidatePolicyV4.candidates(view).stream().anyMatch(a -> a.kind() == Kind.HARVEST && position(ore).equals(a.target()));
    }
    private static boolean offersV5(Observation view, BlockPos ore) {
        return CandidatePolicyV5.candidates(view).stream().anyMatch(a -> a.kind() == Kind.HARVEST && position(ore).equals(a.target()));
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
            Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-mining-availability-v5");
            Files.createDirectories(directory); file = directory.resolve("fractional-edge-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(world, barrel, people, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", "gametest-mining-availability-v5");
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
            var result = colony.observeAgentV5(ID, List.of(position(target)));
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
