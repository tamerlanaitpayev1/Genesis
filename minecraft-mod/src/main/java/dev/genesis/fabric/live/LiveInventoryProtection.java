package dev.genesis.fabric.live;

import net.minecraft.block.entity.BlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/** Server-thread registry for private stockpiles and exchange ports awaiting durable recovery. */
public final class LiveInventoryProtection {
    private static final Map<ServerWorld, Map<BlockPos, Binding>> WORLDS = new IdentityHashMap<>();

    private LiveInventoryProtection() { }

    /** Rebinding may strengthen protection, but never silently clears a failed transaction's freeze. */
    public static void bind(ServerWorld world, BlockPos pos, boolean privateStockpile) {
        Map<BlockPos, Binding> bindings = WORLDS.computeIfAbsent(world, ignored -> new HashMap<>());
        Binding previous = bindings.get(pos);
        bindings.put(pos.toImmutable(), new Binding(privateStockpile || previous != null && previous.stockpile,
                previous != null && previous.frozen));
    }

    public static void unbind(ServerWorld world, BlockPos pos) {
        Map<BlockPos, Binding> bindings = WORLDS.get(world);
        if (bindings == null) return;
        bindings.remove(pos);
        if (bindings.isEmpty()) WORLDS.remove(world);
    }

    public static void setFrozen(ServerWorld world, BlockPos pos, boolean frozen) {
        Map<BlockPos, Binding> bindings = WORLDS.get(world);
        Binding binding = bindings == null ? null : bindings.get(pos);
        if (binding == null) throw new IllegalStateException("Inventory must be bound before changing its freeze state");
        bindings.put(pos.toImmutable(), new Binding(binding.stockpile, frozen));
    }

    public static boolean isProtected(ServerWorld world, BlockPos pos) {
        Binding binding = binding(world, pos);
        return binding != null && (binding.stockpile || binding.frozen);
    }

    public static boolean isBound(ServerWorld world, BlockPos pos) {
        return binding(world, pos) != null;
    }

    public static boolean isFrozen(ServerWorld world, BlockPos pos) {
        Binding binding = binding(world, pos);
        return binding != null && binding.frozen;
    }

    /** Known native wrappers retain protection whenever either physical endpoint is frozen. */
    public static boolean isProtected(Inventory inventory) {
        if(inventory instanceof dev.genesis.fabric.mixin.DoubleInventoryAccess pair)
            return isProtected(pair.genesis$first()) || isProtected(pair.genesis$second());
        return inventory instanceof BlockEntity blockEntity && blockEntity.getWorld() instanceof ServerWorld world
                && isProtected(world, blockEntity.getPos());
    }

    /** Server shutdown fallback; closing one colony must instead unbind only its own positions. */
    public static void clear(MinecraftServer server) {
        WORLDS.keySet().removeIf(world -> world.getServer() == server);
    }

    private static Binding binding(ServerWorld world, BlockPos pos) {
        Map<BlockPos, Binding> bindings = WORLDS.get(world);
        return bindings == null ? null : bindings.get(pos);
    }

    private record Binding(boolean stockpile, boolean frozen) { }
}
