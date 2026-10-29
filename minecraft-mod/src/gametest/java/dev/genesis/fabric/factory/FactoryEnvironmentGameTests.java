package dev.genesis.fabric.factory;

import dev.genesis.core.factory.environment.PollutionGrid;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.entity.projectile.ArrowEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Real world/environment WAL checks. Projectile payment is durable; the subsequent vanilla effect is not replayed. */
public final class FactoryEnvironmentGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void paidFilterPersistsBalancedPollutionAndDoesNotConsumeNamedFuel(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = context.getAbsolutePos(new BlockPos(16, 2, 16)), source = pos.west();
        var placed = new ArrayList<BlockPos>(); var path = path(world, "filter");
        try {
            place(world, pos, "air_filter", placed); place(world, source, "factory_generator", placed); energy(world, source, 1000);
            var state = node(world, pos).snapshot(); state.items.set(0, new ItemStack(Items.CHARCOAL, 2)); node(world, pos).restore(state);
            try (var session = FactorySession.open(world, path)) {
                var batch = session.new Batch(runtime(0)); FactoryEnvironment.emit(batch, pos, 500); FactoryEnvironment.process(batch, pos);
                context.assertTrue(node(world, pos).getStack(0).getCount() == 2 && node(world, source).snapshot().energy == 1000, "Filter changed live resources before its WAL commit");
                batch.commit();
                var air = FactoryEnvironment.state(session.snapshot());
                context.assertTrue(air.emitted() == 500 && air.absorbed() == 200 && air.airborne() == 300 && air.escaped() == 0,
                        "Filter pollution mass is not conserved");
                context.assertTrue(node(world, pos).getStack(0).getCount() == 1 && node(world, source).snapshot().energy == 900 && !session.pending(), "Filter did not pay exactly one charcoal and 100 energy");
            }
            try (var reopened = FactorySession.open(world, path)) {
                context.assertTrue(reopened.recover() && FactoryEnvironment.state(reopened.snapshot()).airborne() == 300, "Environment reload changed paid filtration");
                reopened.configure(pos, changed -> { changed.readyAt = 0; changed.items.get(0).set(DataComponentTypes.CUSTOM_NAME, Text.literal("Keep this charcoal")); });
                var batch = reopened.new Batch(runtime(1)); FactoryEnvironment.process(batch, pos); batch.commit();
                context.assertTrue(node(world, source).snapshot().energy == 900 && node(world, pos).getStack(0).getCount() == 1
                        && FactoryEnvironment.state(reopened.snapshot()).airborne() == 300, "Named fuel was consumed or unproductive filter charged energy");
            }
            context.complete();
        } finally { clear(world, placed); }
    }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void naturalAbsorptionUsesActualSurfaceAndNeverLoadsRemotePollution(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = context.getAbsolutePos(new BlockPos(16, 2, 16)); var surfaces = new ArrayList<BlockPos>();
        var old = new ArrayList<net.minecraft.block.BlockState>();
        try (var session = FactorySession.open(world, path(world, "surface"))) {
            var tile = FactoryEnvironment.tile(pos);
            for (int sample = 0; sample < 4; sample++) {
                BlockPos cell = new BlockPos(tile.x() * 16 + 3 + (sample & 1) * 8, 180, tile.z() * 16 + 3 + (sample >>> 1) * 8);
                surfaces.add(cell); old.add(world.getBlockState(cell)); world.setBlockState(cell, Blocks.OAK_LEAVES.getDefaultState());
            }
            var batch = session.new Batch(runtime(0)); FactoryEnvironment.emit(batch, pos, 160); FactoryEnvironment.tick(batch); batch.commit();
            var result = FactoryEnvironment.state(session.snapshot());
            context.assertTrue(result.absorbed() == 16 && result.airborne() == 144 && result.emitted() == 160,
                    "Actual leaf surfaces did not absorb pollution without production");
            context.assertTrue(batch.runtime.budget().used().get(TickBudget.Kind.SCAN_CELL) == 4, "Environment exceeded its four surface samples");
            BlockPos remote = new BlockPos(29_000_000, 80, 29_000_000); context.assertTrue(!world.isChunkLoaded(remote), "Remote test chunk is already loaded");
            var distant = session.new Batch(runtime(1)); distant.global.remove("environment"); FactoryEnvironment.emit(distant, remote, 100);
            var before = distant.global.deepCopy(); FactoryEnvironment.tick(distant);
            context.assertTrue(before.equals(distant.global) && !world.isChunkLoaded(remote), "Pollution processing generated an unloaded chunk");
            var exhausted = session.new Batch(runtime(2));
            exhausted.runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL, exhausted.runtime.budget().remaining(TickBudget.Kind.SCAN_CELL));
            before = exhausted.global.deepCopy(); FactoryEnvironment.tick(exhausted);
            context.assertTrue(before.equals(exhausted.global), "Pollution bypassed exhausted shared scan budget");
            context.complete();
        } finally { for (int i = 0; i < surfaces.size(); i++) world.setBlockState(surfaces.get(i), old.get(i)); }
    }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void turretPaysBeforeSpawningAndRealProjectileDamagesHostileWithoutRecoveryReplay(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = context.getAbsolutePos(new BlockPos(16, 2, 16)); var placed = new ArrayList<BlockPos>();
        var zombie = zombie(world, Vec3d.ofBottomCenter(pos.east(4))); var path = path(world, "turret");
        try {
            place(world, pos, "gun_turret", placed); place(world, pos.west(), "factory_generator", placed); energy(world, pos.west(), 1000);
            var state = node(world, pos).snapshot(); state.items.set(0, new ItemStack(Registries.ITEM.get(Identifier.of("genesis:ammunition")))); node(world, pos).restore(state);
            try (var session = FactorySession.open(world, path)) {
                var fullEffects = session.new Batch(runtime(0)); for (int i = 0; i < 16; i++) fullEffects.afterCommit(() -> { });
                FactoryDefense.process(fullEffects, pos);
                context.assertTrue(fullEffects.node(pos).items.get(0).getCount() == 1 && fullEffects.node(pos.west()).energy == 1000,
                        "Turret spent ammunition or energy after the bounded effect queue filled");
                var batch = session.new Batch(runtime(0)); FactoryDefense.process(batch, pos);
                context.assertTrue(arrows(world, pos).isEmpty() && node(world, pos).getStack(0).getCount() == 1 && node(world, pos.west()).snapshot().energy == 1000,
                        "Turret spawned an unpaid projectile or mutated inventory before commit");
                batch.commit();
                context.assertTrue(arrows(world, pos).size() == 1 && node(world, pos).getStack(0).isEmpty() && node(world, pos.west()).snapshot().energy == 960,
                        "Committed turret did not pay one ammunition and 40 energy for exactly one shot");
                context.assertTrue(arrows(world, pos).getFirst().pickupType == net.minecraft.entity.projectile.PersistentProjectileEntity.PickupPermission.DISALLOWED,
                        "Projectile could duplicate ammunition through pickup");
            }
            try (var reopened = FactorySession.open(world, path)) { context.assertTrue(reopened.recover() && arrows(world, pos).size() == 1, "Recovery replayed a paid entity effect"); }
            // Drive the real vanilla projectile ticks with the stationary real hostile in this loaded world.
            for (int i = 0; i < 12 && zombie.getHealth() == zombie.getMaxHealth(); i++) for (var arrow : arrows(world, pos)) arrow.tick();
            context.assertTrue(zombie.getHealth() < zombie.getMaxHealth(), "Paid vanilla projectile did not damage the actual hostile");
            context.complete();
        } finally { zombie.discard(); arrows(world, pos).forEach(ArrowEntity::discard); clear(world, placed); }
    }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void hostileContactDamageIsJournaledAndPaidRepairCanReactivateMachine(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = context.getAbsolutePos(new BlockPos(16, 2, 16)); var placed = new ArrayList<BlockPos>();
        var zombie = zombie(world, Vec3d.ofBottomCenter(pos.east())); var path = path(world, "damage");
        try {
            place(world, pos, "assembler", placed);
            try (var session = FactorySession.open(world, path)) {
                var batch = session.new Batch(runtime(0)); FactoryEnvironment.emit(batch, pos, 1000); var state = batch.node(pos);
                FactoryDefense.contact(batch, pos, state);
                context.assertTrue(FactoryDefense.damage(state) == 15 && FactoryDefense.damage(node(world, pos).snapshot()) == 0, "Hostile contact was missing or bypassed WAL");
                FactoryDefense.contact(batch, pos, state); context.assertTrue(FactoryDefense.damage(state) == 15, "Contact cooldown allowed duplicate damage");
                FactoryDefense.damage(state, 200); context.assertTrue(!batch.condition(pos, state) && !FactoryDefense.operational(state), "Broken machine remained operational");
                context.assertTrue(FactoryDefense.repair(state, 20) == 20 && FactoryDefense.damage(state) == 80 && FactoryDefense.operational(state), "Repair did not restore actual machine health");
                batch.commit();
            }
            try (var reopened = FactorySession.open(world, path)) { reopened.recover(); context.assertTrue(FactoryDefense.damage(node(world, pos).snapshot()) == 80, "Reload erased machine damage"); }
            context.complete();
        } finally { zombie.discard(); clear(world, placed); }
    }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void radarUsesFiniteSharedScansAndRecordsActualLoadedSurface(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = context.getAbsolutePos(new BlockPos(16, 2, 16)); var placed = new ArrayList<BlockPos>();
        try {
            place(world, pos, "radar", placed); place(world, pos.west(), "factory_generator", placed); energy(world, pos.west(), 1000);
            var state = node(world, pos).snapshot(); state.cursor = 144; node(world, pos).restore(state);
            try (var session = FactorySession.open(world, path(world, "radar"))) {
                var runtime = runtime(0); runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL, runtime.budget().remaining(TickBudget.Kind.SCAN_CELL) - 3);
                var batch = session.new Batch(runtime); FactoryEnvironment.process(batch, pos); batch.commit();
                var stats = node(world, pos).snapshot().data.getAsJsonObject("statistics"); FactoryEnvironment.validateStatistics(stats);
                context.assertTrue(stats.get("samples").getAsInt() >= 1 && stats.get("samples").getAsInt() <= 3
                                && runtime.budget().remaining(TickBudget.Kind.SCAN_CELL) == 0 && node(world, pos.west()).snapshot().energy == 980,
                        "Radar bypassed scan capacity or charged incorrect energy");
                var center = stats.getAsJsonObject("observed").getAsJsonObject("144");
                int height = world.getTopY(Heightmap.Type.WORLD_SURFACE, pos.getX(), pos.getZ()) - 1;
                context.assertTrue(center.get("height").getAsInt() == height && center.get("block").getAsString().equals(Registries.BLOCK.getId(world.getBlockState(new BlockPos(pos.getX(), height, pos.getZ())).getBlock()).toString()),
                        "Radar reported invented or underground surface data");
            }
            context.complete();
        } finally { clear(world, placed); }
    }
    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void strictEnvironmentAndDefenseSchemasRejectLostMassAndInvalidMetadata(TestContext context) {
        var state = PollutionGrid.emit(PollutionGrid.State.empty(), new PollutionGrid.Tile(-2, 3), 10);
        context.assertTrue(FactoryEnvironment.decode(FactoryEnvironment.encode(state)).equals(state), "Environment save round trip changed mass");
        var cases = new ArrayList<com.google.gson.JsonObject>();
        var lost = FactoryEnvironment.encode(state); lost.addProperty("absorbed", 1); cases.add(lost);
        var typed = FactoryEnvironment.encode(state); typed.addProperty("emitted", "10"); cases.add(typed);
        var noncanonical = FactoryEnvironment.encode(state); noncanonical.getAsJsonObject("tiles").remove("-2,3"); noncanonical.getAsJsonObject("tiles").addProperty("-02,3", 10); cases.add(noncanonical);
        var oversized = FactoryEnvironment.encode(state); oversized.getAsJsonObject("tiles").addProperty("0,0", 1_000_000_001); cases.add(oversized);
        for (var data : cases) { boolean rejected = false; try { FactoryEnvironment.validate(data); } catch (IllegalArgumentException expected) { rejected = true; } context.assertTrue(rejected, "Invalid environment accepted: " + data); }
        var node = new FactoryNodeState(); FactoryDefense.damage(node, 100); var bad = node.data.getAsJsonObject("defense").deepCopy(); bad.addProperty("damage", 101);
        boolean rejected = false; try { FactoryDefense.validate(bad); } catch (IllegalArgumentException expected) { rejected = true; }
        context.assertTrue(rejected && FactoryDefense.repair(node, Integer.MAX_VALUE) == 100 && FactoryDefense.repair(node, 1) == 0, "Damage schema or repair bounds failed");
        context.complete();
    }
    private static ZombieEntity zombie(ServerWorld world, Vec3d at) {
        var zombie = new ZombieEntity(EntityType.ZOMBIE, world); zombie.setPosition(at); zombie.setAiDisabled(true); zombie.setPersistent();
        zombie.equipStack(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET)); world.spawnEntity(zombie); return zombie;
    }
    private static List<ArrowEntity> arrows(ServerWorld world, BlockPos pos) { return world.getEntitiesByClass(ArrowEntity.class, new Box(pos).expand(16), entity -> true); }
    private static PerformanceRuntime runtime(long tick) { var value = new PerformanceRuntime(PerformanceConfig.low()); value.beginTick(tick); return value; }
    private static java.nio.file.Path path(ServerWorld world, String label) { return world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/environment-tests/" + label + "-" + UUID.randomUUID() + ".json"); }
    private static FactoryNodeEntity node(ServerWorld world, BlockPos pos) { return (FactoryNodeEntity) world.getBlockEntity(pos); }
    private static void energy(ServerWorld world, BlockPos pos, int energy) { var state = node(world, pos).snapshot(); state.energy = energy; node(world, pos).restore(state); }
    private static void place(ServerWorld world, BlockPos pos, String kind, List<BlockPos> placed) { world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST)); placed.add(pos); }
    private static void clear(ServerWorld world, List<BlockPos> placed) { for (BlockPos pos : placed) { if (world.getBlockEntity(pos) instanceof FactoryNodeEntity node) node.clear(); world.setBlockState(pos, Blocks.AIR.getDefaultState()); } }
}
