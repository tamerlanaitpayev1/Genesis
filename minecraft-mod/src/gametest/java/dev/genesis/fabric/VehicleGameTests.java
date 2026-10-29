package dev.genesis.fabric;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.vehicle.*;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.packet.c2s.play.PlayerInputC2SPacket;
import net.minecraft.network.packet.c2s.play.VehicleMoveC2SPacket;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.TypeFilter;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.*;
import net.minecraft.world.GameMode;
import java.util.*;

/** Native entity/input/collision/inventory tests. No claim of block-WAL atomicity for entity or player files. */
public final class VehicleGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100, batchId = "genesis_transport_events")
    public void realServerEventsDriveWithWorldTimeAdvancingWithoutManualControllerTicks(TestContext context) {
        var f = new Fixture(context, true); f.car.setYaw(-90); f.car.setStack(24, new ItemStack(Items.COAL));
        Vec3d start = f.car.getPos(); long time = f.world.getTime();
        f.player.networkHandler.onPlayerInput(new PlayerInputC2SPacket(0, 1, false, false));
        context.waitAndRun(40, () -> {
            try {
                context.assertTrue(f.world.getTime() > time && f.car.getX() > start.x + 1
                        && f.car.fuelEnergy() > 0 && f.car.fuelEnergy() < 8000 && f.player.getVehicle() == f.car,
                        "Real server tick pipeline did not drive paid native vehicle: " + f.car.status() + "; at=" + f.car.getPos());
                context.complete();
            } finally { f.close(); }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void vanillaDriverInputPaysFuelMovesAndCollidesWhileClientCoordinatesAreRejected(TestContext context) {
        try (var f = new Fixture(context, true)) {
            f.car.setYaw(-90); Vec3d start = f.car.getPos(); f.step(1, 0);
            context.assertTrue(f.car.getX() == start.x && f.car.fuelEnergy() == 0, "Unpaid vehicle moved");
            f.car.setStack(GroundVehicleEntity.FUEL_SLOT, new ItemStack(Items.COAL, 2));
            for (int tick = 0; tick < 20; tick++) f.step(1, 0);
            context.assertTrue(f.car.getX() > start.x + 3 && f.car.fuelEnergy() == 8000 - 20 * 8
                    && f.car.getStack(GroundVehicleEntity.FUEL_SLOT).getCount() == 1, "Native driving did not exchange one coal for exactly paid movement: " + f.car.status());
            var forged = new GroundVehicleEntity(VehicleContent.VEHICLE, f.world); forged.setPosition(f.car.getX() + 12, f.car.getY(), f.car.getZ());
            Vec3d before = f.car.getPos(); f.player.networkHandler.onVehicleMove(new VehicleMoveC2SPacket(forged));
            context.assertTrue(f.car.getPos().equals(before), "Client coordinate packet bypassed server vehicle fuel/collision");
            int wallX = f.origin.getX() + 6;
            for (int z = -3; z <= 3; z++) for (int y = 0; y < 3; y++) f.world.setBlockState(new BlockPos(wallX, f.origin.getY() + y, f.origin.getZ() + z), Blocks.STONE.getDefaultState());
            for (int tick = 0; tick < 35; tick++) f.step(1, 0);
            context.assertTrue(f.car.getBoundingBox().maxX <= wallX + 0.0001 && f.player.getVehicle() == f.car, "Vehicle clipped through its native collision wall or lost rider");
            context.complete();
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void fuelCanisterWaitsForEmptyContainerSpaceAndNativeNbtPreservesExactCargoAndCharge(TestContext context) {
        try (var f = new Fixture(context, true)) {
            for (int slot = 0; slot < 24; slot++) f.car.setStack(slot, new ItemStack(Items.STONE, 64));
            ItemStack fuel = new ItemStack(dev.genesis.fabric.industry.IndustryContent.FUEL_CANISTER);
            f.car.setStack(GroundVehicleEntity.FUEL_SLOT, fuel); Vec3d before = f.car.getPos();
            f.step(1, 0);
            context.assertTrue(f.car.getPos().equals(before) && f.car.fuelEnergy() == 0 && fuel.getCount() == 1, "Blocked canister return consumed fuel or moved the vehicle");
            f.car.setStack(0, ItemStack.EMPTY); var cargo = new ItemStack(Items.DIAMOND, 7); cargo.set(DataComponentTypes.CUSTOM_NAME, Text.literal("vehicle manifest 12")); f.car.setStack(1, cargo);
            f.step(1, 0);
            context.assertTrue(f.car.fuelEnergy() == 15992 && f.car.getStack(24).isEmpty()
                    && f.car.getStack(0).isOf(dev.genesis.fabric.industry.IndustryContent.EMPTY_CANISTER) && f.car.getStack(0).getCount() == 1,
                    "Canister did not return exactly one empty item and paid energy: " + f.car.status());
            NbtCompound saved = f.car.writeNbt(new NbtCompound());
            for (int reopen = 0; reopen < 2; reopen++) {
                var restored = new GroundVehicleEntity(VehicleContent.VEHICLE, f.world); restored.readNbt(saved);
                context.assertTrue(restored.getUuid().equals(f.car.getUuid()) && restored.fuelEnergy() == 15992
                        && ItemStack.areEqual(restored.getStack(1), cargo) && restored.getStack(0).getCount() == 1, "Native vehicle reload changed UUID, charge, container, or named cargo");
                saved = restored.writeNbt(new NbtCompound());
            }
            var bad = saved.copy(); bad.getCompound("GenesisVehicle").putInt("fuel", 16008);
            var malformed = new GroundVehicleEntity(VehicleContent.VEHICLE, f.world); malformed.readNbt(bad);
            context.assertTrue(malformed.getStack(1).isEmpty() && malformed.status().contains("invalid"), "Malformed fuel state enabled inventory or movement");
            context.assertTrue(malformed.writeNbt(new NbtCompound()).getCompound("GenesisVehicle").equals(bad.getCompound("GenesisVehicle")), "Invalid vehicle data was silently rewritten");
            context.complete();
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void repairConsumesARealPackAndDestructionDropsOwnedCargoOnlyOnce(TestContext context) {
        try (var f = new Fixture(context, false)) {
            var cargo = new ItemStack(Items.DIAMOND, 7); cargo.set(DataComponentTypes.CUSTOM_NAME, Text.literal("wreck cargo")); f.car.setStack(0, cargo);
            f.car.setStack(GroundVehicleEntity.REPAIR_SLOT, new ItemStack(FactoryContent.ITEMS.get("repair_pack"), 2));
            context.assertTrue(f.car.damage(f.car.getDamageSources().generic(), 30), "Vehicle rejected native damage");
            f.step(0, 0);
            context.assertTrue(f.car.vehicleHealth() == 95 && f.car.getStack(26).getCount() == 1, "Repair did not spend exactly one pack for 25 health");
            var saved = f.car.writeNbt(new NbtCompound()); f.car.readNbt(saved); f.step(0, 0);
            context.assertTrue(f.car.vehicleHealth() == 95 && f.car.getStack(26).getCount() == 1, "Reload bypassed the paid repair deadline");
            f.car.damage(f.car.getDamageSources().generic(), 200); f.car.damage(f.car.getDamageSources().generic(), 200);
            var drops = new ArrayList<ItemEntity>(); f.world.collectEntitiesByType(TypeFilter.instanceOf(ItemEntity.class), new Box(f.origin).expand(4), item -> true, drops, 64);
            int diamonds = drops.stream().filter(item -> ItemStack.areItemsAndComponentsEqual(item.getStack(), cargo)).mapToInt(item -> item.getStack().getCount()).sum();
            context.assertTrue(f.car.isRemoved() && diamonds == 7, "Repeated destruction copied or discarded exact cargo");
            for (var item : drops) item.discard(); context.complete();
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void survivalItemPlacementAndEmptyWrenchDismantlingTransferExactlyOneChassis(TestContext context) {
        var world = context.getWorld(); BlockPos feet = SettlementFixture.prepare(context); var player = context.createMockPlayer(GameMode.SURVIVAL);
        var chassis = new ItemStack(FactoryContent.ITEMS.get("utility_vehicle")); player.setStackInHand(Hand.MAIN_HAND, chassis);
        var use = new ItemUsageContext(player, Hand.MAIN_HAND, new BlockHitResult(Vec3d.ofCenter(feet.down()).add(0, 0.5, 0), Direction.UP, feet.down(), false));
        context.assertTrue(chassis.getItem().useOnBlock(use).isAccepted() && chassis.isEmpty(), "Survival placement did not consume the exact chassis");
        var found = new ArrayList<GroundVehicleEntity>(); world.collectEntitiesByType(TypeFilter.instanceOf(GroundVehicleEntity.class), new Box(feet).expand(2), car -> true, found, 2);
        context.assertTrue(found.size() == 1, "Placement did not create one distinct native vehicle");
        var car = found.getFirst();
        try {
            var wrench = new ItemStack(dev.genesis.fabric.industry.IndustryContent.WRENCH); wrench.setDamage(7);
            player.setStackInHand(Hand.MAIN_HAND, wrench);
            context.assertTrue(car.interact(player, Hand.MAIN_HAND).isAccepted() && car.isRemoved(), "Empty parked vehicle did not dismantle");
            car.interact(player, Hand.MAIN_HAND);
            context.assertTrue(player.getInventory().count(FactoryContent.ITEMS.get("utility_vehicle")) == 1 && wrench.getDamage() == 8,
                    "Repeated dismantling created more than one chassis or charged wrench durability more than once");
            context.complete();
        } finally { VehicleRuntime.forget(car); car.discard(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void lowBudgetWaypointsResumeAcrossNativeReloadAndPhysicallyDriveAroundAnObstacle(TestContext context) {
        try (var f = new Fixture(context, false)) {
            var low = new PerformanceRuntime(PerformanceConfig.low()); f.runtime = low;
            f.car.setStack(24, new ItemStack(Items.COAL, 2)); BlockPos goal = f.origin.east(7);
            for (int z = -1; z <= 1; z++) for (int y = 0; y < 2; y++) f.world.setBlockState(f.origin.east(3).south(z).up(y), Blocks.STONE.getDefaultState());
            f.car.addWaypoint(goal); f.car.startAutopilot(); double furthest = 0;
            for (int tick = 0; tick < 1000 && f.car.autopilot(); tick++) {
                f.step(0, 0); furthest = Math.max(furthest, Math.abs(f.car.getZ() - (f.origin.getZ() + 0.5)));
                context.assertTrue(low.budget().remaining(TickBudget.Kind.PATH_PROBE) >= 3 && low.budget().remaining(TickBudget.Kind.MACHINE_OPERATION) >= 3,
                        "Vehicle consumed the low profile's reserved budget for other systems");
                if (tick == 90) { var saved = f.car.writeNbt(new NbtCompound()); f.car.readNbt(saved); }
            }
            context.assertTrue(f.car.waypoints().isEmpty() && f.car.squaredDistanceTo(Vec3d.ofCenter(goal).subtract(0, 0.5, 0)) < 0.5
                    && furthest > 2 && f.car.fuelEnergy() < 8000 && f.car.getStack(24).getCount() == 1,
                    "Bounded native waypoint did not finish around obstacle: " + f.car.status() + "; at=" + f.car.getPos() + "; detour=" + furthest);
            context.complete();
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void exhaustedBudgetAndUnloadedFootprintFreezeBeforeFuelAndMovement(TestContext context) {
        try (var f = new Fixture(context, true)) {
            f.car.setStack(24, new ItemStack(Items.COAL)); f.player.networkHandler.onPlayerInput(new PlayerInputC2SPacket(0, 1, false, false));
            Vec3d before = f.car.getPos(); var capped = new PerformanceRuntime(PerformanceConfig.low()); capped.beginTick(1);
            capped.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION, 4); VehicleRuntime.tick(f.world, capped); f.car.tick();
            context.assertTrue(f.car.getPos().equals(before) && f.car.fuelEnergy() == 0 && f.car.getStack(24).getCount() == 1, "Budget exhaustion still paid or moved");
            BlockPos remote = new BlockPos(28_000_000, f.origin.getY(), 28_000_000); var detached = new GroundVehicleEntity(VehicleContent.VEHICLE, f.world);
            detached.setPosition(remote.getX() + 0.5, remote.getY(), remote.getZ() + 0.5); detached.setStack(24, new ItemStack(Items.COAL)); VehicleRuntime.observe(detached);
            try {
                context.assertTrue(!f.world.isChunkLoaded(remote), "Remote fixture unexpectedly loaded");
                var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(2); VehicleRuntime.tick(f.world, runtime); before = detached.getPos(); detached.tick();
                context.assertTrue(detached.getPos().equals(before) && !f.world.isChunkLoaded(remote) && detached.getStack(24).getCount() == 1, "Unloaded vehicle forced chunks, spent fuel, or moved");
                context.complete();
            } finally { VehicleRuntime.forget(detached); }
        }
    }
    private static final class Fixture implements AutoCloseable {
        final net.minecraft.server.world.ServerWorld world;
        final BlockPos origin;
        final GroundVehicleEntity car;
        final ServerPlayerEntity player;
        PerformanceRuntime runtime = new PerformanceRuntime(PerformanceConfig.balanced());
        long cycle;
        Fixture(TestContext context, boolean driver) {
            world = context.getWorld(); origin = SettlementFixture.prepare(context);
            car = new GroundVehicleEntity(VehicleContent.VEHICLE, world); car.setPosition(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5); world.spawnEntity(car);
            player = driver ? context.createMockCreativeServerPlayerInWorld() : null;
            if (player != null) { player.changeGameMode(GameMode.SURVIVAL); context.assertTrue(car.interact(player, Hand.MAIN_HAND).isAccepted(), "Native vehicle did not mount driver"); }
        }
        void step(float forward, float sideways) {
            if (player != null) player.networkHandler.onPlayerInput(new PlayerInputC2SPacket(sideways, forward, false, false));
            runtime.beginTick(++cycle); VehicleRuntime.tick(world, runtime); car.tick();
            if (player != null && player.getVehicle() == car) car.updatePassengerPosition(player);
        }
        @Override public void close() { if (player != null) { player.stopRiding(); player.discard(); } VehicleRuntime.forget(car); car.discard(); }
    }
}
