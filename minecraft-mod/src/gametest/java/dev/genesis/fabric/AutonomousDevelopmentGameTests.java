package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveAutonomousDevelopment;
import dev.genesis.fabric.live.LiveResourceIndex;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.TallPlantBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.enums.DoubleBlockHalf;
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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** Real loaded-world plans and a paid material chain, without operator-selected engineering sites. */
public final class AutonomousDevelopmentGameTests implements FabricGameTest {
    private static final String[] LEDGERS = {"initialItems", "produced", "crafted", "consumed", "imported", "exported"};

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void mineralIndexUsesExistingBudgetAndDoesNotCountTallGrassTwice(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos stone = anchor.add(8, 0, 0), coal = anchor.add(-8, 0, 0), underground = anchor.add(0, -1, 8);
        BlockPos grass = anchor.add(0, 0, -8);
        world.setBlockState(stone, Blocks.STONE.getDefaultState());
        world.setBlockState(coal, Blocks.COAL_ORE.getDefaultState());
        world.setBlockState(underground, Blocks.STONE.getDefaultState());
        world.setBlockState(grass, Blocks.TALL_GRASS.getDefaultState().with(TallPlantBlock.HALF, DoubleBlockHalf.LOWER),
                Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        world.setBlockState(grass.up(), Blocks.TALL_GRASS.getDefaultState().with(TallPlantBlock.HALF, DoubleBlockHalf.UPPER),
                Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        var index = new LiveResourceIndex(); index.configure(world, Set.of(anchor));
        scan(context, index);
        context.assertTrue(index.observedCounts(anchor).get(LiveResourceIndex.Kind.MINERAL) == 2,
                "The surface mineral index included buried ground or missed exposed candidates");
        context.assertTrue(index.observedCounts(anchor).get(LiveResourceIndex.Kind.SEED_GRASS) == 1,
                "A tall plant must have one indexed harvest target, not separate upper/lower loot");
        context.assertTrue(LiveAutonomousDevelopment.findQuarry(world, anchor, Set.of(), 0, 0, p -> true, p -> true).isEmpty(),
                "Autonomous discovery performed an unbudgeted full scan without its index scope");
        try (var ignored = index.activate()) {
            context.assertTrue(LiveAutonomousDevelopment.findQuarry(world, anchor, Set.of(coal), 0, 0, p -> true, p -> true)
                    .orElseThrow().equals(stone), "A protected candidate hid the remaining usable deposit");
            world.setBlockState(stone, Blocks.AIR.getDefaultState());
            context.assertTrue(LiveAutonomousDevelopment.findQuarry(world, anchor, Set.of(coal), 0, 0, p -> true, p -> true).isEmpty(),
                    "A stale index record proposed a removed deposit");
        }
        context.assertTrue(world.getBlockState(coal).isOf(Blocks.COAL_ORE) && world.getBlockState(underground).isOf(Blocks.STONE),
                "Read-only planning removed mineral blocks");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void quarryProbesAreBoundedAndBlockedFacesRemainUntouched(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        int[][] offsets = {{12, 0}, {8, 8}, {0, 12}, {-8, 8}, {-12, 0}, {-8, -8}, {0, -12}, {8, -8}};
        for (int[] offset : offsets) world.setBlockState(anchor.add(offset[0], 0, offset[1]), Blocks.STONE.getDefaultState());
        var index = new LiveResourceIndex(); index.configure(world, Set.of(anchor)); scan(context, index);
        var probes = new AtomicInteger();
        try (var ignored = index.activate()) {
            context.assertTrue(LiveAutonomousDevelopment.findQuarry(world, anchor, Set.of(), 0, 0, p -> true,
                    p -> { probes.incrementAndGet(); return false; }).isEmpty(), "Rejected routes still selected a quarry");
            context.assertTrue(probes.get() == LiveAutonomousDevelopment.MAX_ROUTE_PROBES,
                    "A quarry proposal bypassed its four-route cap or failed to examine available faces");
            var target = anchor.east(12);
            world.setBlockState(target.up(), Blocks.OAK_PLANKS.getDefaultState());
            context.assertTrue(LiveAutonomousDevelopment.findQuarry(world, anchor, Set.of(), 0, 0,
                    p -> p.equals(target), p -> true).isEmpty(), "Planner selected support under a real block");
            world.setBlockState(target.up(), Blocks.AIR.getDefaultState());
            world.setBlockState(target.north(), Blocks.WATER.getDefaultState());
            context.assertTrue(LiveAutonomousDevelopment.findQuarry(world, anchor, Set.of(), 0, 0,
                    p -> p.equals(target), p -> true).isEmpty(), "Planner selected a deposit next to fluid");
        }
        for (int[] offset : offsets) context.assertTrue(world.getBlockState(anchor.add(offset[0], 0, offset[1])).isOf(Blocks.STONE),
                "Proposal or rejected route mutated a stone block");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void finishedGranaryDoesNotHideMineralsVisibleFromTheResident(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos mineral = anchor.add(8, 0, 8), observer = anchor.east(4);
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        // These are the exact two cells of a granary corner post, between its barrel and the ore.
        world.setBlockState(anchor.add(1, 0, 1), Blocks.OAK_LOG.getDefaultState());
        world.setBlockState(anchor.add(1, 1, 1), Blocks.OAK_LOG.getDefaultState());
        world.setBlockState(mineral, Blocks.STONE.getDefaultState());
        var index = new LiveResourceIndex(); index.configure(world, Set.of(anchor)); scan(context, index);
        try (var ignored = index.activate()) {
            context.assertTrue(LiveAutonomousDevelopment.findQuarry(world, anchor, Set.of(), 0, 0, p -> true, p -> true).isEmpty(),
                    "The granary corner fixture did not block the barrel's view");
            context.assertTrue(LiveAutonomousDevelopment.findQuarry(world, anchor, observer, Set.of(), 0, 0,
                    p -> true, p -> true).orElseThrow().equals(mineral),
                    "Construction hid a real deposit even from an unobstructed resident vantage point");
        }
        context.assertTrue(world.getBlockState(mineral).isOf(Blocks.STONE)
                        && world.getBlockState(anchor.add(1, 0, 1)).isOf(Blocks.OAK_LOG),
                "Observing around a finished building modified it or the mineral");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void furnaceSitesRespectPlansOccupancyAndRouteCapWithoutFreePlacement(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos expectedFirst = anchor.add(-12, 0, -12);
        var probes = new AtomicInteger();
        context.assertTrue(LiveAutonomousDevelopment.findSmelter(world, anchor, Set.of(), 0, p -> true,
                p -> { probes.incrementAndGet(); return false; }).isEmpty(), "Rejected routes selected a furnace");
        context.assertTrue(probes.get() == LiveAutonomousDevelopment.MAX_ROUTE_PROBES, "Furnace proposal exceeded its route cap");
        context.assertTrue(LiveAutonomousDevelopment.findSmelter(world, anchor, Set.of(), 0, p -> true, p -> true)
                .orElseThrow().equals(expectedFirst), "Stable terrain produced an unstable first furnace site");
        context.assertTrue(LiveAutonomousDevelopment.findSmelter(world, anchor, Set.of(expectedFirst.east()), 0,
                p -> p.equals(expectedFirst), p -> true).isEmpty(), "A furnace violated the plan's clearance column");
        world.setBlockState(expectedFirst, Blocks.FURNACE.getDefaultState());
        context.assertTrue(LiveAutonomousDevelopment.findSmelter(world, anchor, Set.of(), 0,
                p -> p.equals(expectedFirst), p -> true).isEmpty(), "Autonomous planning adopted an existing player furnace");
        world.setBlockState(expectedFirst, Blocks.AIR.getDefaultState());
        world.setBlockState(expectedFirst.north(), Blocks.STONE.getDefaultState());
        world.setBlockState(expectedFirst.south(), Blocks.STONE.getDefaultState());
        context.assertTrue(LiveAutonomousDevelopment.findSmelter(world, anchor, Set.of(), 0,
                p -> p.equals(expectedFirst), p -> true).isEmpty(), "Furnace placement would obstruct a narrow passage");
        context.assertTrue(world.getBlockState(expectedFirst).isAir(), "A proposal created a free furnace");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void depletedQuarryChecksPreserveUnknownChunksAndRespectTierAndQuota(TestContext context) {
        var anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos center = anchor.east(10);
        world.setBlockState(center, Blocks.IRON_ORE.getDefaultState());
        context.assertTrue(!LiveAutonomousDevelopment.quarryHasWork(world, anchor, center, Set.of(), 0, p -> true),
                "Wooden tools treated iron as current usable work");
        context.assertTrue(LiveAutonomousDevelopment.quarryHasWork(world, anchor, center, Set.of(), 1, p -> true),
                "An upgraded pickaxe did not unlock the same real ore");
        context.assertTrue(!LiveAutonomousDevelopment.quarryHasWork(world, anchor, center, Set.of(), 1, p -> false)
                        && !LiveAutonomousDevelopment.quarryHasWork(world, anchor, center, Set.of(center), 1, p -> true),
                "Saturated resources or protected blocks kept authorizing mining");
        world.setBlockState(center, Blocks.AIR.getDefaultState());
        context.assertTrue(!LiveAutonomousDevelopment.quarryHasWork(world, anchor, center, Set.of(), 1, p -> true),
                "An exhausted quarry retained nonexistent mineral work");
        BlockPos far = anchor.add(700_000, 0, 700_000);
        context.assertTrue(!world.isChunkLoaded(far), "Remote fixture is already loaded");
        context.assertTrue(LiveAutonomousDevelopment.quarryHasWork(world, far, far, Set.of(), 1, p -> true),
                "Unavailable terrain was treated as proof of depletion");
        context.assertTrue(LiveAutonomousDevelopment.findSmelter(world, far, Set.of(), 0, p -> true, p -> true).isEmpty()
                        && !world.isChunkLoaded(far), "Engineering proposals loaded a remote chunk");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 22100)
    public void residentsChooseTheirQuarryBuildAFurnaceAndSmeltWithPaidReloadedCargo(TestContext context) throws IOException {
        BlockPos anchor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        var barrel = (BarrelBlockEntity) world.getBlockEntity(anchor);
        barrel.setStack(0, new ItemStack(Items.OAK_LOG, 40));
        barrel.setStack(1, new ItemStack(Items.BREAD, 64));
        world.setBlockState(anchor.add(0, -1, 8), Blocks.WATER.getDefaultState());
        Set<BlockPos> deposits = new HashSet<>();
        for (int x = -12; x <= -8; x++) for (int z = 6; z <= 10; z++) {
            BlockPos position = anchor.add(x, 0, z); deposits.add(position);
            world.setBlockState(position, Blocks.STONE.getDefaultState());
        }
        BlockPos coal = anchor.add(-8, 0, 7), iron = anchor.add(-8, 0, 8);
        world.setBlockState(coal, Blocks.COAL_ORE.getDefaultState());
        world.setBlockState(iron, Blocks.IRON_ORE.getDefaultState());
        Path journal = freshJournal(context, "automatic-paid-industry");
        LiveSettlement[] colony = {LiveSettlement.establish(world, anchor, 1, journal)};
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        colony[0].setPerformanceRuntime(runtime);
        context.assertTrue(colony[0].autonomousDevelopment() && colony[0].snapshot().get("quarryCenter").isJsonNull()
                        && colony[0].snapshot().get("smelter").isJsonNull(), "Founding pre-created engineering sites or omitted its autonomous mode");
        colony[0].setPaused(true);
        colony[0].configureAutonomousDevelopment(false);
        colony[0].configureAutonomousDevelopment(true);
        assertConserved(context, anchor, colony[0].snapshot());
        colony[0].setPaused(false);
        boolean[] mineReload = {false}, furnaceReload = {false}, smeltReload = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                assertConserved(context, anchor, state);
                context.assertTrue(runtime.budget().used().get(TickBudget.Kind.SCAN_CELL) <= 1024
                                && runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) <= 4,
                        "Automatic engineering escaped the colony's low-performance budget");
                JsonObject worker = state.getAsJsonArray("residents").get(0).getAsJsonObject();
                if (!mineReload[0] && count(worker, "cargo", "cobblestone") > 0) {
                    colony[0] = reopen(context, colony[0], journal, runtime);
                    mineReload[0] = true; return;
                }
                if (!furnaceReload[0] && count(worker, "cargo", "furnace") == 1) {
                    context.assertTrue(count(state, "crafted", "furnace") == 1 && count(state, "consumed", "cobblestone") >= 8,
                            "The carried furnace was not crafted from paid stone");
                    colony[0] = reopen(context, colony[0], journal, runtime);
                    furnaceReload[0] = true; return;
                }
                if (!smeltReload[0] && worker.get("task").getAsString().equals("CRAFT")
                        && !worker.get("recipe").isJsonNull() && worker.get("recipe").getAsString().startsWith("genesis:smelt_iron_")
                        && worker.get("work").getAsInt() >= 20) {
                    context.assertTrue(count(worker, "cargo", "raw_iron") > 0 && count(worker, "cargo", "coal") == 1,
                            "Smelting started without real mined ore and fuel");
                    colony[0] = reopen(context, colony[0], journal, runtime);
                    smeltReload[0] = true; return;
                }
                if (count(state, "crafted", "iron_ingot") == 0 || inventoryCount(context, anchor, "minecraft:iron_ingot") == 0) return;
                context.assertTrue(mineReload[0] && furnaceReload[0] && smeltReload[0], "The paid chain bypassed one of the cargo reload checks");
                context.assertTrue(count(state, "crafted", "wooden_pickaxe") == 1 && count(state, "crafted", "stone_pickaxe") == 1
                                && count(state, "produced", "cobblestone") >= 11 && count(state, "produced", "coal") == 1
                                && count(state, "produced", "raw_iron") >= 1,
                        "The autonomous chain skipped real tools, mining or a required tier upgrade");
                context.assertTrue(count(state, "consumed", "furnace") == 1 && count(state, "consumed", "coal") == 1
                                && count(state, "crafted", "iron_ingot") == count(state, "consumed", "raw_iron"),
                        "A furnace or ingot batch bypassed its physical resource cost");
                BlockPos station = position(state.getAsJsonObject("smelter"));
                context.assertTrue(world.getBlockState(station).isOf(Blocks.FURNACE) && world.getBlockState(coal).isAir()
                                && world.getBlockState(iron).isAir(), "Ledger production is detached from real world changes");
                var area = new Box(anchor).expand(24);
                context.assertTrue(world.getEntitiesByClass(ItemEntity.class, area, e -> true).isEmpty()
                                && world.getEntitiesByClass(ExperienceOrbEntity.class, area, e -> true).isEmpty(),
                        "Journaled mining or smelting emitted duplicate item or XP entities");
                context.assertTrue(worker.get("health").getAsDouble() > 90 && !state.get("paused").getAsBoolean(),
                        "The paid chain survived only by stopping or neglecting the resident");
                colony[0] = reopen(context, colony[0], journal, runtime);
                colony[0].close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(22000, () -> {
            if (done[0]) return;
            String reason = "Autonomous chain stalled at tick 22000; mineReload=" + mineReload[0]
                    + ", furnaceReload=" + furnaceReload[0] + ", smeltReload=" + smeltReload[0];
            context.assertTrue(false, reason + "; " + saveFailureSnapshot(colony[0], journal, reason));
        });
    }

    /** Vanilla puts failures into a book with a 1,024-character page limit; keep full data in a file. */
    private static String saveFailureSnapshot(LiveSettlement colony, Path journal, String reason) {
        String filename = "autonomous-failure-" + UUID.randomUUID() + ".json";
        Path output = journal.resolveSibling(filename);
        var report = new JsonObject();
        report.addProperty("failure", reason);
        report.addProperty("journal", journal.toString());
        report.add("state", colony.snapshot());
        try {
            Files.writeString(output, report.toString(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            return "full snapshot: " + filename;
        } catch (IOException failure) {
            // Preserve the underlying failure in the server log without overflowing the test book.
            failure.printStackTrace();
            return "snapshot write failed (" + failure.getClass().getSimpleName() + ")";
        }
    }

    private static void scan(TestContext context, LiveResourceIndex index) {
        var budget = PerformanceConfig.low().createBudget();
        for (int tick = 0; tick < 60; tick++) {
            budget.reset();
            context.assertTrue(index.advance(budget) == 1024 && budget.used().get(TickBudget.Kind.SCAN_CELL) == 1024,
                    "Mineral indexing bypassed the existing finite scan budget");
        }
        context.assertTrue(index.firstPassComplete(), "Budgeted index did not finish its discovery pass");
    }

    private static LiveSettlement reopen(TestContext context, LiveSettlement colony, Path journal,
                                          PerformanceRuntime runtime) throws IOException {
        colony.close();
        JsonObject expected = WorldTransactionStore.open(journal).state(); expected.addProperty("paused", true);
        LiveSettlement restored = LiveSettlement.open(context.getWorld().getServer(), journal);
        context.assertTrue(restored.snapshot().equals(expected) && restored.autonomousDevelopment()
                        && WorldTransactionStore.open(journal).pending().isEmpty(),
                "Disk reload changed automatic planning, work, cargo or committed resources");
        restored.setPerformanceRuntime(runtime); restored.setPaused(false);
        return restored;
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
                var worker = element.getAsJsonObject(); actual += amount(worker, "cargo", item);
                if (worker.getAsJsonObject("tools").has(item)) actual++;
            }
            context.assertTrue(actual == expected, "Automatic industry resource mismatch for " + item + ": " + actual + " != " + expected);
        }
    }

    private static int inventoryCount(TestContext context, BlockPos anchor, String item) {
        var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(anchor);
        int result = 0;
        for (int slot = 0; slot < barrel.size(); slot++) {
            var stack = barrel.getStack(slot);
            if (Registries.ITEM.getId(stack.getItem()).toString().equals(item)) result += stack.getCount();
        }
        return result;
    }

    private static int count(JsonObject state, String category, String item) { return amount(state, category, "minecraft:" + item); }
    private static int amount(JsonObject state, String category, String item) {
        return state.getAsJsonObject(category).has(item) ? state.getAsJsonObject(category).get(item).getAsInt() : 0;
    }
    private static BlockPos position(JsonObject value) {
        return new BlockPos(value.get("x").getAsInt(), value.get("y").getAsInt(), value.get("z").getAsInt());
    }
    private static Path freshJournal(TestContext context, String name) throws IOException {
        Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        return directory.resolve(name + "-" + UUID.randomUUID() + ".json");
    }
}
