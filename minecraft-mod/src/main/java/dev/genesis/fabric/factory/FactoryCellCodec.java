package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.util.Set;

/** A block and its factory inventory are one WAL endpoint, including a stable newly allocated identity. */
public final class FactoryCellCodec {
    private static final ThreadLocal<Placement> PLACEMENT = new ThreadLocal<>();
    private record Placement(ServerWorld world, BlockPos pos, BlockState block, FactoryNodeState node, Thread thread) { }
    public record Cell(BlockState block, FactoryNodeState node) {
        public Cell {
            if (block == null || block.hasBlockEntity() != (node != null)
                    || node != null && !(block.getBlock() instanceof FactoryNodeBlock))
                throw new IllegalArgumentException("Unsupported factory construction cell");
            if (node != null) { node.validate(); node = node.copy(); }
        }
    }
    private FactoryCellCodec() { }

    /** Constructor-only hook: unrelated positions, states and threads cannot inherit a placement snapshot. */
    static FactoryNodeState initialState(BlockPos pos, BlockState block, FactoryNodeState fallback) {
        Placement placement = PLACEMENT.get();
        if (placement != null && placement.thread() == Thread.currentThread()
                && placement.world().getServer().isOnThread() && placement.pos().equals(pos)
                && placement.block().equals(block) && placement.world().getBlockState(pos).equals(block)) {
            PLACEMENT.remove(); // A single creation consumes this scope before any world callbacks can create another BE.
            return placement.node().copy();
        }
        return fallback;
    }

    public static Cell read(ServerWorld world, BlockPos pos) throws IOException {
        if (!world.isChunkLoaded(pos)) throw new IOException("Construction cell chunk unavailable");
        BlockState block = world.getBlockState(pos);
        if (!block.hasBlockEntity()) return new Cell(block, null);
        if (!(world.getBlockEntity(pos) instanceof FactoryNodeEntity node)) throw new IOException("Unsupported construction inventory");
        return new Cell(block, node.snapshot());
    }

    public static String encode(ServerWorld world, Cell cell) {
        var json = new JsonObject(); json.addProperty("version", 1);
        json.addProperty("block", NbtHelper.fromBlockState(cell.block()).toString());
        json.addProperty("node", cell.node() == null ? "" : cell.node().encode(world.getRegistryManager()));
        String value = json.toString();
        if (value.length() > FactoryNodeState.MAX_SNAPSHOT_CHARS) throw new IllegalArgumentException("Oversized construction cell");
        return value;
    }

    public static Cell decode(ServerWorld world, String value) {
        try {
            if (value == null || value.length() > FactoryNodeState.MAX_SNAPSHOT_CHARS) throw new IllegalArgumentException("Oversized construction cell");
            var json = JsonParser.parseString(value).getAsJsonObject();
            if (!json.keySet().equals(Set.of("version", "block", "node")) || FactoryNodeState.integer(json, "version") != 1)
                throw new IllegalArgumentException("Unknown construction cell schema");
            String block = FactoryNodeState.string(json, "block"), node = FactoryNodeState.string(json, "node");
            var state = NbtHelper.toBlockState(world.getRegistryManager().getWrapperOrThrow(RegistryKeys.BLOCK), StringNbtReader.parse(block));
            if (!NbtHelper.fromBlockState(state).toString().equals(block)) throw new IllegalArgumentException("Noncanonical construction state");
            var cell = new Cell(state, node.isEmpty() ? null : FactoryNodeState.decode(node, world.getRegistryManager()));
            if (!encode(world, cell).equals(value)) throw new IllegalArgumentException("Noncanonical construction cell");
            return cell;
        } catch (Exception error) { throw new IllegalArgumentException("Invalid construction cell", error); }
    }

    /** The enclosing factory Access owns the world protection permit for this exact journal. */
    public static void write(ServerWorld world, BlockPos pos, Cell next) throws IOException {
        if (!world.getServer().isOnThread() || !world.isChunkLoaded(pos)) throw new IOException("Construction write unavailable");
        if (PLACEMENT.get() != null) throw new IOException("Nested factory cell placement");
        Cell current = read(world, pos);
        if (!current.block().isOf(next.block().getBlock()) && current.node() != null && !empty(current.node()))
            throw new IOException("Construction cannot remove a stocked machine");
        try {
            if (next.node() != null) PLACEMENT.set(new Placement(world, pos.toImmutable(), next.block(), next.node(), Thread.currentThread()));
            if (!current.block().equals(next.block()))
                world.setBlockState(pos, next.block(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            if (next.node() != null) {
                if (!(world.getBlockEntity(pos) instanceof FactoryNodeEntity entity)) throw new IOException("Factory placement did not create its inventory");
                // Same-block configuration changes retain the complete journaled identity too.
                entity.restore(next.node());
            }
        } finally { PLACEMENT.remove(); }
        if (!encode(world, read(world, pos)).equals(encode(world, next))) throw new IOException("Construction cell write was refused");
    }

    public static boolean empty(FactoryNodeState node) {
        return node.items.stream().allMatch(net.minecraft.item.ItemStack::isEmpty) && node.energy == 0 && node.fluids.isEmpty()
                && node.job.isEmpty() && FactoryThermal.storedHeat(node) == 0;
    }
}
