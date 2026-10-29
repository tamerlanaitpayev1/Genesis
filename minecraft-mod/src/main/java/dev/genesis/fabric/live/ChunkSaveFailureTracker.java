package dev.genesis.fabric.live;

import java.io.IOException;

/** Implemented by the required server mixin; the first save failure stays latched until restart. */
public interface ChunkSaveFailureTracker {
    IOException genesis$getChunkSaveFailure();
}
