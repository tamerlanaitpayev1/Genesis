package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import java.util.*;

public final class FactoryStatisticsGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void grossItemFluidAndEnergyStatisticsCommitWithResourcesAndDoNotReplay(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = context.getAbsolutePos(new BlockPos(16, 2, 16));
        var path = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/statistics-tests/" + UUID.randomUUID() + ".json");
        world.setBlockState(pos, FactoryContent.block("chemical_plant").getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST));
        var entity = (FactoryNodeEntity) world.getBlockEntity(pos); var initial = entity.snapshot();
        initial.items.set(0, new ItemStack(Items.IRON_INGOT, 3)); initial.fluids.put("genesis:crude_oil", 500); initial.energy = 1000; entity.restore(initial);
        try {
            JsonObject saved;
            try (var session = FactorySession.open(world, path)) {
                var batch = session.new Batch(runtime(0)); var node = batch.node(pos);
                node.items.set(0, ItemStack.EMPTY); node.items.set(9, new ItemStack(Registries.ITEM.get(Identifier.of("genesis:iron_plate")), 2));
                node.fluids.put("genesis:crude_oil", 400); node.fluids.put("genesis:petroleum", 100); node.energy -= 40;
                FactoryStatistics.record(batch, "item", Map.of("genesis:iron_plate", 2), Map.of("minecraft:iron_ingot", 3));
                FactoryStatistics.record(batch, "fluid", Map.of("genesis:petroleum", 100), Map.of("genesis:crude_oil", 100));
                FactoryStatistics.energy(batch, 0, 40); FactoryStatistics.event(batch, "genesis:craft", 1);
                context.assertTrue(!session.snapshot().has("production") && entity.snapshot().sameAs(initial), "Statistics or physical resources changed before WAL commit");
                batch.commit(); saved = session.snapshot(); FactoryStatistics.validate(saved.getAsJsonObject("production"));
                var production = saved.getAsJsonObject("production");
                context.assertTrue(FactoryStatistics.total(production, "item", true) == 2 && FactoryStatistics.total(production, "item", false) == 3
                                && FactoryStatistics.total(production, "fluid", true) == 100 && FactoryStatistics.total(production, "fluid", false) == 100
                                && FactoryStatistics.total(production, "energy", false) == 40 && FactoryStatistics.total(production, "event", true) == 1,
                        "Committed gross statistics differ from the actual material transformation");
                context.assertTrue(entity.getStack(0).isEmpty() && entity.getStack(9).getCount() == 2 && entity.snapshot().energy == 960, "Statistics committed without its resource change");
            }
            try (var reopened = FactorySession.open(world, path)) { reopened.recover(); context.assertTrue(saved.equals(reopened.snapshot()), "Recovery duplicated production statistics"); }
            context.complete();
        } finally { entity.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); }
    }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void boundedHistoryAndIdentifierOverflowKeepExactTypedTotals(TestContext context) {
        var global = new JsonObject(); global.addProperty("version", 1); var first = new TreeMap<String, Integer>();
        for (int i = 0; i < 64; i++) first.put("test:first_" + i, 1);
        FactoryStatistics.recordAt(global, 0, "item", first, Map.of());
        var firstFrame = global.getAsJsonObject("production").getAsJsonArray("history").get(0).getAsJsonObject();
        context.assertTrue(firstFrame.getAsJsonObject("totals").size() == 32 && firstFrame.getAsJsonObject("overflow").getAsJsonObject("item").get("produced").getAsLong() == 32,
                "Minute history exceeded its ID limit or silently dropped its overflow");
        for (int minute = 1; minute <= 40; minute++) {
            var made = new TreeMap<String, Integer>(); for (int i = 0; i < 16; i++) made.put("test:minute_" + minute + "_" + i, 1);
            FactoryStatistics.recordAt(global, minute * 1200L, "item", made, Map.of());
        }
        var data = global.getAsJsonObject("production"); FactoryStatistics.validate(data);
        context.assertTrue(data.getAsJsonObject("totals").size() == 512 && data.getAsJsonArray("history").size() == 32
                        && FactoryStatistics.total(data, "item", true) == 704
                        && data.getAsJsonObject("overflow").getAsJsonObject("item").get("produced").getAsLong() == 192,
                "Bounded production totals lost item units when identifiers/history filled");
        FactoryStatistics.recordAt(global, 0, "fluid", Map.of("genesis:water", 70), Map.of()); FactoryStatistics.validate(global.getAsJsonObject("production"));
        context.assertTrue(FactoryStatistics.total(data, "fluid", true) == 70 && data.getAsJsonArray("history").size() == 32,
                "Clock rollback created duplicate history or mixed item and fluid overflow");
        context.complete();
    }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void invalidOrOverflowingStatisticsDoNotPartiallyMutateAnExistingBatch(TestContext context) {
        var global = new JsonObject(); global.addProperty("version", 1);
        FactoryStatistics.recordAt(global, 0, "item", Map.of("test:count", Long.MAX_VALUE), Map.of()); var before = global.deepCopy();
        boolean rejected = false; try { FactoryStatistics.recordAt(global, 0, "item", Map.of("test:count", 1), Map.of()); } catch (ArithmeticException expected) { rejected = true; }
        context.assertTrue(rejected && before.equals(global), "Overflow partially changed production counters/history");
        var bad = global.getAsJsonObject("production").deepCopy(); bad.getAsJsonArray("history").get(0).getAsJsonObject().addProperty("tick", "0");
        rejected = false; try { FactoryStatistics.validate(bad); } catch (IllegalArgumentException expected) { rejected = true; }
        context.assertTrue(rejected, "Production schema accepted coerced history time");
        rejected = false; try { FactoryStatistics.recordAt(global, 0, "fluid", Map.of("genesis:water", 0.5), Map.of()); } catch (IllegalArgumentException expected) { rejected = true; }
        context.assertTrue(rejected && before.equals(global), "Fractional fluid statistic was rounded or mutated state"); context.complete();
    }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void pollutionAttractionCommitsOneBoundedVanillaRouteWithoutSpawningOrTeleport(TestContext context) throws Exception {
        var world = context.getWorld(); var anchor = context.getAbsolutePos(new BlockPos(32, 2, 32)); var tile = FactoryEnvironment.tile(anchor);
        BlockPos center = new BlockPos(tile.x() * 16 + 8, 181, tile.z() * 16 + 8);
        var floor = new LinkedHashMap<BlockPos, net.minecraft.block.BlockState>();
        for (int x = -10; x <= 10; x++) for (int z = -3; z <= 3; z++) { var cell = center.add(x, -1, z); floor.put(cell, world.getBlockState(cell)); world.setBlockState(cell, Blocks.STONE.getDefaultState()); }
        var zombie = new ZombieEntity(EntityType.ZOMBIE, world); zombie.setPosition(Vec3d.ofBottomCenter(center.east(6))); zombie.setAiDisabled(true); zombie.setOnGround(true); world.spawnEntity(zombie);
        Vec3d before = zombie.getPos();
        try (var session = FactorySession.open(world, world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/statistics-tests/attract-" + UUID.randomUUID() + ".json"))) {
            var batch = session.new Batch(runtime(0)); FactoryEnvironment.emit(batch, center, 500);
            context.assertTrue(FactoryDefense.attract(batch, tile) && zombie.getNavigation().isIdle(), "Attraction changed navigation before commit or never found a loaded hostile");
            context.assertTrue(batch.runtime.budget().used().get(TickBudget.Kind.PATH_PROBE) == 1, "Attraction exceeded its one shared path probe"); batch.commit();
            context.assertTrue(zombie.getPos().equals(before) && zombie.getNavigation().getCurrentPath() != null
                            && zombie.getNavigation().getCurrentPath().reachesTarget(), "Committed pollution attraction teleported a mob or failed to enqueue its real route");
            var full = session.new Batch(runtime(1)); for (int i = 0; i < 16; i++) full.afterCommit(() -> { }); var original = full.global.deepCopy();
            context.assertTrue(!FactoryDefense.attract(full, tile) && original.equals(full.global), "Attraction bypassed the bounded after-commit effect queue"); context.complete();
        } finally { zombie.discard(); floor.forEach(world::setBlockState); }
    }
    private static PerformanceRuntime runtime(long tick) { var runtime = new PerformanceRuntime(PerformanceConfig.low()); runtime.beginTick(tick); return runtime; }
}
