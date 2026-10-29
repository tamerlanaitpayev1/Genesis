package dev.genesis.fabric.mixin;

import dev.genesis.fabric.live.ChunkSaveFailureTracker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.storage.StorageKey;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

/** Vanilla reports many save errors instead of throwing them; retain their original cause. */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerSaveFailureMixin implements ChunkSaveFailureTracker {
    @Unique private final AtomicReference<IOException> genesis$chunkSaveFailure = new AtomicReference<>();

    @Inject(method = "onChunkSaveFailure", at = @At("HEAD"))
    private void genesis$rememberChunkSaveFailure(Throwable cause, StorageKey storage, ChunkPos chunk,
                                                CallbackInfo callback) {
        genesis$chunkSaveFailure.compareAndSet(null,
                new IOException("Chunk save failed at " + chunk + " in " + storage, cause));
    }

    @Override public IOException genesis$getChunkSaveFailure() {
        return genesis$chunkSaveFailure.get();
    }
}
