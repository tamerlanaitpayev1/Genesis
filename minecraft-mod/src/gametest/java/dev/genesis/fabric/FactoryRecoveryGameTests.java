package dev.genesis.fabric;

import dev.genesis.fabric.factory.*;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

public final class FactoryRecoveryGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void largeItemComponentsUseNativeNbtInsteadOfOneOversizedString(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = SettlementFixture.prepare(context);
        try {
            var entity = machine(context, pos);
            for (int i = 0; i < 27; i++) {
                var book = new ItemStack(Items.BOOK);
                book.set(DataComponentTypes.CUSTOM_NAME, Text.literal("item-" + i + "-" + "a".repeat(5000)));
                entity.setStack(i, book);
            }
            var before = entity.snapshot();
            context.assertTrue(before.encode(world.getRegistryManager()).length() > 65_535, "Large-component fixture did not exceed one NBT string");
            var tag = entity.createNbtWithIdentifyingData(world.getRegistryManager());
            var bytes = new java.io.ByteArrayOutputStream();
            net.minecraft.nbt.NbtIo.write(tag, new java.io.DataOutputStream(bytes));
            var restored = net.minecraft.block.entity.BlockEntity.createFromNbt(pos, world.getBlockState(pos), tag, world.getRegistryManager());
            context.assertTrue(bytes.size() > 65_535 && restored instanceof FactoryNodeEntity
                    && ((FactoryNodeEntity) restored).snapshot().sameAs(before), "Native save truncated or rejected large combined inventory metadata");
            context.complete();
        } finally { clear(context, pos); }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void interruptedCargoAndFluidWriteRecoversExactlyOnceWithProtectedEndpoints(TestContext context) throws Exception {
        var world = context.getWorld(); var first = SettlementFixture.prepare(context); var second = first.east();
        Path path = path(context, "interrupted");
        FactorySession session = null;
        try {
            var a = machine(context, first); var b = machine(context, second);
            var originalA = a.snapshot(); var originalB = b.snapshot();
            var named = new ItemStack(Items.COPPER_INGOT, 7); named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("Cargo 42"));
            originalA.items.set(0, named); originalA.fluids.put("genesis:water", 120); originalA.energy = 500;
            a.restore(originalA);
            session = FactorySession.open(world, path); session.close();
            var afterA = originalA.copy(); afterA.items.get(0).decrement(3); afterA.fluids.put("genesis:water", 80); afterA.energy = 460;
            var afterB = originalB.copy(); afterB.items.set(0, named.copyWithCount(3)); afterB.fluids.put("genesis:water", 40);
            var journal = WorldTransactionStore.open(path); var global = journal.state(); global.addProperty("operations", 1);
            String keyA = FactorySession.key("node", first), keyB = FactorySession.key("node", second);
            try {
                journal.transact(global, List.of(
                        new WorldTransactionStore.Change(keyA, originalA.encode(world.getRegistryManager()), afterA.encode(world.getRegistryManager())),
                        new WorldTransactionStore.Change(keyB, originalB.encode(world.getRegistryManager()), afterB.encode(world.getRegistryManager()))),
                        new WorldTransactionStore.WorldAccess() {
                            public String read(String key) { return (key.equals(keyA) ? a : b).snapshot().encode(world.getRegistryManager()); }
                            public void write(String key, String value) throws IOException {
                                if (key.equals(keyB)) throw new IOException("Injected destination interruption");
                                a.restore(FactoryNodeState.decode(value, world.getRegistryManager()));
                            }
                            public void flush() { }
                        });
                throw new AssertionError("Fault injection not reached");
            } catch (IOException expected) { context.assertTrue(expected.getMessage().contains("Injected"), "Unexpected fixture failure"); }
            session = FactorySession.open(world, path);
            context.assertTrue(session.pending() && LiveInventoryProtection.isProtected(a) && LiveInventoryProtection.isProtected(b), "Pending cargo did not freeze both native inventories");
            context.assertTrue(!world.breakBlock(first, true) && world.getBlockEntity(first) == a, "Pending source was breakable");
            world.savingDisabled = true;
            try { session.recover(); throw new AssertionError("Disabled saving checkpointed pending cargo"); }
            catch (IOException expected) { context.assertTrue(session.pending(), "Failed flush discarded pending cargo"); }
            finally { world.savingDisabled = false; }
            session.recover(); session.close();
            for (int reopen = 0; reopen < 2; reopen++) {
                session = FactorySession.open(world, path); session.recover();
                context.assertTrue(a.snapshot().items.get(0).getCount() == 4 && b.snapshot().items.get(0).getCount() == 3
                        && ItemStack.areItemsAndComponentsEqual(b.snapshot().items.get(0), named), "Cargo replay lost, duplicated or changed components");
                context.assertTrue(a.snapshot().fluids.get("genesis:water") == 80 && b.snapshot().fluids.get("genesis:water") == 40
                        && a.snapshot().energy == 460, "Recovery duplicated fluid or energy");
                context.assertTrue(!session.pending() && !LiveInventoryProtection.isBound(world, first)
                        && !WorldMutationProtection.isProtected(world, second), "Successful checkpoint did not release endpoints");
                session.close();
            }
            context.complete();
        } finally {
            world.savingDisabled = false;
            if (session != null) session.close();
            WorldMutationProtection.release(world, path.toAbsolutePath().normalize().toString());
            LiveInventoryProtection.unbind(world, first); LiveInventoryProtection.unbind(world, second);
            clear(context, first, second);
        }
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void nativeNbtRoundTripPauseAndUnloadedPositionPreserveFactoryCargo(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = SettlementFixture.prepare(context); var target = pos.east();
        try (var session = FactorySession.open(world, path(context, "pause-nbt"))) {
            var source = machine(context, pos); var destination = machine(context, target);
            var state = source.snapshot(); state.items.set(0, new ItemStack(Items.RAW_IRON, 3));
            state.fluids.put("genesis:water", 17); state.energy = 39; state.productivityProgress = 7;
            state.job = "held"; state.readyAt = Math.max(0, world.getTime()) + 200;
            source.restore(state);
            var encoded = source.createNbtWithIdentifyingData(world.getRegistryManager());
            var restored = net.minecraft.block.entity.BlockEntity.createFromNbt(pos, world.getBlockState(pos), encoded, world.getRegistryManager());
            context.assertTrue(restored instanceof FactoryNodeEntity
                    && ((FactoryNodeEntity) restored).snapshot().encode(world.getRegistryManager()).equals(state.encode(world.getRegistryManager())),
                    "Native chunk NBT did not retain identity, exact cargo, fluids, task and productivity");
            session.track(pos); session.pause(true); cycle(session);
            context.assertTrue(source.getStack(0).getCount() == 3 && destination.isEmpty(), "Pause moved factory cargo");
            session.pause(false); cycle(session);
            context.assertTrue(source.getStack(0).getCount() == 2 && destination.getStack(6).getCount() == 1
                    && destination.getStack(0).isEmpty(), "Resume did not perform one bounded head-to-tail hop");
            BlockPos remote = new BlockPos(28_000_000, pos.getY(), 28_000_000);
            context.assertTrue(!world.isChunkLoaded(remote), "Unloaded fixture is already loaded");
            session.track(remote); cycle(session);
            context.assertTrue(!world.isChunkLoaded(remote), "Factory forced an unavailable chunk to load");
            context.complete();
        } finally { clear(context, pos, target); }
    }

    private static FactoryNodeEntity machine(TestContext context, BlockPos pos) {
        context.getWorld().setBlockState(pos, FactoryContent.block("transport_belt").getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST));
        return (FactoryNodeEntity) context.getWorld().getBlockEntity(pos);
    }
    private static void cycle(FactorySession session) throws IOException { var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1); session.cycle(runtime); }
    private static Path path(TestContext context, String name) { return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory-tests/" + name + "-" + UUID.randomUUID() + ".json"); }
    private static void clear(TestContext context, BlockPos... positions) {
        for (var pos : positions) {
            if (context.getWorld().getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear();
            context.getWorld().setBlockState(pos, Blocks.AIR.getDefaultState());
        }
    }
}
