package dev.genesis.fabric;

import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryNodeBlock;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import dev.genesis.fabric.factory.FactorySession;
import dev.genesis.fabric.factory.FactoryUtilities;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.vehicle.ChestMinecartEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Path;
import java.util.UUID;

/** Resource accounting uses the production WAL; timer-expiry injection keeps manual sessions isolated from auto ticks. */
public final class FactoryUtilitiesGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void researchPaysRealPacksAndPowerOnceAcrossPartialJournalReload(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos lab = SettlementFixture.prepare(context), generator = lab.south();
        FactorySession session = null;
        try {
            var entity = machine(world, lab, "lab", Direction.EAST);
            var state = entity.snapshot(); state.recipe = ResearchCatalog.AUTOMATION;
            state.items.set(0, item("science_red", 12));
            var reserved = item("science_red", 2);
            reserved.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Reserved science sample"));
            state.items.set(1, reserved.copy()); entity.restore(state);
            energy(world, generator, 2_000);
            Path path = path(context, "research");
            session = FactorySession.open(world, path); session.track(lab);
            cycle(session);
            context.assertTrue(entity.snapshot().completed == 0 && entity.getStack(0).getCount() == 12
                            && node(world, generator).snapshot().energy == 2_000,
                    "Lab paid before its real work timer elapsed");
            for (int paid = 1; paid <= 10; paid++) {
                // Advance only this lab's persisted deadline; do not modify shared world time or run another journal.
                session.configure(lab, current -> current.readyAt = 0);
                cycle(session);
                var research = FactoryUtilities.researchState(session.snapshot());
                context.assertTrue(entity.getStack(0).getCount() == 12 - paid
                                && node(world, generator).snapshot().energy == 2_000 - paid * FactoryUtilities.RESEARCH_ENERGY_PER_PACK,
                        "A science contribution did not pay exactly one real pack and its energy");
                if (paid < 10) context.assertTrue(research.paid().get(ResearchCatalog.AUTOMATION)
                                .get(ResearchCatalog.RED) == paid && research.unlocked().isEmpty(),
                        "Partial payment unlocked research or lost previous progress");
                if (paid == 3) {
                    String before = session.snapshot().toString();
                    session.close(); session = FactorySession.open(world, path); session.track(lab);
                    context.assertTrue(session.snapshot().toString().equals(before), "Reload changed a partial science payment");
                }
                cycle(session); // Start the next timed contribution, or prove completed research does no further work.
            }
            var finalResearch = FactoryUtilities.researchState(session.snapshot());
            context.assertTrue(finalResearch.unlocked().contains(ResearchCatalog.AUTOMATION) && finalResearch.paid().isEmpty()
                            && ItemStack.areEqual(entity.getStack(1), reserved) && entity.snapshot().completed == 10,
                    "Completed research lost components, retained a payment or paid more than its catalog cost");
            session.close(); session = FactorySession.open(world, path); session.track(lab);
            cycle(session); cycle(session);
            context.assertTrue(entity.getStack(0).getCount() == 2 && node(world, generator).snapshot().energy == 1_000
                            && FactoryUtilities.researchState(session.snapshot()).unlocked().contains(ResearchCatalog.AUTOMATION),
                    "Reopening completed research charged the same science or energy again");
            context.complete();
        } finally { if (session != null) session.close(); remove(world, lab, generator); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void researchWaitsForPrerequisitesAndEnergyWithoutTakingScience(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos lab = SettlementFixture.prepare(context);
        try {
            var entity = machine(world, lab, "lab", Direction.EAST);
            var state = entity.snapshot(); state.recipe = ResearchCatalog.NUCLEAR_PROCESSING;
            state.items.set(0, item("science_blue", 4)); state.items.set(1, item("science_red", 4)); entity.restore(state);
            try (var session = FactorySession.open(world, path(context, "research-wait"))) {
                session.track(lab); cycle(session);
                context.assertTrue(entity.snapshot().job.isEmpty() && entity.getStack(0).getCount() == 4
                                && FactoryUtilities.researchState(session.snapshot()).paid().isEmpty(),
                        "Research bypassed its prerequisites");
                session.configure(lab, current -> current.recipe = ResearchCatalog.AUTOMATION);
                cycle(session); session.configure(lab, current -> current.readyAt = 0); cycle(session);
                context.assertTrue(entity.getStack(1).getCount() == 4 && entity.snapshot().completed == 0
                                && FactoryUtilities.researchState(session.snapshot()).paid().isEmpty(),
                        "Unpowered lab consumed science or committed unpaid progress");
            }
            context.complete();
        } finally { remove(world, lab); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void adjacentCircuitCountsNamedInventoryAndStopsRealPaidConstruction(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos builder = SettlementFixture.prepare(context);
        BlockPos generator = builder.south(), controller = builder.north(), stock = controller.west();
        try {
            var entity = builder(world, builder); energy(world, generator, 2_000);
            var gate = machine(world, controller, "circuit_controller", Direction.EAST);
            var gateState = gate.snapshot(); gateState.conditionItem = "minecraft:cobblestone"; gateState.conditionBelow = 10;
            gate.restore(gateState);
            world.setBlockState(stock, Blocks.BARREL.getDefaultState());
            var inventory = (BarrelBlockEntity) world.getBlockEntity(stock);
            var named = new ItemStack(Items.COBBLESTONE, 10); named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Count these too"));
            inventory.setStack(0, named);
            try (var session = FactorySession.open(world, path(context, "circuit"))) {
                session.track(builder); cycle(session);
                context.assertTrue(entity.snapshot().completed == 0 && entity.getStack(0).getCount() == 9
                                && node(world, generator).snapshot().energy == 2_000,
                        "Closed adjacent circuit consumed construction material or energy");
                inventory.setStack(0, named.copyWithCount(9)); cycle(session);
                context.assertTrue(entity.snapshot().completed == 1 && entity.getStack(0).getCount() == 8
                                && node(world, generator).snapshot().energy == 1_800,
                        "Opening the circuit did not permit exactly one paid construction step");
                context.assertTrue(inventory.getStack(0).getCount() == 9
                                && ItemStack.areItemsAndComponentsEqual(inventory.getStack(0), named),
                        "Circuit observation consumed or rewrote monitored item components");
            }
            context.complete();
        } finally { remove(world, builder, generator, controller, stock); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void blueprintPaysForEightFreeCellsAndPreservesOccupiedCellAcrossReload(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos builder = SettlementFixture.prepare(context), generator = builder.south();
        FactorySession session = null;
        try {
            var entity = builder(world, builder); energy(world, generator, 2_000);
            BlockPos occupied = builder.east().north(); world.setBlockState(occupied, Blocks.IRON_BLOCK.getDefaultState());
            Path path = path(context, "blueprint");
            session = FactorySession.open(world, path); session.track(builder);
            for (int i = 0; i < 18; i++) cycle(session);
            int placed = 0;
            for (int x = 1; x <= 3; x++) for (int z = -1; z <= 1; z++)
                if (world.getBlockState(builder.add(x, 0, z)).isOf(Blocks.COBBLESTONE)) placed++;
            context.assertTrue(placed == 8 && world.getBlockState(occupied).isOf(Blocks.IRON_BLOCK)
                            && entity.getStack(0).getCount() == 1 && entity.snapshot().completed == 8
                            && node(world, generator).snapshot().energy == 400
                            && entity.getStack(18).getCount() == 1 && entity.getStack(19).getCount() == 1,
                    "Builder overwrote terrain, duplicated material or consumed its reusable robot/blueprint");
            session.close(); session = FactorySession.open(world, path); session.track(builder);
            for (int i = 0; i < 18; i++) cycle(session);
            context.assertTrue(entity.getStack(0).getCount() == 1 && entity.snapshot().completed == 8
                            && node(world, generator).snapshot().energy == 400,
                    "Reload rebuilt or charged already occupied blueprint cells");
            session.configure(builder, current -> { current.recipe = "minecraft:barrel"; current.items.set(1, new ItemStack(Items.BARREL)); });
            world.setBlockState(builder.east(), Blocks.AIR.getDefaultState());
            for (int i = 0; i < 9; i++) cycle(session);
            context.assertTrue(world.getBlockState(builder.east()).isAir() && entity.getStack(1).getCount() == 1
                            && node(world, generator).snapshot().energy == 400,
                    "Ordinary-block builder attempted a block-entity placement or charged rejected work");
            context.complete();
        } finally { if (session != null) session.close(); remove(world, builder, generator); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 240)
    public void frozenStationWaitsThenVanillaHopperLoadsARealChestMinecart(TestContext context) {
        var world = context.getWorld(); BlockPos rail = SettlementFixture.prepare(context);
        BlockPos hopperPos = rail.up(), stationPos = rail.up(2);
        world.setBlockState(rail, Blocks.RAIL.getDefaultState());
        world.setBlockState(hopperPos, Blocks.HOPPER.getDefaultState());
        var station = machine(world, stationPos, "train_station", Direction.NORTH);
        var hopper = (HopperBlockEntity) world.getBlockEntity(hopperPos);
        var cargo = new ItemStack(Items.IRON_INGOT, 7); cargo.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Rail consignment"));
        station.setStack(0, cargo.copy());
        var cart = new ChestMinecartEntity(world, rail.getX() + 0.5, rail.getY() + 0.0625, rail.getZ() + 0.5);
        context.assertTrue(world.spawnEntity(cart), "Could not spawn a real vanilla cargo minecart");
        LiveInventoryProtection.bind(world, stationPos, false); LiveInventoryProtection.setFrozen(world, stationPos, true);
        context.runAtTick(40, () -> {
            try {
                context.assertTrue(total(station) == 7 && total(hopper) == 0 && total(cart) == 0,
                        "Vanilla hopper extracted a station inventory frozen for pending journal recovery");
            } catch (RuntimeException error) {
                cart.discard(); remove(world, stationPos, hopperPos); throw error;
            } finally { LiveInventoryProtection.unbind(world, stationPos); }
        });
        context.runAtTick(160, () -> {
            try {
                context.assertTrue(total(station) + total(hopper) + total(cart) == 7 && total(cart) == 7,
                        "Station to vanilla hopper to chest minecart transport lost, duplicated or failed to move cargo");
                for (int i = 0; i < cart.size(); i++) if (!cart.getStack(i).isEmpty())
                    context.assertTrue(ItemStack.areItemsAndComponentsEqual(cart.getStack(i), cargo),
                            "Rail loading stripped cargo components");
                context.complete();
            } finally {
                LiveInventoryProtection.unbind(world, stationPos); cart.discard(); remove(world, stationPos, hopperPos);
            }
        });
    }

    private static FactoryNodeEntity builder(ServerWorld world, BlockPos pos) {
        var entity = machine(world, pos, "blueprint_builder", Direction.EAST);
        var state = entity.snapshot(); state.recipe = "minecraft:cobblestone";
        state.items.set(0, new ItemStack(Items.COBBLESTONE, 9));
        state.items.set(18, item("construction_robot", 1)); state.items.set(19, item("blueprint", 1)); entity.restore(state);
        return entity;
    }
    private static void energy(ServerWorld world, BlockPos pos, int amount) {
        var entity = machine(world, pos, "factory_generator", Direction.EAST);
        var state = entity.snapshot(); state.energy = amount; entity.restore(state);
    }
    private static ItemStack item(String name, int amount) { return new ItemStack(FactoryContent.ITEMS.get(name), amount); }
    private static FactoryNodeEntity machine(ServerWorld world, BlockPos pos, String name, Direction facing) {
        world.setBlockState(pos, FactoryContent.block(name).getDefaultState().with(FactoryNodeBlock.FACING, facing));
        return node(world, pos);
    }
    private static FactoryNodeEntity node(ServerWorld world, BlockPos pos) { return (FactoryNodeEntity) world.getBlockEntity(pos); }
    private static void cycle(FactorySession session) throws IOException {
        var runtime = new PerformanceRuntime(PerformanceConfig.low()); runtime.beginTick(0); session.cycle(runtime);
        contextBudget(runtime);
    }
    private static void contextBudget(PerformanceRuntime runtime) {
        for (var kind : dev.genesis.core.runtime.TickBudget.Kind.values())
            if (runtime.budget().remaining(kind) < 0) throw new AssertionError("Factory exceeded " + kind + " budget");
    }
    private static int total(Inventory inventory) {
        int count = 0; for (int i = 0; i < inventory.size(); i++) count += inventory.getStack(i).getCount(); return count;
    }
    private static void remove(ServerWorld world, BlockPos... positions) {
        for (BlockPos pos : positions) {
            if (world.getBlockEntity(pos) instanceof Inventory inventory) inventory.clear();
            world.setBlockState(pos, Blocks.AIR.getDefaultState());
        }
    }
    private static Path path(TestContext context, String name) {
        return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT)
                .resolve("genesis/factory-gametest/" + name + "-" + UUID.randomUUID() + ".json");
    }
}
