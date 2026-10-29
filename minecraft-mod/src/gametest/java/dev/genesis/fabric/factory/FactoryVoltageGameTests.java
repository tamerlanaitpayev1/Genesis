package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.CheckedWorldFlush;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Physical transformer inventories/WAL. Only the first scenario measures native clock deadlines. */
public final class FactoryVoltageGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement", BATCH = "genesis_voltage_runtime";

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 120)
    public void nativeCooldownAndConvertedLowVoltageActuallyCompleteOnePaidFurnaceRecipe(TestContext context) throws Exception {
        var f = new Fixture(context, "native-chain");
        BlockPos source = f.at(12), pole = f.at(13), up = f.at(14), cable = f.at(15), down = f.at(16), furnace = f.at(17);
        try {
            f.place(source, "factory_generator"); f.place(pole, "power_pole"); f.place(up, "lv_mv_transformer");
            f.place(cable, "mv_cable"); f.place(down, "mv_lv_transformer"); f.place(furnace, "factory_furnace");
            f.session.configure(source, node -> node.energy = 2000);
            f.session.configure(furnace, node -> { node.recipe = "genesis:iron_smelting"; node.items.set(0, new ItemStack(Items.RAW_IRON)); });
            voltage(f.session, up); voltage(f.session, down);
            long deadline = f.state(up).readyAt;
            context.assertTrue(deadline == f.world.getTime() + 20 && f.state(up).energy == 980
                            && f.state(source).energy == 1000 && f.state(down).energy == 0,
                    "First up-conversion or insufficient 980-energy down-conversion violated its exact payment");
            context.assertTrue(consumed(f.session) == 20 && produced(f.session) == 0, "Conversion counted transferred energy as generation or consumption");
            boolean[] second = {false}, done = {false};
            long[] furnaceDeadline = {-1};
            context.runAtEveryTick(() -> {
                if (done[0]) return;
                try {
                    long now = f.world.getTime();
                    if (!second[0]) {
                        voltage(f.session, up);
                        if (now < deadline) {
                            context.assertTrue(f.state(up).energy == 980 && f.state(source).energy == 1000
                                            && f.state(up).completed == 1 && consumed(f.session) == 20,
                                    "Calling the controller before twenty actual world ticks duplicated a conversion");
                            return;
                        }
                        context.assertTrue(now == deadline && f.state(up).energy == 1960 && f.state(source).energy == 0,
                                "The second conversion missed or bypassed its actual native-clock deadline");
                        voltage(f.session, down); production(f.session, furnace);
                        furnaceDeadline[0] = f.state(furnace).readyAt;
                        context.assertTrue(f.state(up).energy == 960 && f.state(down).energy == 980
                                        && furnaceDeadline[0] == now + 60 && f.state(furnace).completed == 0
                                        && f.state(furnace).items.get(0).isOf(Items.RAW_IRON)
                                        && consumed(f.session) == 60 && produced(f.session) == 0,
                                "A transformer or furnace consumed or fabricated energy before the paid job was due");
                        second[0] = true;
                    }
                    production(f.session, furnace);
                    if (now < furnaceDeadline[0]) {
                        context.assertTrue(f.state(furnace).completed == 0 && f.state(down).energy == 980,
                                "Furnace bypassed sixty native production ticks");
                        return;
                    }
                    context.assertTrue(f.state(furnace).completed == 1 && f.state(furnace).items.get(0).isEmpty()
                                    && FactorySession.count(f.state(furnace).items, FactoryProduction.OUTPUT, "minecraft:iron_ingot") == 1
                                    && f.state(source).energy == 0 && f.state(up).energy == 960 && f.state(down).energy == 580
                                    && consumed(f.session) == 460 && produced(f.session) == 0 && !f.session.pending(),
                            "Converted power failed to pay exactly one real iron smelt and sixty conversion loss");
                    f.reopen(); production(f.session, furnace);
                    context.assertTrue(f.state(furnace).completed == 1 && f.state(down).energy == 580 && consumed(f.session) == 460,
                            "Disk-session reopening repeated the furnace or the conversion accounting");
                    done[0] = true; f.close(); context.complete();
                } catch (Exception | AssertionError failure) { f.closeAfterFailure(failure); throw new RuntimeException(failure); }
            });
            context.runAtTick(110, () -> {
                if (!done[0]) { var error = new AssertionError("Native voltage/furnace chain did not complete in 110 ticks"); f.closeAfterFailure(error); throw error; }
            });
        } catch (Exception | AssertionError failure) { f.closeAfterFailure(failure); throw failure; }
    }

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 100)
    public void mediumHighMediumRoundTripKeepsItsBuffersAndOnlyCountsTwoPercentLoss(TestContext context) throws Exception {
        try (var f = new Fixture(context, "high-roundtrip")) {
            BlockPos source = f.at(12), input = f.at(13), up = f.at(14), line = f.at(15), down = f.at(16), output = f.at(17);
            f.place(source, "lv_mv_transformer"); f.place(input, "mv_cable"); f.place(up, "mv_hv_transformer");
            f.place(line, "hv_cable"); f.place(down, "hv_mv_transformer"); f.place(output, "mv_cable");
            // Explicitly precharged source is a fixture. This scenario tests quantities, not how fast it was charged.
            f.session.configure(source, node -> node.energy = 8000);
            voltage(f.session, up); voltage(f.session, down);
            context.assertTrue(f.state(source).energy == 4000 && f.state(up).energy == 3920 && f.state(down).energy == 0,
                    "A high-tier transformer accepted an incomplete 4000-energy input packet");
            f.session.configure(up, node -> node.readyAt = 0); voltage(f.session, up); voltage(f.session, down);
            context.assertTrue(f.state(source).energy == 0 && f.state(up).energy == 3840 && f.state(down).energy == 3920
                            && f.state(up).completed == 2 && f.state(down).completed == 1
                            && consumed(f.session) == 240 && produced(f.session) == 0,
                    "High-tier round trip lost its exact source, buffer or loss balance");
            var inspect = f.session.new Batch(null);
            context.assertTrue(inspect.availableEnergy(output) == 3920, "Medium output could see an input-side buffer across the transformer");
            var upBefore = f.state(up); var downBefore = f.state(down); var global = f.session.snapshot();
            f.reopen(); voltage(f.session, up); voltage(f.session, down);
            context.assertTrue(upBefore.sameAs(f.state(up)) && downBefore.sameAs(f.state(down)) && global.equals(f.session.snapshot()),
                    "High-tier reopening repeated an already paid transfer");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 100)
    public void missingInputFullBufferRedstoneAndDamageLeaveEveryEnergyUnitUntouched(TestContext context) throws Exception {
        try (var f = new Fixture(context, "guards")) {
            BlockPos transformer = f.at(20), source = transformer.west(), redstone = transformer.north();
            f.place(transformer, "lv_mv_transformer");
            unchanged(context, f, transformer, List.of(transformer), "missing input");
            f.place(source, "factory_generator"); f.session.configure(source, node -> node.energy = 999);
            unchanged(context, f, transformer, List.of(transformer, source), "insufficient input");
            f.session.configure(source, node -> node.energy = 5000);
            f.session.configure(transformer, node -> node.energy = FactoryNodeState.ENERGY_CAPACITY - 979);
            unchanged(context, f, transformer, List.of(transformer, source), "output has only 979 free energy units");
            f.session.configure(transformer, node -> node.energy = 0);
            f.positions.add(redstone); f.world.setBlockState(redstone, Blocks.REDSTONE_BLOCK.getDefaultState());
            unchanged(context, f, transformer, List.of(transformer, source), "redstone stopped");
            f.world.setBlockState(redstone, Blocks.AIR.getDefaultState());
            f.session.configure(transformer, node -> FactoryDefense.damage(node, 100));
            unchanged(context, f, transformer, List.of(transformer, source), "broken transformer");
            f.session.configure(transformer, node -> FactoryDefense.repair(node, 100)); voltage(f.session, transformer);
            context.assertTrue(f.state(transformer).energy == 980 && f.state(source).energy == 4000 && consumed(f.session) == 20,
                    "Removing the actual stop conditions failed to restore one paid transfer");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 100)
    public void multipleInputSourcesArePreflightedAndDeductedAtomically(TestContext context) throws Exception {
        try (var f = new Fixture(context, "multiple-sources")) {
            BlockPos transformer = f.at(20), first = transformer.west(), second = transformer.west(2);
            f.place(transformer, "lv_mv_transformer"); f.place(first, "factory_generator"); f.place(second, "factory_generator");
            f.session.configure(first, node -> node.energy = 499); f.session.configure(second, node -> node.energy = 500);
            unchanged(context, f, transformer, List.of(transformer, first, second), "sum of sources is only 999");
            f.session.configure(first, node -> node.energy = 500); voltage(f.session, transformer);
            context.assertTrue(f.state(first).energy == 0 && f.state(second).energy == 0 && f.state(transformer).energy == 980
                            && f.state(transformer).completed == 1 && consumed(f.session) == 20 && produced(f.session) == 0,
                    "Multi-source conversion partially paid, overpaid or counted the transfer itself as energy use");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 100)
    public void schedulerPauseAndRepeatedDiskReopenKeepPaidBuffersAndCooldown(TestContext context) throws Exception {
        try (var f = new Fixture(context, "scheduler-reopen")) {
            BlockPos transformer = f.at(20), source = transformer.west();
            f.place(transformer, "lv_mv_transformer"); f.place(source, "factory_generator");
            f.session.configure(source, node -> node.energy = 2000); f.session.track(transformer); cycle(f.session);
            var first = f.state(transformer); var global = f.session.snapshot();
            context.assertTrue(first.energy == 980 && first.completed == 1 && first.readyAt == f.world.getTime() + 20
                            && f.state(source).energy == 1000 && consumed(f.session) == 20,
                    "The real session dispatcher did not execute a transformer");
            f.session.pause(true); f.reopen(); f.session.track(transformer); cycle(f.session);
            context.assertTrue(!f.session.isRunning() && first.sameAs(f.state(transformer)) && f.state(source).energy == 1000,
                    "A paused reopened scheduler advanced the paid transformer");
            f.session.pause(false); cycle(f.session);
            context.assertTrue(first.sameAs(f.state(transformer)) && global.equals(f.session.snapshot()),
                    "Resume ignored the persisted future cooldown");
            f.session.pause(true); f.session.configure(transformer, node -> node.readyAt = 0);
            cycle(f.session); context.assertTrue(f.state(transformer).energy == 980 && f.state(source).energy == 1000,
                    "A paused scheduler advanced even when its deadline was explicitly made due by the fixture");
            f.session.pause(false); cycle(f.session);
            context.assertTrue(f.state(transformer).energy == 1960 && f.state(transformer).completed == 2
                            && f.state(source).energy == 0 && consumed(f.session) == 40,
                    "A due resumed scheduler did not perform exactly its second conversion");
            for (int repeat = 0; repeat < 2; repeat++) {
                f.reopen(); f.session.track(transformer); cycle(f.session);
                context.assertTrue(f.state(transformer).energy == 1960 && f.state(transformer).completed == 2
                                && f.state(source).energy == 0 && consumed(f.session) == 40 && !f.session.pending(),
                        "Repeated disk reopening duplicated a charged buffer or a source payment");
            }
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 100)
    public void bothPartialWalWriteOrdersRecoverExactlyOnePaidConversion(TestContext context) throws Exception {
        for (boolean bufferFirst : List.of(true, false)) try (var f = new Fixture(context, "partial-write-" + bufferFirst)) {
            BlockPos transformer = f.at(20), source = transformer.west();
            f.place(transformer, "lv_mv_transformer"); f.place(source, "factory_generator");
            f.session.configure(source, node -> node.energy = 1000);
            var before = f.state(transformer); var sourceBefore = f.state(source);
            var plan = f.session.new Batch(null); FactoryVoltage.process(plan, transformer);
            var after = plan.node(transformer).copy(); var sourceAfter = plan.node(source).copy();
            JsonObject globalAfter = plan.global.deepCopy(); globalAfter.addProperty("operations", globalAfter.get("operations").getAsLong() + 1);
            context.assertTrue(after.energy == 980 && after.completed == 1 && sourceAfter.energy == 0
                            && before.sameAs(f.state(transformer)) && sourceBefore.sameAs(f.state(source)),
                    "Detached voltage plan either touched native blocks or failed its exact conversion");
            f.session.close(); CheckedWorldFlush.flush(f.world, List.of(transformer, source));
            String bufferKey = FactorySession.key("node", transformer), sourceKey = FactorySession.key("node", source);
            var bufferChange = new WorldTransactionStore.Change(bufferKey, before.encode(f.world.getRegistryManager()), after.encode(f.world.getRegistryManager()));
            var sourceChange = new WorldTransactionStore.Change(sourceKey, sourceBefore.encode(f.world.getRegistryManager()), sourceAfter.encode(f.world.getRegistryManager()));
            var store = WorldTransactionStore.open(f.path); boolean interrupted = false;
            try {
                store.transact(globalAfter, bufferFirst ? List.of(bufferChange, sourceChange) : List.of(sourceChange, bufferChange),
                        new WorldTransactionStore.WorldAccess() {
                            @Override public String read(String key) { return f.state(key.equals(bufferKey) ? transformer : source).encode(f.world.getRegistryManager()); }
                            @Override public void write(String key, String value) throws IOException {
                                if (key.equals(bufferFirst ? sourceKey : bufferKey)) throw new IOException("Injected stop between transformer and source after-images");
                                ((FactoryNodeEntity) f.world.getBlockEntity(key.equals(bufferKey) ? transformer : source))
                                        .restore(FactoryNodeState.decode(value, f.world.getRegistryManager()));
                            }
                            @Override public void flush() { }
                        });
            } catch (IOException expected) { interrupted = true; }
            context.assertTrue(interrupted && f.state(transformer).energy == (bufferFirst ? 980 : 0)
                            && f.state(source).energy == (bufferFirst ? 1000 : 0),
                    "Fixture failed to interrupt the chosen physical WAL write order");
            for (int repeat = 0; repeat < 2; repeat++) {
                f.session = FactorySession.open(f.world, f.path);
                if (repeat == 0) context.assertTrue(f.session.pending() && WorldMutationProtection.isProtected(f.world, transformer),
                        "Pending transformer after-image was not protected from outside mutation");
                context.assertTrue(f.session.recover() && !f.session.pending(), "Transformer WAL could not recover");
                voltage(f.session, transformer);
                context.assertTrue(f.state(transformer).energy == 980 && f.state(transformer).completed == 1
                                && f.state(source).energy == 0 && consumed(f.session) == 20 && produced(f.session) == 0,
                        "Partial WAL recovery charged twice, fabricated energy or repeated conversion statistics");
                f.session.close();
            }
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, batchId = BATCH, tickLimit = 100)
    public void accumulatorCannotBypassVoltageButCanStoreConvertedLowVoltageWithoutDoubleCounting(TestContext context) throws Exception {
        try (var f = new Fixture(context, "accumulator")) {
            BlockPos transformer = f.at(20), accumulator = transformer.east();
            f.place(transformer, "lv_mv_transformer"); f.place(accumulator, "accumulator");
            f.session.configure(transformer, node -> node.energy = 980);
            production(f.session, accumulator);
            context.assertTrue(f.state(transformer).energy == 980 && f.state(accumulator).energy == 0 && consumed(f.session) == 0,
                    "Legacy accumulator bypassed the incompatible medium-voltage connection");
            f.clear(transformer); f.place(transformer, "mv_lv_transformer");
            f.session.configure(transformer, node -> node.energy = 980); production(f.session, accumulator);
            context.assertTrue(f.state(transformer).energy == 0 && f.state(accumulator).energy == 980
                            && consumed(f.session) == 0 && produced(f.session) == 0,
                    "Accumulator storage created energy or counted an internal transfer as production/consumption");
            f.reopen(); production(f.session, accumulator);
            context.assertTrue(f.state(transformer).energy == 0 && f.state(accumulator).energy == 980 && !f.session.pending(),
                    "Accumulator reopen duplicated the already transferred output buffer");
        }
        context.complete();
    }

    private static void unchanged(TestContext context, Fixture f, BlockPos transformer, List<BlockPos> watched, String reason) throws IOException {
        var before = watched.stream().map(f::state).toList(); var global = f.session.snapshot();
        voltage(f.session, transformer); voltage(f.session, transformer);
        for (int i = 0; i < watched.size(); i++) context.assertTrue(before.get(i).sameAs(f.state(watched.get(i))),
                "Rejected conversion changed a native endpoint: " + reason);
        context.assertTrue(global.equals(f.session.snapshot()) && !f.session.pending(), "Rejected conversion changed statistics or left a pending write: " + reason);
    }
    private static void voltage(FactorySession session, BlockPos pos) throws IOException {
        var batch = session.new Batch(null); FactoryVoltage.process(batch, pos); batch.commit();
    }
    private static void production(FactorySession session, BlockPos pos) throws IOException {
        var batch = session.new Batch(null); FactoryProduction.process(batch, pos); batch.commit();
    }
    private static long consumed(FactorySession session) { return energy(session, false); }
    private static long produced(FactorySession session) { return energy(session, true); }
    private static long energy(FactorySession session, boolean produced) {
        var snapshot = session.snapshot(); return snapshot.has("production") ? FactoryStatistics.total(snapshot.getAsJsonObject("production"), "energy", produced) : 0;
    }
    private static void cycle(FactorySession session) throws IOException {
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1); session.cycle(runtime);
    }
    private static final class Fixture implements AutoCloseable {
        final TestContext context;
        final ServerWorld world;
        final FactorySession shared;
        final boolean resumeShared;
        final Path path;
        final Set<BlockPos> positions = new LinkedHashSet<>();
        FactorySession session;
        boolean closed;
        Fixture(TestContext context, String name) throws IOException {
            this.context = context; world = context.getWorld(); shared = FactoryRuntime.session(world); resumeShared = shared.isRunning();
            shared.pause(true);
            path = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest/voltage-" + name + "-" + UUID.randomUUID() + ".json");
            try { session = FactorySession.open(world, path); }
            catch (IOException failure) { if (resumeShared) shared.pause(false); throw failure; }
        }
        BlockPos at(int x) { return context.getAbsolutePos(new BlockPos(x, 4, 20)); }
        void place(BlockPos pos, String kind) {
            positions.add(pos);
            world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST),
                    Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        }
        FactoryNodeState state(BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot(); }
        void reopen() throws IOException { session.close(); session = FactorySession.open(world, path); }
        void clear(BlockPos pos) {
            if (world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) entity.clear();
            world.setBlockState(pos, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        }
        @Override public void close() throws IOException {
            if (closed) return;
            closed = true; session.close();
            for (BlockPos pos : positions) clear(pos);
            if (resumeShared) shared.pause(false);
        }
        void closeAfterFailure(Throwable failure) { try { close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); } }
    }
}
