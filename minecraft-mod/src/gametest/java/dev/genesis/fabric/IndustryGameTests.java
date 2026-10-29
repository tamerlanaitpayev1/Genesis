package dev.genesis.fabric;

import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.industry.GeneratorBlockEntity;
import dev.genesis.fabric.industry.IndustryDirectionalBlock;
import dev.genesis.fabric.industry.IndustryNetwork;
import dev.genesis.fabric.industry.IndustrySession;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.BlockRenderType;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Paid production, finite reservoirs and exact transfers use actual Minecraft inventories. */
public final class IndustryGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void oilExtractionRefiningAndFuelReturnOneCanisterAcrossDoubleReload(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos pump = SettlementFixture.prepare(context), refinery = pump.east(2), generator = pump.east(4);
        try {
        machine(world, pump, IndustryContent.OIL_PUMP, Direction.EAST);
        machine(world, refinery, IndustryContent.REFINERY, Direction.EAST);
        machine(world, generator, IndustryContent.COAL_GENERATOR, Direction.EAST);
        world.setBlockState(pump.down(), IndustryContent.OIL_DEPOSIT.getDefaultState());
        wire(world, pump.south(), 5);
        var empty = barrel(world, pump.west());
        var crude = barrel(world, pump.east());
        var fuel = barrel(world, refinery.east());
        var returned = barrel(world, generator.east());
        empty.setStack(0, new ItemStack(IndustryContent.EMPTY_CANISTER, 2));
        fuel.setStack(0, new ItemStack(Items.COAL));
        Path path = path(context, "oil-cycle");
        var session = IndustrySession.open(world, path);
        session.track(generator, false); session.track(pump, false); session.track(refinery, false);
        cycle(session);
        context.assertTrue(world.getBlockState(pump.down()).isOf(Blocks.STONE), "Pump did not consume its finite deposit");
        context.assertTrue(count(empty, IndustryContent.EMPTY_CANISTER) == 1 && count(crude, IndustryContent.CRUDE_OIL_CANISTER) == 0
                        && count(fuel, IndustryContent.FUEL_CANISTER) == 1 && count(fuel, Items.COAL) == 0,
                "Oil chain did not spend one canister, one deposit and the initial coal");
        context.assertTrue(session.energyAt(generator) == 6800 && session.operations() == 3,
                "Oil chain did not pay 400 extraction and 800 refining energy");
        cycle(session);
        context.assertTrue(count(fuel, IndustryContent.FUEL_CANISTER) == 0 && count(returned, IndustryContent.EMPTY_CANISTER) == 1
                        && session.energyAt(generator) == 22800 && session.operations() == 4,
                "Burning refined fuel did not return exactly one empty canister");
        session.close();
        for (int reopen = 0; reopen < 2; reopen++) {
            session = IndustrySession.open(world, path);
            session.track(pump, false); session.track(refinery, false);
            cycle(session);
            context.assertTrue(session.energyAt(generator) == 22800 && session.operations() == 4
                            && count(empty, IndustryContent.EMPTY_CANISTER) == 1 && count(returned, IndustryContent.EMPTY_CANISTER) == 1
                            && count(fuel, IndustryContent.FUEL_CANISTER) == 0 && world.getBlockState(pump.down()).isOf(Blocks.STONE),
                    "Reload duplicated fuel, canisters, stored energy or an exhausted deposit");
            session.close();
        }
        context.complete();
        } finally {
            removeMachines(world, pump, refinery, generator);
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void uraniumProcessingWaitsForWireAndOutputCapacityWithoutSpendingInput(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos furnace = SettlementFixture.prepare(context), generator = furnace.east(4);
        try {
        machine(world, furnace, IndustryContent.ELECTRIC_FURNACE, Direction.EAST);
        machine(world, generator, IndustryContent.COAL_GENERATOR, Direction.EAST);
        wire(world, furnace.south(), 5);
        BlockPos gap = furnace.add(2, 0, 1);
        world.setBlockState(gap, Blocks.AIR.getDefaultState());
        var input = barrel(world, furnace.west()); var output = barrel(world, furnace.east());
        var fuel = barrel(world, generator.west());
        input.setStack(0, new ItemStack(IndustryContent.RAW_URANIUM, 2));
        fuel.setStack(0, new ItemStack(Items.CHARCOAL));
        var session = IndustrySession.open(world, path(context, "uranium-wire"));
        session.track(generator, false); session.track(furnace, false);
        cycle(session);
        context.assertTrue(session.energyAt(generator) == 8000 && count(input, IndustryContent.RAW_URANIUM) == 2
                        && count(output, IndustryContent.URANIUM_INGOT) == 0, "Broken cable transmitted power or consumed ore");
        world.setBlockState(gap, IndustryContent.CABLE.getDefaultState());
        for (int slot = 0; slot < output.size(); slot++) output.setStack(slot, new ItemStack(Items.COBBLESTONE, 64));
        cycle(session);
        context.assertTrue(session.energyAt(generator) == 8000 && count(input, IndustryContent.RAW_URANIUM) == 2,
                "Full output destroyed input or charged energy");
        output.setStack(0, ItemStack.EMPTY);
        cycle(session);
        context.assertTrue(session.energyAt(generator) == 7200 && count(input, IndustryContent.RAW_URANIUM) == 1
                        && count(output, IndustryContent.URANIUM_INGOT) == 1, "Uranium processing must spend one ore and 800 energy");
        var named = new ItemStack(IndustryContent.RAW_URANIUM);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Reserved sample"));
        input.setStack(0, named);
        cycle(session);
        context.assertTrue(input.getStack(0).getCount() == 1 && ItemStack.areEqual(input.getStack(0), named) && session.energyAt(generator) == 7200,
                "Machine consumed a named sample or discarded its components");
        session.close();
        context.complete();
        } finally {
            removeMachines(world, furnace, generator);
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void conveyorPreservesComponentsHandlesPartialCapacityAndStopsOnLoop(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos first = SettlementFixture.prepare(context), turn = first.east(2);
        try {
        machine(world, first, IndustryContent.CONVEYOR, Direction.EAST);
        machine(world, first.east(), IndustryContent.CONVEYOR, Direction.EAST);
        machine(world, turn, IndustryContent.CONVEYOR, Direction.SOUTH);
        var input = barrel(world, first.west()); var output = barrel(world, turn.south());
        var named = new ItemStack(Items.RAW_IRON, 12);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Survey sample A"));
        named.set(DataComponentTypes.MAX_STACK_SIZE, 99);
        input.setStack(0, named.copy());
        for (int slot = 0; slot < output.size(); slot++) output.setStack(slot, new ItemStack(Items.COBBLESTONE, 64));
        output.setStack(0, named.copyWithCount(63));
        Path path = path(context, "belt-capacity");
        var session = IndustrySession.open(world, path);
        session.track(first, false);
        world.setBlockState(turn.up(), Blocks.REDSTONE_BLOCK.getDefaultState());
        cycle(session);
        context.assertTrue(input.getStack(0).getCount() == 12 && output.getStack(0).getCount() == 63 && session.operations() == 0,
                "A powered intermediate belt segment did not pause the complete transfer route");
        world.setBlockState(turn.up(), Blocks.AIR.getDefaultState());
        cycle(session);
        context.assertTrue(input.getStack(0).getCount() == 11 && output.getStack(0).getCount() == 64
                        && output.getStack(0).getMaxCount() == 99
                        && ItemStack.areItemsAndComponentsEqual(input.getStack(0), output.getStack(0)),
                "Partial belt transfer changed components or exceeded the barrel's 64-item cap for a custom 99-item stack");
        cycle(session);
        context.assertTrue(input.getStack(0).getCount() == 11 && session.operations() == 1, "Full belt endpoint lost or duplicated cargo");
        output.setStack(1, ItemStack.EMPTY);
        cycle(session);
        context.assertTrue(input.getStack(0).getCount() == 3 && output.getStack(1).getCount() == 8
                        && ItemStack.areItemsAndComponentsEqual(output.getStack(1), named), "Belt exceeded its eight-item batch or lost item metadata");
        machine(world, first.east(), IndustryContent.CONVEYOR, Direction.WEST);
        cycle(session);
        context.assertTrue(input.getStack(0).getCount() == 3 && session.operations() == 2, "Cyclic belt route moved items");
        session.close();
        session = IndustrySession.open(world, path);
        session.track(first, false);
        cycle(session);
        context.assertTrue(input.getStack(0).getCount() == 3 && output.getStack(1).getCount() == 8 && session.operations() == 2,
                "Reopening a belt journal replayed an already committed transfer");
        session.close();
        context.complete();
        } finally {
            removeMachines(world, first, first.east(), turn);
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void interruptedInventoryWriteRecoversOnceAndFlushFailureRetainsJournal(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos origin = SettlementFixture.prepare(context);
        var input = barrel(world, origin.west()); var output = barrel(world, origin.east());
        input.setStack(0, new ItemStack(Items.COPPER_INGOT, 10));
        Path path = path(context, "recovery");
        var initial = IndustrySession.open(world, path); initial.close();
        var journal = WorldTransactionStore.open(path);
        String sourceKey = key(origin.west()), targetKey = key(origin.east());
        var sourceAfter = contents(input); sourceAfter.get(0).decrement(8);
        var targetAfter = contents(output); targetAfter.set(0, new ItemStack(Items.COPPER_INGOT, 8));
        var state = journal.state(); state.addProperty("operations", 1);
        try {
            journal.transact(state, List.of(
                    new WorldTransactionStore.Change(sourceKey, encode(world, contents(input)), encode(world, sourceAfter)),
                    new WorldTransactionStore.Change(targetKey, encode(world, contents(output)), encode(world, targetAfter))),
                    new WorldTransactionStore.WorldAccess() {
                        @Override public String read(String key) { return encode(world, contents(key.equals(sourceKey) ? input : output)); }
                        @Override public void write(String key, String value) throws IOException {
                            if (key.equals(targetKey)) throw new IOException("Injected interruption after source write");
                            try {
                                var slots = DefaultedList.ofSize(input.size(), ItemStack.EMPTY);
                                Inventories.readNbt(StringNbtReader.parse(value), slots, world.getRegistryManager());
                                for (int i = 0; i < slots.size(); i++) input.setStack(i, slots.get(i));
                                input.markDirty();
                            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) { throw new IOException(exception); }
                        }
                        @Override public void flush() { }
                    });
            throw new AssertionError("Interruption injection was not reached");
        } catch (IOException expected) {
            context.assertTrue(expected.getMessage().contains("Injected interruption"), "Unexpected journal setup failure");
        }
        context.assertTrue(count(input, Items.COPPER_INGOT) == 2 && count(output, Items.COPPER_INGOT) == 0,
                "Fixture did not interrupt between the two absolute inventory writes");
        String conflictingOwner = "industry-recovery-conflict-" + UUID.randomUUID();
        WorldMutationProtection.bind(world, origin.east(), conflictingOwner);
        try {
            try {
                IndustrySession.open(world, path);
                throw new AssertionError("Recovery opened despite a foreign pending-block lease");
            } catch (IOException expected) {
                context.assertTrue(!WorldMutationProtection.isProtected(world, origin.west())
                                && !LiveInventoryProtection.isBound(world, origin.west())
                                && !LiveInventoryProtection.isBound(world, origin.east()),
                        "Rejected recovery constructor acquired partial protection leases");
            }
        } finally { WorldMutationProtection.release(world, conflictingOwner); }
        var recovered = IndustrySession.open(world, path);
        context.assertTrue(recovered.pending() && LiveInventoryProtection.isFrozen(world, origin.west())
                        && LiveInventoryProtection.isFrozen(world, origin.east()), "Recovery did not freeze both incomplete endpoints");
        recovered.close();
        recovered = IndustrySession.open(world, path);
        context.assertTrue(recovered.pending() && LiveInventoryProtection.isFrozen(world, origin.west())
                        && LiveInventoryProtection.isFrozen(world, origin.east()),
                "Reopening the same pending journal did not retain its existing protection leases");
        var field = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var failure = (java.util.concurrent.atomic.AtomicReference<IOException>) field.get(world.getServer());
        failure.set(new IOException("Injected industry checkpoint failure"));
        try {
            recovered.recover();
            throw new AssertionError("Checkpoint failure was not observed");
        } catch (IOException expected) {
            context.assertTrue(recovered.pending(), "Failed world flush discarded the authoritative journal");
        } finally { failure.set(null); }
        context.assertTrue(count(input, Items.COPPER_INGOT) == 2 && count(output, Items.COPPER_INGOT) == 8,
                "First recovery did not apply the missing absolute output");
        context.assertTrue(recovered.recover() && !recovered.pending() && recovered.operations() == 1,
                "Second recovery did not checkpoint the same transfer");
        recovered.close();
        for (int retry = 0; retry < 2; retry++) {
            recovered = IndustrySession.open(world, path);
            context.assertTrue(recovered.recover() && recovered.operations() == 1
                            && count(input, Items.COPPER_INGOT) == 2 && count(output, Items.COPPER_INGOT) == 8,
                    "Repeated reopen/recovery duplicated or lost the interrupted transfer");
            recovered.close();
        }
        context.assertTrue(!LiveInventoryProtection.isBound(world, origin.west()) && !LiveInventoryProtection.isBound(world, origin.east()),
                "Successful recovery left the player's containers frozen");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void networksRejectUnloadedChunksAndOversizedPowerGraphs(TestContext context) {
        var world = context.getWorld();
        BlockPos unknown = new BlockPos(760008, 80, 760008);
        context.assertTrue(!world.isChunkLoaded(unknown), "Unloaded fixture is already loaded");
        var unavailable = IndustryNetwork.power(world, unknown);
        context.assertTrue(!unavailable.complete() && unavailable.nodes() == 0
                        && IndustryNetwork.beltOutput(world, unknown) == null && !world.isChunkLoaded(unknown),
                "Network search loaded an unavailable chunk or invented a usable route");
        BlockPos origin = SettlementFixture.prepare(context);
        for (int x = 0; x < 6; x++) for (int y = 0; y < 6; y++) for (int z = 0; z < 6; z++) {
            world.setBlockState(origin.add(x, y, z), IndustryContent.CABLE.getDefaultState());
        }
        var oversized = IndustryNetwork.power(world, origin);
        context.assertTrue(!oversized.complete() && oversized.nodes() == IndustryNetwork.MAX_NODES,
                "Power traversal exceeded its fixed cap or accepted a partially observed network");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void replacedGeneratorCannotRecoverItsPredecessorsChargeAfterDoubleOpen(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos generator = SettlementFixture.prepare(context);
        try {
            machine(world, generator, IndustryContent.COAL_GENERATOR, Direction.EAST);
            var input = barrel(world, generator.west());
            input.setStack(0, new ItemStack(Items.COAL));
            Path path = path(context, "generator-identity");
            var session = IndustrySession.open(world, path);
            session.track(generator, false);
            cycle(session);
            context.assertTrue(session.energyAt(generator) == 8000 && count(input, Items.COAL) == 0,
                    "Original generator did not persist its paid energy");
            var original = (GeneratorBlockEntity) world.getBlockEntity(generator);
            UUID originalIdentity = original.identity();
            var restored = (GeneratorBlockEntity) BlockEntity.createFromNbt(generator, world.getBlockState(generator),
                    original.createNbtWithIdentifyingData(world.getRegistryManager()), world.getRegistryManager());
            context.assertTrue(restored != null && restored.identity().equals(originalIdentity),
                    "Normal block-entity NBT reload changed the generator placement identity");
            session.close();

            world.setBlockState(generator, Blocks.AIR.getDefaultState());
            machine(world, generator, IndustryContent.COAL_GENERATOR, Direction.EAST);
            var replacement = (GeneratorBlockEntity) world.getBlockEntity(generator);
            context.assertTrue(!replacement.identity().equals(originalIdentity), "Replacement reused the removed generator's identity");
            context.assertTrue(world.getBlockState(generator).getRenderType() == BlockRenderType.MODEL
                            && IndustryContent.COAL_GENERATOR.getTicker(world, world.getBlockState(generator), IndustryContent.GENERATOR_BLOCK_ENTITY) == null,
                    "Identity persistence introduced a special renderer or per-block ticker");
            for (int reopen = 0; reopen < 2; reopen++) {
                session = IndustrySession.open(world, path);
                session.track(generator, false);
                cycle(session);
                context.assertTrue(session.energyAt(generator) == 0 && session.operations() == 1
                                && count(input, Items.COAL) == 0,
                        "Stale journal revived the removed generator's charge in its replacement");
                session.close();
            }
            input.setStack(0, new ItemStack(Items.COAL));
            session = IndustrySession.open(world, path);
            session.track(generator, false);
            cycle(session);
            context.assertTrue(session.energyAt(generator) == 8000 && session.operations() == 2
                            && count(input, Items.COAL) == 0,
                    "Replacement could not acquire a new charge from newly paid fuel");
            session.close();
            context.complete();
        } finally {
            removeMachines(world, generator);
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void wrenchRotatesWithoutReplacingGeneratorAndSpendsExactDurability(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos generator = SettlementFixture.prepare(context);
        try {
            machine(world, generator, IndustryContent.COAL_GENERATOR, Direction.NORTH);
            var input = barrel(world, generator.south());
            var output = barrel(world, generator.north());
            input.setStack(0, new ItemStack(Items.COAL));
            output.setStack(0, new ItemStack(Items.DIAMOND, 3));
            Path path = path(context, "wrench");
            var session = IndustrySession.open(world, path);
            session.track(generator, false);
            cycle(session);
            var generatorEntity = (GeneratorBlockEntity) world.getBlockEntity(generator);
            UUID identity = generatorEntity.identity();
            String inputBefore = encode(world, contents(input)), outputBefore = encode(world, contents(output));
            var player = context.createMockPlayer(GameMode.SURVIVAL);
            var wrench = new ItemStack(IndustryContent.WRENCH);
            player.setStackInHand(Hand.MAIN_HAND, wrench);
            var hit = new BlockHitResult(Vec3d.ofCenter(generator), Direction.UP, generator, false);
            var usage = new ItemUsageContext(world, player, Hand.MAIN_HAND, wrench, hit);
            for (int turns = 1; turns <= 4; turns++) {
                context.assertTrue(IndustryContent.WRENCH.useOnBlock(usage) == ActionResult.CONSUME,
                        "Server wrench use did not consume the interaction");
                context.assertTrue(wrench.getDamage() == turns && wrench.getMaxDamage() == 128,
                        "Wrench did not spend exactly one of its 128 durability per turn");
                context.assertTrue(world.getBlockEntity(generator) == generatorEntity
                                && generatorEntity.identity().equals(identity), "Rotation replaced generator placement identity");
            }
            context.assertTrue(world.getBlockState(generator).get(IndustryDirectionalBlock.FACING) == Direction.NORTH,
                    "Four clockwise turns did not restore the original machine direction");
            context.assertTrue(inputBefore.equals(encode(world, contents(input))) && outputBefore.equals(encode(world, contents(output))),
                    "Wrench rotation changed neighboring inventories");
            var barrelHit = new BlockHitResult(Vec3d.ofCenter(generator.north()), Direction.UP, generator.north(), false);
            context.assertTrue(IndustryContent.WRENCH.useOnBlock(new ItemUsageContext(world, player, Hand.MAIN_HAND, wrench, barrelHit)) == ActionResult.PASS
                            && wrench.getDamage() == 4 && outputBefore.equals(encode(world, contents(output))),
                    "Wrench modified an ordinary barrel or charged durability for an unsupported block");
            session.close();
            session = IndustrySession.open(world, path);
            session.track(generator, false);
            cycle(session);
            context.assertTrue(session.energyAt(generator) == 8000 && session.operations() == 1,
                    "Rotating and reopening the generator lost or duplicated its paid charge");
            session.close();
            var worn = new ItemStack(IndustryContent.WRENCH);
            worn.setDamage(127);
            player.setStackInHand(Hand.MAIN_HAND, worn);
            context.assertTrue(IndustryContent.WRENCH.useOnBlock(new ItemUsageContext(world, player, Hand.MAIN_HAND, worn, hit)) == ActionResult.CONSUME
                            && worn.isEmpty() && world.getBlockState(generator).get(IndustryDirectionalBlock.FACING) == Direction.EAST,
                    "The final paid turn did not rotate once and break the exhausted wrench");
            context.complete();
        } finally {
            removeMachines(world, generator);
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void redstonePausesFuelProcessingAndTransfersThenResumesPaidWork(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos furnace = SettlementFixture.prepare(context), generator = furnace.east(4), belt = furnace.north(5);
        try {
            machine(world, furnace, IndustryContent.ELECTRIC_FURNACE, Direction.EAST);
            machine(world, generator, IndustryContent.COAL_GENERATOR, Direction.EAST);
            machine(world, belt, IndustryContent.CONVEYOR, Direction.EAST);
            wire(world, furnace.south(), 5);
            var raw = barrel(world, furnace.west()); var smelted = barrel(world, furnace.east());
            var fuel = barrel(world, generator.west());
            var beltInput = barrel(world, belt.west()); var beltOutput = barrel(world, belt.east());
            raw.setStack(0, new ItemStack(Items.RAW_IRON, 2));
            fuel.setStack(0, new ItemStack(Items.COAL, 2));
            beltInput.setStack(0, new ItemStack(Items.COPPER_INGOT, 10));
            for (BlockPos pos : new BlockPos[]{generator, furnace, belt}) world.setBlockState(pos.up(), Blocks.REDSTONE_BLOCK.getDefaultState());
            var session = IndustrySession.open(world, path(context, "redstone-control"));
            session.track(generator, false); session.track(furnace, false); session.track(belt, false);
            cycle(session);
            context.assertTrue(session.operations() == 0 && session.energyAt(generator) == 0
                            && count(fuel, Items.COAL) == 2 && count(raw, Items.RAW_IRON) == 2
                            && count(beltInput, Items.COPPER_INGOT) == 10,
                    "Redstone pause burned fuel, processed an ingredient or transferred cargo");
            world.setBlockState(generator.up(), Blocks.AIR.getDefaultState());
            cycle(session);
            context.assertTrue(session.energyAt(generator) == 8000 && session.operations() == 1 && count(fuel, Items.COAL) == 1
                            && count(raw, Items.RAW_IRON) == 2 && count(beltInput, Items.COPPER_INGOT) == 10,
                    "Resuming only the generator also resumed paused consumers");
            world.setBlockState(generator.up(), Blocks.REDSTONE_BLOCK.getDefaultState());
            world.setBlockState(furnace.up(), Blocks.AIR.getDefaultState());
            world.setBlockState(belt.up(), Blocks.AIR.getDefaultState());
            cycle(session);
            context.assertTrue(session.energyAt(generator) == 7600 && session.operations() == 3 && count(fuel, Items.COAL) == 1
                            && count(smelted, Items.IRON_INGOT) == 1 && count(beltOutput, Items.COPPER_INGOT) == 8,
                    "Consumers could not use paid stored energy while fuel generation remained paused");
            world.setBlockState(generator.up(), Blocks.AIR.getDefaultState());
            cycle(session);
            context.assertTrue(session.energyAt(generator) == 15200 && session.operations() == 6 && count(fuel, Items.COAL) == 0
                            && count(raw, Items.RAW_IRON) == 0 && count(smelted, Items.IRON_INGOT) == 2
                            && count(beltInput, Items.COPPER_INGOT) == 0 && count(beltOutput, Items.COPPER_INGOT) == 10,
                    "Removing redstone did not resume the remaining exact paid operations");
            session.close();
            context.complete();
        } finally {
            removeMachines(world, furnace, generator, belt);
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void leaseConflictBeforeJournalIntentReleasesOnlyItsOwnFreezes(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos belt = SettlementFixture.prepare(context);
        String otherOwner = "industry-test-owner-" + UUID.randomUUID();
        try {
            machine(world, belt, IndustryContent.CONVEYOR, Direction.EAST);
            var input = barrel(world, belt.west()); var output = barrel(world, belt.east());
            input.setStack(0, new ItemStack(Items.COPPER_INGOT, 10));
            var session = IndustrySession.open(world, path(context, "lease-conflict"));
            session.track(belt, false);
            WorldMutationProtection.bind(world, belt.east(), otherOwner);
            try {
                cycle(session);
                throw new AssertionError("Foreign destination lease was not rejected");
            } catch (IllegalStateException expected) {
                context.assertTrue(expected.getMessage().contains("Another journal owns block"), "Unexpected pre-intent failure");
            }
            context.assertTrue(!session.pending() && session.operations() == 0 && session.failure() != null
                            && count(input, Items.COPPER_INGOT) == 10 && count(output, Items.COPPER_INGOT) == 0,
                    "A lease conflict persisted an intent or changed actual resources");
            context.assertTrue(!LiveInventoryProtection.isBound(world, belt.west())
                            && !LiveInventoryProtection.isBound(world, belt.east())
                            && !WorldMutationProtection.isProtected(world, belt.west())
                            && WorldMutationProtection.isProtected(world, belt.east()),
                    "Failed pre-intent acquisition leaked its own freezes or released the foreign lease");
            WorldMutationProtection.release(world, otherOwner);
            context.assertTrue(session.recover(), "An empty journal could not resume after the conflict was removed");
            cycle(session);
            context.assertTrue(session.operations() == 1 && count(input, Items.COPPER_INGOT) == 2 && count(output, Items.COPPER_INGOT) == 8,
                    "Resuming after the pre-intent failure duplicated or skipped the paid transfer");
            session.close();
            context.complete();
        } finally {
            WorldMutationProtection.release(world, otherOwner);
            removeMachines(world, belt);
        }
    }

    private static void cycle(IndustrySession session) throws IOException {
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced());
        runtime.beginTick(1);
        session.cycle(runtime);
    }
    private static void machine(ServerWorld world, BlockPos pos, Block block, Direction direction) {
        world.setBlockState(pos, block.getDefaultState().with(IndustryDirectionalBlock.FACING, direction));
    }
    private static void removeMachines(ServerWorld world, BlockPos... positions) {
        for (BlockPos pos : positions) world.setBlockState(pos, Blocks.AIR.getDefaultState());
    }
    private static void wire(ServerWorld world, BlockPos start, int count) {
        for (int i = 0; i < count; i++) world.setBlockState(start.east(i), IndustryContent.CABLE.getDefaultState());
    }
    private static BarrelBlockEntity barrel(ServerWorld world, BlockPos pos) {
        world.setBlockState(pos, Blocks.BARREL.getDefaultState());
        return (BarrelBlockEntity) world.getBlockEntity(pos);
    }
    private static int count(BarrelBlockEntity barrel, Item item) {
        int total = 0;
        for (int i = 0; i < barrel.size(); i++) if (barrel.getStack(i).isOf(item)) total += barrel.getStack(i).getCount();
        return total;
    }
    private static Path path(TestContext context, String name) {
        return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT)
                .resolve("genesis/gametest-industry-" + name + "-" + UUID.randomUUID() + ".json");
    }
    private static String key(BlockPos pos) { return "inventory/" + pos.getX() + "/" + pos.getY() + "/" + pos.getZ(); }
    private static DefaultedList<ItemStack> contents(BarrelBlockEntity barrel) {
        var slots = DefaultedList.ofSize(barrel.size(), ItemStack.EMPTY);
        for (int i = 0; i < slots.size(); i++) slots.set(i, barrel.getStack(i).copy());
        return slots;
    }
    private static String encode(ServerWorld world, DefaultedList<ItemStack> contents) {
        var nbt = new NbtCompound(); Inventories.writeNbt(nbt, contents, world.getRegistryManager()); return nbt.toString();
    }
}
