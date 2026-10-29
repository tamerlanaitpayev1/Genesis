package dev.genesis.fabric;

import dev.genesis.fabric.live.CheckedWorldFlush;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.fabric.physics.PhysicsObservation;
import dev.genesis.fabric.physics.PhysicsSession;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.piston.PistonHandler;
import net.minecraft.entity.ItemEntity;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.world.explosion.Explosion;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Real block moves use no item entities and recover absolute source/destination states exactly once. */
public final class PhysicsGameTests implements FabricGameTest {
    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void unsupportedBeamFallsInsideItsWatchZoneAndReloadDoesNotDuplicateBlocks(TestContext context) throws IOException {
        BlockPos floor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos center = floor.up(3);
        for (int x = 0; x < 3; x++) world.setBlockState(center.east(x), Blocks.OAK_LOG.getDefaultState());
        // This equally unsupported block is explicitly outside the selected zone.
        world.setBlockState(center.west(6), Blocks.OAK_LOG.getDefaultState());
        Path path = path(context, "beam");
        PhysicsSession session = PhysicsSession.open(world, path);
        session.watch(center, 4);
        run(session, 120);
        context.assertTrue(session.moves() == 3, "The three-block beam did not fall exactly once: " + session.status());
        for (int x = 0; x < 3; x++) context.assertTrue(world.getBlockState(center.east(x)).isAir()
                        && world.getBlockState(floor.east(x)).isOf(Blocks.OAK_LOG), "Falling beam lost a block or failed to land");
        context.assertTrue(world.getBlockState(center.west(6)).isOf(Blocks.OAK_LOG), "Physics changed a block outside its explicit watch zone");
        session.close();
        for (int reload = 0; reload < 2; reload++) {
            session = PhysicsSession.open(world, path); run(session, 20);
            context.assertTrue(session.moves() == 3 && !session.pending(), "Reload repeated a physical block move");
            session.close();
        }
        context.assertTrue(world.getEntitiesByClass(ItemEntity.class, new Box(center).expand(8), item -> true).isEmpty(),
                "Physics generated a duplicate item entity");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void heavyStoneOverloadsTimberButTheSameBeamRestsOnMetal(TestContext context) throws IOException {
        BlockPos base = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos anchor = base.up(2);
        world.setBlockState(base, Blocks.DIRT.getDefaultState());
        world.setBlockState(base.up(), Blocks.DIRT.getDefaultState());
        world.setBlockState(anchor, Blocks.IRON_BLOCK.getDefaultState());
        for (int x = 1; x <= 3; x++) world.setBlockState(anchor.east(x), Blocks.STONE.getDefaultState());
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1);
        var supported = PhysicsObservation.inspect(world, anchor, 4, anchor, runtime);
        context.assertTrue(supported.complete() && supported.load().stable(), "Metal failed to carry a twenty-unit structure");
        PhysicsSession session = PhysicsSession.open(world, path(context, "overload"));
        session.watch(anchor, 4); run(session, 40);
        context.assertTrue(session.moves() == 0, "A grounded metal beam moved without overload");
        world.setBlockState(anchor, Blocks.OAK_LOG.getDefaultState());
        runtime.beginTick(2);
        var overloaded = PhysicsObservation.inspect(world, anchor, 4, anchor, runtime);
        context.assertTrue(overloaded.complete() && overloaded.load().overloaded().contains(PhysicsObservation.cell(anchor))
                        && overloaded.load().loads().get(PhysicsObservation.cell(anchor)) == 14,
                "The real timber support did not account for its own and its three dependent stone masses");
        run(session, 120);
        context.assertTrue(session.moves() == 3 && world.getBlockState(anchor).isOf(Blocks.OAK_LOG),
                "The overloaded beam did not release its three stones while preserving the grounded support: " + session.status());
        for (int x = 1; x <= 3; x++) context.assertTrue(world.getBlockState(base.east(x)).isOf(Blocks.STONE), "A falling stone disappeared");
        session.close(); context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void unknownConnectedBoundaryAndOversizedComponentNeverAuthorizeAPartialCollapse(TestContext context) {
        var world = context.getWorld();
        int chunkZ = 55000;
        world.getChunk(55000, chunkZ);
        int unknownX = 55001;
        while (unknownX < 55009 && world.isChunkLoaded(unknownX, chunkZ)) unknownX++;
        context.assertTrue(unknownX < 55009, "No unloaded frontier for physics fixture");
        BlockPos unknown = new BlockPos(unknownX * 16, 80, chunkZ * 16 + 8);
        BlockPos beam = unknown.west();
        world.setBlockState(beam, Blocks.OAK_LOG.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1);
        var incomplete = PhysicsObservation.inspect(world, beam, 4, beam, runtime);
        context.assertTrue(!incomplete.complete() && !world.isChunkLoaded(unknown)
                        && world.getBlockState(beam).isOf(Blocks.OAK_LOG), "An unloaded adjacent branch allowed collapse or forced loading");
        // A profile cap is an observation limit, never a reason to discard supporting structure.
        BlockPos stableChunk = beam.west(8);
        for (int dx = -3; dx <= 3; dx++) for (int dy = -3; dy <= 3; dy++) {
            world.setBlockState(stableChunk.add(dx, dy, 0), Blocks.OAK_PLANKS.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        }
        var small = new PerformanceRuntime(new PerformanceConfig("custom", 1024, 4, 4, 16, 32)); small.beginTick(1);
        var capped = PhysicsObservation.inspect(world, stableChunk, 4, stableChunk, small);
        context.assertTrue(!capped.complete() && capped.blocks().size() == 16,
                "The structural node cap silently truncated a connected component");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void partiallyAppliedBlockMoveRecoversOnceAndUnknownRecoveryWaitsWithoutChunkLoads(TestContext context) throws IOException {
        BlockPos floor = SettlementFixture.prepare(context);
        var world = context.getWorld();
        BlockPos source = floor.up(3), destination = floor;
        world.setBlockState(source, Blocks.OAK_LOG.getDefaultState());
        Path path = path(context, "recovery");
        PhysicsSession session = PhysicsSession.open(world, path); session.watch(floor.up(2), 4); session.close();
        CheckedWorldFlush.flush(world, List.of(source, destination));
        WorldTransactionStore store = WorldTransactionStore.open(path);
        var after = store.state(); after.addProperty("moves", 1);
        String air = NbtHelper.fromBlockState(Blocks.AIR.getDefaultState()).toString();
        String log = NbtHelper.fromBlockState(Blocks.OAK_LOG.getDefaultState()).toString();
        boolean interrupted = false;
        try {
            store.transact(after, List.of(new WorldTransactionStore.Change(key(source), log, air),
                    new WorldTransactionStore.Change(key(destination), air, log)), new WorldTransactionStore.WorldAccess() {
                @Override public String read(String key) { return NbtHelper.fromBlockState(world.getBlockState(key.equals(key(source)) ? source : destination)).toString(); }
                @Override public void write(String key, String value) throws IOException {
                    if (key.equals(key(destination))) throw new IOException("Injected stop after source removal");
                    world.setBlockState(source, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
                }
                @Override public void flush() { }
            });
        } catch (IOException expected) { interrupted = true; }
        context.assertTrue(interrupted && world.getBlockState(source).isAir() && world.getBlockState(destination).isAir(),
                "Fixture did not interrupt between source removal and destination placement");
        for (int reload = 0; reload < 2; reload++) {
            session = PhysicsSession.open(world, path);
            context.assertTrue(session.recover() && !session.pending() && session.moves() == 1
                            && world.getBlockState(source).isAir() && world.getBlockState(destination).isOf(Blocks.OAK_LOG),
                    "Absolute block recovery duplicated or lost a falling beam");
            session.close();
        }

        BlockPos remote = new BlockPos(760008, 80, 760008);
        Path unknownPath = path(context, "unknown-recovery");
        var unknownSession = PhysicsSession.open(world, unknownPath); unknownSession.watch(remote, 4); unknownSession.close();
        WorldTransactionStore unknownStore = WorldTransactionStore.open(unknownPath);
        var unknownAfter = unknownStore.state(); unknownAfter.addProperty("moves", 1);
        var fixture = new HashMap<String, String>(); fixture.put(key(remote), log); fixture.put(key(remote.down()), air);
        unknownStore.transact(unknownAfter, List.of(new WorldTransactionStore.Change(key(remote), log, air),
                new WorldTransactionStore.Change(key(remote.down()), air, log)), new WorldTransactionStore.WorldAccess() {
            @Override public String read(String key) { return fixture.get(key); }
            @Override public void write(String key, String value) { fixture.put(key, value); }
            @Override public void flush() { }
        });
        unknownSession = PhysicsSession.open(world, unknownPath);
        context.assertTrue(!world.isChunkLoaded(remote) && !unknownSession.recover() && unknownSession.pending()
                        && !world.isChunkLoaded(remote), "Physics recovery loaded unknown chunks or discarded pending movement");
        context.complete();
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 100)
    public void failedCheckpointProtectsBothBlocksFromBreaksEditsAndExplosionDropsUntilRecovery(TestContext context) throws Exception {
        BlockPos destination = SettlementFixture.prepare(context), source = destination.up(3);
        var world = context.getWorld();
        world.setBlockState(source, Blocks.OAK_LOG.getDefaultState());
        Path path = path(context, "protected-recovery");
        var created = PhysicsSession.open(world, path); created.watch(destination.up(2), 4); created.close();
        CheckedWorldFlush.flush(world, List.of(source, destination));
        WorldTransactionStore journal = WorldTransactionStore.open(path);
        var after = journal.state(); after.addProperty("moves", 1);
        String air = NbtHelper.fromBlockState(Blocks.AIR.getDefaultState()).toString();
        String log = NbtHelper.fromBlockState(Blocks.OAK_LOG.getDefaultState()).toString();
        journal.transact(after, List.of(new WorldTransactionStore.Change(key(source), log, air),
                new WorldTransactionStore.Change(key(destination), air, log)), new WorldTransactionStore.WorldAccess() {
            @Override public String read(String key) { return NbtHelper.fromBlockState(world.getBlockState(key.equals(key(source)) ? source : destination)).toString(); }
            @Override public void write(String key, String value) {
                world.setBlockState(key.equals(key(source)) ? source : destination,
                        value.equals(air) ? Blocks.AIR.getDefaultState() : Blocks.OAK_LOG.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            }
            @Override public void flush() { }
        });
        var session = PhysicsSession.open(world, path);
        var failureField = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure");
        failureField.setAccessible(true);
        @SuppressWarnings("unchecked") AtomicReference<IOException> failures = (AtomicReference<IOException>) failureField.get(world.getServer());
        IOException previous = failures.get();
        context.assertTrue(previous == null, "A real save failure preceded this fixture");
        boolean failed = false;
        failures.set(new IOException("Injected physics checkpoint failure"));
        try { session.recover(); }
        catch (IOException expected) { failed = true; }
        finally { failures.set(previous); }
        context.assertTrue(failed && session.pending() && WorldMutationProtection.isProtected(world, source)
                        && WorldMutationProtection.isProtected(world, destination), "Failed checkpoint released its block ownership");
        context.assertTrue(!world.breakBlock(destination, true), "Vanilla break emitted a recoverable block as loot");
        context.assertTrue(!world.setBlockState(destination, Blocks.AIR.getDefaultState())
                        && !world.setBlockState(source, Blocks.DIAMOND_BLOCK.getDefaultState()),
                "External edits changed a pending physics source or destination");
        context.assertTrue(!new PistonHandler(world, destination.west(), Direction.EAST, true).calculatePush(),
                "A piston prepared to copy the protected destination into a moving block entity");
        world.setBlockState(source.west(), Blocks.OAK_LOG.getDefaultState());
        context.assertTrue(!new PistonHandler(world, source.west(2), Direction.EAST, true).calculatePush(),
                "A piston prepared to fill the protected air source while its block remained pending");
        try (var ignored = WorldMutationProtection.permit("different-journal")) {
            context.assertTrue(!world.breakBlock(destination, true), "Another journal's permit bypassed ownership");
        }
        boolean ownershipRejected = false;
        try { WorldMutationProtection.bind(world, source, "different-journal"); }
        catch (IllegalStateException expected) { ownershipRejected = true; }
        context.assertTrue(ownershipRejected, "A second journal replaced a pending block owner");
        var explosion = new Explosion(world, null, destination.getX(), destination.getY(), destination.getZ(),
                1.0F, false, Explosion.DestructionType.DESTROY);
        AtomicInteger drops = new AtomicInteger();
        world.getBlockState(destination).onExploded(world, destination, explosion, (stack, pos) -> drops.addAndGet(stack.getCount()));
        context.assertTrue(drops.get() == 0 && world.getBlockState(destination).isOf(Blocks.OAK_LOG)
                        && world.getEntitiesByClass(ItemEntity.class, new Box(destination).expand(5), item -> true).isEmpty(),
                "A protected explosion or break produced duplicate drops");
        // Same normalized journal path may reopen and retain ownership, then release it only after checkpoint.
        var reopened = PhysicsSession.open(world, path);
        context.assertTrue(reopened.recover() && !reopened.pending() && reopened.moves() == 1
                        && !WorldMutationProtection.isProtected(world, source) && !WorldMutationProtection.isProtected(world, destination),
                "Recovery failed to finish the same protected move and release both block leases");
        context.assertTrue(world.getBlockState(source).isAir() && world.getBlockState(destination).isOf(Blocks.OAK_LOG),
                "Protection changed the conserved physical result");
        context.assertTrue(new PistonHandler(world, destination.west(), Direction.EAST, true).calculatePush()
                        && new PistonHandler(world, source.west(2), Direction.EAST, true).calculatePush(),
                "Finished recovery left ordinary piston plans blocked");
        reopened.close(); context.complete();
    }

    private static void run(PhysicsSession session, int count) throws IOException {
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced());
        for (int step = 0; step < count; step++) { runtime.beginTick(step); session.cycle(runtime); }
    }
    private static Path path(TestContext context, String name) {
        return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT)
                .resolve("genesis-gametest/physics-" + name + "-" + UUID.randomUUID() + ".json");
    }
    private static String key(BlockPos pos) { return "block/" + pos.getX() + "/" + pos.getY() + "/" + pos.getZ(); }
}
