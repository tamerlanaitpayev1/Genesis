package dev.genesis.fabric.factory;

import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.factory.FactoryRecipe;
import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.fabric.live.CheckedWorldFlush;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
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
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Physical native inventories and the production WAL, with explicit fixture resources/research.
 * Deadlines are advanced only by a fixture configuration: these test quantities and recovery,
 * not elapsed production speed, survival acquisition or autonomous colony construction.
 */
public final class MaterialProcessingGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";
    private static final Map<String, String> EXAMPLES = Map.of(
            "ore_crusher", "crush_raw_iron", "ore_washer", "wash_iron",
            "thermal_separator", "separate_iron", "compressor", "compact_tiny_iron_dust",
            "extractor", "extract_rubber", "metal_former", "formed_metal_casing",
            "recycler", "recycle_iron_bars", "alloy_furnace", "bronze_alloy");

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void oreCrusherPaysRawOreAndEnergyForExactlyTwoCrushedOre(TestContext context) throws Exception { paid(context, "ore_crusher"); }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void oreWasherPaysOreWaterAndEnergyForBothProducts(TestContext context) throws Exception { paid(context, "ore_washer"); }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void thermalSeparatorPaysWashedOreAndEnergyForDust(TestContext context) throws Exception { paid(context, "thermal_separator"); }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void compressorPaysNineTinyDustAndEnergyForOneDust(TestContext context) throws Exception { paid(context, "compressor"); }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void extractorPaysActualHoneycombAndEnergyForRubber(TestContext context) throws Exception { paid(context, "extractor"); }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void metalFormerPaysBothMetalInputsAndEnergyForCasing(TestContext context) throws Exception { paid(context, "metal_former"); }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void recyclerPaysThreeBarsAndEnergyForOneScrap(TestContext context) throws Exception { paid(context, "recycler"); }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void alloyFurnacePaysCopperTinAndEnergyForBronze(TestContext context) throws Exception { paid(context, "alloy_furnace"); }

    private static void paid(TestContext context, String kind) throws Exception {
        var world = context.getWorld(); BlockPos pos = origin(context), power = pos.west();
        var recipe = recipe(EXAMPLES.get(kind));
        machine(world, pos, kind); machine(world, power, "factory_generator");
        try (var session = FactorySession.open(world, path(context, kind))) {
            unlock(session); supply(session, pos, recipe); session.configure(power, node -> node.energy = 10_000);
            var before = snapshot(world, pos);
            process(session, pos);
            var started = snapshot(world, pos);
            context.assertTrue(started.job.startsWith("craft/" + recipe.id() + "/") && started.readyAt > world.getTime(),
                    kind + " never entered real production");
            context.assertTrue(FactoryNodeState.sameItems(before.items, started.items) && before.fluids.equals(started.fluids)
                    && snapshot(world, power).energy == 10_000, kind + " consumed resources before completion");
            due(session, pos); process(session, pos);
            var after = snapshot(world, pos);
            context.assertTrue(FactorySession.counts(after.items, FactoryProduction.INPUT).isEmpty()
                            && FactorySession.counts(after.items, FactoryProduction.OUTPUT).equals(recipe.outputs())
                            && FactorySession.counts(after.items, FactoryProduction.AUX).isEmpty()
                            && after.fluids.equals(recipe.fluidOutputs()) && after.completed == 1 && after.job.isEmpty()
                            && snapshot(world, power).energy == 10_000 - recipe.energy() && !session.pending(),
                    kind + " did not atomically commit its exact ingredients, products, fluids and energy");
        } finally { clear(world, pos); clear(world, power); }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void washerRefusesMissingWrongWaterAndPartiallyFittingMultiOutput(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = origin(context), power = pos.west();
        machine(world, pos, "ore_washer"); machine(world, power, "factory_generator");
        try (var session = FactorySession.open(world, path(context, "washer-refusals"))) {
            unlock(session); session.configure(power, node -> node.energy = 10_000);
            session.configure(pos, node -> { node.recipe = "genesis:wash_iron"; node.items.set(0, item("genesis:crushed_iron", 1)); });
            unchanged(context, session, pos, power, "missing water");
            session.configure(pos, node -> node.fluids.put("genesis:steam", 100));
            unchanged(context, session, pos, power, "steam substituted for water");
            session.configure(pos, node -> {
                node.fluids.clear(); node.fluids.put("genesis:water", 100);
                // Tiny dust fits first in sorted output order, but the washed ore cannot fit.
                // Eight non-stackable tools keep aggregate count below the planner's 576 bound.
                node.items.set(9, item("genesis:tiny_iron_dust", 63));
                for (int slot = 10; slot < 18; slot++) node.items.set(slot, new ItemStack(Items.WOODEN_PICKAXE));
            });
            unchanged(context, session, pos, power, "only the by-product had a physical slot");
            session.configure(pos, node -> node.items.set(10, ItemStack.EMPTY));
            process(session, pos); due(session, pos); process(session, pos);
            var after = snapshot(world, pos);
            context.assertTrue(after.items.get(0).isEmpty() && after.items.get(9).getCount() == 64
                            && FactorySession.count(after.items, FactoryProduction.OUTPUT, "genesis:washed_iron") == 1
                            && after.fluids.isEmpty() && after.completed == 1 && snapshot(world, power).energy == 9_700,
                    "Making room for the second output did not unblock exactly one paid wash");
        } finally { clear(world, pos); clear(world, power); }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void pausedUnfinishedCrusherSurvivesDiskReopenAndCompletedBatchDoesNotRepeat(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = origin(context), power = pos.west(); Path path = path(context, "pause-reopen");
        machine(world, pos, "ore_crusher"); machine(world, power, "factory_generator");
        try {
            FactoryNodeState pending;
            try (var session = FactorySession.open(world, path)) {
                unlock(session); supply(session, pos, recipe("crush_raw_iron")); session.configure(power, node -> node.energy = 10_000);
                session.track(pos); session.cycle(runtime()); session.pause(true); pending = snapshot(world, pos);
                context.assertTrue(!pending.job.isEmpty() && pending.readyAt > world.getTime() && pending.completed == 0,
                        "Crusher fixture never entered unfinished work");
            }
            try (var reopened = FactorySession.open(world, path)) {
                reopened.track(pos); reopened.cycle(runtime());
                context.assertTrue(!reopened.isRunning() && pending.sameAs(snapshot(world, pos))
                        && snapshot(world, power).energy == 10_000, "Paused disk reopen advanced or paid unfinished work");
                reopened.pause(false); reopened.cycle(runtime());
                context.assertTrue(pending.sameAs(snapshot(world, pos)) && snapshot(world, power).energy == 10_000,
                        "Resume ignored the saved future deadline");
                reopened.pause(true); due(reopened, pos); var dueWhilePaused = snapshot(world, pos);
                reopened.cycle(runtime());
                context.assertTrue(dueWhilePaused.sameAs(snapshot(world, pos)) && snapshot(world, power).energy == 10_000,
                        "Paused queue completed an already-due batch");
                reopened.pause(false); reopened.cycle(runtime());
                assertCrushedOnce(context, world, pos, power);
            }
            for (int repeat = 0; repeat < 2; repeat++) try (var reopened = FactorySession.open(world, path)) {
                reopened.track(pos); reopened.cycle(runtime()); assertCrushedOnce(context, world, pos, power);
                context.assertTrue(!reopened.pending(), "Repeated reopen left a paid batch pending");
            }
        } finally { clear(world, pos); clear(world, power); }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void recyclerRetainsNamedMetadataAndUnlistedInputsButConsumesOrdinaryPlate(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = origin(context), power = pos.west();
        machine(world, pos, "recycler"); machine(world, power, "factory_generator");
        try (var session = FactorySession.open(world, path(context, "recycler-inputs"))) {
            unlock(session); session.configure(power, node -> node.energy = 10_000);
            ItemStack named = item("genesis:iron_plate", 1); named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Keep my plate"));
            ItemStack marked = item("genesis:iron_plate", 1); NbtComponent.set(DataComponentTypes.CUSTOM_DATA, marked, data -> data.putString("ownerNote", "Keep exact metadata"));
            for (ItemStack rejected : List.of(named, marked, new ItemStack(Items.COBBLESTONE, 64), new ItemStack(Items.OAK_LOG, 64))) {
                session.configure(pos, node -> { node.recipe = "genesis:recycle_iron_plate"; node.items.set(0, rejected.copy()); });
                unchanged(context, session, pos, power, "unlisted or component-bearing recycling input");
                context.assertTrue(ItemStack.areEqual(rejected, snapshot(world, pos).items.get(0)), "Rejected scrap lost exact components");
            }
            session.configure(pos, node -> node.items.set(0, item("genesis:iron_plate", 1)));
            process(session, pos); due(session, pos); process(session, pos);
            context.assertTrue(snapshot(world, pos).items.get(0).isEmpty()
                            && FactorySession.count(snapshot(world, pos).items, FactoryProduction.OUTPUT, "genesis:metal_scrap") == 1
                            && snapshot(world, power).energy == 9_900 && snapshot(world, pos).completed == 1,
                    "Ordinary whitelisted iron plate failed to produce precisely one paid scrap");
        } finally { clear(world, pos); clear(world, power); }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void everyNewMachineHasServerValidatedMenuChoicesAndConcreteReadOnlyDiagnosis(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = origin(context); var player = context.createMockPlayer(GameMode.SURVIVAL);
        player.setPosition(Vec3d.ofCenter(pos.up()));
        try (var session = FactorySession.open(world, path(context, "menus"))) {
            unlock(session);
            for (var example : new java.util.TreeMap<>(EXAMPLES).entrySet()) {
                var entity = machine(world, pos, example.getKey());
                try {
                    var menu = new FactoryMachineScreenHandler(1, player.getInventory(), entity, session);
                    var recipe = recipe(example.getValue()); var initial = entity.snapshot();
                    context.assertTrue(menu.kind().equals(example.getKey()) && menu.choices().contains(recipe.id()) && menu.selectable(recipe.id()),
                            example.getKey() + " has no usable recipe in the actual machine menu");
                    context.assertTrue(!menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor("genesis:gear"))
                                    && menu.onButtonClick(player, FactoryMachineScreenHandler.buttonFor(recipe.id())),
                            example.getKey() + " accepted an unrelated recipe or rejected its real work");
                    var selected = entity.snapshot();
                    context.assertTrue(selected.recipe.equals(recipe.id()) && FactoryNodeState.sameItems(initial.items, selected.items)
                                    && selected.completed == 0 && selected.energy == initial.energy && selected.job.isEmpty(),
                            "Selecting a recipe performed work or created inventory");
                    var beforeDiagnosis = entity.snapshot(); var global = session.snapshot();
                    var diagnosis = FactoryInspector.inspect(session, pos, runtime());
                    context.assertTrue(diagnosis.reason().equals("ingredient_missing") && beforeDiagnosis.sameAs(entity.snapshot()) && global.equals(session.snapshot()),
                            example.getKey() + " was inert or its inspector wrote state: " + diagnosis);
                    supply(session, pos, recipe);
                    diagnosis = FactoryInspector.inspect(session, pos, runtime());
                    context.assertTrue(diagnosis.reason().equals("job_ready_to_start"), example.getKey() + " cannot diagnose its paid recipe: " + diagnosis);
                    menu.onClosed(player);
                } finally { clear(world, pos); }
            }
        } finally { player.discard(); clear(world, pos); }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void interruptedRealCrusherAfterImageRecoversItsSingleEnergyPaymentAndOutput(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = origin(context), power = pos.west(); Path path = path(context, "partial-write");
        machine(world, pos, "ore_crusher"); machine(world, power, "factory_generator");
        try {
            FactoryNodeState before, powerBefore, after, powerAfter; com.google.gson.JsonObject globalAfter;
            try (var initial = FactorySession.open(world, path)) {
                unlock(initial); supply(initial, pos, recipe("crush_raw_iron")); initial.configure(power, node -> node.energy = 10_000);
                process(initial, pos); due(initial, pos); before = snapshot(world, pos); powerBefore = snapshot(world, power);
                // Capture the real production plan, then interrupt its world writes, not the recipe arithmetic.
                var planned = initial.new Batch(runtime());
                context.assertTrue(FactoryProduction.process(planned, pos), "New crusher was not claimed by production");
                after = planned.node(pos).copy(); powerAfter = planned.node(power).copy();
                globalAfter = planned.global.deepCopy(); globalAfter.addProperty("operations", globalAfter.get("operations").getAsLong() + 1);
                context.assertTrue(after.completed == 1 && powerAfter.energy == 9_600 && before.sameAs(snapshot(world, pos)),
                        "Detached plan did not remain isolated or failed to plan one paid crusher batch");
            }
            CheckedWorldFlush.flush(world, List.of(pos, power));
            String nodeKey = FactorySession.key("node", pos), powerKey = FactorySession.key("node", power);
            var store = WorldTransactionStore.open(path); boolean interrupted = false;
            try {
                store.transact(globalAfter, List.of(
                                new WorldTransactionStore.Change(nodeKey, before.encode(world.getRegistryManager()), after.encode(world.getRegistryManager())),
                                new WorldTransactionStore.Change(powerKey, powerBefore.encode(world.getRegistryManager()), powerAfter.encode(world.getRegistryManager()))),
                        new WorldTransactionStore.WorldAccess() {
                            @Override public String read(String key) { return snapshot(world, key.equals(nodeKey) ? pos : power).encode(world.getRegistryManager()); }
                            @Override public void write(String key, String value) throws IOException {
                                if (key.equals(powerKey)) throw new IOException("Injected crusher stop before generator payment write");
                                ((FactoryNodeEntity) world.getBlockEntity(pos)).restore(FactoryNodeState.decode(value, world.getRegistryManager()));
                            }
                            @Override public void flush() { }
                        });
            } catch (IOException expected) { interrupted = true; }
            context.assertTrue(interrupted && snapshot(world, power).energy == 10_000
                            && FactorySession.count(snapshot(world, pos).items, FactoryProduction.OUTPUT, "genesis:crushed_iron") == 2,
                    "Fixture did not stop between machine and power after-images");
            for (int repeat = 0; repeat < 2; repeat++) try (var reopened = FactorySession.open(world, path)) {
                if (repeat == 0) context.assertTrue(reopened.pending() && WorldMutationProtection.isProtected(world, pos), "Pending new machine was not protected");
                context.assertTrue(reopened.recover() && !reopened.pending(), "Partial new-machine journal failed recovery");
                process(reopened, pos); assertCrushedOnce(context, world, pos, power);
            }
        } finally { clear(world, pos); clear(world, power); }
        context.complete();
    }

    private static void unchanged(TestContext context, FactorySession session, BlockPos pos, BlockPos power, String reason) throws IOException {
        var before = snapshot(context.getWorld(), pos); var source = snapshot(context.getWorld(), power); var global = session.snapshot();
        process(session, pos); process(session, pos);
        context.assertTrue(before.sameAs(snapshot(context.getWorld(), pos)) && source.sameAs(snapshot(context.getWorld(), power))
                        && global.equals(session.snapshot()) && !session.pending(), "Rejected work mutated resources or state: " + reason);
    }

    private static void assertCrushedOnce(TestContext context, ServerWorld world, BlockPos pos, BlockPos power) {
        var node = snapshot(world, pos);
        context.assertTrue(FactorySession.counts(node.items, FactoryProduction.INPUT).isEmpty()
                        && FactorySession.counts(node.items, FactoryProduction.OUTPUT).equals(Map.of("genesis:crushed_iron", 2))
                        && node.completed == 1 && node.job.isEmpty() && snapshot(world, power).energy == 9_600,
                "Crusher completion/recovery duplicated output or lost its unique energy payment");
    }

    private static FactoryRecipe recipe(String name) { return FactoryCatalog.recipe("genesis:" + name).orElseThrow(); }
    private static BlockPos origin(TestContext context) { return context.getAbsolutePos(new BlockPos(20, 4, 20)); }
    private static FactoryNodeEntity machine(ServerWorld world, BlockPos pos, String kind) {
        world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        return (FactoryNodeEntity) world.getBlockEntity(pos);
    }
    private static FactoryNodeState snapshot(ServerWorld world, BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot(); }
    private static ItemStack item(String id, int count) { return new ItemStack(Registries.ITEM.get(Identifier.of(id)), count); }
    private static void supply(FactorySession session, BlockPos pos, FactoryRecipe recipe) throws IOException {
        session.configure(pos, node -> {
            node.recipe = recipe.id(); int slot = 0;
            for (var ingredient : recipe.inputs().entrySet()) node.items.set(slot++, item(ingredient.getKey(), ingredient.getValue()));
            node.fluids.putAll(recipe.fluidInputs());
        });
    }
    private static void due(FactorySession session, BlockPos pos) throws IOException { session.configure(pos, node -> node.readyAt = 0); }
    private static PerformanceRuntime runtime() { var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1); return runtime; }
    private static void process(FactorySession session, BlockPos pos) throws IOException {
        var batch = session.new Batch(runtime()); FactoryProduction.process(batch, pos); batch.commit();
    }
    private static void unlock(FactorySession session) throws IOException {
        var batch = session.new Batch(null); ResearchCatalog.all().keySet().forEach(id -> batch.global.getAsJsonObject("technologies").addProperty(id, true)); batch.commit();
    }
    private static Path path(TestContext context, String name) {
        return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest/materials-" + name + "-" + UUID.randomUUID() + ".json");
    }
    private static void clear(ServerWorld world, BlockPos pos) {
        if (world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) { var node = entity.snapshot(); node.items.clear(); entity.restore(node); }
        world.setBlockState(pos, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
    }
}
