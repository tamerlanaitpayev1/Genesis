package dev.genesis.fabric.live;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ActionResult;
import net.minecraft.util.math.BlockPos;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Server-thread ownership of pending WAL block keys; inventories have their separate protection registry. */
public final class WorldMutationProtection {
    private static final Map<ServerWorld, Map<BlockPos, String>> WORLDS = new IdentityHashMap<>();
    private static final ThreadLocal<String> PERMIT = new ThreadLocal<>();
    private static boolean registered;

    private WorldMutationProtection() { }

    /** Use the normalized absolute journal path as owner, so reopening that same journal retains its lease. */
    public static void bind(ServerWorld world, BlockPos position, String owner) {
        Objects.requireNonNull(world, "world"); Objects.requireNonNull(position, "position"); requireOwner(owner);
        Map<BlockPos, String> bindings = WORLDS.computeIfAbsent(world, ignored -> new HashMap<>());
        String current = bindings.get(position);
        if (current != null && !current.equals(owner)) throw new IllegalStateException("Another journal owns block " + position.toShortString());
        bindings.put(position.toImmutable(), owner);
    }

    /** Call only after checkpoint successfully cleared the durable pending list. A failed flush keeps ownership. */
    public static void release(ServerWorld world, String owner) {
        requireOwner(owner);
        Map<BlockPos, String> bindings = WORLDS.get(world);
        if (bindings == null) return;
        bindings.values().removeIf(owner::equals);
        if (bindings.isEmpty()) WORLDS.remove(world);
    }

    public static boolean isProtected(ServerWorld world, BlockPos position) { return owner(world, position) != null; }
    public static boolean isOwnedByAnother(ServerWorld world, BlockPos position, String expectedOwner) {
        requireOwner(expectedOwner);
        String current = owner(world, position);
        return current != null && !current.equals(expectedOwner);
    }
    public static boolean isBlocked(ServerWorld world, BlockPos position) {
        String owner = owner(world, position);
        return owner != null && !owner.equals(PERMIT.get());
    }

    /** Scope narrowly around the journal's world.write call, never around an entire server tick. */
    public static Scope permit(String owner) {
        requireOwner(owner);
        String previous = PERMIT.get(); PERMIT.set(owner);
        return new Scope(previous);
    }

    public static final class Scope implements AutoCloseable {
        private final String previous;
        private boolean closed;
        private Scope(String previous) { this.previous = previous; }
        @Override public void close() {
            if (closed) return;
            if (previous == null) PERMIT.remove(); else PERMIT.set(previous);
            closed = true;
        }
    }

    public static void clear(MinecraftServer server) { WORLDS.keySet().removeIf(world -> world.getServer() == server); }

    public static void register() {
        if (registered) return;
        registered = true;
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, entity) ->
                !(world instanceof ServerWorld serverWorld) || !isProtected(serverWorld, pos));
        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) ->
                world instanceof ServerWorld serverWorld && isProtected(serverWorld, pos) ? ActionResult.FAIL : ActionResult.PASS);
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!(world instanceof ServerWorld serverWorld)) return ActionResult.PASS;
            return isProtected(serverWorld, hit.getBlockPos()) || isProtected(serverWorld, hit.getBlockPos().offset(hit.getSide()))
                    ? ActionResult.FAIL : ActionResult.PASS;
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(WorldMutationProtection::clear);
    }

    private static String owner(ServerWorld world, BlockPos position) {
        Map<BlockPos, String> bindings = WORLDS.get(world);
        return bindings == null ? null : bindings.get(position);
    }
    private static void requireOwner(String owner) {
        if (owner == null || owner.isBlank()) throw new IllegalArgumentException("A journal owner is required");
    }
}
