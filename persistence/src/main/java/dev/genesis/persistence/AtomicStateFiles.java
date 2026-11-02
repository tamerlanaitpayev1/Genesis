package dev.genesis.persistence;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Bounded retry for temporary sharing conflicts; never changes permissions or deletes the destination. */
public final class AtomicStateFiles {
    static final int MAX_ATTEMPTS = 3;
    static final long RETRY_MILLIS = 20;
    @FunctionalInterface interface Move { void run(Path source, Path destination, boolean atomic) throws IOException; }
    @FunctionalInterface interface Pause { void run(long millis) throws InterruptedException; }
    private AtomicStateFiles() { }

    public static void replace(Path source, Path destination) throws IOException {
        replace(source, destination, (from, to, atomic) -> {
            if (atomic) Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }, Thread::sleep);
    }

    static void replace(Path source, Path destination, Move move, Pause pause) throws IOException {
        AccessDeniedException first = null;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            if (Thread.currentThread().isInterrupted()) throw interrupted(first);
            try {
                try { move.run(source, destination, true); }
                catch (AtomicMoveNotSupportedException unsupported) { move.run(source, destination, false); }
                return;
            } catch (AccessDeniedException denied) {
                if (first == null) first = denied;
                else if (first != denied) first.addSuppressed(denied);
                // Never replay a move with a missing source; a directory is not a temporary file lock.
                if (attempt + 1 == MAX_ATTEMPTS || !Files.exists(source, LinkOption.NOFOLLOW_LINKS)
                        || Files.isDirectory(destination, LinkOption.NOFOLLOW_LINKS)) throw first;
                try { pause.run(RETRY_MILLIS); }
                catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    var failure = interrupted(first); failure.addSuppressed(stop); throw failure;
                }
            }
        }
        throw new AssertionError("Bounded replacement did not return or fail");
    }

    private static InterruptedIOException interrupted(IOException cause) {
        var failure = new InterruptedIOException("Snapshot replacement interrupted");
        if (cause != null) failure.initCause(cause);
        return failure;
    }
}
