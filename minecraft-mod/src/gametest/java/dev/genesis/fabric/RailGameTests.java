package dev.genesis.fabric;

import dev.genesis.core.factory.rail.RailWait;
import dev.genesis.fabric.factory.*;
import dev.genesis.fabric.factory.rail.RailRuntime;
import dev.genesis.fabric.factory.rail.RailState;
import dev.genesis.fabric.factory.rail.RailCargoRevision;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.RailBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.block.enums.RailShape;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.vehicle.ChestMinecartEntity;
import net.minecraft.entity.vehicle.FurnaceMinecartEntity;
import net.minecraft.entity.vehicle.MinecartEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.util.List;
import java.util.UUID;

/** Actual native minecart movement, native hopper cargo, paid permits and reload/identity safety. */
public final class RailGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 350, batchId = "genesis_transport_events")
    public void realServerEventsAdvancePaidTrainAcrossWorldTimeIncrementWithoutManualTicks(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false);
        var session = FactoryRuntime.session(f.world); boolean paused = session.snapshot().get("paused").getAsBoolean();
        session.pause(false); f.configure(2); long time = f.world.getTime();
        context.waitAndRun(280, () -> {
            try {
                context.assertTrue(f.world.getTime() > time && f.state().atStop && f.station().getStack(18).getCount() == 1,
                        "Real server event rail pipeline did not complete paid leg: " + RailRuntime.inspect(f.world, f.controller));
                context.complete();
            } finally {
                try { f.close(); session.pause(paused); } catch (Exception cleanup) { throw new RuntimeException(cleanup); }
            }
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 200)
    public void paidTrainPhysicallyMovesAndNativeHopperUnloadsExactNamedCargo(TestContext context) throws Exception {
        Fixture f = new Fixture(context, true);
        try {
            var cargo = new ItemStack(Items.COPPER_INGOT, 7); cargo.set(DataComponentTypes.CUSTOM_NAME, Text.literal("rail cargo 42")); f.cargo.setStack(0, cargo.copy());
            f.configure(2); f.drive(220);
            context.assertTrue(f.state().atStop && f.state().permit == null, "Train did not physically dock: " + RailRuntime.inspect(f.world, f.controller));
            context.assertTrue(f.engine.getX() > f.start.getX() + 7 && f.cargo.getX() > f.start.getX() + 5, "Native minecarts were not moved along the rails");
            context.assertTrue(f.station().getStack(18).getCount() == 1, "One short leg did not consume exactly one station coal");
            context.assertTrue(ItemStack.areEqual(cargo, f.cargo.getStack(0)), "Controller copied, removed or changed native cargo");
            BlockPos cargoRail = RailRuntime.railAt(f.world, f.cargo), hopperPos = cargoRail.down();
            f.world.setBlockState(hopperPos, Blocks.HOPPER.getDefaultState());
            var hopper = (HopperBlockEntity) f.world.getBlockEntity(hopperPos);
            context.assertTrue(HopperBlockEntity.extract(f.world, hopper), "Native hopper did not find the actual chest minecart");
            context.assertTrue(hopper.getStack(0).getCount() == 1 && f.cargo.getStack(0).getCount() == 6
                    && ItemStack.areItemsAndComponentsEqual(cargo, hopper.getStack(0)), "Native hopper transfer duplicated or changed exact cargo");
            context.complete();
        } finally { f.close(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 200)
    public void paidPermitSurvivesNativeNbtAndDerivedReloadWithoutSecondFuelCharge(TestContext context) throws Exception {
        Fixture f = new Fixture(context, true);
        try {
            f.cargo.setStack(0, new ItemStack(Items.DIAMOND, 3)); f.configure(3); f.awaitPermit(); f.drive(25);
            RailState paid = f.state(); context.assertTrue(paid.permit != null, "Fixture did not enter a paid moving leg");
            int coal = f.station().getStack(18).getCount(); double x = f.engine.getX();
            NbtCompound cartNbt = f.cargo.writeNbt(new NbtCompound());
            var detached = new ChestMinecartEntity(f.world, 0, 0, 0); detached.readNbt(cartNbt);
            context.assertTrue(detached.getUuid().equals(f.cargo.getUuid()) && detached.getStack(0).getCount() == 3
                    && RailRuntime.managed(detached), "Native entity save lost identity, safety tag, or cargo");
            for (int reopen = 0; reopen < 2; reopen++) {
                var tag = f.station().createNbtWithIdentifyingData(f.world.getRegistryManager());
                var restored = BlockEntity.createFromNbt(f.controller, f.world.getBlockState(f.controller), tag, f.world.getRegistryManager());
                context.assertTrue(restored instanceof FactoryNodeEntity && RailState.read(((FactoryNodeEntity) restored).snapshot()).encode().equals(paid.encode()), "Native station reload lost paid route/progress");
                RailRuntime.reloadStation(f.world, f.controller); f.step();
                context.assertTrue(f.station().getStack(18).getCount() == coal && f.state().permit != null, "Reload charged an already paid route again");
            }
            f.drive(220);
            context.assertTrue(f.state().atStop && f.engine.getX() > x && f.station().getStack(18).getCount() == coal
                    && f.cargo.getStack(0).getCount() == 3, "Reload did not resume forward with conserved native cargo/fuel");
            context.complete();
        } finally { f.close(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void pauseMissingEngineAndBrokenNextRailNeverCreateFreeMovement(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false);
        try {
            f.configure(2); f.awaitPermit(); f.drive(2); int coal = f.station().getStack(18).getCount();
            RailRuntime.paused(f.world, f.controller, true); Vec3d before = f.engine.getPos();
            f.engine.setVelocity(0.4, 0, 0); f.step();
            context.assertTrue(f.engine.getPos().equals(before), "Paused managed cart moved under its native tick");
            RailRuntime.paused(f.world, f.controller, false);
            BlockPos current = RailRuntime.railAt(f.world, f.engine); f.world.setBlockState(current.east(), Blocks.AIR.getDefaultState());
            before = f.engine.getPos(); f.drive(5);
            context.assertTrue(f.engine.getPos().equals(before) && f.station().getStack(18).getCount() == coal, "Missing next rail moved the cart or rebilled its permit");
            // A replacement UUID must never inherit this station's engine or paid permit.
            String paidEngine = f.state().permit.engine(); var replacement = new FurnaceMinecartEntity(f.world, current.getX() + 0.5, current.getY() + 0.0625, current.getZ() + 0.5);
            context.assertTrue(!paidEngine.equals(replacement.getUuidAsString()), "Replacement fixture reused the old entity UUID");
            f.engine.remove(net.minecraft.entity.Entity.RemovalReason.UNLOADED_TO_CHUNK); RailRuntime.reloadStation(f.world, f.controller); f.step();
            context.assertTrue(f.state().permit.engine().equals(paidEngine) && f.station().getStack(18).getCount() == coal,
                    "Missing bound engine allocated a new free permit");
            context.complete();
        } finally { f.close(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void durableBindingRejectsNativeRefuelAndUnknownControllerTagsFreezeBeforePhysics(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false);
        try {
            RailRuntime.bind(f.world, f.controller, f.engine.getUuid(), List.of());
            var player = context.createMockPlayer(GameMode.SURVIVAL); player.setStackInHand(Hand.MAIN_HAND, new ItemStack(Items.COAL, 2));
            ActionResult result = UseEntityCallback.EVENT.invoker().interact(player, f.world, Hand.MAIN_HAND, f.engine, null);
            context.assertTrue(result == ActionResult.FAIL && player.getMainHandStack().getCount() == 2, "Managed native furnace accepted fuel outside its paid station permit");
            f.engine.getCommandTags().clear(); // Simulate entity NBT from just before bind; the durable UUID stop index still applies.
            Vec3d before = f.engine.getPos(); f.engine.setVelocity(0.5, -0.1, 0); f.engine.tick();
            context.assertTrue(f.engine.getPos().equals(before) && RailRuntime.managed(f.engine), "Lost native tag bypassed the durable safety binding");
            var orphan = new FurnaceMinecartEntity(f.world, f.start.getX() + 0.5, f.start.getY() + 0.0625, f.start.getZ() + 0.5);
            orphan.addCommandTag(RailRuntime.TAG_PREFIX + UUID.randomUUID()); orphan.setVelocity(0.5, 0, 0); before = orphan.getPos(); orphan.tick();
            context.assertTrue(orphan.getPos().equals(before), "Unknown/unloaded station tag did not fail closed before native physics");
            context.complete();
        } finally { f.close(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 200)
    public void regularAndChainSignalsStopAndResumeARealPaidTrain(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false);
        BlockPos chain = f.start.east(2).north(), normal = f.start.east(7).north();
        try {
            f.world.setBlockState(chain, FactoryContent.block("rail_chain_signal").getDefaultState());
            f.world.setBlockState(normal, FactoryContent.block("rail_signal").getDefaultState());
            f.world.setBlockState(normal.up(), Blocks.REDSTONE_BLOCK.getDefaultState());
            f.configure(2); f.awaitPermit(); f.drive(40);
            context.assertTrue(f.engine.getX() < f.start.getX() + 3 && f.station().getStack(18).getCount() == 1,
                    "Chain signal entered a downstream red stop, or billed fuel more than once");
            f.world.setBlockState(normal.up(), Blocks.AIR.getDefaultState()); f.drive(220);
            context.assertTrue(f.state().atStop && f.station().getStack(18).getCount() == 1, "Signal resume did not finish the same paid leg");
            context.complete();
        } finally { f.world.setBlockState(chain, Blocks.AIR.getDefaultState()); f.world.setBlockState(normal, Blocks.AIR.getDefaultState()); f.world.setBlockState(normal.up(), Blocks.AIR.getDefaultState()); f.close(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void unavailableDestinationAndUnpaidRouteNeverConsumeCoalOrForceChunks(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false);
        try {
            f.configure(0); Vec3d before = f.engine.getPos(); f.drive(10);
            context.assertTrue(f.state().permit == null && f.engine.getPos().equals(before), "Unpaid train moved");
            RailRuntime.paused(f.world, f.controller, true); RailRuntime.clearSchedule(f.world, f.controller);
            BlockPos remote = new BlockPos(28_000_000, f.controller.getY(), 28_000_000);
            context.assertTrue(!f.world.isChunkLoaded(remote), "Remote fixture already loaded");
            try { RailRuntime.addStop(f.world, f.controller, remote, new RailWait(RailWait.Kind.TIME, 20, "")); throw new AssertionError("Unloaded destination accepted"); }
            catch (IllegalArgumentException expected) { context.assertTrue(!f.world.isChunkLoaded(remote), "Configuring rail stop forced a chunk load"); }
            context.complete();
        } finally { f.close(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void railMetadataAndFuelUseTheSameReopenableFactoryTransaction(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false);
        var path = f.world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/rail-tests/permit-" + UUID.randomUUID() + ".json");
        try {
            f.configure(2); f.awaitPermit(); RailState paid = f.state();
            context.assertTrue(paid.permit != null && f.station().getStack(18).getCount() == 1, "Paid permit fixture was not committed");
            try (var session = FactorySession.open(f.world, path)) {
                session.configure(f.controller, node -> { RailState rail = RailState.read(node); rail.paused = true; rail.write(node); });
            }
            for (int reopen = 0; reopen < 2; reopen++) try (var session = FactorySession.open(f.world, path)) {
                session.recover(); var node = f.station().snapshot(); String encoded = node.encode(f.world.getRegistryManager());
                context.assertTrue(FactoryNodeState.decode(encoded, f.world.getRegistryManager()).sameAs(node)
                        && RailState.read(node).permit.equals(paid.permit) && node.items.get(18).getCount() == 1,
                        "Factory reopen changed station fuel or duplicated the paid rail permit");
            }
            var invalid = paid.encode(); invalid.getAsJsonObject("permit").addProperty("engine", UUID.randomUUID().toString());
            try { RailState.decode(invalid); throw new AssertionError("Mismatched permit engine accepted"); }
            catch (IllegalArgumentException expected) { }
            context.complete();
        } finally { f.close(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 200)
    public void nativeCurveSlopeAndCurvedStationDockWithoutTeleportingOrExtraFuel(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false);
        BlockPos destinationRail = f.start.east(7).south(5).up(), destination = destinationRail.south();
        try {
            for (int x = 4; x <= 14; x++) f.world.setBlockState(f.start.east(x), Blocks.AIR.getDefaultState());
            var track = new java.util.LinkedHashMap<BlockPos, RailShape>();
            track.put(f.start.east(4), RailShape.ASCENDING_EAST);
            track.put(f.start.east(5).up(), RailShape.EAST_WEST);
            track.put(f.start.east(6).up(), RailShape.EAST_WEST);
            track.put(f.start.east(7).up(), RailShape.SOUTH_WEST);
            for (int z = 1; z < 5; z++) track.put(f.start.east(7).south(z).up(), RailShape.NORTH_SOUTH);
            track.put(destinationRail, RailShape.NORTH_EAST);
            track.put(destinationRail.east(), RailShape.EAST_WEST);
            for (var pos : track.keySet()) f.world.setBlockState(pos.down(), Blocks.STONE.getDefaultState());
            for (var entry : track.entrySet()) f.world.setBlockState(entry.getKey(), Blocks.RAIL.getDefaultState().with(RailBlock.SHAPE, entry.getValue()));
            // Final explicit shapes avoid construction-order neighbour updates changing the test's intended curve.
            for (var entry : track.entrySet()) f.world.setBlockState(entry.getKey(), Blocks.RAIL.getDefaultState().with(RailBlock.SHAPE, entry.getValue()), 2);
            f.node(destination); f.station().setStack(18, new ItemStack(Items.COAL, 2));
            RailRuntime.bind(f.world, f.controller, f.engine.getUuid(), List.of());
            RailRuntime.addStop(f.world, f.controller, destination, new RailWait(RailWait.Kind.TIME, 20, ""));
            RailRuntime.paused(f.world, f.controller, false);
            double initialY = f.engine.getY(), highest = initialY;
            for (int tick = 0; tick < 400 && !f.state().atStop; tick++) { f.step(); highest = Math.max(highest, f.engine.getY()); }
            context.assertTrue(f.state().atStop && f.state().permit == null && highest > initialY + 0.8
                    && destinationRail.equals(RailRuntime.railAt(f.world, f.engine)),
                    "Native curve/slope docking failed: " + RailRuntime.inspect(f.world, f.controller) + "; at=" + f.engine.getPos());
            context.assertTrue(f.station().getStack(18).getCount() == 1, "Native geometry route paid more than its one coal leg");
            context.complete();
        } finally { f.world.setBlockState(destination, Blocks.AIR.getDefaultState()); RailRuntime.reloadStation(f.world, destination); f.close(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 200)
    public void passengerUsesNativeMountAndPaidCartSurvivesPauseAndReloadWithTheSameRider(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false);
        var passenger = new MinecartEntity(f.world, f.start.getX() + 0.5, f.start.getY() + 0.0625, f.start.getZ() + 0.5);
        var player = context.createMockCreativeServerPlayerInWorld(); player.changeGameMode(GameMode.SURVIVAL);
        try {
            f.world.spawnEntity(passenger); f.station().setStack(18, new ItemStack(Items.COAL, 2));
            RailRuntime.bind(f.world, f.controller, f.engine.getUuid(), List.of(passenger.getUuid()));
            context.assertTrue(passenger.interact(player, Hand.MAIN_HAND).isAccepted() && player.getVehicle() == passenger,
                    "Ordinary minecart did not accept its real native passenger");
            RailRuntime.addStop(f.world, f.controller, f.target, new RailWait(RailWait.Kind.TIME, 20, "")); RailRuntime.paused(f.world, f.controller, false);
            for (int tick = 0; tick < 160 && f.state().permit == null; tick++) { f.step(); passenger.tick(); player.tickRiding(); }
            for (int tick = 0; tick < 40; tick++) { f.step(); passenger.tick(); player.tickRiding(); }
            context.assertTrue(f.state().permit != null && player.getVehicle() == passenger && passenger.getX() > f.start.getX() + 0.5,
                    "Native passenger train did not begin physical movement: " + RailRuntime.inspect(f.world, f.controller));
            Vec3d stopped = passenger.getPos(); RailRuntime.paused(f.world, f.controller, true);
            f.step(); passenger.setVelocity(0.5, 0, 0); passenger.tick(); player.tickRiding();
            context.assertTrue(passenger.getPos().equals(stopped) && player.getVehicle() == passenger, "Paused native rider bypassed rail movement protection");
            NbtCompound nativeNbt = passenger.writeNbt(new NbtCompound());
            var detached = new MinecartEntity(f.world, 0, 0, 0); detached.readNbt(nativeNbt);
            context.assertTrue(detached.getUuid().equals(passenger.getUuid()) && RailRuntime.managed(detached),
                    "Native passenger cart NBT lost its UUID or durable control ownership");
            RailRuntime.reloadStation(f.world, f.controller); RailRuntime.paused(f.world, f.controller, false);
            for (int tick = 0; tick < 220 && !f.state().atStop; tick++) { f.step(); passenger.tick(); player.tickRiding(); }
            context.assertTrue(f.state().atStop && player.getVehicle() == passenger && player.squaredDistanceTo(passenger) < 4
                    && f.station().getStack(18).getCount() == 1, "Passenger arrival/reload changed rider or rebilled its paid leg: " + RailRuntime.inspect(f.world, f.controller));
            player.stopRiding(); context.assertTrue(player.getVehicle() == null, "Native passenger could not dismount");
            context.complete();
        } finally { player.stopRiding(); player.discard(); f.close(); passenger.discard(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void twoCargoWaitsFinishWithScan64AndNativeMutationInvalidatesPartialObservation(TestContext context) throws Exception {
        Fixture f = new Fixture(context, true);
        var extra = new ChestMinecartEntity(f.world, f.start.getX() + 1.5, f.start.getY() + 0.0625, f.start.getZ() + 0.5);
        try {
            f.world.spawnEntity(extra); f.runtime = new PerformanceRuntime(new PerformanceConfig("custom", 64, 8, 4, 64, 32));
            for (int slot = 0; slot < 27; slot++) { f.cargo.setStack(slot, new ItemStack(Items.IRON_INGOT, 64)); extra.setStack(slot, new ItemStack(Items.IRON_INGOT, 64)); }
            f.station().setStack(18, new ItemStack(Items.COAL, 2));
            // Engine x2 -> wagon x1 -> tail x0, matching the public bind ordering contract.
            RailRuntime.bind(f.world, f.controller, f.engine.getUuid(), List.of(extra.getUuid(), f.cargo.getUuid()));
            RailRuntime.addStop(f.world, f.controller, f.controller, new RailWait(RailWait.Kind.FULL, 0, ""));
            RailRuntime.addStop(f.world, f.controller, f.target, new RailWait(RailWait.Kind.TIME, 20, ""));
            FactoryRuntime.session(f.world).configure(f.controller, node -> { var rail = RailState.read(node); rail.atStop = true; rail.write(node); });
            RailRuntime.paused(f.world, f.controller, false); f.step();
            context.assertTrue(f.state().permit == null && f.runtime.budget().remaining(dev.genesis.core.runtime.TickBudget.Kind.SCAN_CELL) >= 32,
                    "First cargo scan exceeded its slice or accepted a partial full predicate");
            long revision = ((RailCargoRevision) f.cargo).genesis$cargoRevision();
            f.cargo.getStackReference(0).set(ItemStack.EMPTY);
            context.assertTrue(((RailCargoRevision) f.cargo).genesis$cargoRevision() != revision, "Native command inventory edit did not invalidate the observation");
            f.drive(12);
            context.assertTrue(f.state().permit == null && f.station().getStack(18).getCount() == 2,
                    "Cargo mutation during a partial scan launched a stale full train");
            f.cargo.setStack(0, new ItemStack(Items.IRON_INGOT, 64)); f.awaitPermit();
            context.assertTrue(f.state().permit != null && f.station().getStack(18).getCount() == 1,
                    "Two cargo inventories waited forever with a scan64 budget: " + RailRuntime.inspect(f.world, f.controller));
            context.complete();
        } finally { extra.clear(); f.close(); extra.discard(); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void stationDamageAndInventoryConditionStopPaidTrainAndReplacementInvalidatesPreparedMotion(TestContext context) throws Exception {
        Fixture f = new Fixture(context, false); BlockPos barrelPos = f.controller.south();
        FactoryNodeState original = null;
        try {
            f.configure(2); f.awaitPermit(); var session = FactoryRuntime.session(f.world);
            session.configure(f.controller, node -> FactoryDefense.damage(node, 100)); Vec3d before = f.engine.getPos(); f.drive(3);
            context.assertTrue(f.engine.getPos().equals(before) && f.station().getStack(18).getCount() == 1,
                    "Destroyed station still controlled its paid locomotive");
            f.world.setBlockState(barrelPos, Blocks.BARREL.getDefaultState());
            var barrel = (net.minecraft.block.entity.BarrelBlockEntity) f.world.getBlockEntity(barrelPos); barrel.setStack(0, new ItemStack(Items.STONE));
            session.configure(f.controller, node -> { FactoryDefense.repair(node, 100); node.conditionItem = "minecraft:stone"; node.conditionBelow = 1; });
            f.drive(3); context.assertTrue(f.engine.getPos().equals(before), "Station's native inventory condition was bypassed");
            barrel.clear(); f.drive(3); context.assertTrue(!f.engine.getPos().equals(before), "Repaired/open station did not resume its same paid route");
            f.runtime.beginTick(++f.cycle); RailRuntime.tick(f.world, f.runtime); before = f.engine.getPos();
            original = f.station().snapshot(); f.world.setBlockState(f.controller, Blocks.AIR.getDefaultState());
            f.world.setBlockState(f.controller, FactoryContent.block("train_station").getDefaultState().with(FactoryNodeBlock.FACING, Direction.NORTH));
            f.engine.tick();
            context.assertTrue(f.engine.getPos().equals(before), "A replaced controller allowed its predecessor's prepared native movement");
            context.complete();
        } finally {
            if (original != null && f.world.getBlockEntity(f.controller) instanceof FactoryNodeEntity node) node.restore(original);
            f.world.setBlockState(barrelPos, Blocks.AIR.getDefaultState()); f.close();
        }
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final ServerWorld world; final BlockPos start, controller, target;
        final FurnaceMinecartEntity engine; final ChestMinecartEntity cargo;
        PerformanceRuntime runtime = new PerformanceRuntime(PerformanceConfig.balanced());
        long cycle;
        Fixture(TestContext context, boolean cargo) {
            this.context = context; world = context.getWorld(); start = context.getAbsolutePos(new BlockPos(12, 2, 20));
            for (int x = 0; x <= 14; x++) {
                world.setBlockState(start.east(x).down(), Blocks.STONE.getDefaultState());
                world.setBlockState(start.east(x), Blocks.RAIL.getDefaultState().with(RailBlock.SHAPE, RailShape.EAST_WEST));
            }
            controller = start.east(2).south(); target = start.east(12).south();
            node(controller); node(target);
            engine = new FurnaceMinecartEntity(world, start.getX() + 2.5, start.getY() + 0.0625, start.getZ() + 0.5); world.spawnEntity(engine);
            this.cargo = cargo ? new ChestMinecartEntity(world, start.getX() + 0.5, start.getY() + 0.0625, start.getZ() + 0.5) : null;
            if (this.cargo != null) world.spawnEntity(this.cargo);
        }
        void node(BlockPos pos) { world.setBlockState(pos.down(), Blocks.STONE.getDefaultState()); world.setBlockState(pos, FactoryContent.block("train_station").getDefaultState().with(FactoryNodeBlock.FACING, Direction.NORTH)); RailRuntime.placed(world, pos); }
        FactoryNodeEntity station() { return (FactoryNodeEntity) world.getBlockEntity(controller); }
        RailState state() { return RailState.read(station().snapshot()); }
        void configure(int coal) throws Exception {
            station().setStack(18, coal == 0 ? ItemStack.EMPTY : new ItemStack(Items.COAL, coal));
            RailRuntime.bind(world, controller, engine.getUuid(), cargo == null ? List.of() : List.of(cargo.getUuid()));
            RailRuntime.addStop(world, controller, target, new RailWait(RailWait.Kind.TIME, 20, "")); RailRuntime.paused(world, controller, false);
        }
        void step() { runtime.beginTick(++cycle); RailRuntime.tick(world, runtime); engine.tick(); if (cargo != null) cargo.tick(); }
        void drive(int ticks) { for (int i = 0; i < ticks; i++) step(); }
        void awaitPermit() { for (int i = 0; i < 100 && state().permit == null; i++) step(); context.assertTrue(state().permit != null, "No paid rail permit: " + RailRuntime.inspect(world, controller)); }
        @Override public void close() throws Exception {
            try { RailRuntime.unbind(world, controller); }
            finally {
                engine.discard(); if (cargo != null) { cargo.clear(); cargo.discard(); }
                for (BlockPos pos : List.of(controller, target)) { if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); RailRuntime.reloadStation(world, pos); }
            }
        }
    }
}
