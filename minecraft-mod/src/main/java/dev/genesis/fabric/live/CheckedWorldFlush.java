package dev.genesis.fabric.live;

import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.ChunkSerializer;
import net.minecraft.world.chunk.WorldChunk;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Persists the actual journal chunks using checked I/O futures before the WAL is discarded. */
public final class CheckedWorldFlush {
    private CheckedWorldFlush() { }

    public static void flush(ServerWorld world, Collection<BlockPos> positions) throws IOException {
        if (world.savingDisabled) throw new IOException("World saving is disabled; journal retained");
        if (!(world.getServer() instanceof ChunkSaveFailureTracker tracker)) {
            throw new IOException("Required chunk-save failure tracker is unavailable; journal retained");
        }
        checkFailure(tracker);
        var manager = world.getChunkManager();
        var chunks = new LinkedHashSet<ChunkPos>();
        for (BlockPos position : positions) chunks.add(new ChunkPos(position));
        var writes = new ArrayList<CompletableFuture<Void>>();
        try {
            for (ChunkPos position : chunks) {
                WorldChunk chunk = manager.getWorldChunk(position.x, position.z);
                if (chunk == null) throw new IOException("Journal chunk unloaded before save: " + position);
                // Vanilla save(true) swallows individual serializer/write failures. Await the
                // original futures ourselves, so even an already-completed failed write is seen.
                writes.add(manager.chunkLoadingManager.setNbt(position, ChunkSerializer.serialize(world, chunk)));
            }
            CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).join();
            // Writes above acknowledge actual chunk output; completeAll additionally synchronizes
            // region storage. Server-thread ownership prevents later world edits during this call.
            manager.chunkLoadingManager.completeAll();
            checkFailure(tracker);
        } catch (CompletionException exception) {
            throw new IOException("Could not persist journal chunks; journal retained", exception.getCause());
        } catch (RuntimeException exception) {
            throw new IOException("Could not serialize or flush journal chunks; journal retained", exception);
        }
    }

    private static void checkFailure(ChunkSaveFailureTracker tracker) throws IOException {
        IOException failure = tracker.genesis$getChunkSaveFailure();
        if (failure != null) throw new IOException("A chunk save failed earlier in this server session; journal retained", failure);
    }
}
