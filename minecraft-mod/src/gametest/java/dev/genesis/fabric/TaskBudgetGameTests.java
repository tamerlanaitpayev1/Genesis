package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;

/** An unworkable higher-priority job must not spend every route probe before wood gathering. */
public final class TaskBudgetGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 2500)
    public void tenResidentsBootstrapWithoutToolsUnderLowPathBudget(TestContext context) throws IOException {
        bootstrap(context, PerformanceConfig.low());
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 2500)
    public void tenResidentsBootstrapWithoutToolsUnderBalancedPathBudget(TestContext context) throws IOException {
        bootstrap(context, PerformanceConfig.balanced());
    }

    private static void bootstrap(TestContext context, PerformanceConfig config) throws IOException {
        BlockPos source = SettlementFixture.prepare(context);
        var world = context.getWorld();
        world.setTimeOfDay(6000);
        world.setBlockState(source, Blocks.BARREL.getDefaultState());
        var inventory = (BarrelBlockEntity) world.getBlockEntity(source);
        inventory.setStack(0, new ItemStack(Items.WHEAT_SEEDS, 64));
        inventory.setStack(1, new ItemStack(Items.SWEET_BERRIES, 64));
        world.setBlockState(source.add(0, -1, 8), Blocks.WATER.getDefaultState());
        for (int x : new int[]{8, 14, 20, 26, 32, 38}) {
            SettlementFixture.oak(context, x, 8);
            SettlementFixture.oak(context, x, 14);
        }
        var directory = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        var colony = LiveSettlement.create(world, source, 10,
                directory.resolve("task-budget-" + java.util.UUID.randomUUID() + ".json"));
        var runtime = new PerformanceRuntime(config);
        colony.setPerformanceRuntime(runtime);
        colony.develop();
        context.assertTrue(colony.snapshot().getAsJsonArray("farmPlots").size() >= 8,
                "Fixture needs enough untilled plots to exhaust both path profiles before the fix");
        colony.setPaused(false);
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony.tick();
                context.assertTrue(runtime.budget().used().get(TickBudget.Kind.PATH_PROBE)
                                <= config.pathProbesPerTick(),
                        "Task selection exceeded the configured path budget");
                JsonObject state = colony.snapshot();
                assertConserved(context, inventory, state);
                if (count(state, "produced", "minecraft:oak_log") < 4
                        || count(state, "crafted", "minecraft:oak_planks") < 4
                        || state.getAsJsonArray("developmentBuilt").isEmpty()) return;
                context.assertTrue(state.getAsJsonArray("residents").size() == 10, "Task scheduling changed population");
                for (var resident : state.getAsJsonArray("residents")) {
                    context.assertTrue(resident.getAsJsonObject().get("health").getAsDouble() > 90,
                            "Bootstrap left a resident unhealthy");
                }
                colony.close(); done[0] = true; context.complete();
            } catch (IOException error) { throw new RuntimeException(error); }
        });
        context.runAtTick(2400, () -> context.assertTrue(done[0],
                "Missing tools or materials starved reachable timber work: " + colony.status()));
    }

    private static int count(JsonObject state, String field, String item) {
        var values = state.getAsJsonObject(field);
        return values.has(item) ? values.get(item).getAsInt() : 0;
    }

    private static void assertConserved(TestContext context, BarrelBlockEntity inventory, JsonObject state) {
        var actual = new HashMap<String, Integer>();
        for (int slot = 0; slot < inventory.size(); slot++) {
            ItemStack stack = inventory.getStack(slot);
            if (!stack.isEmpty()) actual.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        for (var element : state.getAsJsonArray("residents")) {
            var resident = element.getAsJsonObject();
            resident.getAsJsonObject("cargo").entrySet().forEach(entry -> actual.merge(entry.getKey(), entry.getValue().getAsInt(), Integer::sum));
            resident.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        var items = new HashSet<>(actual.keySet());
        for (String field : new String[]{"initialItems", "produced", "crafted", "consumed", "imported", "exported"}) {
            items.addAll(state.getAsJsonObject(field).keySet());
        }
        for (String item : items) {
            int expected = count(state, "initialItems", item) + count(state, "produced", item)
                    + count(state, "crafted", item) + count(state, "imported", item)
                    - count(state, "consumed", item) - count(state, "exported", item);
            context.assertTrue(expected == actual.getOrDefault(item, 0), "Bootstrap resource imbalance for " + item);
        }
    }
}
