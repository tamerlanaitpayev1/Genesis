package dev.genesis.fabric.physics;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import dev.genesis.core.physics.StructuralLoad;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.CheckedWorldFlush;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** One explicit bounded zone; at most one journaled vertical block move per cycle, without falling entities. */
public final class PhysicsSession implements AutoCloseable {
    public static final int MAX_RADIUS = 8;
    public static final int MAX_DROP = 8;
    private static final int SCAN_PER_TICK = 64;
    private static final int QUEUE_LIMIT = 128;
    private final ServerWorld world;
    private final WorldTransactionStore store;
    private final String blockOwner;
    private final Access access = new Access();
    private final ArrayDeque<BlockPos> queue = new ArrayDeque<>();
    private final Set<BlockPos> queued = new LinkedHashSet<>();
    private BlockPos center;
    private int radius, cursor;
    private long moves;
    private String waiting = "off", failure;

    public static PhysicsSession open(ServerWorld world, Path path) throws IOException {
        return new PhysicsSession(world, Files.exists(path) ? WorldTransactionStore.open(path)
                : WorldTransactionStore.create(path, empty(world)), path.toAbsolutePath().normalize().toString());
    }

    private PhysicsSession(ServerWorld world, WorldTransactionStore store, String blockOwner) throws IOException {
        this.world = world; this.store = store; this.blockOwner = blockOwner; decode(store.state());
        for (var change : store.pending()) {
            BlockPos pos = position(change.key());
            if (center == null || !PhysicsObservation.contains(center, radius, pos)) throw new IOException("Physics journal leaves its watched zone");
            for (String value : change.allowedValues()) parseState(value);
        }
        validatePendingMove();
        for (var change : store.pending()) WorldMutationProtection.bind(world, position(change.key()), blockOwner);
        waiting = center == null ? "off" : pending() ? "waiting for recovery chunks" : "watching saved zone";
    }

    public void watch(BlockPos selected, int requestedRadius) throws IOException {
        if (requestedRadius < 1 || requestedRadius > MAX_RADIUS || !world.isInBuildLimit(selected.add(0, -requestedRadius - 1, 0))
                || !world.isInBuildLimit(selected.add(0, requestedRadius + 1, 0))
                || Math.abs((long) selected.getX()) + requestedRadius + 1 > 29_999_984
                || Math.abs((long) selected.getZ()) + requestedRadius + 1 > 29_999_984) {
            throw new IllegalArgumentException("Use a radius of 1..8 inside world bounds");
        }
        if (pending() && !recover()) throw new IOException("Load pending physics chunks before changing the watched zone");
        JsonObject next = encode(selected, requestedRadius, moves);
        store.updateState(next); decode(next); failure = null; resetScan();
        waiting = "watching " + center.toShortString() + " radius " + radius;
    }

    public void off() throws IOException {
        if (pending() && !recover()) throw new IOException("Load pending physics chunks before disabling physics");
        JsonObject next = encode(null, 0, moves); store.updateState(next); decode(next);
        resetScan(); failure = null; waiting = "off";
    }

    public long moves() { return moves; }
    public boolean pending() { return !store.pending().isEmpty(); }
    public String status() {
        return "Physics: " + (failure == null ? waiting : "STOPPED: " + failure) + "; zone="
                + (center == null ? "off" : center.toShortString() + " radius " + radius)
                + "; queued=" + queue.size() + "; blockMoves=" + moves + "; pending=" + store.pending().size();
    }

    /** Returns false without loading chunks. An unexpected real block preserves the journal and fails closed. */
    public boolean recover() throws IOException {
        try {
            for (var change : store.pending()) if (!world.isChunkLoaded(position(change.key()))) {
                waiting = "waiting for recovery chunks"; return false;
            }
            if (pending()) { store.recover(access); store.checkpoint(access); decode(store.state()); }
            WorldMutationProtection.release(world, blockOwner);
            failure = null; return true;
        } catch (IOException | RuntimeException exception) {
            failure = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
            throw exception;
        }
    }

