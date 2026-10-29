package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.production.ProductionCatalog;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveMechanicalDevelopment;
import dev.genesis.fabric.live.LiveResourceIndex;
import dev.genesis.fabric.live.LiveSawmill;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.PillarBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.ExperienceOrbEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual fluid flow, bounded proposals and a resource-backed resident construction/production chain. */
public final class MechanicalDevelopmentGameTests implements FabricGameTest {
    private static final String[] LEDGERS = {"initialItems", "produced", "crafted", "consumed", "imported", "exported"};

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 180)
    public void nativeFlowTailAllowsAReadOnlyMillProposalWithoutMovingWater(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var channel = channel(context, 12);
        context.runAtTick(80, () -> {
            var world = context.getWorld();
            assertNativeFlow(context, channel);
            var source = world.getBlockState(channel.source());
            var flowing = world.getBlockState(channel.water());
            var index = index(context, anchor);
            context.assertTrue(LiveMechanicalDevelopment.findSite(world, anchor, Set.of(), 0, p -> true, p -> true).isEmpty(),
                    "An inactive index caused an unbudgeted water search");
            try (var ignored = index.activate()) {
                var proposal = LiveMechanicalDevelopment.findSite(world, anchor, channel.machine().west(4), Set.of(), 0,
                        p -> true, p -> true).orElseThrow();
                context.assertTrue(proposal.machine().equals(channel.machine()) && proposal.shaft().equals(channel.shaft())
                                && proposal.water().equals(channel.water()) && proposal.axis() == Direction.Axis.X,
                        "Planner failed to use the actual dry end of the naturally flowing channel");
                context.assertTrue(LiveMechanicalDevelopment.findSite(world, anchor, channel.machine().west(4),
                        Set.of(channel.shaft()), 0, p -> true, p -> true).isEmpty(),
                        "A planned building did not protect the proposed shaft cell");
                context.assertTrue(LiveMechanicalDevelopment.findSite(world, anchor, channel.machine().west(4),
                        Set.of(channel.source()), 0, p -> false, p -> true).isEmpty(),
                        "Caller restrictions were ignored");
            }
            context.assertTrue(world.getBlockState(channel.machine()).isAir() && world.getBlockState(channel.shaft()).isAir()
                            && world.getBlockState(channel.source()).equals(source) && world.getBlockState(channel.water()).equals(flowing),
                    "Read-only planning created blocks or altered real water");
            context.complete();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 180)
    public void exactPlacementRequiresPaidMarkersAndCurrentFlowAndPreservesTheSource(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var channel = channel(context, 12);
        context.runAtTick(80, () -> {
            var world = context.getWorld();
            assertNativeFlow(context, channel);
            var proposal = new LiveMechanicalDevelopment.Proposal(channel.machine(), channel.shaft(), channel.water(), Direction.Axis.X);
            var source = world.getBlockState(channel.source());
            var water = world.getBlockState(channel.water());
            var shaft = LiveMechanicalDevelopment.placement(world, anchor, proposal, proposal.shaft(), false, false).orElseThrow();
            context.assertTrue(shaft.position().equals(channel.shaft()) && shaft.before().isAir()
                            && shaft.after().isOf(Blocks.OAK_LOG) && shaft.after().get(PillarBlock.AXIS) == Direction.Axis.X,
                    "Shaft plan did not preserve the paid horizontal orientation");
            context.assertTrue(world.getBlockState(channel.shaft()).isAir(), "Planning a placement applied it without a transaction");
            // Only this fixture applies the proposed block: this test isolates geometry and durable ownership markers.
            world.setBlockState(shaft.position(), shaft.after());
            context.assertTrue(LiveMechanicalDevelopment.placement(world, anchor, proposal, proposal.machine(), false, false).isEmpty(),
                    "A matching pre-existing shaft was silently adopted as paid construction");
            var machine = LiveMechanicalDevelopment.placement(world, anchor, proposal, proposal.machine(), false, true).orElseThrow();
            context.assertTrue(machine.position().equals(channel.machine()) && machine.after().isOf(Blocks.STONECUTTER),
                    "Machine plan wrote outside its paid target");
            world.setBlockState(channel.water(), Blocks.WATER.getDefaultState());
            context.assertTrue(LiveMechanicalDevelopment.placement(world, anchor, proposal, proposal.machine(), false, true).isEmpty(),
                    "A source block was accepted as moving mechanical power");
            world.setBlockState(channel.water(), water);
            world.setBlockState(channel.machine(), Blocks.COBBLESTONE.getDefaultState());
            context.assertTrue(LiveMechanicalDevelopment.placement(world, anchor, proposal, proposal.machine(), false, true).isEmpty(),
                    "Placement would overwrite a player's obstruction");
            world.setBlockState(channel.machine(), machine.after());
            context.assertTrue(LiveMechanicalDevelopment.available(world, anchor, proposal, true, true)
                            && LiveSawmill.inspect(world, channel.machine()).powered(),
                    "The two validated paid blocks do not form the existing physical drive");
            context.assertTrue(LiveMechanicalDevelopment.placement(world, anchor, proposal, proposal.machine(), true, true).isEmpty()
                            && LiveMechanicalDevelopment.placement(world, anchor, proposal, proposal.shaft(), true, true).isEmpty(),
                    "A completed placement could consume the same material twice");
            context.assertTrue(world.getBlockState(channel.source()).equals(source) && world.getBlockState(channel.water()).equals(water),
                    "Mechanical placement plans changed the channel's real source or flowing cell");
            context.complete();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 180)
    public void rejectedRoutesCannotExceedFourProbesAcrossManyActualWaterEdges(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var first = channel(context, 10);
        var channels = java.util.List.of(first, channel(context, 18), channel(context, 26), channel(context, 34));
        // Far enough in front of the dry banks to see all four tails, outside their side-wall shadows.
        // From the barrel, the two outside channels are physically occluded by the last wall block.
        var observer = anchor.west(8);
        context.runAtTick(80, () -> {
            channels.forEach(channel -> assertNativeFlow(context, channel));
            var index = index(context, anchor);
            var probes = new AtomicInteger();
            try (var ignored = index.activate()) {
                for (var channel : channels) {
                    var found = LiveMechanicalDevelopment.findSite(context.getWorld(), anchor, observer, Set.of(), 0,
                            p -> p.equals(channel.machine()) || p.equals(channel.shaft()), p -> true);
                    context.assertTrue(found.isPresent() && found.get().water().equals(channel.water()),
                            "Four-probe fixture has a hidden or invalid bank at " + channel.water().toShortString());
                }
                var result = LiveMechanicalDevelopment.findSite(context.getWorld(), anchor, observer, Set.of(), 0,
                        p -> true, p -> { probes.incrementAndGet(); return false; });
                context.assertTrue(result.isEmpty() && probes.get() == LiveMechanicalDevelopment.MAX_ROUTE_PROBES,
                        "Expected four exercised route probes, got " + probes.get() + "; proposal=" + result.isPresent());
            }
            var remote = anchor.add(900_000, 0, 900_000);
            var proposed = new LiveMechanicalDevelopment.Proposal(remote, remote.west(), remote.east(), Direction.Axis.X);
            context.assertTrue(!context.getWorld().isChunkLoaded(remote)
                            && LiveMechanicalDevelopment.placement(context.getWorld(), remote, proposed, remote, false, false).isEmpty()
                            && !context.getWorld().isChunkLoaded(remote), "Placement validation loaded remote terrain");
            context.complete();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 180)
    public void foreignMechanicalPartsAndUnsupportedDryBanksAreNotAdopted(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var channel = channel(context, 12);
        context.runAtTick(80, () -> {
            var world = context.getWorld();
            assertNativeFlow(context, channel);
            var proposal = new LiveMechanicalDevelopment.Proposal(channel.machine(), channel.shaft(), channel.water(), Direction.Axis.X);
            world.setBlockState(channel.shaft().west(), Blocks.OAK_LOG.getDefaultState().with(PillarBlock.AXIS, Direction.Axis.X));
            context.assertTrue(!LiveMechanicalDevelopment.available(world, anchor, proposal, false, false),
                    "A player's adjacent transmission was absorbed into the planned circuit");
            world.setBlockState(channel.shaft().west(), Blocks.AIR.getDefaultState());
            world.setBlockState(channel.shaft().down(), Blocks.AIR.getDefaultState());
            context.assertTrue(!LiveMechanicalDevelopment.available(world, anchor, proposal, false, false),
                    "An unsupported shaft site was accepted");
            context.complete();
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 18100)
    public void residentBuildsPaidMillFromRealMaterialsAndReloadsBothPartsAndSixPlankBatch(TestContext context) throws IOException {
        BlockPos anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        // Keep the initial bank beside the open side of the completed northern shelter.
        // This tests a paid visible-site transition, not autonomous exploration around its wall.
        var channel = channel(context, 25);
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        world.setBlockState(anchor.add(0, -1, 8), Blocks.WATER.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(anchor);
        // Explicit initial materials isolate this transition; the separate quarry/furnace test covers their extraction.
        inventory.setStack(0, new ItemStack(Items.OAK_LOG, 40));
        inventory.setStack(1, new ItemStack(Items.BREAD, 64));
        inventory.setStack(2, new ItemStack(Items.STONE, 3));
        inventory.setStack(3, new ItemStack(Items.IRON_INGOT));
        Path journal = freshJournal(context, "automatic-paid-watermill");
        LiveSettlement[] colony = {null};
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        boolean[] shaftReload = {false}, machineReload = {false}, sawReload = {false}, converted = {false}, done = {false};
        boolean[] fixtureViewChecked = {false};
        int[] deliveredPlanks = {-1};
        context.runAtTick(80, () -> {
            assertNativeFlow(context, channel);
            try {
                colony[0] = LiveSettlement.establish(world, anchor, 1, journal);
                colony[0].setPerformanceRuntime(runtime);
                JsonObject state = colony[0].snapshot();
                context.assertTrue(colony[0].autonomousDevelopment() && state.get("sawmill").isJsonNull()
                                && state.get("mechanicalPlan").isJsonNull(),
                        "Founding pre-selected a sawmill or gave the colony a free mechanical block");
                assertConserved(context, anchor, state);
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtEveryTick(() -> {
            if (done[0] || colony[0] == null) return;
            try {
                JsonObject before = colony[0].snapshot();
                JsonObject previous = worker(before);
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                JsonObject resident = worker(state);
                assertConserved(context, anchor, state);
                context.assertTrue(runtime.budget().used().get(TickBudget.Kind.SCAN_CELL) <= 1024
                                && runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 4,
                        "Automatic mechanical construction escaped the low-performance budget");
                context.assertTrue(world.getBlockState(channel.source()).isOf(Blocks.WATER)
                                && world.getFluidState(channel.source()).isStill()
                                && world.getBlockState(channel.water()).isOf(Blocks.WATER)
                                && !world.getFluidState(channel.water()).isStill(),
                        "Residents fabricated or damaged the existing power-water supply");
                if (!fixtureViewChecked[0] && state.get("mechanicalPlan").isJsonNull()
                        && resident.get("task").getAsString().equals("IDLE")
                        && state.getAsJsonArray("built").size() == state.getAsJsonArray("shelterBlocks").size()
                        && state.getAsJsonArray("developmentBuilt").size() == state.getAsJsonArray("developmentPlan").size()) {
                    var observer = colony[0].residents().getFirst().getBlockPos();
                    var eyes = net.minecraft.util.math.Vec3d.ofBottomCenter(observer)
                            .add(0, net.minecraft.entity.EntityType.VILLAGER.getDimensions().eyeHeight(), 0);
                    var hit = world.raycast(new net.minecraft.world.RaycastContext(eyes,
                            net.minecraft.util.math.Vec3d.ofCenter(channel.water()),
                            net.minecraft.world.RaycastContext.ShapeType.COLLIDER,
                            net.minecraft.world.RaycastContext.FluidHandling.ANY, net.minecraft.block.ShapeContext.absent()));
                    context.assertTrue(hit.getType() == net.minecraft.util.hit.HitResult.Type.MISS
                                    || hit.getBlockPos().equals(channel.water()),
                            "Positive mill fixture hides its initial water behind completed buildings; exploration is not under test");
                    fixtureViewChecked[0] = true;
                }
                if (!shaftReload[0] && resident.get("task").getAsString().equals("PLACE_MECHANICAL")
                        && count(resident, "cargo", "oak_log") == 1) {
                    context.assertTrue(!state.getAsJsonObject("mechanicalPlan").get("shaftPaid").getAsBoolean()
                                    && world.getBlockState(channel.shaft()).isAir(),
                            "The shaft was placed before its carried item was spent");
                    colony[0] = reopen(context, colony[0], journal, runtime); shaftReload[0] = true; return;
                }
                if (!machineReload[0] && resident.get("task").getAsString().equals("PLACE_MECHANICAL")
                        && count(resident, "cargo", "stonecutter") == 1) {
                    context.assertTrue(count(state, "crafted", "stonecutter") == 1 && count(state, "consumed", "stone") == 3
                                    && count(state, "consumed", "iron_ingot") == 1
                                    && world.getBlockState(channel.machine()).isAir(),
                            "The carried machine was not crafted from exactly three stone and one iron");
                    colony[0] = reopen(context, colony[0], journal, runtime); machineReload[0] = true; return;
                }
                if (!sawReload[0] && sawCraft(resident) && resident.get("work").getAsInt() >= 20) {
                    var plan = state.getAsJsonObject("mechanicalPlan");
                    context.assertTrue(shaftReload[0] && machineReload[0] && plan.get("machinePaid").getAsBoolean()
                                    && plan.get("shaftPaid").getAsBoolean() && count(resident, "cargo", "oak_log") == 1
                                    && LiveSawmill.inspect(world, channel.machine()).powered(),
                            "Sawing began before the two paid blocks and their actual water drive existed");
                    colony[0] = reopen(context, colony[0], journal, runtime); sawReload[0] = true; return;
                }
                if (sawCraft(previous) && count(state, "crafted", "oak_planks") > count(before, "crafted", "oak_planks")) {
                    context.assertTrue(sawReload[0] && !converted[0]
                                    && count(state, "crafted", "oak_planks") - count(before, "crafted", "oak_planks") == 6
                                    && count(state, "consumed", "oak_log") - count(before, "consumed", "oak_log") == 1
                                    && count(resident, "cargo", "oak_planks") == 6,
                            "One paid sawmill log did not become exactly one six-plank batch");
                    deliveredPlanks[0] = inventoryCount(context, anchor, ProductionCatalog.OAK_PLANKS) + 6;
                    converted[0] = true;
                    colony[0] = reopen(context, colony[0], journal, runtime); return;
                }
                if (!converted[0] || !resident.getAsJsonObject("cargo").isEmpty()) return;
                context.assertTrue(inventoryCount(context, anchor, ProductionCatalog.OAK_PLANKS) == deliveredPlanks[0]
                                && count(state, "crafted", "stonecutter") == 1 && count(state, "consumed", "stonecutter") == 1
                                && world.getBlockState(channel.machine()).isOf(Blocks.STONECUTTER)
                                && world.getBlockState(channel.shaft()).isOf(Blocks.OAK_LOG)
                                && world.getBlockState(channel.shaft()).get(PillarBlock.AXIS) == Direction.Axis.X,
                        "Construction or the resumed plank delivery duplicated a paid item");
                var area = new Box(anchor).expand(24);
                context.assertTrue(world.getEntitiesByClass(ItemEntity.class, area, e -> true).isEmpty()
                                && world.getEntitiesByClass(ExperienceOrbEntity.class, area, e -> true).isEmpty(),
                        "Journaled construction or production emitted duplicate drops or experience");
                context.assertTrue(resident.get("health").getAsDouble() > 90 && !state.get("paused").getAsBoolean(),
                        "Mechanical construction neglected the resident or silently stopped");
                colony[0] = reopen(context, colony[0], journal, runtime);
                colony[0].close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(18000, () -> {
            if (done[0]) return;
            String reason = "Paid mill stalled; shaftReload=" + shaftReload[0] + ", machineReload=" + machineReload[0]
                    + ", sawReload=" + sawReload[0] + ", converted=" + converted[0];
            context.assertTrue(false, reason + "; " + saveFailureSnapshot(colony[0], journal, reason));
        });
    }

    private static LiveResourceIndex index(TestContext context, BlockPos anchor) {
        var index = new LiveResourceIndex(); index.configure(context.getWorld(), Set.of(anchor));
        var budget = PerformanceConfig.low().createBudget();
        for (int tick = 0; tick < 60; tick++) { budget.reset(); index.advance(budget); }
        context.assertTrue(index.firstPassComplete(), "Incremental water observations did not finish");
        return index;
    }

    /** One real source. Vanilla fluid ticks create the seven flowing cells, leaving a dry supported bank. */
    private static Channel channel(TestContext context, int z) {
        var world = context.getWorld();
        for (int x = 33; x <= 40; x++) {
            world.setBlockState(context.getAbsolutePos(new BlockPos(x, 1, z - 1)), Blocks.BRICKS.getDefaultState());
            world.setBlockState(context.getAbsolutePos(new BlockPos(x, 1, z + 1)), Blocks.BRICKS.getDefaultState());
        }
        world.setBlockState(context.getAbsolutePos(new BlockPos(41, 1, z)), Blocks.BRICKS.getDefaultState());
        var source = context.getAbsolutePos(new BlockPos(40, 1, z));
        world.setBlockState(source, Blocks.WATER.getDefaultState());
        return new Channel(source, context.getAbsolutePos(new BlockPos(33, 1, z)),
                context.getAbsolutePos(new BlockPos(32, 1, z)), context.getAbsolutePos(new BlockPos(31, 1, z)));
    }

    private static void assertNativeFlow(TestContext context, Channel channel) {
        var world = context.getWorld();
        context.assertTrue(world.getBlockState(channel.source()).isOf(Blocks.WATER)
                        && world.getFluidState(channel.source()).isStill()
                        && world.getBlockState(channel.water()).isOf(Blocks.WATER)
                        && !world.getFluidState(channel.water()).isStill()
                        && world.getBlockState(channel.machine()).isAir() && world.getBlockState(channel.shaft()).isAir(),
                "Native fluid ticks did not produce the intended stable dry-bank fixture");
    }

    private static LiveSettlement reopen(TestContext context, LiveSettlement colony, Path journal,
                                          PerformanceRuntime runtime) throws IOException {
        colony.close();
        JsonObject expected = WorldTransactionStore.open(journal).state(); expected.addProperty("paused", true);
        LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
        context.assertTrue(restored.snapshot().equals(expected) && restored.autonomousDevelopment()
                        && WorldTransactionStore.open(journal).pending().isEmpty(),
                "Disk reload changed the mechanical plan, paid flags, cargo, unfinished work or resource balance");
        restored.setPerformanceRuntime(runtime); restored.setPaused(false); return restored;
    }

    private static void assertConserved(TestContext context, BlockPos anchor, JsonObject state) {
        Set<String> items = new HashSet<>();
        for (String ledger : LEDGERS) items.addAll(state.getAsJsonObject(ledger).keySet());
        for (var element : state.getAsJsonArray("residents")) {
            items.addAll(element.getAsJsonObject().getAsJsonObject("cargo").keySet());
            items.addAll(element.getAsJsonObject().getAsJsonObject("tools").keySet());
        }
        for (String item : items) {
            int expected = amount(state, "initialItems", item) + amount(state, "produced", item) + amount(state, "crafted", item)
                    + amount(state, "imported", item) - amount(state, "consumed", item) - amount(state, "exported", item);
            int actual = inventoryCount(context, anchor, item);
            for (var element : state.getAsJsonArray("residents")) {
                var resident = element.getAsJsonObject(); actual += amount(resident, "cargo", item);
                if (resident.getAsJsonObject("tools").has(item)) actual++;
            }
            context.assertTrue(actual == expected, "Mechanical resource mismatch for " + item + ": " + actual + " != " + expected);
        }
    }

    private static int inventoryCount(TestContext context, BlockPos anchor, String item) {
        var inventory = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        int count = 0;
        for (int slot = 0; slot < inventory.size(); slot++) {
            var stack = inventory.getStack(slot);
            if (Registries.ITEM.getId(stack.getItem()).toString().equals(item)) count += stack.getCount();
        }
        return count;
    }

    private static boolean sawCraft(JsonObject resident) {
        return resident.get("task").getAsString().equals("CRAFT") && !resident.get("recipe").isJsonNull()
                && resident.get("recipe").getAsString().equals(ProductionCatalog.SAWN_PLANKS);
    }
    private static JsonObject worker(JsonObject state) { return state.getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static int count(JsonObject state, String category, String item) { return amount(state, category, "minecraft:" + item); }
    private static int amount(JsonObject state, String category, String item) {
        return state.getAsJsonObject(category).has(item) ? state.getAsJsonObject(category).get(item).getAsInt() : 0;
    }
    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory); return directory.resolve(name + "-" + UUID.randomUUID() + ".json");
    }
    private static String saveFailureSnapshot(LiveSettlement colony, Path journal, String reason) {
        String filename = "mechanical-failure-" + UUID.randomUUID() + ".json";
        var report = new JsonObject(); report.addProperty("failure", reason); report.addProperty("journal", journal.toString());
        if (colony != null) report.add("state", colony.snapshot());
        try {
            Files.writeString(journal.resolveSibling(filename), report.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return "full snapshot: " + filename;
        } catch (IOException failure) {
            failure.printStackTrace(); return "snapshot write failed (" + failure.getClass().getSimpleName() + ")";
        }
    }

    private record Channel(BlockPos source, BlockPos water, BlockPos machine, BlockPos shaft) { }
}
