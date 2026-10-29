package dev.genesis.fabric.factory.rail;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Durable safety ownership only: it contains no cargo, fuel, or movement permission. Orphans remain stopped. */
final class RailSafetyIndex {
    private static final int MAX_CARTS = 160;
    private static final int MAX_OWNERS = 32;
    record Binding(String owner, BlockPos station) { }
    private final Path path;
    private Map<String, Binding> bindings = new LinkedHashMap<>();
    RailSafetyIndex(ServerWorld world) throws IOException {
        var dimension = world.getRegistryKey().getValue();
        String dimensionKey = Base64.getUrlEncoder().withoutPadding().encodeToString(dimension.toString().getBytes(StandardCharsets.UTF_8));
        path = world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/rail/" + dimensionKey + ".json");
        if (!Files.exists(path)) return;
        if (Files.size(path) > 65_536) throw new IOException("Oversized rail safety index");
        try {
            var json = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!json.keySet().equals(Set.of("version", "bindings")) || json.get("version").getAsInt() != 1) throw new IllegalArgumentException("Unknown rail safety schema");
            var values = json.getAsJsonArray("bindings");
            if (values.size() > MAX_CARTS) throw new IllegalArgumentException("Too many safety bindings");
            for (var value : values) {
                JsonObject record = value.getAsJsonObject();
                if (!record.keySet().equals(Set.of("cart", "owner", "x", "y", "z"))) throw new IllegalArgumentException("Invalid safety binding");
                String id = UUID.fromString(record.get("cart").getAsString()).toString();
                String owner = UUID.fromString(record.get("owner").getAsString()).toString();
                BlockPos pos = new BlockPos(record.get("x").getAsInt(), record.get("y").getAsInt(), record.get("z").getAsInt());
                if (Math.abs((long) pos.getX()) > 30_000_000 || Math.abs((long) pos.getZ()) > 30_000_000 || Math.abs((long) pos.getY()) > 4096
                        || bindings.put(id, new Binding(owner, pos)) != null) throw new IllegalArgumentException("Invalid safety position/duplicate cart");
            }
            validateOwners(bindings);
        } catch (RuntimeException invalid) { throw new IOException("Invalid rail safety index; carts remain stopped", invalid); }
    }
    Binding get(String cart) { return bindings.get(cart); }
    Set<BlockPos> stations() { var result = new LinkedHashSet<BlockPos>(); bindings.values().forEach(value -> result.add(value.station())); return Set.copyOf(result); }
    List<String> members(String owner) { return bindings.entrySet().stream().filter(entry -> entry.getValue().owner().equals(owner)).map(Map.Entry::getKey).toList(); }
    void bind(String owner, BlockPos station, List<String> ids) throws IOException {
        var next = new LinkedHashMap<>(bindings);
        for (String id : ids) {
            Binding existing = next.get(id);
            if (existing != null && (!existing.owner.equals(owner) || !existing.station.equals(station))) throw new IOException("Cart already has a durable rail owner");
            next.put(id, new Binding(owner, station.toImmutable()));
        }
        if (next.size() > MAX_CARTS) throw new IOException("Rail safety limit: 160 carts");
        try { validateOwners(next); } catch (IllegalArgumentException invalid) { throw new IOException(invalid.getMessage(), invalid); }
        write(next);
    }
    private static void validateOwners(Map<String, Binding> values) {
        var owners = new HashMap<String, BlockPos>();
        for (var binding : values.values()) {
            BlockPos previous = owners.putIfAbsent(binding.owner(), binding.station());
            if (previous != null && !previous.equals(binding.station())) throw new IllegalArgumentException("Rail owner has conflicting station positions");
        }
        if (owners.size() > MAX_OWNERS) throw new IllegalArgumentException("Rail safety limit: 32 controlled trains, including unloaded trains");
    }
    void release(String owner) throws IOException {
        var next = new LinkedHashMap<>(bindings); next.values().removeIf(value -> value.owner.equals(owner)); write(next);
    }
    void releaseCart(String cart) throws IOException { var next = new LinkedHashMap<>(bindings); next.remove(cart); write(next); }
    private void write(Map<String, Binding> next) throws IOException {
        if (next.equals(bindings)) return;
        var root = new JsonObject(); root.addProperty("version", 1); var entries = new JsonArray();
        next.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            var value = new JsonObject(); value.addProperty("cart", entry.getKey()); value.addProperty("owner", entry.getValue().owner);
            BlockPos pos = entry.getValue().station; value.addProperty("x", pos.getX()); value.addProperty("y", pos.getY()); value.addProperty("z", pos.getZ()); entries.add(value);
        }); root.add("bindings", entries);
        Files.createDirectories(path.getParent()); Path temp = path.resolveSibling(path.getFileName() + ".tmp");
        byte[] bytes = root.toString().getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
        }
        Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); bindings = next;
    }
}