    public void tick(PerformanceRuntime runtime, long serverTick) throws IOException {
        if (failure != null || center == null && !pending()) return;
        if (pending() && !recover()) return;
        scan(runtime);
        if (serverTick % 20 == 0) evaluate(runtime);
    }

    /** Direct bounded step for GameTests; production calls tick and permits movement only every twenty server ticks. */
    public void cycle(PerformanceRuntime runtime) throws IOException {
        if (failure != null || center == null && !pending()) return;
        if (pending() && !recover()) return;
        scan(runtime); evaluate(runtime);
    }

    private void scan(PerformanceRuntime runtime) {
        if (center == null) return;
        int edge = radius * 2 + 1, cells = edge * edge * edge;
        for (int checked = 0; checked < SCAN_PER_TICK && queue.size() < QUEUE_LIMIT; checked++) {
            if (!runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL)) return;
            int index = cursor; cursor = (cursor + 1) % cells;
            BlockPos position = center.add(index % edge - radius, index / (edge * edge) - radius,
                    index / edge % edge - radius);
            if (!world.isChunkLoaded(position)) { waiting = "some watched cells are unloaded"; continue; }
            if (PhysicsObservation.material(world.getBlockState(position)) != null && queued.add(position)) queue.addLast(position);
        }
        runtime.backlog("physics", queue.size());
    }

    private void evaluate(PerformanceRuntime runtime) throws IOException {
        if (center == null || queue.isEmpty()) return;
        try {
            int attempts = Math.min(queue.size(), 4);
            // Assessing one component removes all its queued members; it may drain the queue early.
            for (int attempt = 0; attempt < attempts && !queue.isEmpty(); attempt++) {
                if (runtime.budget().remaining(TickBudget.Kind.STRUCTURE_NODE) == 0) return;
                BlockPos position = queue.removeFirst(); queued.remove(position);
                var observation = PhysicsObservation.inspect(world, center, radius, position, runtime);
                waiting = observation.reason();
                if (!observation.complete()) continue;
                // A fresh component accounts for every queued member; avoid assessing it repeatedly this cycle.
                queued.removeAll(observation.blocks().keySet());
                queue.removeIf(observation.blocks()::containsKey);
                if (observation.load().stable()) { waiting = "observed component is stable"; continue; }
                var unstable = observation.load().unstable().stream().map(PhysicsObservation::position)
                        .sorted(Comparator.comparingInt(BlockPos::getY).thenComparingInt(BlockPos::getX).thenComparingInt(BlockPos::getZ)).toList();
                for (BlockPos source : unstable) {
                    BlockPos destination = destination(source, runtime);
                    if (destination == null) continue;
                    move(source, destination, observation.blocks().get(source));
                    waiting = "moved one unstable block " + source.toShortString() + " -> " + destination.toShortString();
                    runtime.backlog("physics", queue.size()); return;
                }
                waiting = "unstable component has no safe empty fall path inside the zone";
            }
        } catch (IOException | RuntimeException exception) {
            decode(store.state());
            failure = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
            throw exception;
        } finally {
            runtime.backlog("physics", queue.size());
        }
    }

    private BlockPos destination(BlockPos source, PerformanceRuntime runtime) {
        // Attached fragile blocks, fluid, inventories and entities are deliberately left untouched.
        for (Direction direction : Direction.values()) {
            BlockPos neighbor = source.offset(direction);
            if (!world.isChunkLoaded(neighbor) || !runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL)) return null;
            BlockState state = world.getBlockState(neighbor);
            if (state.hasBlockEntity() || !state.getFluidState().isEmpty()
                    || !state.isAir() && PhysicsObservation.material(state) == null && !state.isSolidBlock(world, neighbor)) return null;
        }
        BlockPos result = null;
        for (int distance = 1; distance <= MAX_DROP; distance++) {
            BlockPos next = source.down(distance);
            if (!PhysicsObservation.contains(center, radius, next) || !world.isInBuildLimit(next)) break;
            if (!world.isChunkLoaded(next) || !runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL)) return null;
            BlockState actual = world.getBlockState(next);
            if (!actual.isAir() || !actual.getFluidState().isEmpty()) break;
            if (!world.getOtherEntities(null, new Box(source).stretch(0, -distance, 0)).isEmpty()) return null;
            result = next;
        }
        return result;
    }

    private void move(BlockPos source, BlockPos destination, BlockState before) throws IOException {
        if (before == null || PhysicsObservation.material(before) == null || !world.getBlockState(source).equals(before)
                || !world.getBlockState(destination).isAir()) throw new IOException("Physics movement observation changed");
        try {
            WorldMutationProtection.bind(world, source, blockOwner);
            WorldMutationProtection.bind(world, destination, blockOwner);
            // The player may have just placed this block; establish its real disk baseline before the WAL.
            CheckedWorldFlush.flush(world, List.of(source, destination));
            JsonObject next = encode(center, radius, Math.addExact(moves, 1));
            store.transact(next, List.of(new WorldTransactionStore.Change(key(source), state(before), state(Blocks.AIR.getDefaultState())),
                    new WorldTransactionStore.Change(key(destination), state(world.getBlockState(destination)), state(before))), access);
            decode(store.state());
            store.checkpoint(access);
        } finally {
            if (!pending()) WorldMutationProtection.release(world, blockOwner);
        }
    }

    @Override public void close() throws IOException {
        if (pending()) recover();
        if (!pending()) WorldMutationProtection.release(world, blockOwner);
    }

    private void resetScan() { cursor = 0; queue.clear(); queued.clear(); }
    private static JsonObject empty(ServerWorld world) {
        JsonObject state = new JsonObject(); state.addProperty("version", 1);
        state.addProperty("dimension", world.getRegistryKey().getValue().toString());
        state.add("center", JsonNull.INSTANCE); state.addProperty("radius", 0); state.addProperty("moves", 0);
        return state;
    }
    private JsonObject encode(BlockPos selected, int selectedRadius, long completed) {
        JsonObject state = empty(world);
        if (selected != null) state.addProperty("center", key(selected));
        state.addProperty("radius", selectedRadius); state.addProperty("moves", completed); return state;
    }
    private void decode(JsonObject state) throws IOException {
        try {
            if (!state.keySet().equals(Set.of("version", "dimension", "center", "radius", "moves"))
                    || !number(state, "version") || !number(state, "radius") || !number(state, "moves")
                    || !state.get("dimension").isJsonPrimitive() || !state.getAsJsonPrimitive("dimension").isString()
                    || !state.get("center").isJsonNull() && (!state.get("center").isJsonPrimitive() || !state.getAsJsonPrimitive("center").isString())
                    || state.get("version").getAsBigDecimal().intValueExact() != 1
                    || !state.get("dimension").getAsString().equals(world.getRegistryKey().getValue().toString())) {
                throw new IllegalArgumentException("Unknown physics schema or dimension");
            }
            BlockPos next = state.get("center").isJsonNull() ? null : position(state.get("center").getAsString());
            int selectedRadius = state.get("radius").getAsBigDecimal().intValueExact();
            long completed = state.get("moves").getAsBigDecimal().longValueExact();
            if (completed < 0 || next == null && selectedRadius != 0 || next != null && (selectedRadius < 1 || selectedRadius > MAX_RADIUS
                    || !world.isInBuildLimit(next.add(0, -selectedRadius - 1, 0)) || !world.isInBuildLimit(next.add(0, selectedRadius + 1, 0))
                    || Math.abs((long) next.getX()) + selectedRadius + 1 > 29_999_984
                    || Math.abs((long) next.getZ()) + selectedRadius + 1 > 29_999_984)) {
                throw new IllegalArgumentException("Invalid watched physics zone");
            }
            center = next; radius = selectedRadius; moves = completed;
        } catch (RuntimeException exception) { throw new IOException("Physics save rejected", exception); }
    }
    private static boolean number(JsonObject object, String key) {
        return object.get(key).isJsonPrimitive() && object.getAsJsonPrimitive(key).isNumber();
    }
    private void validatePendingMove() throws IOException {
        if (!pending()) return;
        if (store.pending().size() != 2 || moves == 0) throw new IOException("A pending physics move requires exactly two cells");
        WorldTransactionStore.PendingChange removal = null, placement = null;
        for (var change : store.pending()) {
            if (change.allowedValues().size() != 2) throw new IOException("Unexpected intermediate physics block state");
            BlockState before = parseState(change.before()), after = parseState(change.after());
            if (!before.isAir() && after.isAir() && removal == null) removal = change;
            else if (before.isAir() && !after.isAir() && placement == null) placement = change;
            else throw new IOException("Physics move must conserve one supported block state");
        }
        if (removal == null || placement == null || !removal.before().equals(placement.after())) {
            throw new IOException("Physics journal changes block type or count");
        }
        BlockPos source = position(removal.key()), destination = position(placement.key());
        long drop = (long) source.getY() - destination.getY();
        if (source.getX() != destination.getX() || source.getZ() != destination.getZ() || drop < 1 || drop > MAX_DROP) {
            throw new IOException("Physics journal moves outside the bounded vertical fall path");
        }
    }
    private static String key(BlockPos pos) { return "block/" + pos.getX() + "/" + pos.getY() + "/" + pos.getZ(); }
    private static BlockPos position(String key) {
        String[] parts = key.split("/", -1);
        if (parts.length != 4 || !parts[0].equals("block")) throw new IllegalArgumentException("Invalid physics block key");
        int x = Integer.parseInt(parts[1]), y = Integer.parseInt(parts[2]), z = Integer.parseInt(parts[3]);
        if (Math.abs((long) x) > 29_999_984 || Math.abs((long) z) > 29_999_984) throw new IllegalArgumentException("Physics position outside world bounds");
        BlockPos position = new BlockPos(x, y, z);
        if (!key(position).equals(key)) throw new IllegalArgumentException("Noncanonical physics block key");
        return position;
    }
    private static String state(BlockState state) { return NbtHelper.fromBlockState(state).toString(); }
    private BlockState parseState(String value) throws IOException {
        try {
            var nbt = StringNbtReader.parse(value);
            BlockState state = NbtHelper.toBlockState(world.getRegistryManager().getWrapperOrThrow(RegistryKeys.BLOCK), nbt);
            if ((!state.isAir() && PhysicsObservation.material(state) == null) || !state(state).equals(value)) {
                throw new IOException("Unknown or unsupported physics journal block state");
            }
            return state;
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) { throw new IOException("Malformed physics journal state", exception); }
    }
    private final class Access implements WorldTransactionStore.WorldAccess {
        @Override public String read(String key) throws IOException {
            BlockPos pos = position(key);
            if (!world.isChunkLoaded(pos)) throw new IOException("Physics journal chunk unloaded");
            return state(world.getBlockState(pos));
        }
        @Override public void write(String key, String value) throws IOException {
            BlockPos pos = position(key);
            if (!world.isChunkLoaded(pos)) throw new IOException("Physics journal chunk unloaded");
            BlockState after = parseState(value);
            // No neighbor callbacks may create drops or cascading unrelated terrain changes inside this WAL.
            try (var ignored = WorldMutationProtection.permit(blockOwner)) {
                if (!world.getBlockState(pos).equals(after)
                        && !world.setBlockState(pos, after, Block.NOTIFY_LISTENERS | Block.FORCE_STATE)) {
                    throw new IOException("Could not apply journaled physical block move");
                }
            }
        }
        @Override public void flush() throws IOException {
            CheckedWorldFlush.flush(world, store.pending().stream().map(change -> position(change.key())).toList());
        }
    }
}
