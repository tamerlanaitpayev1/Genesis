package dev.genesis.fabric.factory.rail;

import dev.genesis.core.factory.rail.*;
import dev.genesis.core.factory.rail.RailTopology.Cell;
import dev.genesis.core.factory.rail.RailTopology.Shape;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.core.runtime.TransportBudgetPolicy;
import dev.genesis.fabric.factory.*;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.block.AbstractRailBlock;
import net.minecraft.entity.Entity;
import net.minecraft.entity.vehicle.AbstractMinecartEntity;
import net.minecraft.entity.vehicle.ChestMinecartEntity;
import net.minecraft.entity.vehicle.FurnaceMinecartEntity;
import net.minecraft.entity.vehicle.MinecartEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ActionResult;
import net.minecraft.util.TypeFilter;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.util.*;

/** Bounded physical minecart controller. Cargo stays in native cart inventories; only paid drive permits use the station WAL. */
public final class RailRuntime {
    public static final int MAX_STATIONS = 128, MAX_TRAINS = 32;
    public static final String TAG_PREFIX = "genesis.rail/";
    private static final Map<ServerWorld, WorldState> WORLDS = new IdentityHashMap<>();
    private static final Map<net.minecraft.server.MinecraftServer, Quota> QUOTAS = new IdentityHashMap<>();
    private static final class Quota {
        long tick = Long.MIN_VALUE; int used;
        PerformanceRuntime source, slice, withoutPath;
        PerformanceRuntime slice(PerformanceRuntime runtime, long tick) {
            if (source != runtime) {
                source = runtime;
                var limits = new EnumMap<TickBudget.Kind, Integer>(TickBudget.Kind.class);
                limits.put(TickBudget.Kind.PATH_PROBE, Math.max(1, runtime.config().pathProbesPerTick() / 4));
                limits.put(TickBudget.Kind.STRUCTURE_NODE, Math.max(1, runtime.config().structuralNodesPerTick() / 4));
                // A five-cart movement guard is atomic and needs 32 observations, even in custom scan64.
                limits.put(TickBudget.Kind.SCAN_CELL, Math.max(32, runtime.config().scanCellsPerTick() / 4));
                slice = runtime.boundedSlice(limits); limits.put(TickBudget.Kind.PATH_PROBE, 0); withoutPath = runtime.boundedSlice(limits);
            }
            return runtime.isServerShared() && runtime.config().pathProbesPerTick() == 1 && Math.floorMod(tick, 4) != 3 ? withoutPath : slice;
        }
    }
    private static boolean registered;
    private RailRuntime() { }
    public static void register() {
        if (registered) return; registered = true;
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk) -> {
            for (BlockPos pos : chunk.getBlockEntityPositions()) if (FactoryContent.kind(chunk.getBlockState(pos)).equals("train_station")) placed(world, pos);
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> {
            WorldState state = WORLDS.get(world); if (state == null) return;
            var removed = state.stations.stream().filter(pos -> new net.minecraft.util.math.ChunkPos(pos).equals(chunk.getPos())).toList();
            removed.forEach(pos -> { state.stations.remove(pos); state.forget(pos); });
        });
        ServerTickEvents.START_SERVER_TICK.register(server -> {
            PerformanceRuntime runtime = PerformanceRuntime.forServer(server); runtime.beginTick(server.getTicks());
            var worlds = WORLDS.keySet().stream().filter(world -> world.getServer() == server)
                    .sorted(Comparator.comparing(world -> world.getRegistryKey().getValue().toString())).toList();
            int size = worlds.size(), first = size == 0 ? 0 : TransportBudgetPolicy.worldStart(server.getTicks(), size);
            for (int i = 0; i < size; i++) tick(worlds.get((first + i) % size), runtime);
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> { WORLDS.keySet().removeIf(world -> world.getServer() == server); QUOTAS.remove(server); });
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            // Native furnace refuelling would bypass the station's durable paid-leg permit.
            if (entity instanceof FurnaceMinecartEntity && managed(entity)) return ActionResult.FAIL;
            return ActionResult.PASS;
        });
        RailCommands.register();
    }
    public static void placed(ServerWorld world, BlockPos pos) {
        // Called from CHUNK_LOAD/onBlockAdded: querying world state here can wait for this very chunk.
        // Callers use their already available block state; validation is deferred to START_SERVER_TICK.
        WorldState state = WORLDS.computeIfAbsent(world, WorldState::new);
        if (state.stations.size() < MAX_STATIONS) state.stations.add(pos.toImmutable());
    }
    public static boolean managed(Entity entity) {
        if (!(entity.getWorld() instanceof ServerWorld world)) return false;
        WorldState state = WORLDS.computeIfAbsent(world, WorldState::new);
        if (state.index == null || state.index.get(entity.getUuidAsString()) != null) return true;
        for (String tag : List.copyOf(entity.getCommandTags())) if (tag.startsWith(TAG_PREFIX)) {
            // An explicit unbind may precede an unloaded entity's next native save.
            // Coordinates in its tag let that entity confirm the loaded station no longer owns it.
            Tag parsed = parseTag(tag);
            if (parsed != null && detached(world, parsed.owner, parsed.station, entity.getUuidAsString())) entity.removeCommandTag(tag);
            else return true;
        }
        return false;
    }
    /** Safety gate called at HEAD of AbstractMinecartEntity.tick, before powered rails, gravity, or collisions can move it. */
    public static boolean beforeNativeTick(AbstractMinecartEntity cart) {
        if (!(cart.getWorld() instanceof ServerWorld world) || !managed(cart)) return true;
        WorldState state = WORLDS.get(world); Motion motion = state == null ? null : state.prepared.remove(cart.getUuidAsString());
        brake(cart);
        if (motion == null || motion.tick != world.getServer().getTicks() || !state.running || !state.session.isRunning()
                || !world.isChunkLoaded(motion.controller) || WorldMutationProtection.isProtected(world, motion.controller)
                || LiveInventoryProtection.isProtected(world, motion.controller)
                || !cart.getCommandTags().contains(tag(motion.owner, motion.controller))) return false;
        if (!(world.getBlockEntity(motion.controller) instanceof FactoryNodeEntity controller)
                || !controller.identity().equals(motion.owner) || !FactoryContent.kind(controller.getCachedState()).equals("train_station")
                || !FactoryDefense.operational(controller.snapshot()) || FactorySession.redstoneStopped(world, motion.controller)) return false;
        BlockPos current = railAt(world, cart);
        if (current == null || !current.equals(motion.current) || !FactorySession.neighborhoodLoaded(world, current)
                || !FactorySession.neighborhoodLoaded(world, motion.next)) return false;
        Shape here = shape(world, current), next = shape(world, motion.next);
        if (here == null || next == null || !current.equals(motion.next)
                && !RailTopology.connected(RailState.cell(current), here, RailState.cell(motion.next), next)) return false;
        if (WorldMutationProtection.isProtected(world, current) || WorldMutationProtection.isProtected(world, motion.next)) return false;
        cart.setVelocity(motion.velocity); cart.velocityModified = true; return true;
    }
    public static void tick(ServerWorld world, PerformanceRuntime runtime) {
        WorldState state = WORLDS.get(world); if (state == null) return;
        state.tick(runtime);
    }
    /** Drops only derived caches/reservations. Native tags fail closed until the station is discovered again. */
    public static void reset(ServerWorld world) { WORLDS.remove(world); }
    public static void reloadStation(ServerWorld world, BlockPos pos) { invalidate(world, pos); placed(world, pos); }
    public static String inspect(ServerWorld world, BlockPos pos) {
        FactoryNodeEntity entity = station(world, pos); RailState rail = RailState.read(entity.snapshot());
        WorldState state = WORLDS.get(world); Train train = state == null ? null : state.trains.get(pos);
        return "Rail station " + entity.identity() + "; engine=" + rail.engine + "; cars=" + rail.cars.size()
                + "; stops=" + rail.stops.size() + "; index=" + rail.stopIndex + "; paused=" + rail.paused
                + "; paid=" + (rail.permit != null) + "; limit=" + rail.stationLimit
                + "; " + (state != null && state.index == null ? state.indexFailure : train == null ? "awaiting controller" : train.message);
    }
    public static void bind(ServerWorld world, BlockPos pos, UUID engineId, List<UUID> cars) throws IOException {
        FactoryNodeEntity station = station(world, pos); RailState previous = RailState.read(station.snapshot());
        if (!previous.engine.isEmpty()) throw new IllegalArgumentException("Unbind the current train first");
        if (cars.size() > RailState.MAX_CARS || new HashSet<>(cars).size() != cars.size() || cars.contains(engineId)) throw new IllegalArgumentException("Use at most four distinct chest or passenger carts");
        WorldState state = WORLDS.computeIfAbsent(world, WorldState::new);
        if (state.index == null) throw new IOException(state.indexFailure);
        if (state.stations.size() >= MAX_STATIONS && !state.stations.contains(pos)) throw new IllegalArgumentException("Rail station limit reached");
        long bound = state.stations.stream().filter(p -> world.isChunkLoaded(p) && world.getBlockEntity(p) instanceof FactoryNodeEntity node
                && !RailState.read(node.snapshot()).engine.isEmpty()).count();
        if (bound >= MAX_TRAINS) throw new IllegalArgumentException("At most 32 controlled trains per dimension");
        Entity engine = world.getEntity(engineId);
        if (!(engine instanceof FurnaceMinecartEntity) || engine.squaredDistanceTo(Vec3d.ofCenter(pos)) > 64 || managed(engine))
            throw new IllegalArgumentException("Choose an unbound furnace minecart within eight blocks");
        var members = new ArrayList<AbstractMinecartEntity>(); members.add((AbstractMinecartEntity) engine);
        for (UUID id : cars) {
            Entity entity = world.getEntity(id);
            if (!(entity instanceof ChestMinecartEntity || entity instanceof MinecartEntity)
                    || entity.squaredDistanceTo(Vec3d.ofCenter(pos)) > 64 || managed(entity))
                throw new IllegalArgumentException("Every wagon must be an unbound chest or passenger minecart within eight blocks");
            members.add((AbstractMinecartEntity) entity);
        }
        for (var member : members) if (railAt(world, member) == null) throw new IllegalArgumentException("All train members must stand on real loaded rails");
        for (var member : members) if (member.getCommandTags().size() >= 1024) throw new IllegalArgumentException("Minecart tag capacity is exhausted");
        // Publish durable stop ownership BEFORE the station transaction: a crash may leave an orphan, never an uncontrolled paid train.
        state.index.bind(station.identity(), pos, members.stream().map(Entity::getUuidAsString).toList());
        FactoryRuntime.session(world).configure(pos, node -> {
            RailState rail = RailState.read(node); rail.engine = engineId.toString(); rail.cars = cars.stream().map(UUID::toString).toList();
            rail.paused = true; rail.atStop = false; rail.permit = null; rail.write(node);
        });
        for (var member : members) { if (!member.addCommandTag(tag(station.identity(), pos))) throw new IllegalStateException("Minecart cannot store its controller tag"); brake(member); }
        placed(world, pos); state.forget(pos);
    }
    public static void unbind(ServerWorld world, BlockPos pos) throws IOException {
        FactoryNodeEntity entity = station(world, pos); RailState rail = RailState.read(entity.snapshot());
        WorldState state = WORLDS.computeIfAbsent(world, WorldState::new);
        if (state.index == null) throw new IOException(state.indexFailure);
        var ids = new LinkedHashSet<>(rail.members()); ids.addAll(state.index.members(entity.identity()));
        var carts = new ArrayList<AbstractMinecartEntity>();
        for (String id : ids) {
            Entity found = world.getEntity(UUID.fromString(id));
            if (found instanceof AbstractMinecartEntity cart) carts.add(cart);
        }
        FactoryRuntime.session(world).configure(pos, node -> {
            RailState next = RailState.read(node); next.engine = ""; next.cars = List.of(); next.permit = null; next.paused = true; next.atStop = false; next.write(node);
        });
        state.index.release(entity.identity());
        for (var cart : carts) { brake(cart); cart.removeCommandTag(tag(entity.identity(), pos)); cart.removeCommandTag(TAG_PREFIX + entity.identity()); }
        invalidate(world, pos);
    }
    public static void addStop(ServerWorld world, BlockPos pos, BlockPos target, RailWait wait) throws IOException {
        FactoryNodeEntity destination = station(world, target); track(world, target);
        if (trackAt(world, target) == null) throw new IllegalArgumentException("Target station needs a rail directly in front");
        FactoryRuntime.session(world).configure(pos, node -> {
            RailState rail = RailState.read(node); requireEditable(rail);
            if (rail.stops.size() >= RailState.MAX_STOPS) throw new IllegalArgumentException("At most 16 schedule stops");
            var stops = new ArrayList<>(rail.stops); stops.add(new RailState.Stop(target, destination.identity(), wait)); rail.stops = List.copyOf(stops); rail.write(node);
        }); invalidate(world, pos);
    }
    public static void clearSchedule(ServerWorld world, BlockPos pos) throws IOException {
        station(world, pos);
        FactoryRuntime.session(world).configure(pos, node -> {
            RailState rail = RailState.read(node); requireEditable(rail); rail.stops = List.of(); rail.stopIndex = 0; rail.atStop = false; rail.write(node);
        }); invalidate(world, pos);
    }
    public static void paused(ServerWorld world, BlockPos pos, boolean paused) throws IOException {
        station(world, pos);
        FactoryRuntime.session(world).configure(pos, node -> { RailState rail = RailState.read(node); rail.paused = paused; rail.write(node); });
        invalidate(world, pos); placed(world, pos);
    }
    public static void stationLimit(ServerWorld world, BlockPos pos, int limit) throws IOException {
        station(world, pos);
        if (limit < 1 || limit > 4) throw new IllegalArgumentException("Station limit must be 1..4");
        FactoryRuntime.session(world).configure(pos, node -> { RailState rail = RailState.read(node); rail.stationLimit = limit; rail.write(node); });
    }
    /** Explicit cancellation burns the already paid permit; it never returns fuel. */
    public static void cancel(ServerWorld world, BlockPos pos) throws IOException {
        station(world, pos);
        FactoryRuntime.session(world).configure(pos, node -> { RailState rail = RailState.read(node); rail.paused = true; rail.permit = null; rail.atStop = false; rail.write(node); });
        invalidate(world, pos);
    }
    /** Recovery for a loaded wagon whose old station has been destroyed/replaced or explicitly unbound. */
    public static void releaseOrphan(ServerWorld world, UUID id) throws IOException {
        if (!(world.getEntity(id) instanceof AbstractMinecartEntity cart)) throw new IllegalArgumentException("Load the actual minecart first");
        WorldState state = WORLDS.computeIfAbsent(world, WorldState::new);
        if (state.index == null) throw new IOException(state.indexFailure);
        RailSafetyIndex.Binding binding = state.index.get(id.toString());
        if (binding != null) {
            if (!detached(world, binding.owner(), binding.station(), id.toString())) throw new IllegalArgumentException("Load and unbind the owning station first");
            state.index.releaseCart(id.toString());
        }
        for (String saved : List.copyOf(cart.getCommandTags())) if (saved.startsWith(TAG_PREFIX)) {
            Tag parsed = parseTag(saved);
            if (parsed != null && detached(world, parsed.owner, parsed.station, id.toString())) cart.removeCommandTag(saved);
            else if (binding != null && saved.equals(TAG_PREFIX + binding.owner())) cart.removeCommandTag(saved);
            else throw new IllegalArgumentException("Controller tag cannot yet be verified; load its station");
        }
        brake(cart);
    }
    private static boolean detached(ServerWorld world, String owner, BlockPos pos, String cart) {
        if (!world.isChunkLoaded(pos) || WorldMutationProtection.isProtected(world, pos) || LiveInventoryProtection.isProtected(world, pos)) return false;
        if (!(world.getBlockEntity(pos) instanceof FactoryNodeEntity entity) || !entity.identity().equals(owner)
                || !FactoryContent.kind(world.getBlockState(pos)).equals("train_station")) return true;
        try { return !RailState.read(entity.snapshot()).members().contains(cart); }
        catch (RuntimeException corrupt) { return false; }
    }
    private record Tag(String owner, BlockPos station) { }
    private static String tag(String owner, BlockPos pos) { return TAG_PREFIX + owner + "/" + pos.getX() + "," + pos.getY() + "," + pos.getZ(); }
    private static Tag parseTag(String value) {
        try {
            String[] parts = value.substring(TAG_PREFIX.length()).split("/", -1);
            if (parts.length != 2) return null;
            String owner = UUID.fromString(parts[0]).toString(); String[] coordinates = parts[1].split(",", -1);
            if (coordinates.length != 3) return null;
            BlockPos pos = new BlockPos(Integer.parseInt(coordinates[0]), Integer.parseInt(coordinates[1]), Integer.parseInt(coordinates[2]));
            if (Math.abs((long) pos.getX()) > 30_000_000 || Math.abs((long) pos.getZ()) > 30_000_000 || Math.abs((long) pos.getY()) > 4096) return null;
            return new Tag(owner, pos);
        } catch (RuntimeException invalid) { return null; }
    }
    private static void requireEditable(RailState rail) {
        if (!rail.paused || rail.permit != null) throw new IllegalArgumentException("Pause and cancel the paid route before editing the schedule");
    }
    private static void invalidate(ServerWorld world, BlockPos pos) { WorldState state = WORLDS.get(world); if (state != null) state.forget(pos); }
    private static void track(ServerWorld world, BlockPos pos) { placed(world, pos); }
    static FactoryNodeEntity station(ServerWorld world, BlockPos pos) {
        if (!FactorySession.neighborhoodLoaded(world, pos) || !world.isChunkLoaded(pos)
                || WorldMutationProtection.isProtected(world, pos) || LiveInventoryProtection.isProtected(world, pos)
                || !FactoryContent.kind(world.getBlockState(pos)).equals("train_station")
                || !(world.getBlockEntity(pos) instanceof FactoryNodeEntity entity)) throw new IllegalArgumentException("Expected an available loaded train station");
        return entity;
    }
    static BlockPos trackAt(ServerWorld world, BlockPos station) {
        if (!world.isChunkLoaded(station)) return null;
        var state = world.getBlockState(station);
        if (!state.contains(FactoryNodeBlock.FACING)) return null;
        BlockPos candidate = station.offset(state.get(FactoryNodeBlock.FACING));
        return world.isChunkLoaded(candidate) && shape(world, candidate) != null ? candidate : null;
    }
    static Shape shape(ServerWorld world, BlockPos pos) {
        if (!world.isInBuildLimit(pos) || !world.isChunkLoaded(pos) || WorldMutationProtection.isProtected(world, pos)) return null;
        var state = world.getBlockState(pos);
        if (!(state.getBlock() instanceof AbstractRailBlock rail)) return null;
        return Shape.valueOf(state.get(rail.getShapeProperty()).name());
    }
    public static BlockPos railAt(ServerWorld world, AbstractMinecartEntity cart) {
        BlockPos pos = cart.getBlockPos();
        if (shape(world, pos) != null) return pos;
        return shape(world, pos.down()) != null ? pos.down() : null;
    }
    private static List<AbstractMinecartEntity> members(ServerWorld world, RailState rail) {
        var carts = new ArrayList<AbstractMinecartEntity>();
        for (String id : rail.members()) {
            Entity entity = world.getEntity(UUID.fromString(id));
            if (!(entity instanceof AbstractMinecartEntity cart) || cart.isRemoved()
                    || id.equals(rail.engine) && !(cart instanceof FurnaceMinecartEntity)
                    || !id.equals(rail.engine) && !(cart instanceof ChestMinecartEntity || cart instanceof MinecartEntity)) return List.of();
            carts.add(cart);
        }
        return carts;
    }
    private static void brake(AbstractMinecartEntity cart) {
        cart.setVelocity(Vec3d.ZERO); cart.velocityModified = true;
        if (cart instanceof FurnaceMinecartEntity furnace) { furnace.pushX = 0; furnace.pushZ = 0; }
    }
    private record Motion(long tick, BlockPos controller, String owner, BlockPos current, BlockPos next, Vec3d velocity) { }
    private static final class Train {
        final String owner;
        RailRouteSearch search;
        String searchTarget = "";
        int searchAttempt, validation;
        List<Cell> validatedRoute = List.of();
        List<Integer> lastProgress = List.of();
        final List<Shape> shapes = new ArrayList<>();
        int chainFrom = -1, chainCursor;
        String message = "idle";
        RailCargoObservation cargoObservation;
        Train(String owner) { this.owner = owner; }
    }
    private static final class WorldState {
        final ServerWorld world;
        final Set<BlockPos> stations = new LinkedHashSet<>();
        final Map<BlockPos, Train> trains = new LinkedHashMap<>();
        final RailReservations reservations = new RailReservations();
        final Map<String, Motion> prepared = new HashMap<>();
        RailSafetyIndex index;
        String indexFailure = "";
        FactorySession session;
        boolean running;
        int cursor;
        WorldState(ServerWorld world) {
            this.world = world;
            try { index = new RailSafetyIndex(world); }
            catch (IOException | RuntimeException failure) {
                indexFailure = "Rail safety index unavailable: " + failure.getMessage();
                org.slf4j.LoggerFactory.getLogger("genesis-rail").error(indexFailure);
            }
        }
        void forget(BlockPos pos) {
            Train old = trains.remove(pos);
            if (old != null) { reservations.release(UUID.fromString(old.owner)); prepared.values().removeIf(motion -> motion.owner.equals(old.owner)); }
        }
        void tick(PerformanceRuntime runtime) {
            prepared.clear(); running = false;
            if (index == null) return;
            Set<BlockPos> controlled = index.stations();
            if (controlled.isEmpty()) return;
            Quota quota = runtime.isServerShared() ? QUOTAS.computeIfAbsent(world.getServer(), ignored -> new Quota()) : new Quota();
            long tick = world.getServer().getTicks();
            if (quota.tick != tick) { quota.tick = tick; quota.used = 0; }
            runtime = quota.slice(runtime, tick);
            int limit = TransportBudgetPolicy.quota(runtime.config().machineOperationsPerTick());
            if (runtime.isServerShared() && !TransportBudgetPolicy.admitted(runtime.config().machineOperationsPerTick(), tick, 3)) return;
            for (BlockPos pos : controlled) if (stations.size() < MAX_STATIONS && world.isChunkLoaded(pos)
                    && FactoryContent.kind(world.getBlockState(pos)).equals("train_station")) stations.add(pos);
            if (stations.isEmpty()) return;
            try { session = FactoryRuntime.session(world); running = session.isRunning(); }
            catch (IOException | RuntimeException failure) { return; }
            if (!running || stations.isEmpty()) return;
            var ordered = new ArrayList<>(stations); int attempts = Math.min(MAX_STATIONS, ordered.size());
            for (int i = 0; i < attempts; i++) {
                if (quota.used >= limit) break;
                BlockPos pos = ordered.get(Math.floorMod(cursor++, ordered.size()));
                if (!controlled.contains(pos)) continue;
                if (!world.isChunkLoaded(pos)) continue;
                if (!FactoryContent.kind(world.getBlockState(pos)).equals("train_station")) { stations.remove(pos); forget(pos); continue; }
                if (!FactorySession.neighborhoodLoaded(world, pos) || WorldMutationProtection.isProtected(world, pos) || LiveInventoryProtection.isProtected(world, pos)) continue;
                FactoryNodeEntity entity = (FactoryNodeEntity) world.getBlockEntity(pos);
                if (entity == null) continue;
                try {
                    RailState rail = RailState.read(entity.snapshot()); if (rail.engine.isEmpty()) continue;
                    if (!runtime.budget().tryAcquire(TickBudget.Kind.MACHINE_OPERATION)) { cursor--; break; }
                    quota.used++;
                    if (!session.allowsExternal(pos, runtime)) {
                        Train old = trains.get(pos); if (old != null) old.message = "station disabled by damage, condition, circuit or protection";
                        continue;
                    }
                    Train train = trains.get(pos);
                    if (train == null || !train.owner.equals(entity.identity())) {
                        forget(pos); if (trains.size() >= MAX_TRAINS) continue;
                        train = new Train(entity.identity()); trains.put(pos, train);
                    }
                    step(pos, rail, train, runtime);
                } catch (IOException | RuntimeException error) {
                    Train train = trains.get(pos); if (train != null) train.message = "stopped: " + error.getMessage();
                }
            }
            runtime.backlog("rail", WORLDS.entrySet().stream().filter(entry -> entry.getKey().getServer() == world.getServer())
                    .mapToInt(entry -> entry.getValue().trains.size()).sum());
        }
        void step(BlockPos controller, RailState rail, Train train, PerformanceRuntime runtime) throws IOException {
            var carts = members(world, rail);
            if (carts.size() != rail.members().size()) { train.message = "missing or unloaded bound minecart"; return; }
            for (var cart : carts) {
                String tag = tag(train.owner, controller);
                RailSafetyIndex.Binding binding = index.get(cart.getUuidAsString());
                if (binding == null || !binding.owner().equals(train.owner) || !binding.station().equals(controller)) { train.message = "durable cart binding missing/mismatched"; return; }
                cart.removeCommandTag(TAG_PREFIX + train.owner);
                if (cart.getCommandTags().stream().anyMatch(other -> other.startsWith(TAG_PREFIX) && !other.equals(tag))) { train.message = "cart belongs to a different station"; return; }
                if (!cart.getCommandTags().contains(tag) && !cart.addCommandTag(tag)) { train.message = "cart tag limit"; return; }
            }
            if (rail.paused || FactorySession.redstoneStopped(world, controller)) { train.message = "paused / station redstone"; return; }
            if (rail.stops.isEmpty()) { train.message = "add a schedule"; return; }
            if (rail.permit == null) {
                if (rail.atStop && !waitReady(controller, rail, carts, runtime, train)) return;
                depart(controller, rail, carts, train, runtime); return;
            }
            RailState.Permit paid = rail.permit;
            FactoryNodeEntity destination;
            try { destination = station(world, rail.stops.get(paid.stopIndex()).station()); }
            catch (IllegalArgumentException unavailable) { train.message = "destination unloaded / protected / removed"; return; }
            if (!destination.identity().equals(paid.destination()) || !Objects.equals(trackAt(world, destination.getPos()), RailState.pos(paid.route().getLast()))) {
                train.message = "destination identity or rail changed"; return;
            }
            if (!validateRoute(paid.route(), carts, train, runtime)) return;
            if (!reservations.reserve(UUID.fromString(train.owner), paid.route())) { train.message = "reserved route occupied"; return; }
            drive(controller, rail, carts, train, runtime);
        }
        boolean waitReady(BlockPos controller, RailState rail, List<AbstractMinecartEntity> carts, PerformanceRuntime runtime, Train train) throws IOException {
            if (rail.stops.size() < 2) { train.message = "at final stop; add another stop after cancelling"; return false; }
            RailWait wait = rail.stops.get(rail.stopIndex).waitCondition();
            int count = 0, matching = 0; boolean full = carts.stream().anyMatch(ChestMinecartEntity.class::isInstance); long signature = 1;
            if (wait.kind() != RailWait.Kind.TIME) {
                var cargo = carts.stream().filter(ChestMinecartEntity.class::isInstance).map(ChestMinecartEntity.class::cast).toList();
                if (train.cargoObservation == null || !train.cargoObservation.matches(cargo, wait.item()))
                    train.cargoObservation = new RailCargoObservation(cargo, wait.item());
                var observed = train.cargoObservation.advance(runtime.budget());
                if (observed == null) { train.message = "waiting for a complete unchanged cargo observation"; return false; }
                count = observed.count(); matching = observed.matching(); full = observed.full(); signature = observed.signature();
                if (wait.kind() == RailWait.Kind.INACTIVITY && !rail.cargoSignature.equals(Long.toUnsignedString(signature, 16))) {
                    rail.cargoSignature = Long.toUnsignedString(signature, 16); rail.cargoChangedAt = world.getTime();
                    save(controller, rail); train.message = "cargo changed"; return false;
                }
            }
            boolean ready = wait.ready(world.getTime(), rail.arrivedAt, new RailWait.Cargo(count, matching, full, rail.cargoChangedAt));
            train.message = ready ? "planning next leg" : "waiting " + wait.kind(); return ready;
        }
        void depart(BlockPos controller, RailState rail, List<AbstractMinecartEntity> carts, Train train, PerformanceRuntime runtime) throws IOException {
            int targetIndex = rail.atStop ? (rail.stopIndex + 1) % rail.stops.size() : rail.stopIndex;
            RailState.Stop stop = rail.stops.get(targetIndex); FactoryNodeEntity target;
            try { target = station(world, stop.station()); }
            catch (IllegalArgumentException unavailable) { train.message = "destination is not loaded"; return; }
            if (!target.identity().equals(stop.identity())) { train.message = "destination was replaced"; return; }
            BlockPos targetRail = trackAt(world, stop.station());
            if (targetRail == null) { train.message = "destination needs a front rail"; return; }
            int arrivals = 0;
            for (var other : trains.entrySet()) {
                if (other.getKey().equals(controller) || !world.isChunkLoaded(other.getKey()) || !(world.getBlockEntity(other.getKey()) instanceof FactoryNodeEntity node)) continue;
                RailState otherRail = RailState.read(node.snapshot());
                if (!otherRail.stops.isEmpty() && (otherRail.atStop || otherRail.permit != null)
                        && otherRail.stops.get(otherRail.stopIndex).identity().equals(stop.identity())) arrivals++;
            }
            if (arrivals >= RailState.read(target.snapshot()).stationLimit) { train.message = "station train limit"; return; }
            if (train.search == null || !train.searchTarget.equals(stop.identity())) {
                train.searchTarget = stop.identity(); train.searchAttempt = 0;
                BlockPos start = railAt(world, carts.getLast());
                if (start == null) { train.message = "train left its rails"; return; }
                train.search = new RailRouteSearch(RailState.cell(start), RailState.cell(targetRail));
            }
            RailRouteSearch.Status status = train.search.advance(cell -> probe(RailState.pos(cell)), runtime.budget());
            if (status == RailRouteSearch.Status.SEARCHING) { train.message = "route search " + train.search.visited() + "/256"; return; }
            if (status != RailRouteSearch.Status.FOUND) { train.message = "route " + status; train.search = null; return; }
            List<Cell> route = train.search.path();
            var positions = new LinkedHashMap<String, Integer>();
            for (var cart : carts) {
                BlockPos at = railAt(world, cart); int index = at == null ? -1 : route.indexOf(RailState.cell(at));
                if (index < 0) {
                    if (train.searchAttempt++ == 0) {
                        BlockPos engineRail = railAt(world, carts.getFirst());
                        if (engineRail != null) train.search = new RailRouteSearch(RailState.cell(engineRail), RailState.cell(targetRail));
                    } else train.search = null;
                    train.message = "route must contain the whole coupled train"; return;
                }
                positions.put(cart.getUuidAsString(), index);
            }
            var order = positions.keySet().stream().sorted(Comparator.<String>comparingInt(positions::get).reversed().thenComparing(String::compareTo)).toList();
            var progress = order.stream().map(positions::get).toList();
            var offsets = progress.stream().map(index -> progress.getFirst() - index).toList();
            for (int i = 1; i < offsets.size(); i++) if (offsets.get(i) <= offsets.get(i - 1) || offsets.get(i) - offsets.get(i - 1) > 4) {
                train.message = "coupled wagons need distinct rail cells, one to four cells apart"; return;
            }
            if (!validateRoute(route, carts, train, runtime) || !reservations.reserve(UUID.fromString(train.owner), route)) { train.message = "waiting for complete free route"; return; }
            int fuel = RailTopology.fuelForEdges(Math.max(0, route.size() - 1 - progress.getFirst()));
            RailState.Permit permit = new RailState.Permit(rail.engine, stop.identity(), targetIndex, route, order, offsets, progress);
            session.configure(controller, node -> {
                RailState current = RailState.read(node);
                if (current.permit != null || !current.engine.equals(rail.engine) || !current.stops.equals(rail.stops) || current.paused) throw new IllegalStateException("Train configuration changed");
                int available = 0;
                for (int slot = 18; slot < 27; slot++) if (fuel(node.items.get(slot))) available += node.items.get(slot).getCount();
                if (available < fuel) throw new IllegalArgumentException("Station AUX row needs " + fuel + " coal/charcoal for this leg");
                int left = fuel;
                for (int slot = 18; slot < 27 && left > 0; slot++) if (fuel(node.items.get(slot))) {
                    ItemStack stack = node.items.get(slot); int amount = Math.min(left, stack.getCount()); stack.decrement(amount); left -= amount;
                }
                current.stopIndex = targetIndex; current.atStop = false; current.permit = permit; current.write(node);
            });
            train.search = null; train.lastProgress = progress; train.message = "paid leg ready";
        }
        RailRouteSearch.Probe probe(BlockPos pos) {
            if (!world.isChunkLoaded(pos)) return RailRouteSearch.Probe.unloaded();
            return new RailRouteSearch.Probe(true, shape(world, pos));
        }
        boolean validateRoute(List<Cell> route, List<AbstractMinecartEntity> carts, Train train, PerformanceRuntime runtime) {
            if (!route.equals(train.validatedRoute)) { train.validatedRoute = List.copyOf(route); train.validation = 0; train.shapes.clear(); train.lastProgress = List.of(); }
            Set<UUID> members = new HashSet<>(); carts.forEach(cart -> members.add(cart.getUuid()));
            while (train.validation < route.size()) {
                if (!runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL)) { train.message = "route validation budget"; return false; }
                BlockPos at = RailState.pos(route.get(train.validation)); Shape shape = shape(world, at);
                if (!FactorySession.neighborhoodLoaded(world, at) || shape == null) { train.message = "route rail unavailable"; train.validation = 0; train.shapes.clear(); return false; }
                if (train.validation > 0 && !RailTopology.connected(route.get(train.validation - 1), train.shapes.getLast(), route.get(train.validation), shape)) {
                    train.message = "rail connection changed"; train.validation = 0; train.shapes.clear(); return false;
                }
                var occupied = new ArrayList<AbstractMinecartEntity>();
                world.collectEntitiesByType(TypeFilter.instanceOf(AbstractMinecartEntity.class), new Box(at).expand(0.1, 0.5, 0.1),
                        cart -> !members.contains(cart.getUuid()), occupied, 1);
                if (!occupied.isEmpty()) { train.message = "uncontrolled or other train on route"; return false; }
                train.shapes.add(shape); train.validation++;
            }
            return true;
        }
        void drive(BlockPos controller, RailState rail, List<AbstractMinecartEntity> carts, Train train, PerformanceRuntime runtime) throws IOException {
            RailState.Permit paid = rail.permit;
            if (!runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL, carts.size() * 4 + 12)) { train.message = "movement budget"; return; }
            Map<String, AbstractMinecartEntity> byId = new HashMap<>(); carts.forEach(cart -> byId.put(cart.getUuidAsString(), cart));
            var progress = new ArrayList<Integer>(); var motions = new HashMap<String, Motion>(); boolean arrived = true;
            for (int i = 0; i < paid.order().size(); i++) {
                AbstractMinecartEntity cart = byId.get(paid.order().get(i)); BlockPos at = railAt(world, cart);
                int index = at == null ? -1 : paid.route().indexOf(RailState.cell(at));
                int prior = train.lastProgress.isEmpty() ? paid.progress().get(i) : Math.max(paid.progress().get(i), train.lastProgress.get(i));
                if (index < prior || index < 0 || i > 0 && progress.get(i - 1) - index > 5) { train.message = "train separated or moved behind paid progress"; return; }
                progress.add(index);
                int goal = paid.route().size() - 1 - paid.offsets().get(i);
                if (index > goal) { train.message = "wagon passed its reserved stop"; return; }
                if (i > 0 && index >= progress.get(i - 1)) { train.message = "coupled wagons overlap"; return; }
                BlockPos next = RailState.pos(paid.route().get(Math.min(index + 1, goal)));
                if (!FactorySession.neighborhoodLoaded(world, at) || !FactorySession.neighborhoodLoaded(world, next)
                        || shape(world, at) == null || shape(world, next) == null
                        || !at.equals(next) && !RailTopology.connected(RailState.cell(at), shape(world, at), RailState.cell(next), shape(world, next))) {
                    train.message = "next rail/chunk unavailable"; return;
                }
                if (i == 0 && !signalsClear(paid, index, train, runtime)) { train.message = "signal stopped"; return; }
                var occupied = new ArrayList<AbstractMinecartEntity>();
                world.collectEntitiesByType(TypeFilter.instanceOf(AbstractMinecartEntity.class), new Box(next).expand(0.1, 0.5, 0.1),
                        other -> !byId.containsKey(other.getUuidAsString()), occupied, 1);
                if (!occupied.isEmpty()) { train.message = "another native minecart blocks the next rail"; return; }
                // A curved rail never passes through the block centre. Use vanilla's real track projection
                // for both travel and docking; the neighbourhood was checked above before this world read.
                Vec3d target = cart.snapPositionToRail(next.getX() + 0.5, next.getY() + 0.0625, next.getZ() + 0.5);
                if (target == null) { train.message = "native rail projection unavailable"; return; }
                double dx = target.x - cart.getX(), dz = target.z - cart.getZ();
                double distance = Math.sqrt(dx * dx + dz * dz);
                if (index == goal && distance < 0.18) continue;
                arrived = false;
                if (distance < 0.001) { train.message = "invalid next rail direction"; return; }
                // Native moveOnRail projects this velocity onto the real straight/slope/curve geometry.
                double speed = Math.min(0.12, distance * 0.5);
                motions.put(cart.getUuidAsString(), new Motion(world.getServer().getTicks(), controller, train.owner, at, next,
                        new Vec3d(dx / distance * speed, 0, dz / distance * speed)));
            }
            train.lastProgress = List.copyOf(progress);
            if (arrived) {
                rail.permit = null; rail.atStop = true; rail.arrivedAt = world.getTime(); rail.cargoChangedAt = world.getTime(); rail.cargoSignature = "";
                save(controller, rail); train.message = "docked; native hoppers may load/unload"; return;
            }
            // Checkpoints every sixteen traversed cells; reloading accepts only equal or forward native positions.
            if (progress.getFirst() - paid.progress().getFirst() >= 16) { rail.permit = paid.progress(progress); save(controller, rail); }
            prepared.putAll(motions); train.message = "moving " + progress.getFirst() + "/" + (paid.route().size() - 1);
        }
        boolean signalsClear(RailState.Permit paid, int index, Train train, PerformanceRuntime runtime) {
            boolean chain = false;
            for (int cursor = index; cursor <= Math.min(index + 1, paid.route().size() - 1); cursor++) {
                BlockPos rail = RailState.pos(paid.route().get(cursor));
                for (Direction direction : Direction.values()) {
                    BlockPos signal = rail.offset(direction); if (!world.isChunkLoaded(signal)) return false;
                    String kind = FactoryContent.kind(world.getBlockState(signal));
                    if (kind.equals("rail_signal") || kind.equals("rail_chain_signal")) {
                        if (FactorySession.redstoneStopped(world, signal)) return false;
                        chain |= kind.equals("rail_chain_signal");
                    }
                }
            }
            if (!chain) return true;
            if (train.chainFrom != index) { train.chainFrom = index; train.chainCursor = index + 2; }
            // A chain signal additionally checks its reserved exit through the next ordinary signal.
            for (int cursor = train.chainCursor; cursor < paid.route().size(); cursor++) {
                if (!runtime.budget().tryAcquire(TickBudget.Kind.STRUCTURE_NODE)) return false;
                BlockPos rail = RailState.pos(paid.route().get(cursor));
                if (!FactorySession.neighborhoodLoaded(world, rail) || shape(world, rail) == null
                        || !reservations.owns(UUID.fromString(train.owner), paid.route().get(cursor))) return false;
                for (Direction direction : Direction.values()) {
                    BlockPos signal = rail.offset(direction); String kind = FactoryContent.kind(world.getBlockState(signal));
                    if (kind.equals("rail_signal") || kind.equals("rail_chain_signal")) {
                        if (FactorySession.redstoneStopped(world, signal)) { train.chainCursor = index + 2; return false; }
                        if (kind.equals("rail_signal")) { train.chainCursor = index + 2; return true; }
                    }
                }
                train.chainCursor = cursor + 1;
            }
            train.chainCursor = index + 2;
            return true;
        }
        void save(BlockPos controller, RailState rail) throws IOException { session.configure(controller, rail::write); }
    }
    private static boolean fuel(ItemStack stack) {
        return !stack.isEmpty() && (stack.isOf(Items.COAL) || stack.isOf(Items.CHARCOAL))
                && ItemStack.areItemsAndComponentsEqual(stack, new ItemStack(stack.getItem()));
    }
}
