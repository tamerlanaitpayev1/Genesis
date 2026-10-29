package dev.genesis.fabric.factory.vehicle;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.core.runtime.TransportBudgetPolicy;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import java.util.*;
import static net.minecraft.server.command.CommandManager.literal;
import static net.minecraft.server.command.CommandManager.argument;

/** Bounded fair movement admission. Native entity ticks do no path or collision work without a permit. */
public final class VehicleRuntime {
    public static final int MAX_LOADED = 64;
    private static final Map<ServerWorld, Fleet> WORLDS = new IdentityHashMap<>();
    private static final Map<net.minecraft.server.MinecraftServer, Quota> QUOTAS = new IdentityHashMap<>();
    private static final class Quota {
        long tick = Long.MIN_VALUE; int used;
        PerformanceRuntime source, slice, withoutPath;
        PerformanceRuntime slice(PerformanceRuntime runtime, long tick) {
            if (source != runtime) {
                source = runtime;
                slice = runtime.boundedSlice(Map.of(TickBudget.Kind.PATH_PROBE, Math.max(1, runtime.config().pathProbesPerTick() / 4)));
                withoutPath = runtime.boundedSlice(Map.of(TickBudget.Kind.PATH_PROBE, 0));
            }
            return runtime.isServerShared() && runtime.config().pathProbesPerTick() == 1 && Math.floorMod(tick, 4) != 1 ? withoutPath : slice;
        }
    }
    private static boolean registered;
    private static final class Fleet {
        final LinkedHashMap<UUID, GroundVehicleEntity> vehicles = new LinkedHashMap<>();
        final Set<UUID> permitted = new HashSet<>();
        long tick = Long.MIN_VALUE;
        int cursor;
    }
    private VehicleRuntime() { }
    public static void register() {
        if (registered) return; registered = true; VehicleContent.register();
        ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> { if (entity instanceof GroundVehicleEntity vehicle) observe(vehicle); });
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, world) -> { if (entity instanceof GroundVehicleEntity vehicle) forget(vehicle); });
        ServerTickEvents.START_SERVER_TICK.register(server -> {
            var runtime = PerformanceRuntime.forServer(server); runtime.beginTick(server.getTicks());
            var worlds = WORLDS.keySet().stream().filter(world -> world.getServer() == server)
                    .sorted(Comparator.comparing(world -> world.getRegistryKey().getValue().toString())).toList();
            int size = worlds.size(), first = size == 0 ? 0 : TransportBudgetPolicy.worldStart(server.getTicks(), size);
            for (int i = 0; i < size; i++) tick(worlds.get((first + i) % size), runtime);
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> { WORLDS.keySet().removeIf(world -> world.getServer() == server); QUOTAS.remove(server); });
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> {
            var command = literal("vehicle")
                    .then(literal("inspect").executes(c -> command(c.getSource(), vehicle -> vehicle.status())))
                    .then(literal("pause").executes(c -> command(c.getSource(), vehicle -> { vehicle.pauseAutopilot(); return "Vehicle autopilot paused"; })))
                    .then(literal("start").executes(c -> command(c.getSource(), vehicle -> { vehicle.startAutopilot(); return "Vehicle autopilot started"; })))
                    .then(literal("clear").executes(c -> command(c.getSource(), vehicle -> { vehicle.clearWaypoints(); return "Vehicle waypoints cleared"; })))
                    .then(literal("waypoint").then(argument("position", BlockPosArgumentType.blockPos()).executes(c -> command(c.getSource(), vehicle -> {
                        vehicle.addWaypoint(BlockPosArgumentType.getBlockPos(c, "position")); return "Loaded waypoint added; vehicle=" + vehicle.status();
                    }))));
            dispatcher.register(literal("factory").requires(source -> source.getEntity() instanceof ServerPlayerEntity).then(command));
        });
    }
    private static int command(net.minecraft.server.command.ServerCommandSource source, java.util.function.Function<GroundVehicleEntity, String> change) {
        try {
            var player = source.getPlayerOrThrow();
            if (!(player.getVehicle() instanceof GroundVehicleEntity vehicle) || vehicle.getControllingPassenger() != player || player.isSpectator())
                throw new IllegalArgumentException("Sit in the driver's seat of your loaded vehicle");
            String result = change.apply(vehicle); source.sendFeedback(() -> Text.literal(result), false); return 1;
        } catch (Exception error) { source.sendError(Text.literal("Vehicle: " + error.getMessage())); return 0; }
    }
    public static void observe(GroundVehicleEntity vehicle) {
        if (!(vehicle.getWorld() instanceof ServerWorld world)) return;
        Fleet fleet = WORLDS.computeIfAbsent(world, ignored -> new Fleet());
        if (fleet.vehicles.size() < MAX_LOADED || fleet.vehicles.containsKey(vehicle.getUuid())) fleet.vehicles.put(vehicle.getUuid(), vehicle);
    }
    public static void forget(GroundVehicleEntity vehicle) {
        if (vehicle.getWorld() instanceof ServerWorld world) {
            Fleet fleet = WORLDS.get(world);
            if (fleet != null) { fleet.vehicles.remove(vehicle.getUuid()); fleet.permitted.remove(vehicle.getUuid()); }
        }
    }
    public static void tick(ServerWorld world, PerformanceRuntime runtime) {
        Fleet fleet = WORLDS.get(world); if (fleet == null) return;
        runtime.backlog("vehicle", WORLDS.entrySet().stream().filter(entry -> entry.getKey().getServer() == world.getServer())
                .mapToInt(entry -> entry.getValue().vehicles.size()).sum());
        fleet.tick = world.getServer().getTicks(); fleet.permitted.clear();
        Quota quota = runtime.isServerShared() ? QUOTAS.computeIfAbsent(world.getServer(), ignored -> new Quota()) : new Quota();
        if (quota.tick != fleet.tick) { quota.tick = fleet.tick; quota.used = 0; }
        runtime = quota.slice(runtime, fleet.tick);
        int limit = TransportBudgetPolicy.quota(runtime.config().machineOperationsPerTick());
        // Small custom budgets leave phases zero and two to later industrial/factory work.
        if (runtime.isServerShared() && !TransportBudgetPolicy.admitted(runtime.config().machineOperationsPerTick(), fleet.tick, 1)) return;
        fleet.vehicles.values().removeIf(vehicle -> vehicle.isRemoved());
        var vehicles = List.copyOf(fleet.vehicles.values()); int count = vehicles.size();
        if (count == 0) return;
        int first = Math.floorMod(fleet.cursor, count);
        for (int index = 0; index < count; index++) {
            var vehicle = vehicles.get((first + index) % count);
            if (!vehicle.needsTick()) continue;
            if (quota.used >= limit) { fleet.cursor = (first + index) % count; return; }
            if (!runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION)) { fleet.cursor = (first + index) % count; return; }
            quota.used++; vehicle.plan(runtime.budget()); fleet.permitted.add(vehicle.getUuid());
        }
        fleet.cursor = (first + 1) % count;
    }
    static boolean admitted(GroundVehicleEntity vehicle) {
        observe(vehicle);
        if (!(vehicle.getWorld() instanceof ServerWorld world)) return false;
        Fleet fleet = WORLDS.get(world);
        return fleet != null && fleet.tick == world.getServer().getTicks() && fleet.permitted.remove(vehicle.getUuid());
    }
    /** Check before every vanilla world collision query: neither search nor motion acquires missing chunks. */
    public static boolean loaded(ServerWorld world, Box box) {
        int minX = ((int) Math.floor(box.minX) - 2) >> 4, maxX = ((int) Math.floor(box.maxX) + 2) >> 4;
        int minZ = ((int) Math.floor(box.minZ) - 2) >> 4, maxZ = ((int) Math.floor(box.maxZ) + 2) >> 4;
        if (maxX - minX > 2 || maxZ - minZ > 2 || box.minY < world.getBottomY() || box.maxY >= world.getTopY()) return false;
        for (int x = minX; x <= maxX; x++) for (int z = minZ; z <= maxZ; z++) if (!world.isChunkLoaded(x, z)) return false;
        return true;
    }
    static Box box(BlockPos feet) { return new Box(feet.getX() - 0.2, feet.getY(), feet.getZ() - 0.2, feet.getX() + 1.2, feet.getY() + 1.0, feet.getZ() + 1.2); }
    static boolean driveable(ServerWorld world, GroundVehicleEntity vehicle, BlockPos feet) {
        Box bounds = box(feet);
        return loaded(world, bounds) && world.getBlockState(feet.down()).isSideSolidFullSquare(world, feet.down(), Direction.UP)
                && world.isSpaceEmpty(vehicle, bounds);
    }
}
