package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.core.factory.circuit.CircuitLogic;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import static dev.genesis.core.factory.circuit.CircuitLogic.*;

public final class FactorySignalsGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement", X = "virtual:genesis:x", Y = "virtual:genesis:y";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void gatesAndCombinatorsReadPreviousFrameRegardlessOfVisitOrder(TestContext context) throws Exception {
        var world = context.getWorld(); var anchor = context.getAbsolutePos(new BlockPos(16, 2, 16)); var placed = new ArrayList<BlockPos>();
        try {
            for (int order = 0; order < 2; order++) {
                BlockPos constant = anchor.south(order * 5), wire = constant.east(), arithmetic = constant.east(2), output = constant.east(3), gate = constant.east(4);
                place(world, constant, "constant_combinator", Direction.EAST, placed); place(world, wire, "signal_wire", Direction.EAST, placed);
                place(world, arithmetic, "arithmetic_combinator", Direction.EAST, placed); place(world, output, "signal_wire", Direction.EAST, placed);
                place(world, gate, "assembler", Direction.EAST, placed);
                config(world, constant, constant(Map.of(X, 5), "red"));
                config(world, arithmetic, arithmetic(X, Operator.ADD, 1, Y));
                config(world, gate, new FactorySignalConfig("gate", "red", FactorySignalConfig.condition(
                        new Condition(Operand.channel(Y), Comparison.EQUAL, Operand.value(6))), Signals.empty(), true));
                try (var session = FactorySession.open(world, path(world, "previous"))) {
                    for (int frame = 0; frame < 3; frame++) {
                        var batch = session.new Batch(runtime(PerformanceConfig.balanced(), frame));
                        boolean before = batch.signals().allows(batch, gate);
                        var visits = order == 0 ? List.of(constant, arithmetic) : List.of(arithmetic, constant);
                        for (BlockPos visit : visits) { acquire(context, batch); batch.signals().process(batch, visit); }
                        context.assertTrue(batch.signals().allows(batch, gate) == before && before == (frame == 2),
                                "Gate observed a same-frame write or depended on queue order");
                        batch.commit();
                        context.assertTrue(output(world, arithmetic).get(Y) == (frame == 0 ? 1 : 6), "Combinator skipped its previous-frame delay");
                    }
                }
            }
            context.complete();
        } finally { clear(world, placed); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void feedbackStartsFromZeroAndRecoversFromUnknownInputWithoutStaleGateValues(TestContext context) throws Exception {
        var world = context.getWorld(); var origin = context.getAbsolutePos(new BlockPos(16, 2, 16)); var placed = new ArrayList<BlockPos>();
        try {
            place(world, origin, "arithmetic_combinator", Direction.EAST, placed); config(world, origin, arithmetic(X, Operator.ADD, 1, X));
            for (BlockPos wire : List.of(origin.east(), origin.east().north(), origin.north(), origin.west().north(), origin.west()))
                place(world, wire, "signal_wire", Direction.EAST, placed);
            try (var session = FactorySession.open(world, path(world, "feedback"))) {
                for (int frame = 0; frame < 5; frame++) {
                    step(context, session, origin, frame);
                    context.assertTrue(output(world, origin).get(X) == frame + 1, "Feedback did not advance exactly one previous-frame step");
                }
                world.setBlockState(origin.west(), Blocks.AIR.getDefaultState());
                step(context, session, origin, 6);
                var unavailable = FactorySignalConfig.get(node(world, origin).snapshot(), "arithmetic_combinator");
                context.assertTrue(!unavailable.known() && unavailable.output().get(X) == 5, "Unknown input used stale feedback as a valid frame");
                var check = session.new Batch(runtime(PerformanceConfig.balanced(), 7));
                context.assertTrue(!check.signals().atWire(check, origin.east(), "red").known(), "Downstream gate could use invalid feedback");
                place(world, origin.west(), "signal_wire", Direction.EAST, placed);
                step(context, session, origin, 8);
                context.assertTrue(FactorySignalConfig.get(node(world, origin).snapshot(), "arithmetic_combinator").known()
                                && output(world, origin).get(X) == 1 && !session.pending(),
                        "Repaired feedback did not restart from confirmed zero or left pending WAL");
            }
            context.complete();
        } finally { clear(world, placed); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void readerUsesOriginalItemFluidAndEnergySnapshotsAndKeepsCustomItemsUntouched(TestContext context) throws Exception {
        var world = context.getWorld(); var reader = context.getAbsolutePos(new BlockPos(16, 2, 16)); var target = reader.west(); var placed = new ArrayList<BlockPos>();
        try {
            place(world, target, "factory_generator", Direction.EAST, placed); place(world, reader, "signal_reader", Direction.EAST, placed);
            var source = node(world, target).snapshot(); var named = new ItemStack(Items.IRON_INGOT, 11);
            named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Exact reader cargo")); source.items.set(0, named);
            source.fluids.put("genesis:water", 250); source.energy = 640; node(world, target).restore(source);
            var program = new JsonObject(); program.addProperty("mode", "all");
            config(world, reader, new FactorySignalConfig("reader", "red", program, Signals.empty(), false));
            try (var session = FactorySession.open(world, path(world, "reader"))) {
                var batch = session.new Batch(runtime(PerformanceConfig.low(), 1));
                // Other simulated work has already changed this mutable batch copy, but not its original snapshot.
                var working = batch.node(target); working.items.get(0).decrement(7); working.energy = 520; working.fluids.put("genesis:water", 130);
                acquire(context, batch); batch.signals().process(batch, reader); batch.commit();
                Signals signals = output(world, reader);
                context.assertTrue(signals.get("item:minecraft:iron_ingot") == 11 && signals.get("fluid:genesis:water") == 250
                                && signals.get("energy:genesis:energy") == 640, "Reader mixed current and previous batch values");
                context.assertTrue(node(world, target).getStack(0).getCount() == 4
                                && ItemStack.areItemsAndComponentsEqual(node(world, target).getStack(0), named),
                        "Observational reader consumed cargo or discarded components");
            }
            context.complete();
        } finally { clear(world, placed); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void redAndGreenAreIsolatedAndChannelOverflowFailsClosed(TestContext context) throws Exception {
        var world = context.getWorld(); var red = context.getAbsolutePos(new BlockPos(16, 2, 16)); var green = red.east(); var placed = new ArrayList<BlockPos>();
        try {
            place(world, red, "signal_wire", Direction.EAST, placed); place(world, green, "signal_wire", Direction.EAST, placed);
            config(world, green, FactorySignalConfig.defaults("signal_wire").withChannel("green"));
            BlockPos a = red.west(), b = green.north(), c = red.south();
            place(world, a, "constant_combinator", Direction.EAST, placed); place(world, b, "constant_combinator", Direction.SOUTH, placed);
            config(world, a, constant(Map.of(X, 5), "red").withOutput(new Signals(Map.of(X, 5)), true));
            config(world, b, constant(Map.of(X, 9), "green").withOutput(new Signals(Map.of(X, 9)), true));
            try (var session = FactorySession.open(world, path(world, "colors"))) {
                var batch = session.new Batch(runtime(PerformanceConfig.balanced(), 1));
                context.assertTrue(batch.signals().atWire(batch, red, "red").signals().get(X) == 5
                                && batch.signals().atWire(batch, green, "green").signals().get(X) == 9,
                        "Adjacent differently colored wires merged their signal channels");
                var many = new TreeMap<String, Integer>(); for (int i = 0; i < 32; i++) many.put("virtual:genesis:s" + i, 1);
                config(world, a, constant(many, "red").withOutput(new Signals(many), true));
                place(world, c, "constant_combinator", Direction.NORTH, placed);
                config(world, c, constant(Map.of(Y, 1), "red").withOutput(new Signals(Map.of(Y, 1)), true));
                var overflow = session.new Batch(runtime(PerformanceConfig.balanced(), 2));
                context.assertTrue(!overflow.signals().atWire(overflow, red, "red").known(), "33 signal channels were silently truncated or accepted");
            }
            context.complete();
        } finally { clear(world, placed); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void eightyWiresResumeUnderLowBudgetAndUnloadedOrOversizedNetworksStayClosed(TestContext context) throws Exception {
        var world = context.getWorld(); var origin = context.getAbsolutePos(new BlockPos(10, 2, 10)); var placed = new ArrayList<BlockPos>();
        try {
            for (int i = 0; i < 80; i++) place(world, origin.add(i % 10, 0, i / 10), "signal_wire", Direction.EAST, placed);
            place(world, origin.west(), "constant_combinator", Direction.EAST, placed);
            config(world, origin.west(), constant(Map.of(X, 17), "red").withOutput(new Signals(Map.of(X, 17)), true));
            try (var session = FactorySession.open(world, path(world, "bounds"))) {
                boolean complete = false;
                for (int frame = 0; frame < 32; frame++) {
                    var runtime = runtime(PerformanceConfig.low(), frame); var batch = session.new Batch(runtime);
                    var input = batch.signals().atWire(batch, origin, "red");
                    context.assertTrue(runtime.budget().used().get(TickBudget.Kind.STRUCTURE_NODE) <= 64, "Circuit bypassed low structure budget");
                    if (frame == 0) context.assertTrue(!input.known() && runtime.budget().used().get(TickBudget.Kind.STRUCTURE_NODE) == 64,
                            "Long circuit did not preserve an unfinished bounded search");
                    if (input.known()) { context.assertTrue(input.signals().get(X) == 17, "Complete circuit lost its source"); complete = true; break; }
                }
                context.assertTrue(complete, "Low budget repeatedly restarted a long network instead of resuming");
                for (int i = 80; i < 129; i++) place(world, origin.add(i % 10, 0, i / 10), "signal_wire", Direction.EAST, placed);
                for (int frame = 0; frame < 32; frame++) {
                    var batch = session.new Batch(runtime(PerformanceConfig.low(), frame));
                    context.assertTrue(!batch.signals().atWire(batch, origin, "red").known(), "Oversized circuit became valid");
                }
                BlockPos remote = new BlockPos(29_000_000, origin.getY(), 29_000_000);
                context.assertTrue(!world.isChunkLoaded(remote), "Remote chunk already loaded");
                var batch = session.new Batch(runtime(PerformanceConfig.low(), 100));
                context.assertTrue(!batch.signals().atWire(batch, remote, "red").known() && !world.isChunkLoaded(remote)
                                && batch.signals().pendingCount() <= 16 && batch.signals().cachedCount() <= 64 && batch.signals().aliasCount() <= 8192,
                        "Circuit discovery forced a chunk or exceeded metadata limits");
            }
            context.complete();
        } finally { clear(world, placed); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void survivalGesturesConfigureSignalsAndGatesButCannotChangeProtectedOrDistantBlocks(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = context.getAbsolutePos(new BlockPos(16, 2, 16)); var placed = new ArrayList<BlockPos>();
        var player = context.createMockPlayer(GameMode.SURVIVAL); player.setSneaking(true); player.setPosition(Vec3d.ofCenter(pos.up()));
        var hit = new BlockHitResult(Vec3d.ofCenter(pos), Direction.UP, pos, false); String owner = "circuit-test-" + UUID.randomUUID();
        try {
            place(world, pos, "constant_combinator", Direction.EAST, placed); player.setStackInHand(Hand.MAIN_HAND, new ItemStack(Items.IRON_INGOT, 7));
            context.assertTrue(FactorySignalCommands.use(player, world, Hand.MAIN_HAND, hit) == ActionResult.SUCCESS
                            && FactorySignalConfig.get(node(world, pos).snapshot(), "constant_combinator").evaluate(Signals.empty()).get("item:minecraft:iron_ingot") == 7
                            && player.getMainHandStack().getCount() == 7, "Survival sample gesture required operator privilege or consumed its example");
            player.setStackInHand(Hand.MAIN_HAND, new ItemStack(IndustryContent.WRENCH)); FactorySignalCommands.use(player, world, Hand.MAIN_HAND, hit);
            context.assertTrue(FactorySignalConfig.get(node(world, pos).snapshot(), "constant_combinator").channel().equals("green"), "Wrench gesture did not select network color");
            WorldMutationProtection.bind(world, pos, owner); var before = node(world, pos).snapshot(); player.setStackInHand(Hand.MAIN_HAND, ItemStack.EMPTY);
            context.assertTrue(FactorySignalCommands.use(player, world, Hand.MAIN_HAND, hit) == ActionResult.FAIL && node(world, pos).snapshot().sameAs(before), "Protected circuit was reconfigured");
            WorldMutationProtection.release(world, owner); player.setPosition(Vec3d.ofCenter(pos.east(20)));
            context.assertTrue(FactorySignalCommands.use(player, world, Hand.MAIN_HAND, hit) == ActionResult.FAIL && node(world, pos).snapshot().sameAs(before), "Distant circuit accepted a player gesture");
            player.setPosition(Vec3d.ofCenter(pos.up())); place(world, pos, "assembler", Direction.EAST, placed);
            player.setStackInHand(Hand.MAIN_HAND, new ItemStack(Items.COMPARATOR)); player.setStackInHand(Hand.OFF_HAND, new ItemStack(Items.COPPER_INGOT, 12));
            context.assertTrue(FactorySignalCommands.use(player, world, Hand.MAIN_HAND, hit) == ActionResult.SUCCESS
                            && FactorySignalConfig.get(node(world, pos).snapshot(), "assembler").type().equals("gate"), "Survival player could not configure a machine gate");
            context.complete();
        } finally { WorldMutationProtection.release(world, owner); clear(world, placed); }
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void strictCircuitSchemaRejectsCoercedNumbersAndPreservesRoundTripOutput(TestContext context) {
        var config = arithmetic(X, Operator.ADD, 1, Y).withOutput(new Signals(Map.of(Y, Integer.MIN_VALUE)), true);
        context.assertTrue(FactorySignalConfig.decode(config.encode()).encode().equals(config.encode()), "Circuit persistence round trip changed its previous frame");
        var invalid = new ArrayList<JsonObject>();
        var version = config.encode(); version.addProperty("version", "1"); invalid.add(version);
        var number = config.encode(); number.getAsJsonObject("program").getAsJsonObject("right").addProperty("constant", 1.0); invalid.add(number);
        var big = config.encode(); big.getAsJsonObject("output").addProperty(Y, 2147483648L); invalid.add(big);
        var extra = config.encode(); extra.addProperty("surprise", true); invalid.add(extra);
        for (var value : invalid) {
            boolean rejected = false; try { FactorySignalConfig.validate(value); } catch (IllegalArgumentException expected) { rejected = true; }
            context.assertTrue(rejected, "Invalid typed circuit configuration was accepted: " + value);
        }
        context.complete();
    }

    private static void acquire(TestContext context, FactorySession.Batch batch) { context.assertTrue(batch.runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION), "Test exceeded machine budget"); }
    private static void step(TestContext context, FactorySession session, BlockPos pos, int frame) throws IOException {
        var batch = session.new Batch(runtime(PerformanceConfig.balanced(), frame)); acquire(context, batch); batch.signals().process(batch, pos); batch.commit();
    }
    private static PerformanceRuntime runtime(PerformanceConfig config, long tick) { var runtime = new PerformanceRuntime(config); runtime.beginTick(tick); return runtime; }
    private static java.nio.file.Path path(ServerWorld world, String label) { return world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/circuit-tests/" + label + "-" + UUID.randomUUID() + ".json"); }
    private static FactoryNodeEntity node(ServerWorld world, BlockPos pos) { return (FactoryNodeEntity) world.getBlockEntity(pos); }
    private static Signals output(ServerWorld world, BlockPos pos) { return FactorySignalConfig.get(node(world, pos).snapshot(), FactoryContent.kind(world.getBlockState(pos))).output(); }
    private static void config(ServerWorld world, BlockPos pos, FactorySignalConfig config) { var state = node(world, pos).snapshot(); FactorySignalConfig.put(state, config); node(world, pos).restore(state); FactoryRuntime.topologyChanged(world); }
    private static FactorySignalConfig constant(Map<String, Integer> signals, String color) {
        var program = new JsonObject(); program.add("signals", FactorySignalConfig.signals(new Signals(signals)));
        return new FactorySignalConfig("constant", color, program, Signals.empty(), true);
    }
    private static FactorySignalConfig arithmetic(String input, Operator operator, int right, String output) {
        var program = new JsonObject(); program.add("left", FactorySignalConfig.operand(Operand.channel(input))); program.add("right", FactorySignalConfig.operand(Operand.value(right)));
        program.addProperty("operator", operator.name().toLowerCase(java.util.Locale.ROOT)); program.addProperty("output", output);
        return new FactorySignalConfig("arithmetic", "red", program, Signals.empty(), true);
    }
    private static void place(ServerWorld world, BlockPos pos, String kind, Direction facing, List<BlockPos> positions) {
        world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, facing)); if (!positions.contains(pos)) positions.add(pos);
    }
    private static void clear(ServerWorld world, List<BlockPos> positions) {
        for (BlockPos pos : positions) { if (world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) entity.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
    }
}
