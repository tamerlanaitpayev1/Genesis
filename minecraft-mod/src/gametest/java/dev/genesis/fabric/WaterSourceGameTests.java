package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveEcology;
import dev.genesis.fabric.live.LiveResourceIndex;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.state.property.Properties;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Actual controller choices and work completion; no reach changes or synthetic drinking actions. */
public final class WaterSourceGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 900)
    public void residentWalksToWaterloggedBottomSlabAndDrinks(TestContext context) throws IOException {
        drink(context, wetSlab(), false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 900)
    public void residentWalksToSeagrassWaterAndDrinks(TestContext context) throws IOException {
        drink(context, Blocks.SEAGRASS.getDefaultState(), false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 900)
    public void ordinaryWaterStillWorksWithoutConsumptionOfTheWorldSource(TestContext context) throws IOException {
        drink(context, Blocks.WATER.getDefaultState(), false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 900)
    public void removingWaterBeforeCompletionDoesNotRelieveThirstOrReportDrinking(TestContext context) throws IOException {
        drink(context, wetSlab(), true);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 400)
    public void drySlabDoesNotSupplyWater(TestContext context) throws IOException {
        reject(context, Blocks.OAK_SLAB.getDefaultState(), false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 400)
    public void lavaDoesNotSupplyDrinkingWater(TestContext context) throws IOException {
        reject(context, Blocks.LAVA.getDefaultState(), false);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 400)
    public void enclosedWaterloggedSourceCannotBeDrunkThroughStone(TestContext context) throws IOException {
        reject(context, wetSlab(), true);
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void waterloggedLeavesRemainIndexedAsBothLeavesAndWater(TestContext context) {
        BlockPos anchor = SettlementFixture.prepare(context);
        BlockPos source = anchor.add(3, -1, 0);
        var world = context.getWorld();
        BlockState leaf = Blocks.OAK_LEAVES.getDefaultState().with(Properties.WATERLOGGED, true);
        world.setBlockState(source, leaf);
        var index = new LiveResourceIndex();
        index.configure(world, Set.of(anchor));
        scan(index);
        context.assertTrue(index.observedWater(world, anchor)
                        && index.observedCounts(anchor).get(LiveResourceIndex.Kind.OAK_LEAVES) == 1,
                "Water observation hid the existing leaf resource");
        world.setBlockState(source, leaf.with(Properties.WATERLOGGED, false));
        context.assertTrue(!index.observedWater(world, anchor), "A stale wet-leaf observation supplied water");
        scan(index);
        context.assertTrue(index.observedCounts(anchor).get(LiveResourceIndex.Kind.WATER) == 0
                        && index.observedCounts(anchor).get(LiveResourceIndex.Kind.OAK_LEAVES) == 1,
                "Drying a leaf removed its other resource kind or retained water");
        world.setBlockState(source, Blocks.DIRT.getDefaultState());
        scan(index);
        context.assertTrue(index.observedCounts(anchor).get(LiveResourceIndex.Kind.OAK_LEAVES) == 0,
                "Removed leaf remained indexed");
        BlockPos remote = new BlockPos(29_000_000, 80, 29_000_000);
        context.assertTrue(!world.isChunkLoaded(remote) && !LiveEcology.hasWater(world, remote)
                        && !world.isChunkLoaded(remote), "Water observation loaded a remote chunk");
        context.complete();
    }

    private static void drink(TestContext context, BlockState sourceState, boolean removeBeforeCompletion) throws IOException {
        Fixture fixture = fixture(context, sourceState, false);
        var colony = fixture.colony;
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                JsonObject before = worker(colony);
                boolean completing = before.get("task").getAsString().equals("DRINK")
                        && before.get("work").getAsInt() == 11;
                double priorThirst = before.get("thirst").getAsDouble();
                if (completing && removeBeforeCompletion) {
                    context.getWorld().setBlockState(fixture.source, Blocks.OAK_SLAB.getDefaultState());
                    context.assertTrue(!LiveEcology.hasWater(context.getWorld(), fixture.source),
                            "Disappearance fixture retained native water");
                }
                colony.tick();
                if (!completing) return;
                JsonObject after = worker(colony);
                double thirst = after.get("thirst").getAsDouble();
                if (removeBeforeCompletion) {
                    context.assertTrue(thirst >= priorThirst
                                    && after.get("lastDecision").getAsString().equals("Water source changed; did not drink"),
                            "Missing water relieved thirst or produced a false successful drink: " + after);
                } else {
                    context.assertTrue(thirst < priorThirst - 54
                                    && after.get("lastDecision").getAsString().equals("Drank from accessible world water"),
                            "Actual reachable native water did not relieve thirst: " + after);
                    context.assertTrue(context.getWorld().getBlockState(fixture.source).equals(sourceState),
                            "Drinking consumed or replaced the native source");
                }
                context.assertTrue(after.get("task").getAsString().equals("IDLE"), "Drinking task remained active");
                colony.close();
                try (var restored = LiveSettlement.open(context.getWorld().getServer(), fixture.journal)) {
                    JsonObject reopened = worker(restored);
                    context.assertTrue(Math.abs(reopened.get("thirst").getAsDouble() - thirst) < 1.0e-9
                                    && reopened.get("lastDecision").equals(after.get("lastDecision")),
                            "Reopening changed the completed drink result");
                }
                done[0] = true;
                context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(850, () -> context.assertTrue(done[0],
                "Controller never completed the real drinking approach: " + colony.status()));
    }

    private static void reject(TestContext context, BlockState sourceState, boolean enclosed) throws IOException {
        Fixture fixture = fixture(context, sourceState, enclosed);
        var colony = fixture.colony;
        context.assertTrue(LiveEcology.hasWater(context.getWorld(), fixture.source) == enclosed,
                "Negative fixture has the wrong native fluid");
        double initialThirst = worker(colony).get("thirst").getAsDouble();
        int[] ticks = {0};
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                JsonObject resident = worker(colony);
                context.assertTrue(resident.get("thirst").getAsDouble() >= initialThirst
                                && !resident.get("task").getAsString().equals("DRINK")
                                && !resident.get("lastDecision").getAsString().equals("Drank from accessible world water"),
                        "Dry/lava/enclosed source supplied a drinking action: " + resident);
                if (++ticks[0] < 200) return;
                colony.close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
    }

    private static Fixture fixture(TestContext context, BlockState sourceState, boolean enclosed) throws IOException {
        BlockPos anchor = SettlementFixture.prepare(context);
        BlockPos source = anchor.add(6, -1, 0);
        var world = context.getWorld();
        world.setBlockState(anchor, Blocks.BARREL.getDefaultState());
        world.setBlockState(source.down(), Blocks.DIRT.getDefaultState());
        if (enclosed) {
            for (BlockPos cell : BlockPos.iterate(source.add(-1, 0, -1), source.add(1, 3, 1)))
                world.setBlockState(cell, Blocks.STONE.getDefaultState());
        }
        world.setBlockState(source, sourceState);
        Path directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        Path journal = directory.resolve("water-source-" + UUID.randomUUID() + ".json");
        LiveSettlement.create(world, anchor, 1, journal).close();
        // Only initial thirst is controlled. Target choice, navigation and twelve work ticks are production behavior.
        WorldTransactionStore store = WorldTransactionStore.open(journal);
        JsonObject state = store.state();
        state.getAsJsonArray("residents").get(0).getAsJsonObject().addProperty("thirst", 80);
        store.updateState(state);
        var colony = LiveSettlement.open(world.getServer(), journal);
        colony.setPaused(false);
        return new Fixture(colony, source, journal);
    }

    private static JsonObject worker(LiveSettlement colony) {
        return colony.snapshot().getAsJsonArray("residents").get(0).getAsJsonObject();
    }

    private static BlockState wetSlab() {
        return Blocks.OAK_SLAB.getDefaultState().with(Properties.WATERLOGGED, true);
    }

    private static void scan(LiveResourceIndex index) {
        index.advance(new TickBudget(Map.of(TickBudget.Kind.SCAN_CELL, 60_025,
                TickBudget.Kind.PATH_PROBE, 1, TickBudget.Kind.MACHINE_OPERATION, 1, TickBudget.Kind.STRUCTURE_NODE, 1)));
    }

    private record Fixture(LiveSettlement colony, BlockPos source, Path journal) { }
}
