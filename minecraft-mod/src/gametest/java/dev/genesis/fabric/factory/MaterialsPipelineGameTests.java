package dev.genesis.fabric.factory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.factory.MiningCatalog;
import dev.genesis.core.industry.IndustrialRecipes;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Isolated factory controller called once per native server tick; not an ordinary gameplay recording. */
public final class MaterialsPipelineGameTests implements FabricGameTest {
    @GameTest(templateName = "genesis-gametest:settlement", batchId = "genesis_materials_pipeline", tickLimit = 2000)
    public void finiteIronPassesAllPaidMaterialStagesAndFilteredHandsAcrossPausedDiskReopen(TestContext context) throws Exception {
        Trial trial = new Trial(context);
        try { trial.initialize(); }
        catch (Exception | AssertionError error) { trial.fail(error); throw error; }
        context.runAtEveryTick(trial::step);
    }

    private static final class Trial {
        static final String[] KINDS = {"electric_drill", "inserter", "ore_crusher", "filter_inserter", "ore_washer",
                "filter_inserter", "thermal_separator", "filter_inserter", "factory_furnace", "inserter", "storage_chest"};
        static final String CRUSH = "genesis:crush_raw_iron", WASH = "genesis:wash_iron",
                SEPARATE = "genesis:separate_iron", SMELT = "genesis:smelt_iron_dust";
        final TestContext context;
        final ServerWorld world;
        final FactorySession shared;
        final boolean sharedWasRunning;
        final PerformanceRuntime runtime = new PerformanceRuntime(PerformanceConfig.low());
        final List<BlockPos> positions = new ArrayList<>();
        final JsonArray samples = new JsonArray();
        final BlockPos start, source, power;
        final Path directory, journal;
        FactorySession session;
        boolean done, reopened, resumed;
        long steps, lastWorldTick = Long.MIN_VALUE, pauseAt = -1, pausedDeadline;
        String pausedNodes, pausedGlobal;
        int maximumMachineOperations, maximumStructuralNodes;

        Trial(TestContext context) throws IOException {
            this.context = context; world = context.getWorld();
            shared = FactoryRuntime.session(world); sharedWasRunning = shared.isRunning();
            start = context.getAbsolutePos(new BlockPos(20, 10, 20)); source = start.down(); power = start.north(2);
            directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest/materials-pipeline-" + UUID.randomUUID());
            Files.createDirectories(directory); journal = directory.resolve("factory.json");
        }

