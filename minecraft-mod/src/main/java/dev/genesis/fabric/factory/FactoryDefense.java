package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.core.factory.environment.PollutionGrid.Tile;
import dev.genesis.fabric.mixin.WorldEntityLookupAccessor;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.block.ShapeContext;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ai.pathing.LandPathNodeMaker;
import net.minecraft.entity.ai.pathing.MobNavigation;
import net.minecraft.entity.ai.pathing.PathNodeNavigator;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.projectile.ArrowEntity;
import net.minecraft.entity.projectile.PersistentProjectileEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.TypeFilter;
import net.minecraft.util.function.LazyIterationConsumer.NextIteration;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.Heightmap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Journaled machine damage. A disabled machine retains its physical inventory for paid repair. */
public final class FactoryDefense {
    private FactoryDefense() { }
    public static int damage(FactoryNodeState node) { return (int) value(node, "damage"); }
    public static boolean operational(FactoryNodeState node) { return damage(node) < 100; }
    public static int damage(FactoryNodeState node, int amount) {
        if (amount < 0) throw new IllegalArgumentException("Negative machine damage");
        int changed = Math.min(100 - damage(node), amount);
        if (changed != 0) state(node).addProperty("damage", damage(node) + changed);
        return changed;
    }
    public static int repair(FactoryNodeState node, int amount) {
        if (amount < 0) throw new IllegalArgumentException("Negative machine repair");
        int changed = Math.min(damage(node), amount);
        if (changed != 0) state(node).addProperty("damage", damage(node) - changed);
        return changed;
    }
    /** Existing hostile mobs can damage a polluted machine by physical contact, at most once per 100 ticks. */
    public static void contact(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node) {
        if (!operational(node) || FactoryProduction.now(batch) < value(node, "nextContact") || FactoryEnvironment.concentration(batch, pos) == 0) return;
        var hostiles = nearby(batch, pos, 1.8);
        for (var hostile : hostiles) {
            if (!visible(batch, Vec3d.ofCenter(pos).add(0, 0.6, 0), hostile.getPos().add(0, hostile.getHeight() * 0.5, 0))) continue;
            int severity = 5 + Math.min(15, FactoryEnvironment.concentration(batch, pos) / 100);
            damage(node, severity); state(node).addProperty("nextContact", Math.addExact(FactoryProduction.now(batch), 100));
            batch.operation(); return;
        }
    }
    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        if (!Set.of("gun_turret", "laser_turret", "flamethrower_turret").contains(kind)) return false;
        FactoryNodeState node = batch.node(pos);
        if (node == null || !operational(node) || !batch.canScheduleEffect() || FactoryProduction.now(batch) < value(node, "nextShot")) return true;
        boolean laser = kind.equals("laser_turret"), flame = kind.equals("flamethrower_turret");
        int cost = laser ? 500 : flame ? 100 : 40; double range = flame ? 8 : 12;
        var after = FactorySession.copy(node.items);
        String oil = flame ? node.fluids.getOrDefault("genesis:light_oil", 0) >= 20 ? "genesis:light_oil"
                : node.fluids.getOrDefault("genesis:heavy_oil", 0) >= 20 ? "genesis:heavy_oil" : "" : "";
        if (flame && oil.isEmpty() || !laser && !flame && !FactorySession.remove(after, FactoryProduction.INPUT, "genesis:ammunition", 1)
                || batch.availableEnergy(pos) < cost) return true;
        Vec3d muzzle = Vec3d.ofCenter(pos).add(0, 0.65, 0);
        for (var target : nearby(batch, pos, range)) {
            if (WorldMutationProtection.isProtected(batch.world(), target.getBlockPos())) continue;
            if (!visible(batch, muzzle, target.getPos().add(0, target.getHeight() * 0.5, 0))) continue;
            if (!batch.spendEnergy(pos, cost)) return true;
            if (flame) { FactoryProduction.takeFluid(node.fluids, oil, 20); FactoryStatistics.record(batch, "fluid", Map.of(), Map.of(oil, 20)); }
            else if (!laser) FactoryStatistics.record(batch, "item", Map.of(), Map.of("genesis:ammunition", 1));
            FactoryStatistics.event(batch, laser ? "genesis:laser_shot_paid" : flame ? "genesis:flame_shot_paid" : "genesis:turret_shot_paid", 1);
            node.items = after; state(node).addProperty("nextShot", Math.addExact(FactoryProduction.now(batch), 20));
            state(node).addProperty("shots", Math.addExact(value(node, "shots"), 1)); batch.operation();
            var targetId = target.getUuid(); ServerWorld world = batch.world();
            // Entity storage is not part of the block WAL. A paid shot may be lost on a crash; it is never replayed.
            batch.afterCommit(() -> {
                if (!world.isChunkLoaded(pos) || WorldMutationProtection.isProtected(world, pos)
                        || !(world.getBlockEntity(pos) instanceof FactoryNodeEntity installed)
                        || !installed.identity().equals(node.identity) || !FactoryContent.kind(installed.getCachedState()).equals(kind)) return;
                Entity found = world.getEntity(targetId);
                if (!(found instanceof HostileEntity hostile) || !hostile.isAlive() || !world.isChunkLoaded(hostile.getBlockPos())
                        || hostile.squaredDistanceTo(Vec3d.ofCenter(pos)) > range * range
                        || WorldMutationProtection.isProtected(world, hostile.getBlockPos())
                        || !loadedLine(world, muzzle, hostile.getPos())) return;
                Vec3d aim = hostile.getPos().add(0, hostile.getHeight() * 0.5, 0);
                // One final line check per committed effect (queue cap 16), after any terrain changes in this batch.
                if (world.raycast(new RaycastContext(muzzle, aim, RaycastContext.ShapeType.COLLIDER,
                        RaycastContext.FluidHandling.NONE, ShapeContext.absent())).getType() != HitResult.Type.MISS) return;
                if (laser) {
                    hostile.damage(world.getDamageSources().magic(), 8);
                    for (int sample = 1; sample <= 6; sample++) {
                        Vec3d point = muzzle.lerp(aim, sample / 6.0);
                        world.spawnParticles(ParticleTypes.ELECTRIC_SPARK, point.x, point.y, point.z, 1, 0, 0, 0, 0);
                    }
                    return;
                }
                if (flame) {
                    hostile.damage(world.getDamageSources().inFire(), 4); hostile.setOnFireFor(5);
                    world.spawnParticles(ParticleTypes.FLAME, aim.x, aim.y, aim.z, 6, 0.2, 0.2, 0.2, 0.01);
                    return;
                }
                var arrow = new ArrowEntity(world, muzzle.x, muzzle.y, muzzle.z, new ItemStack(Items.ARROW), null);
                arrow.pickupType = PersistentProjectileEntity.PickupPermission.DISALLOWED; arrow.setDamage(4);
                Vec3d direction = aim.subtract(muzzle);
                arrow.setVelocity(direction.x, direction.y + direction.horizontalLength() * 0.03, direction.z, 3, 0);
                world.spawnEntity(arrow);
            });
            return true;
        }
        return true;
    }
    /** One existing idle hostile is attracted toward a polluted tile. No spawning, teleporting or stolen combat target. */
    public static boolean attract(FactorySession.Batch batch, Tile tile) {
        if (!batch.canScheduleEffect()) return false;
        BlockPos column = new BlockPos(tile.x() * 16 + 8, batch.world().getBottomY(), tile.z() * 16 + 8);
        if (!batch.world().isChunkLoaded(column) || !acquire(batch, TickBudget.Kind.SCAN_CELL)) return false;
        int y = batch.world().getTopY(Heightmap.Type.WORLD_SURFACE, column.getX(), column.getZ());
        BlockPos target = new BlockPos(column.getX(), y, column.getZ());
        for (var hostile : nearby(batch, target, 12)) {
            if (hostile.getTarget() != null || !hostile.getNavigation().isIdle() || hostile.squaredDistanceTo(Vec3d.ofCenter(target)) < 9
                    || !loadedPathRegion(batch.world(), hostile.getBlockPos())) continue;
            if (!acquire(batch, TickBudget.Kind.PATH_PROBE)) return false;
            var id = hostile.getUuid(); ServerWorld world = batch.world();
            FactoryStatistics.event(batch, "genesis:pollution_attraction_attempt", 1); batch.operation();
            batch.afterCommit(() -> {
                Entity found = world.getEntity(id);
                if (!(found instanceof HostileEntity mob) || !mob.isAlive() || mob.getTarget() != null || !mob.getNavigation().isIdle()
                        || mob.squaredDistanceTo(Vec3d.ofCenter(target)) > 144 || !loadedPathRegion(world, mob.getBlockPos())) return;
                // A separate probe avoids changing active navigation before a committed effect. Explicit 128-node search cap.
                var probe = new MobNavigation(mob, world) {
                    @Override protected PathNodeNavigator createPathNodeNavigator(int ignored) {
                        nodeMaker = new LandPathNodeMaker(); nodeMaker.setCanEnterOpenDoors(true);
                        return new PathNodeNavigator(nodeMaker, 128);
                    }
                };
                var path = probe.findPathTo(target, 1, 12);
                if (path != null && path.reachesTarget()) mob.getNavigation().startMovingAlong(path, 0.8);
            });
            return true;
        }
        return false;
    }
    private static boolean loadedPathRegion(ServerWorld world, BlockPos origin) {
        // MobNavigation.findPathTo(target, 1, 12) uses a 12+8 block ChunkCache; retain a two-block collision margin.
        for (int x = Math.floorDiv(origin.getX() - 22, 16); x <= Math.floorDiv(origin.getX() + 22, 16); x++)
            for (int z = Math.floorDiv(origin.getZ() - 22, 16); z <= Math.floorDiv(origin.getZ() + 22, 16); z++)
                if (!world.isChunkLoaded(new BlockPos(x * 16, origin.getY(), z * 16))) return false;
        return true;
    }
    /** The vanilla spatial index visits only intersecting sections; at most 16 hostile callbacks are examined. */
    static List<HostileEntity> nearby(FactorySession.Batch batch, BlockPos pos, double radius) {
        if (radius <= 0 || radius > 12) throw new IllegalArgumentException("Invalid hostile query radius");
        if (!batch.world().isChunkLoaded(pos) || !acquire(batch, TickBudget.Kind.SCAN_CELL)) return List.of();
        var result = new ArrayList<HostileEntity>(16); int[] examined = {0};
        var lookup = ((WorldEntityLookupAccessor) batch.world()).genesis$getEntityLookup();
        lookup.forEachIntersects(TypeFilter.instanceOf(HostileEntity.class), new Box(pos).expand(radius), hostile -> {
            if (++examined[0] > 16 || !acquire(batch, TickBudget.Kind.SCAN_CELL)) return NextIteration.ABORT;
            if (hostile.isAlive() && !hostile.isSpectator() && batch.world().isChunkLoaded(hostile.getBlockPos())
                    && hostile.squaredDistanceTo(Vec3d.ofCenter(pos)) <= radius * radius) result.add(hostile);
            return examined[0] == 16 ? NextIteration.ABORT : NextIteration.CONTINUE;
        });
        result.sort(Comparator.comparingDouble((HostileEntity hostile) -> hostile.squaredDistanceTo(Vec3d.ofCenter(pos)))
                .thenComparing(Entity::getUuid));
        return result;
    }
    private static boolean visible(FactorySession.Batch batch, Vec3d from, Vec3d to) {
        if (!loadedLine(batch.world(), from, to) || !acquire(batch, TickBudget.Kind.PATH_PROBE)) return false;
        return batch.world().raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE, ShapeContext.absent())).getType() == HitResult.Type.MISS;
    }
    private static boolean loadedLine(ServerWorld world, Vec3d from, Vec3d to) {
        // At most a 3x3 chunk rectangle for the fixed 12-block range, including collision neighbor margin.
        int minX = Math.floorDiv((int) Math.floor(Math.min(from.x, to.x)) - 1, 16);
        int maxX = Math.floorDiv((int) Math.floor(Math.max(from.x, to.x)) + 1, 16);
        int minZ = Math.floorDiv((int) Math.floor(Math.min(from.z, to.z)) - 1, 16);
        int maxZ = Math.floorDiv((int) Math.floor(Math.max(from.z, to.z)) + 1, 16);
        if (maxX - minX > 2 || maxZ - minZ > 2) return false;
        for (int x = minX; x <= maxX; x++) for (int z = minZ; z <= maxZ; z++)
            if (!world.isChunkLoaded(new BlockPos(x * 16, world.getBottomY(), z * 16))) return false;
        return true;
    }
    private static boolean acquire(FactorySession.Batch batch, TickBudget.Kind kind) {
        return batch.runtime == null || batch.runtime.budget().tryAcquire(kind);
    }
    private static long value(FactoryNodeState node, String key) {
        return node.data.has("defense") ? node.data.getAsJsonObject("defense").get(key).getAsLong() : 0;
    }
    private static JsonObject state(FactoryNodeState node) {
        if (!node.data.has("defense")) {
            var data = new JsonObject(); data.addProperty("version", 1); data.addProperty("damage", 0);
            data.addProperty("nextContact", 0); data.addProperty("nextShot", 0); data.addProperty("shots", 0);
            node.data.add("defense", data);
        }
        return node.data.getAsJsonObject("defense");
    }
    public static void validate(JsonObject data) {
        if (!data.keySet().equals(Set.of("version", "damage", "nextContact", "nextShot", "shots")))
            throw new IllegalArgumentException("Invalid machine defense data");
        FactoryModuleData.integer(data, "version", 1, 1);
        FactoryModuleData.integer(data, "damage", 0, 100);
        FactoryModuleData.integer(data, "nextContact", 0, Long.MAX_VALUE);
        FactoryModuleData.integer(data, "nextShot", 0, Long.MAX_VALUE);
        FactoryModuleData.integer(data, "shots", 0, Long.MAX_VALUE);
    }
}
