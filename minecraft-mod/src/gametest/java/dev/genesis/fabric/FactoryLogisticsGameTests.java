package dev.genesis.fabric;

import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryLogistics;
import dev.genesis.fabric.factory.FactoryNodeBlock;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import dev.genesis.fabric.factory.FactoryNodeState;
import dev.genesis.fabric.factory.FactorySession;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.nio.file.Path;
import java.util.UUID;
import java.util.function.Consumer;

/** Exact buffered items, energy preflight and persisted cargo are checked against actual block entities. */
public final class FactoryLogisticsGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void beltsKeepComponentsRespectEightItemSlotsAndDoNotRelayNewCargoInTheSameBatch(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos first = SettlementFixture.prepare(context), second = first.east(), fast = first.south(4), receiver = fast.east();
        try {
            node(world, first, "transport_belt", Direction.EAST);
            node(world, second, "express_belt", Direction.EAST);
            var output = barrel(world, second.east());
            ItemStack named = new ItemStack(Items.COPPER_INGOT, 8);
            named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("paid cargo"));
            named.set(DataComponentTypes.MAX_STACK_SIZE, 99);
            edit(world, first, state -> state.items.set(0, named.copy()));
            try (var session = FactorySession.open(world, path(context, "belts"))) {
                session.track(first); session.track(second);
                cycle(session);
                context.assertTrue(count(state(world, first), Items.COPPER_INGOT) == 7
                                && count(state(world, second), Items.COPPER_INGOT) == 1 && count(output, Items.COPPER_INGOT) == 0,
                        "Freshly received cargo crossed two belts in the same transaction");
                for (int cell = 0; cell < 4; cell++) cycle(session);
                context.assertTrue(count(output, Items.COPPER_INGOT) == 1
                                && count(state(world, first), Items.COPPER_INGOT) + count(state(world, second), Items.COPPER_INGOT)
                                + count(output, Items.COPPER_INGOT) == 8,
                        "Buffered belt transfer changed the exact item balance");
                context.assertTrue(ItemStack.areItemsAndComponentsEqual(named, output.getStack(0)), "Belt lost custom item components");
            }

            node(world, fast, "express_belt", Direction.EAST);
            node(world, receiver, "fast_belt", Direction.EAST);
            edit(world, fast, state -> state.items.set(0, named.copy()));
            edit(world, receiver, state -> {
                for (int slot = 0; slot < 8; slot++) state.items.set(slot, new ItemStack(Items.COBBLESTONE, 8));
                state.items.set(6, named.copyWithCount(7));
            });
            try (var session = FactorySession.open(world, path(context, "belt-capacity"))) {
                session.track(fast);
                cycle(session);
                context.assertTrue(state(world, receiver).items.get(6).getCount() == 8
                                && state(world, fast).items.get(0).getCount() == 7,
                        "Custom MAX_STACK_SIZE overrode the belt's eight-item slot limit");
                cycle(session);
                context.assertTrue(state(world, fast).items.get(0).getCount() == 7, "A blocked belt consumed source items");
            }
            context.complete();
        } finally { remove(world, first, second, fast, receiver); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void splitterChangesItsTurnOnlyOnSuccessAndUndergroundCargoWaitsAtItsExit(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos split = SettlementFixture.prepare(context), entrance = split.south(5), exit = entrance.east(4);
        try {
            node(world, split, "splitter", Direction.EAST);
            var left = barrel(world, split.north()); var right = barrel(world, split.south());
            fill(left, Items.DIRT); fill(right, Items.DIRT);
            edit(world, split, state -> state.items.set(0, new ItemStack(Items.IRON_INGOT, 2)));
            try (var session = FactorySession.open(world, path(context, "splitter"))) {
                session.track(split); cycle(session);
                context.assertTrue(state(world, split).turn == 0 && count(state(world, split), Items.IRON_INGOT) == 2,
                        "Backpressure advanced the splitter or consumed cargo");
                left.setStack(0, ItemStack.EMPTY); cycle(session);
                context.assertTrue(count(left, Items.IRON_INGOT) == 1 && state(world, split).turn == 1,
                        "First successful splitter output was not the preferred left side");
                right.setStack(0, ItemStack.EMPTY); cycle(session);
                context.assertTrue(count(right, Items.IRON_INGOT) == 1 && state(world, split).turn == 0,
                        "Second successful splitter output did not alternate right");
            }
            node(world, entrance, "underground_belt", Direction.EAST);
            node(world, exit, "underground_belt", Direction.NORTH);
            world.setBlockState(entrance.east(), Blocks.STONE.getDefaultState());
            var output = barrel(world, exit.east());
            edit(world, entrance, state -> state.items.set(0, new ItemStack(Items.GOLD_INGOT, 2)));
            try (var session = FactorySession.open(world, path(context, "underground"))) {
                session.track(entrance); session.track(exit); cycle(session);
                context.assertTrue(count(state(world, entrance), Items.GOLD_INGOT) == 2, "Misaligned underground output received cargo");
                world.setBlockState(exit, world.getBlockState(exit).with(FactoryNodeBlock.FACING, Direction.EAST));
                cycle(session);
                context.assertTrue(count(state(world, entrance), Items.GOLD_INGOT) == 1
                                && count(state(world, exit), Items.GOLD_INGOT) == 1 && count(output, Items.GOLD_INGOT) == 0,
                        "Underground transfer failed or relayed across its exit in the same batch");
                for (int cell = 0; cell < 4; cell++) cycle(session);
                context.assertTrue(count(output, Items.GOLD_INGOT) == 1
                                && count(state(world, exit), Items.GOLD_INGOT) == 1,
                        "Underground exit did not release only previously buffered cargo");
            }
            context.complete();
        } finally { remove(world, split, entrance, exit); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void filteredInserterPaysOnlyForItemsThatActuallyFitAndPreservesTheirComponents(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos inserter = SettlementFixture.prepare(context), generator = inserter.north();
        try {
            node(world, inserter, "filter_inserter", Direction.EAST);
            node(world, generator, "factory_generator", Direction.EAST);
            edit(world, generator, state -> state.energy = 100);
            var input = barrel(world, inserter.west()); var output = barrel(world, inserter.east());
            ItemStack named = new ItemStack(Items.COPPER_INGOT, 3);
            named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("filtered copper"));
            input.setStack(0, new ItemStack(Items.IRON_INGOT, 5)); input.setStack(1, named.copy());
            try (var session = FactorySession.open(world, path(context, "filter-inserter"))) {
                session.track(inserter); cycle(session);
                context.assertTrue(state(world, generator).energy == 100 && count(output, Items.COPPER_INGOT) == 0,
                        "An unconfigured filter inserter consumed power or transferred cargo");
                session.configure(inserter, state -> state.filter = "minecraft:copper_ingot");
                fill(output, Items.DIRT); cycle(session);
                context.assertTrue(state(world, generator).energy == 100 && count(input, Items.COPPER_INGOT) == 3,
                        "A full output spent insertion energy or source items");
                output.setStack(0, ItemStack.EMPTY); cycle(session);
                context.assertTrue(state(world,inserter).items.get(0).getCount()==1 && count(output,Items.COPPER_INGOT)==0,
                        "Inserter bypassed its physical hand and movement deadline");
                session.configure(inserter,state->state.readyAt=0); cycle(session);
                context.assertTrue(state(world, generator).energy == 90 && count(input, Items.COPPER_INGOT) == 2
                                && count(input, Items.IRON_INGOT) == 5 && count(output, Items.COPPER_INGOT) == 1,
                        "Inserter did not charge exactly ten energy for the filtered item");
                context.assertTrue(ItemStack.areItemsAndComponentsEqual(named, output.getStack(0)), "Inserter changed exact components");
                edit(world, generator, state -> state.energy = 0); cycle(session);
                context.assertTrue(count(input, Items.COPPER_INGOT) == 2 && count(output, Items.COPPER_INGOT) == 1,
                        "An unpowered inserter transferred cargo");
            }
            context.complete();
        } finally { remove(world, inserter, generator); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void paidRobotCargoAndDeadlineSurviveTwoReopensWithoutEarlyDeliveryOrDuplication(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos port = SettlementFixture.prepare(context), provider = port.west(4), receiver = port.east(4), generator = port.north();
        try {
            node(world, port, "roboport", Direction.EAST); node(world, provider, "provider_chest", Direction.EAST);
            node(world, receiver, "requester_chest", Direction.EAST); node(world, generator, "factory_generator", Direction.EAST);
            edit(world, port, state -> state.items.set(18, new ItemStack(FactoryContent.ITEMS.get("logistic_robot"))));
            edit(world, receiver, state -> state.filter = "minecraft:copper_ingot");
            edit(world, generator, state -> state.energy = 1_000);
            ItemStack named = new ItemStack(Items.COPPER_INGOT, 10);
            named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("reserved flight"));
            edit(world, provider, state -> state.items.set(0, named.copy()));
            Path path = path(context, "robot-flight");
            long deadline;
            try (var session = FactorySession.open(world, path)) {
                track(session, port, provider, receiver, generator); cycle(session);
                deadline = state(world, port).readyAt;
                context.assertTrue(deadline == world.getTime() + 8L * FactoryLogistics.ROBOT_TICKS_PER_BLOCK
                                && state(world, port).job.startsWith("logistics/deliver/")
                                && count(state(world, provider), Items.COPPER_INGOT) == 2
                                && count(state(world, port), Items.COPPER_INGOT) == 8
                                && count(state(world, receiver), Items.COPPER_INGOT) == 0
                                && state(world, generator).energy == 900,
                        "Robot did not reserve exact real cargo and pay one distance-dependent flight");
            }
            for (int reopen = 0; reopen < 2; reopen++) try (var session = FactorySession.open(world, path)) {
                track(session, port, provider, receiver, generator); cycle(session);
                context.assertTrue(state(world, port).readyAt == deadline && count(state(world, port), Items.COPPER_INGOT) == 8
                                && count(state(world, receiver), Items.COPPER_INGOT) == 0 && state(world, generator).energy == 900,
                        "Reload paid again, lost cargo or skipped the travel deadline");
            }
            // Simulate a player moving the remaining two real items into the cargo row mid-flight.
            // The paid reservation remains eight; the extra two must stay in the port.
            edit(world, provider, state -> state.items.set(0, ItemStack.EMPTY));
            edit(world, port, state -> state.items.set(0, named.copy()));
            try (var session = FactorySession.open(world, path)) {
                track(session, port, provider, receiver, generator);
                // Advance only this test flight; changing global world time would affect parallel settlements.
                session.configure(port, state -> state.readyAt = world.getTime()); cycle(session);
                context.assertTrue(count(state(world, port), Items.COPPER_INGOT) == 2
                                && count(state(world, receiver), Items.COPPER_INGOT) == 8
                                && count(state(world, provider), Items.COPPER_INGOT) == 0
                                && state(world, port).job.isEmpty() && state(world, generator).energy == 900,
                        "Flight lost balance, delivered more than its paid reservation or spent energy twice");
                context.assertTrue(state(world, port).items.get(18).isOf(FactoryContent.ITEMS.get("logistic_robot"))
                                && ItemStack.areItemsAndComponentsEqual(named, state(world, receiver).items.get(0)),
                        "Robot operator or delivered item components changed");
            }
            context.complete();
        } finally { remove(world, port, provider, receiver, generator); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void robotWaitsForEnergyAndSpaceAndKeepsCargoWhenItsReceiverIsReplaced(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos port = SettlementFixture.prepare(context), provider = port.west(2), receiver = port.east(2), generator = port.north();
        try {
            node(world, port, "roboport", Direction.EAST); node(world, provider, "provider_chest", Direction.EAST);
            node(world, receiver, "requester_chest", Direction.EAST); node(world, generator, "factory_generator", Direction.EAST);
            edit(world, port, state -> state.items.set(18, new ItemStack(FactoryContent.ITEMS.get("logistic_robot"))));
            edit(world, receiver, state -> state.filter = "minecraft:iron_ingot");
            edit(world, provider, state -> state.items.set(0, new ItemStack(Items.IRON_INGOT, 8)));
            try (var session = FactorySession.open(world, path(context, "robot-wait"))) {
                track(session, port, provider, receiver, generator); cycle(session);
                context.assertTrue(count(state(world, provider), Items.IRON_INGOT) == 8 && count(state(world, port), Items.IRON_INGOT) == 0,
                        "An unpowered robot removed provider cargo");
                edit(world, generator, state -> state.energy = 200);
                edit(world, receiver, state -> { for (int slot = 0; slot < 27; slot++) state.items.set(slot, new ItemStack(Items.DIRT, 64)); });
                cycle(session);
                context.assertTrue(state(world, generator).energy == 200 && count(state(world, provider), Items.IRON_INGOT) == 8,
                        "A full requester consumed flight energy or cargo");
                edit(world, receiver, state -> state.items.set(0, ItemStack.EMPTY));
                // Exhausting an unavailable request rotates through lower priorities before retrying it.
                // Allow that bounded observation pass without advancing the paid flight's deadline.
                for (int attempt = 0; attempt < 4 && count(state(world, port), Items.IRON_INGOT) == 0; attempt++) {
                    cycle(session);
                    if (count(state(world, port), Items.IRON_INGOT) == 0)
                        context.assertTrue(count(state(world, provider), Items.IRON_INGOT) == 8 && state(world, generator).energy == 200,
                                "A pending requester rescan consumed cargo or flight energy");
                }
                context.assertTrue(count(state(world, port), Items.IRON_INGOT) == 8
                                && count(state(world, provider), Items.IRON_INGOT) == 0 && state(world, generator).energy == 100,
                        "Robot did not resume within a bounded requester rescan once its destination had room");
                remove(world, receiver); node(world, receiver, "requester_chest", Direction.EAST);
                edit(world, receiver, state -> state.filter = "minecraft:iron_ingot");
                session.configure(port, state -> state.readyAt = world.getTime()); cycle(session);
                context.assertTrue(count(state(world, port), Items.IRON_INGOT) == 8
                                && count(state(world, receiver), Items.IRON_INGOT) == 0 && state(world, generator).energy == 100,
                        "A replacement requester hijacked a reserved flight or destroyed its cargo");
            }
            context.complete();
        } finally { remove(world, port, provider, receiver, generator); }
    }

    private static void cycle(FactorySession session) throws Exception {
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1); session.cycle(runtime);
    }
    private static void track(FactorySession session, BlockPos... positions) { for (BlockPos pos : positions) session.track(pos); }
    private static void node(ServerWorld world, BlockPos pos, String kind, Direction facing) {
        world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, facing));
    }
    private static FactoryNodeState state(ServerWorld world, BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot(); }
    private static void edit(ServerWorld world, BlockPos pos, Consumer<FactoryNodeState> change) {
        FactoryNodeState snapshot = state(world, pos); change.accept(snapshot); ((FactoryNodeEntity) world.getBlockEntity(pos)).restore(snapshot);
    }
    private static BarrelBlockEntity barrel(ServerWorld world, BlockPos pos) {
        world.setBlockState(pos, Blocks.BARREL.getDefaultState()); return (BarrelBlockEntity) world.getBlockEntity(pos);
    }
    private static void fill(BarrelBlockEntity barrel, Item item) { for (int i = 0; i < 27; i++) barrel.setStack(i, new ItemStack(item, 64)); }
    private static int count(BarrelBlockEntity barrel, Item item) {
        int count = 0; for (int i = 0; i < barrel.size(); i++) if (barrel.getStack(i).isOf(item)) count += barrel.getStack(i).getCount(); return count;
    }
    private static int count(FactoryNodeState state, Item item) {
        return state.items.stream().filter(stack -> stack.isOf(item)).mapToInt(ItemStack::getCount).sum();
    }
    private static Path path(TestContext context, String suffix) {
        return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis").resolve("test-factory-" + suffix + "-" + UUID.randomUUID() + ".json");
    }
    private static void remove(ServerWorld world, BlockPos... positions) {
        for (BlockPos pos : positions) {
            if (world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) {
                var state = entity.snapshot(); for (int slot = 0; slot < 27; slot++) state.items.set(slot, ItemStack.EMPTY); entity.restore(state);
            }
            world.setBlockState(pos, Blocks.AIR.getDefaultState());
        }
    }
}
