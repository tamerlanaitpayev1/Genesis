package dev.genesis.fabric.factory;

import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import java.util.UUID;

public final class FactoryTurretGameTests implements FabricGameTest {
    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void laserPaysExactlyOnceBeforeActualDamageAndRecoveryDoesNotReplay(TestContext context) throws Exception {
        try (var fixture = new Fixture(context, "laser_turret")) {
            var zombie = fixture.zombie(4); var world = fixture.world; var pos = fixture.pos;
            try {
                fixture.energy(1000);
                try (var session = fixture.session()) {
                    var full = session.new Batch(runtime()); for (int i = 0; i < 16; i++) full.afterCommit(() -> { });
                    FactoryDefense.process(full, pos);
                    context.assertTrue(full.node(pos.west()).energy == 1000 && !full.node(pos).data.has("defense"), "Laser billed a full effect queue");
                    var batch = session.new Batch(runtime()); FactoryDefense.process(batch, pos);
                    context.assertTrue(zombie.getHealth() == 20 && fixture.source().snapshot().energy == 1000, "Laser damaged a mob or consumed live energy before WAL commit");
                    batch.commit();
                    context.assertTrue(zombie.getHealth() == 12 && fixture.source().snapshot().energy == 500
                            && fixture.node().snapshot().data.getAsJsonObject("defense").get("shots").getAsLong() == 1, "Laser did not pay 500 energy for one actual eight-damage effect");
                }
                try (var reopened = fixture.session()) {
                    context.assertTrue(reopened.recover() && zombie.getHealth() == 12 && fixture.source().snapshot().energy == 500, "Recovery repeated the laser effect or payment");
                }
                context.complete();
            } finally { zombie.discard(); }
        }
    }
    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void flamethrowerRequiresTypedOilAndPowerThenCommitsFuelBeforeActualFire(TestContext context) throws Exception {
        try (var fixture = new Fixture(context, "flamethrower_turret")) {
            var zombie = fixture.zombie(4); var pos = fixture.pos;
            // Zombies have two innate armor points: compare to actual vanilla fire damage, not an unarmored 20-4.
            var control = new ZombieEntity(EntityType.ZOMBIE, fixture.world);
            control.damage(fixture.world.getDamageSources().inFire(), 4); float expectedHealth = control.getHealth(); control.discard();
            try (var session = fixture.session()) {
                fixture.energy(100); var state = fixture.node().snapshot(); state.fluids.put("genesis:water", 1000); fixture.node().restore(state);
                var wrong = session.new Batch(runtime()); FactoryDefense.process(wrong, pos); wrong.commit();
                context.assertTrue(fixture.source().snapshot().energy == 100 && !zombie.isOnFire(), "Flamethrower burned water or fired for free");
                state.fluids.clear(); state.fluids.put("genesis:light_oil", 19); fixture.node().restore(state);
                var shortFuel = session.new Batch(runtime()); FactoryDefense.process(shortFuel, pos); shortFuel.commit();
                context.assertTrue(fixture.source().snapshot().energy == 100 && fixture.node().snapshot().fluids.get("genesis:light_oil") == 19, "Insufficient oil was consumed");
                state.fluids.clear(); state.fluids.put("genesis:heavy_oil", 40); fixture.node().restore(state); fixture.energy(99);
                var shortPower = session.new Batch(runtime()); FactoryDefense.process(shortPower, pos); shortPower.commit();
                context.assertTrue(fixture.node().snapshot().fluids.get("genesis:heavy_oil") == 40 && !zombie.isOnFire(), "Insufficient energy still burned oil");
                fixture.energy(100); var paid = session.new Batch(runtime()); FactoryDefense.process(paid, pos);
                context.assertTrue(zombie.getHealth() == 20 && !zombie.isOnFire() && fixture.node().snapshot().fluids.get("genesis:heavy_oil") == 40, "Uncommitted flame escaped the WAL");
                paid.commit();
                context.assertTrue(expectedHealth < 20 && Math.abs(zombie.getHealth() - expectedHealth) < 0.001f && zombie.isOnFire() && fixture.source().snapshot().energy == 0
                        && fixture.node().snapshot().fluids.get("genesis:heavy_oil") == 20,
                        "Flame payment/effect differs from vanilla: health=" + zombie.getHealth() + "; vanilla=" + expectedHealth
                                + "; burning=" + zombie.isOnFire() + "; energy=" + fixture.source().snapshot().energy + "; fluids=" + fixture.node().snapshot().fluids);
                context.complete();
            } finally { zombie.discard(); }
        }
    }
    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void turretRangeWallAndPlayersAreExcludedAndPostCommitWallCannotBeShotThrough(TestContext context) throws Exception {
        try (var fixture = new Fixture(context, "laser_turret")) {
            var zombie = fixture.zombie(4); var pos = fixture.pos; var world = fixture.world; var wall = pos.east(2).up();
            var player = context.createMockCreativeServerPlayerInWorld(); player.changeGameMode(GameMode.SURVIVAL); player.setPosition(Vec3d.ofBottomCenter(pos.east(3)));
            try (var session = fixture.session()) {
                fixture.energy(1000); world.setBlockState(wall, Blocks.STONE.getDefaultState());
                var blocked = session.new Batch(runtime()); FactoryDefense.process(blocked, pos); blocked.commit();
                context.assertTrue(fixture.source().snapshot().energy == 1000 && zombie.getHealth() == 20, "Laser paid or damaged through a solid wall");
                world.setBlockState(wall, Blocks.AIR.getDefaultState()); zombie.setPosition(Vec3d.ofBottomCenter(pos.east(13)));
                var distant = session.new Batch(runtime()); FactoryDefense.process(distant, pos); distant.commit();
                context.assertTrue(fixture.source().snapshot().energy == 1000 && player.getHealth() == 20, "Laser targeted a distant hostile or a nearby player");
                zombie.setPosition(Vec3d.ofBottomCenter(pos.east(4)));
                var changed = session.new Batch(runtime()); FactoryDefense.process(changed, pos); changed.replace(wall, Blocks.STONE.getDefaultState()); changed.commit();
                context.assertTrue(fixture.source().snapshot().energy == 500 && zombie.getHealth() == 20 && player.getHealth() == 20,
                        "Committed beam skipped its final terrain visibility check or refunded an already paid shot");
                context.complete();
            } finally { player.discard(); zombie.discard(); world.setBlockState(wall, Blocks.AIR.getDefaultState()); }
        }
    }
    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void flamethrowerPipePortAcceptsOnlyOilAndNeverReturnsFuel(TestContext context) throws Exception {
        try (var fixture = new Fixture(context, "flamethrower_turret")) {
            var pipe = fixture.pos.north(); fixture.world.setBlockState(pipe, FactoryContent.block("pipe").getDefaultState());
            try (var session = fixture.session()) {
                var batch = session.new Batch(runtime()); batch.node(pipe).fluids.put("genesis:water", 100);
                FactoryFluidFlow.process(batch, pipe, batch.node(pipe), "pipe");
                context.assertTrue(batch.node(fixture.pos).fluids.isEmpty(), "Turret admitted water from a pipe");
                batch.node(pipe).fluids.clear(); batch.node(pipe).fluids.put("genesis:light_oil", 100);
                FactoryFluidFlow.process(batch, pipe, batch.node(pipe), "pipe");
                context.assertTrue(batch.node(fixture.pos).fluids.getOrDefault("genesis:light_oil", 0) == 50, "Turret rejected its typed light-oil pipe input");
                batch.node(pipe).fluids.clear(); batch.node(pipe).readyAt = 0;
                FactoryFluidFlow.process(batch, pipe, batch.node(pipe), "pipe");
                context.assertTrue(batch.node(fixture.pos).fluids.get("genesis:light_oil") == 50 && batch.node(pipe).fluids.isEmpty(), "Turret exposed consumed-input fuel as a pipe output");
                batch.commit(); context.complete();
            } finally { ((FactoryNodeEntity) fixture.world.getBlockEntity(pipe)).clear(); fixture.world.setBlockState(pipe, Blocks.AIR.getDefaultState()); }
        }
    }
    private static PerformanceRuntime runtime() { var runtime = new PerformanceRuntime(PerformanceConfig.low()); runtime.beginTick(0); return runtime; }
    private static final class Fixture implements AutoCloseable {
        final ServerWorld world; final BlockPos pos; final java.nio.file.Path path;
        Fixture(TestContext context, String kind) {
            world = context.getWorld(); pos = context.getAbsolutePos(new BlockPos(16, 2, 16));
            path = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/turret-tests/" + UUID.randomUUID() + ".json");
            world.setBlockState(pos, FactoryContent.block(kind).getDefaultState()); world.setBlockState(pos.west(), FactoryContent.block("factory_generator").getDefaultState());
        }
        FactoryNodeEntity node() { return (FactoryNodeEntity) world.getBlockEntity(pos); }
        FactoryNodeEntity source() { return (FactoryNodeEntity) world.getBlockEntity(pos.west()); }
        void energy(int value) { var state = source().snapshot(); state.energy = value; source().restore(state); }
        FactorySession session() throws java.io.IOException { return FactorySession.open(world, path); }
        ZombieEntity zombie(int distance) {
            var mob = new ZombieEntity(EntityType.ZOMBIE, world); mob.setPosition(Vec3d.ofBottomCenter(pos.east(distance))); mob.setAiDisabled(true); mob.setPersistent(); world.spawnEntity(mob); return mob;
        }
        @Override public void close() { node().clear(); source().clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); world.setBlockState(pos.west(), Blocks.AIR.getDefaultState()); }
    }
}
