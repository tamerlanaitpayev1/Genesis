package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Real factory inventories, shared budgets and native NBT/WAL for fictional thermal game units. */
public final class FactoryThermalGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void paidReactorKeepsItsOldElectricalChargeAndUnfinishedDeadlineAcrossReload(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context); Path path = path(context, "reactor");
        try {
            machine(world, pos, "nuclear_reactor");
            try (var session = FactorySession.open(world, path)) {
                unlock(session); session.configure(pos, node -> { node.items.set(18, item("genesis:uranium_fuel_cell", 1)); node.energy = 1_234; });
                process(session, pos);
                context.assertTrue(snapshot(world, pos).job.equals("reactor") && snapshot(world, pos).readyAt > world.getTime()
                        && count(world, pos, "genesis:uranium_fuel_cell") == 1 && FactoryThermal.storedHeat(snapshot(world, pos)) == 0,
                        "Starting a thermal reactor consumed its fuel before the saved deadline");
            }
            try (var session = FactorySession.open(world, path)) {
                long deadline = snapshot(world, pos).readyAt; process(session, pos);
                context.assertTrue(snapshot(world, pos).readyAt == deadline && count(world, pos, "genesis:spent_fuel_cell") == 0,
                        "Reload skipped the unfinished reactor work");
                finish(session, pos); process(session, pos);
                context.assertTrue(FactoryThermal.storedHeat(snapshot(world, pos)) == 64_000 && snapshot(world, pos).energy == 1_234
                        && count(world, pos, "genesis:uranium_fuel_cell") == 0 && count(world, pos, "genesis:spent_fuel_cell") == 1,
                        "Fuel did not become exactly one spent cell and paid heat while preserving old electric charge");
            }
            var before = snapshot(world, pos); var entity = (FactoryNodeEntity) world.getBlockEntity(pos);
            var restored = BlockEntity.createFromNbt(pos, world.getBlockState(pos), entity.createNbtWithIdentifyingData(world.getRegistryManager()), world.getRegistryManager());
            context.assertTrue(restored instanceof FactoryNodeEntity && ((FactoryNodeEntity) restored).snapshot().sameAs(before),
                    "Native chunk NBT changed heat, fuel remainder or compatibility charge");
            try (var session = FactorySession.open(world, path)) { process(session, pos); context.assertTrue(snapshot(world, pos).sameAs(before), "Reload burned or credited the same fuel cell twice"); }
            context.complete();
        } finally { clear(world, pos); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void fullSpentOutputFullHeatAndNonstandardFuelCannotAuthorizeAPartialBurn(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = origin(context);
        try {
            machine(world, pos, "nuclear_reactor");
            try (var session = FactorySession.open(world, path(context, "reactor-pressure"))) {
                unlock(session); session.configure(pos, node -> {
                    node.items.set(18, item("genesis:uranium_fuel_cell", 2));
                    for (int slot = 9; slot < 18; slot++) node.items.set(slot, new ItemStack(Items.STONE, 64));
                });
                var before = snapshot(world, pos); process(session, pos);
                context.assertTrue(snapshot(world, pos).sameAs(before), "A blocked spent-cell output consumed fuel or started work");
                session.configure(pos, node -> { node.items.set(9, ItemStack.EMPTY); heat(node, 64_001); });
                before = snapshot(world, pos); process(session, pos);
                context.assertTrue(snapshot(world, pos).sameAs(before), "A reactor exceeded its finite heat capacity");
                session.configure(pos, node -> { heat(node, 64_000); }); process(session, pos); finish(session, pos); process(session, pos);
                context.assertTrue(FactoryThermal.storedHeat(snapshot(world, pos)) == 128_000
                        && count(world, pos, "genesis:uranium_fuel_cell") == 1 && count(world, pos, "genesis:spent_fuel_cell") == 1,
                        "Exactly available heat/output space did not permit one fully paid burn");
                session.configure(pos, node -> {
                    heat(node, 0); node.items.set(9, ItemStack.EMPTY);
                    var named = item("genesis:uranium_fuel_cell", 1); named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("kept collectible")); node.items.set(18, named);
                });
                before = snapshot(world, pos); process(session, pos);
                context.assertTrue(snapshot(world, pos).sameAs(before), "Reactor silently consumed customized fuel components");
            }
            context.complete();
        } finally { clear(world, pos); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void heatMovesOneLocalEdgeAtATimeAndWaitsAcrossReloadOrDisconnectedPipes(TestContext context) throws Exception {
        var world = context.getWorld(); var first = origin(context); var middle = first.east(); var last = middle.east();
        Path path = path(context, "network");
        try {
            machine(world, first, "heat_pipe"); machine(world, middle, "heat_pipe"); machine(world, last, "heat_exchanger");
            try (var session = FactorySession.open(world, path)) {
                session.configure(first, node -> heat(node, 8_000)); process(session, first, middle, last);
                context.assertTrue(FactoryThermal.storedHeat(snapshot(world, first)) == 6_000
                        && FactoryThermal.storedHeat(snapshot(world, middle)) == 2_000 && FactoryThermal.storedHeat(snapshot(world, last)) == 0,
                        "Heat crossed two edges in one batch or ignored its per-edge limit");
            }
            var firstSaved = snapshot(world, first); var middleSaved = snapshot(world, middle);
            try (var session = FactorySession.open(world, path)) {
                process(session, last, middle, first);
                context.assertTrue(snapshot(world, first).sameAs(firstSaved) && snapshot(world, middle).sameAs(middleSaved)
                        && FactoryThermal.storedHeat(snapshot(world, last)) == 0, "Reload reset the paid heat transfer cooldown");
                // Isolate an empty gap; removal itself must not be mistaken for a traversable thermal edge.
                session.configure(middle, node -> heat(node, 0)); session.configure(first, node -> heat(node, 8_000));
                clear(world, middle); process(session, first, last);
                context.assertTrue(FactoryThermal.storedHeat(snapshot(world, first)) == 8_000 && FactoryThermal.storedHeat(snapshot(world, last)) == 0,
                        "Heat jumped across a removed pipe");
                machine(world, middle, "heat_pipe"); process(session, first, middle, last);
                context.assertTrue(totalHeat(world, first, middle, last) == 8_000 && FactoryThermal.storedHeat(snapshot(world, middle)) == 2_000,
                        "Reconnected heat network changed its total stock");
                session.configure(middle, FactoryThermalGameTests::releaseHeatCooldown); session.configure(last, FactoryThermalGameTests::releaseHeatCooldown);
                process(session, middle, last);
                context.assertTrue(totalHeat(world, first, middle, last) == 8_000 && FactoryThermal.storedHeat(snapshot(world, last)) > 0,
                        "Loaded pipes did not resume conservative local heat transfer");
            }
            context.complete();
        } finally { clear(world, first, middle, last); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void realSteamPortsConvertOnlyPaidHeatAndFullTurbinesKeepTheirSteam(TestContext context) throws Exception {
        var world = context.getWorld(); var exchanger = origin(context); var pipe = exchanger.east(); var turbine = pipe.east();
        try {
            machine(world, exchanger, "heat_exchanger"); machine(world, pipe, "pipe"); machine(world, turbine, "steam_turbine");
            try (var session = FactorySession.open(world, path(context, "conversion"))) {
                session.configure(exchanger, node -> { heat(node, 2_400); node.fluids.put("genesis:water", 400); });
                session.configure(pipe, node -> node.filter = "genesis:steam");
                process(session, exchanger); finish(session, exchanger); process(session, exchanger);
                context.assertTrue(snapshot(world, exchanger).fluids.equals(Map.of("genesis:steam", 400))
                        && FactoryThermal.storedHeat(snapshot(world, exchanger)) == 0, "Exchanger created steam without consuming its heat and water");
                for (int step = 0; step < 12 && snapshot(world, turbine).fluids.getOrDefault("genesis:steam", 0) < 100; step++) {
                    session.configure(pipe, node -> node.readyAt = 0);
                    var batch = session.new Batch(runtime(PerformanceConfig.balanced()));
                    FactoryProduction.process(batch, pipe); batch.commit();
                }
                int delivered = snapshot(world, turbine).fluids.getOrDefault("genesis:steam", 0);
                context.assertTrue(delivered >= 100 && thermalEquivalent(world, exchanger, pipe, turbine) == 2_400,
                        "Typed native pipes could not deliver the exchanger's conserved steam to the turbine");
                session.configure(turbine, node -> node.energy = 128_000);
                var blocked = snapshot(world, turbine); process(session, turbine);
                context.assertTrue(snapshot(world, turbine).sameAs(blocked), "A full turbine consumed its waiting steam");
                session.configure(turbine, node -> node.energy = 0); process(session, turbine); finish(session, turbine); process(session, turbine);
                context.assertTrue(snapshot(world, turbine).energy >= 600 && thermalEquivalent(world, exchanger, pipe, turbine) == 2_400,
                        "Turbine electricity was not paid by the exact consumed steam");
                var finished = snapshot(world, turbine); process(session, turbine);
                context.assertTrue(snapshot(world, turbine).energy == finished.energy, "Completed turbine work generated energy again immediately");
            }
            context.complete();
        } finally { clear(world, exchanger, pipe, turbine); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void heatObservationHonorsTheSharedBudgetAndNeverLoadsAnUnavailableNeighbor(TestContext context) throws Exception {
        var world = context.getWorld(); var source = origin(context); var target = source.east();
        BlockPos remote = null, remoteTarget = null;
        try {
            machine(world, source, "heat_pipe"); machine(world, target, "heat_pipe");
            try (var session = FactorySession.open(world, path(context, "budget"))) {
                session.configure(source, node -> heat(node, 8_000));
                var limited = runtime(new PerformanceConfig("custom", 64, 1, 4, 16, 32));
                context.assertTrue(limited.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE, 15), "Could not reserve another subsystem's structural work");
                var batch = session.new Batch(limited); FactoryThermal.process(batch, source); batch.commit();
                context.assertTrue(FactoryThermal.storedHeat(snapshot(world, source)) == 8_000 && FactoryThermal.storedHeat(snapshot(world, target)) == 0
                        && limited.budget().used().get(TickBudget.Kind.STRUCTURE_NODE) == 16
                        && limited.budget().denied().get(TickBudget.Kind.STRUCTURE_NODE) > 0, "Thermal observations bypassed another system's shared work cap");
            }
            int chunkZ = 75_000, boundary = 75_001; world.getChunk(75_000, chunkZ);
            while (boundary < 75_017 && world.isChunkLoaded(new BlockPos(boundary * 16, 80, chunkZ * 16 + 8))) boundary++;
            context.assertTrue(boundary < 75_017, "Could not establish a bounded unloaded thermal frontier");
            remote = new BlockPos(boundary * 16 - 3, 80, chunkZ * 16 + 8); remoteTarget = remote.east(); var unknown = remote.east(3);
            machine(world, remote, "heat_pipe"); machine(world, remoteTarget, "heat_pipe");
            try (var session = FactorySession.open(world, path(context, "unloaded"))) {
                session.configure(remote, node -> heat(node, 8_000));
                context.assertTrue(FactorySession.neighborhoodLoaded(world, remote) && !FactorySession.neighborhoodLoaded(world, remoteTarget)
                        && !world.isChunkLoaded(unknown), "Unloaded thermal fixture does not straddle the guarded frontier");
                process(session, remote);
                context.assertTrue(FactoryThermal.storedHeat(snapshot(world, remote)) == 8_000 && FactoryThermal.storedHeat(snapshot(world, remoteTarget)) == 0
                        && !world.isChunkLoaded(unknown), "Thermal network forced a chunk load or moved heat into an unavailable endpoint");
            }
            context.complete();
        } finally { clear(world, source, target); if (remote != null) clear(world, remote, remoteTarget); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void interruptedHeatTransferRestoresBothEndpointsAndItsCooldownExactlyOnce(TestContext context) throws Exception {
        var world = context.getWorld(); var first = origin(context); var second = first.east(); var positions = List.of(first, second);
        Path path = path(context, "heat-recovery"); FactorySession session = null;
        try {
            machine(world, first, "heat_pipe"); machine(world, second, "heat_pipe");
            session = FactorySession.open(world, path); session.configure(first, node -> heat(node, 8_000));
            var before = positions.stream().map(pos -> snapshot(world, pos)).toList(); process(session, first);
            var after = positions.stream().map(pos -> snapshot(world, pos)).toList(); session.close();
            for (int i = 0; i < positions.size(); i++) ((FactoryNodeEntity) world.getBlockEntity(positions.get(i))).restore(before.get(i));
            var changes = new ArrayList<WorldTransactionStore.Change>();
            for (int i = 0; i < positions.size(); i++) changes.add(new WorldTransactionStore.Change(FactorySession.key("node", positions.get(i)),
                    before.get(i).encode(world.getRegistryManager()), after.get(i).encode(world.getRegistryManager())));
            var journal = WorldTransactionStore.open(path);
            try {
                journal.transact(journal.state(), changes, new WorldTransactionStore.WorldAccess() {
                    private BlockPos position(String key) { return FactorySession.position(key); }
                    public String read(String key) { return snapshot(world, position(key)).encode(world.getRegistryManager()); }
                    public void write(String key, String value) throws IOException {
                        if (position(key).equals(second)) throw new IOException("Injected heat destination interruption");
                        ((FactoryNodeEntity) world.getBlockEntity(position(key))).restore(FactoryNodeState.decode(value, world.getRegistryManager()));
                    }
                    public void flush() { }
                });
                throw new AssertionError("Heat fault injection not reached");
            } catch (IOException expected) { context.assertTrue(expected.getMessage().contains("Injected"), "Unexpected thermal fixture failure"); }
            session = FactorySession.open(world, path);
            context.assertTrue(session.pending() && !world.breakBlock(first, true) && !world.breakBlock(second, true), "Pending heat endpoints were not protected");
            session.recover(); session.close();
            for (int reopen = 0; reopen < 2; reopen++) {
                session = FactorySession.open(world, path); session.recover(); process(session, first, second);
                for (int i = 0; i < positions.size(); i++) context.assertTrue(snapshot(world, positions.get(i)).sameAs(after.get(i)),
                        "Heat recovery repeated a transfer or reset its cooldown");
                context.assertTrue(totalHeat(world, first, second) == 8_000 && !session.pending(), "Heat recovery changed its conserved total"); session.close();
            }
            context.complete();
        } finally {
            if (session != null) session.close(); WorldMutationProtection.release(world, path.toAbsolutePath().normalize().toString());
            for (var pos : positions) LiveInventoryProtection.unbind(world, pos); clear(world, first, second);
        }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void thermalModuleRejectsMalformedNumbersUnknownFieldsAndOutOfRangeStock(TestContext context) {
        JsonObject valid = module(100); FactoryThermal.validate(valid);
        var stringCount = valid.deepCopy(); stringCount.addProperty("heat", "100"); rejected(context, stringCount);
        var extra = valid.deepCopy(); extra.addProperty("freeFuel", true); rejected(context, extra);
        var tooHot = valid.deepCopy(); tooHot.addProperty("heat", 128_001); rejected(context, tooHot);
        var badPort = valid.deepCopy(); badPort.addProperty("port", 6); rejected(context, badPort);
        var fractional = valid.deepCopy(); fractional.addProperty("transferAt", 1.5); rejected(context, fractional);
        var overflow = valid.deepCopy(); overflow.addProperty("transferAt", new java.math.BigInteger("9223372036854775808")); rejected(context, overflow);
        context.complete();
    }

    private static void rejected(TestContext context, JsonObject data) {
        try { FactoryThermal.validate(data); throw new AssertionError("Malformed thermal module was accepted: " + data); }
        catch (IllegalArgumentException expected) { context.assertTrue(true, "Strict module validation rejected malformed state"); }
    }
    private static JsonObject module(int amount) { var result = new JsonObject(); result.addProperty("version", 1); result.addProperty("heat", amount); result.addProperty("transferAt", 0); result.addProperty("port", 0); return result; }
    private static void heat(FactoryNodeState node, int amount) { node.data.add("thermal", module(amount)); }
    private static void releaseHeatCooldown(FactoryNodeState node) { if (node.data.has("thermal")) node.data.getAsJsonObject("thermal").addProperty("transferAt", 0); }
    private static FactoryNodeState snapshot(ServerWorld world, BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot(); }
    private static int totalHeat(ServerWorld world, BlockPos... positions) { int total = 0; for (var pos : positions) total += FactoryThermal.storedHeat(snapshot(world, pos)); return total; }
    private static int thermalEquivalent(ServerWorld world, BlockPos... positions) { int total = totalHeat(world, positions); for (var pos : positions) { var node = snapshot(world, pos); total += node.energy + 6 * node.fluids.getOrDefault("genesis:steam", 0); } return total; }
    private static int count(ServerWorld world, BlockPos pos, String id) { return FactorySession.count(snapshot(world, pos).items, FactorySession.range(0, 27), id); }
    private static ItemStack item(String id, int amount) { return new ItemStack(Registries.ITEM.get(Identifier.of(id)), amount); }
    private static BlockPos origin(TestContext context) { return context.getAbsolutePos(new BlockPos(24, 2, 24)); }
    private static void machine(ServerWorld world, BlockPos pos, String kind) { world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST), Block.NOTIFY_LISTENERS | Block.FORCE_STATE); }
    private static PerformanceRuntime runtime(PerformanceConfig config) { var runtime = new PerformanceRuntime(config); runtime.beginTick(1); return runtime; }
    private static void process(FactorySession session, BlockPos... positions) throws IOException { var batch = session.new Batch(runtime(PerformanceConfig.balanced())); for (var pos : positions) FactoryThermal.process(batch, pos); batch.commit(); }
    private static void finish(FactorySession session, BlockPos pos) throws IOException { session.configure(pos, node -> node.readyAt = 0); }
    private static void unlock(FactorySession session) throws IOException { var batch = session.new Batch(null); for (String id : ResearchCatalog.all().keySet()) batch.global.getAsJsonObject("technologies").addProperty(id, true); batch.commit(); }
    private static Path path(TestContext context, String name) { return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory-tests/thermal-" + name + "-" + UUID.randomUUID() + ".json"); }
    private static void clear(ServerWorld world, BlockPos... positions) { for (var pos : positions) { if (world.getBlockEntity(pos) instanceof Inventory inventory) inventory.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE); } }
}