        void initialize() throws IOException {
            shared.pause(true); session = FactorySession.open(world, journal);
            for (int x = 0; x < KINDS.length; x++) {
                machine(start.east(x), KINDS[x]); session.track(start.east(x));
                if (x < KINDS.length - 1) machine(start.east(x).north(), "power_pole");
            }
            machine(power, "factory_generator"); session.track(power);
            world.setBlockState(source, Blocks.IRON_ORE.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            // These are the only supplied quantities. The machines and research are declared fixture prerequisites.
            session.configure(power, node -> node.items.set(18, new ItemStack(Items.COAL, 1)));
            session.configure(start, node -> node.filter = "minecraft:iron_ore");
            session.configure(start.east(2), node -> node.recipe = CRUSH);
            session.configure(start.east(3), node -> node.filter = "genesis:crushed_iron");
            session.configure(start.east(4), node -> { node.recipe = WASH; node.items.set(0, new ItemStack(Items.WATER_BUCKET)); });
            session.configure(start.east(5), node -> node.filter = "genesis:washed_iron");
            session.configure(start.east(6), node -> node.recipe = SEPARATE);
            session.configure(start.east(7), node -> node.filter = "genesis:iron_dust");
            session.configure(start.east(8), node -> node.recipe = SMELT);
            var research = session.new Batch(null);
            for (String technology : List.of("genesis:automation", "genesis:steel_processing", "genesis:oil_processing", "genesis:advanced_electronics"))
                research.global.getAsJsonObject("technologies").addProperty(technology, true);
            research.commit();
            var initial = record("INITIAL", observe());
            initial.addProperty("fixturePrerequisites", "Placed machines, poles and explicit automation/steel_processing/oil_processing/advanced_electronics unlocks; their manufacture/research are outside this trial.");
            initial.addProperty("initialResources", "One real iron ore block, one coal item, one water bucket. No replenishment after setup.");
            write("initial.json", initial);
        }

        void step() {
            if (done) return;
            try {
                long now = world.getTime();
                context.assertTrue(lastWorldTick == Long.MIN_VALUE || now == lastWorldTick + 1,
                        "Factory controller must run once per complete native server tick");
                lastWorldTick = now; steps++;
                if (pauseAt >= 0 && !resumed) {
                    context.assertTrue(pausedNodes.equals(encodedNodes()) && pausedGlobal.equals(session.snapshot().toString()),
                            "Paused material pipeline changed inventory, paid energy or unfinished work");
                    if (!reopened && now >= pauseAt + 10) {
                        session.close(); session = FactorySession.open(world, journal); trackMachines();
                        context.assertTrue(!session.isRunning() && pausedNodes.equals(encodedNodes())
                                        && pausedGlobal.equals(session.snapshot().toString()),
                                "Disk-session reopening lost pause, cargo or unfinished job state");
                        context.assertTrue(state(start.east(2)).readyAt == pausedDeadline && !state(start.east(2)).job.isEmpty(),
                                "Reopening replaced the original unfinished deadline");
                        reopened = true;
                    }
                    if (now >= pauseAt + 25) { session.pause(false); resumed = true; }
                }
                runtime.beginTick(now); session.cycle(runtime);
                var used = runtime.budget().used();
                maximumMachineOperations = Math.max(maximumMachineOperations, used.get(TickBudget.Kind.MACHINE_OPERATION));
                maximumStructuralNodes = Math.max(maximumStructuralNodes, used.get(TickBudget.Kind.STRUCTURE_NODE));
                context.assertTrue(used.get(TickBudget.Kind.MACHINE_OPERATION) <= 4 && used.get(TickBudget.Kind.STRUCTURE_NODE) <= 64
                                && used.get(TickBudget.Kind.SCAN_CELL) <= 1024 && used.get(TickBudget.Kind.PATH_PROBE) <= 4,
                        "Material pipeline exceeded its low-profile per-tick budget");
                var counts = observe(); // Every tick includes all machine slots and held inserter cargo.
                var crusher = state(start.east(2));
                if (pauseAt < 0 && crusher.job.startsWith("craft/" + CRUSH + "/") && crusher.readyAt > now + 25) {
                    session.pause(true); pauseAt = now; pausedDeadline = crusher.readyAt;
                    pausedNodes = encodedNodes(); pausedGlobal = session.snapshot().toString();
                }
                if (steps % 100 == 0) samples.add(record("SAMPLE", counts));
                if (reopened && resumed && FactorySession.count(state(start.east(10)).items, FactorySession.range(0, 27), "minecraft:iron_ingot") == 2) {
                    verifyFinished(counts); var result = record("PASSED", counts);
                    cleanup(); write("result.json", result); done = true; context.complete();
                } else context.assertTrue(steps < 1950, "Material pipeline did not finish within 1950 native ticks: " + session.status());
            } catch (Exception | AssertionError error) { fail(error); throw new RuntimeException(error); }
        }

        Map<String, Integer> observe() {
            var counts = new LinkedHashMap<String, Integer>();
            int iron = world.getBlockState(source).isOf(Blocks.IRON_ORE) ? 2 : 0;
            context.assertTrue(iron == 2 || world.getBlockState(source).isAir(), "Finite ore source was replaced by an unrelated block");
            long water = 0;
            for (var pos : positions) {
                var node = state(pos); water += node.fluids.getOrDefault("genesis:water", 0);
                for (var stack : node.items) if (!stack.isEmpty()) {
                    String id = Registries.ITEM.getId(stack.getItem()).toString();
                    counts.merge(id, stack.getCount(), Math::addExact);
                    iron += stack.getCount() * (id.equals("minecraft:raw_iron") ? 2
                            : List.of("genesis:crushed_iron", "genesis:washed_iron", "genesis:iron_dust", "minecraft:iron_ingot").contains(id) ? 1 : 0);
                }
            }
            context.assertTrue(iron == 2, "Main iron stream lost or duplicated material across machine/held cargo boundary: " + iron);
            long washed = state(start.east(4)).completed;
            context.assertTrue(washed <= 2 && counts.getOrDefault("genesis:tiny_iron_dust", 0) == washed,
                    "Tiny dust must equal paid washing byproducts, separately from the main iron stream");
            context.assertTrue(water + 1000L * counts.getOrDefault("minecraft:water_bucket", 0) + 100L * washed == 1000,
                    "Water bucket conversion or washing lost/created fluid");
            context.assertTrue(counts.getOrDefault("minecraft:water_bucket", 0) + counts.getOrDefault("minecraft:bucket", 0) == 1,
                    "Water container disappeared or duplicated");
            context.assertTrue(!session.pending(), "Completed controller cycle left unresolved WAL changes");
            return counts;
        }

        void verifyFinished(Map<String, Integer> counts) {
            context.assertTrue(world.getBlockState(source).isAir() && state(start).completed == 1
                            && state(start.east(2)).completed == 1 && state(start.east(4)).completed == 2
                            && state(start.east(6)).completed == 2 && state(start.east(8)).completed == 2,
                    "An input/output stage was bypassed or repeated");
            context.assertTrue(counts.getOrDefault("minecraft:iron_ingot", 0) == 2 && counts.getOrDefault("genesis:tiny_iron_dust", 0) == 2
                            && counts.getOrDefault("minecraft:bucket", 0) == 1 && counts.getOrDefault("minecraft:water_bucket", 0) == 0
                            && state(start.east(4)).fluids.getOrDefault("genesis:water", 0) == 800,
                    "Wrong final metal, byproduct, bucket or remaining wash water");
            for (String intermediate : List.of("minecraft:raw_iron", "genesis:crushed_iron", "genesis:washed_iron", "genesis:iron_dust"))
                context.assertTrue(counts.getOrDefault(intermediate, 0) == 0, "Unfinished intermediate at successful output: " + intermediate);
            int fuelEnergy = IndustrialRecipes.fuel("minecraft:coal").orElseThrow().energy();
            int generated = (1 - counts.getOrDefault("minecraft:coal", 0)) * fuelEnergy;
            int remaining = positions.stream().mapToInt(pos -> state(pos).energy).sum();
            context.assertTrue(expectedEnergy() == 3490 && generated - remaining == expectedEnergy()
                            && state(power).completed == 1 && remaining == fuelEnergy - 3490,
                    "Pipeline energy mismatch: generated=" + generated + " remaining=" + remaining + " expected=" + expectedEnergy());
            context.assertTrue(reopened && resumed && pauseAt >= 0, "Trial never paused and reopened unfinished work");
        }

        int expectedEnergy() {
            return MiningCatalog.Drill.ELECTRIC.energyPerBlock() + FactoryCatalog.recipe(CRUSH).orElseThrow().energy()
                    + 2 * FactoryCatalog.recipe(WASH).orElseThrow().energy() + 2 * FactoryCatalog.recipe(SEPARATE).orElseThrow().energy()
                    + 2 * FactoryCatalog.recipe(SMELT).orElseThrow().energy() + (1 + 2 + 2 + 2 + 2) * 10;
        }

        JsonObject record(String outcome, Map<String, Integer> counts) {
            var result = new JsonObject(); result.addProperty("outcome", outcome);
            result.addProperty("scope", "Isolated factory controller called once per native server tick; fixed prerequisite machines/research; not ordinary gameplay or full-world disk reload.");
            result.addProperty("serverTicks", steps); result.addProperty("worldTime", world.getTime());
            result.addProperty("pausedAtWorldTick", pauseAt); result.addProperty("unfinishedJobDeadline", pausedDeadline);
            result.addProperty("diskSessionReopened", reopened); result.addProperty("resumed", resumed);
            result.addProperty("expectedEnergySpent", expectedEnergy());
            result.addProperty("maximumMachineOperationsPerTick", maximumMachineOperations);
            result.addProperty("maximumStructuralNodesPerTick", maximumStructuralNodes);
            result.addProperty("waterRemaining", state(start.east(4)).fluids.getOrDefault("genesis:water", 0));
            var items = new JsonObject(); counts.forEach(items::addProperty); result.add("actualItemsIncludingHeldCargo", items);
            if (!outcome.equals("SAMPLE")) { result.add("periodicSamples", samples.deepCopy()); result.addProperty("nodes", encodedNodes()); result.add("factoryState", session.snapshot()); }
            return result;
        }

        void machine(BlockPos pos, String kind) {
            world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            positions.add(pos);
        }
        FactoryNodeState state(BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot(); }
        void trackMachines() { for (int x = 0; x < KINDS.length; x++) session.track(start.east(x)); session.track(power); }
        String encodedNodes() { var value = new StringBuilder(); for (var pos : positions) value.append(pos.toShortString()).append(':').append(state(pos).encode(world.getRegistryManager())).append('\n'); return value.toString(); }
        void write(String name, JsonObject value) throws IOException {
            byte[] bytes = (value + "\n").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 256 * 1024) throw new IOException("Material test evidence exceeded 256 KiB per artifact");
            Files.write(directory.resolve(name), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        }
        void cleanup() throws IOException {
            try { if (session != null) session.close(); }
            finally {
                for (var pos : positions) world.setBlockState(pos, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
                world.setBlockState(source, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
                shared.pause(!sharedWasRunning);
            }
        }
        void fail(Throwable error) {
            done = true;
            try { var value = new JsonObject(); value.addProperty("failure", error.toString()); value.addProperty("serverTicks", steps); value.addProperty("nodes", encodedNodes()); if (session != null) value.add("factoryState", session.snapshot()); write("failure.json", value); }
            catch (Exception | AssertionError capture) { error.addSuppressed(capture); }
            try { cleanup(); } catch (Exception | AssertionError cleanup) { error.addSuppressed(cleanup); }
        }
    }
}
