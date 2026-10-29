package dev.genesis.persistence;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class AtomicStateFilesTest {
    @TempDir Path directory;
    private Path source() throws IOException { return Files.writeString(directory.resolve("candidate"), "new state"); }
    private Path destination() throws IOException { return Files.writeString(directory.resolve("snapshot"), "old state"); }

    @Test void transientSharingConflictKeepsOriginalUntilAtomicReplacement() throws IOException {
        Path from = source(), to = destination(); var calls = new AtomicInteger(); var waits = new ArrayList<Long>();
        AtomicStateFiles.replace(from, to, (s, d, atomic) -> {
            assertTrue(atomic, "Sharing conflicts must not downgrade to non-atomic replacement");
            assertEquals("old state", Files.readString(d));
            if (calls.incrementAndGet() < 3) throw new AccessDeniedException(d.toString());
            Files.move(s, d, StandardCopyOption.REPLACE_EXISTING);
        }, waits::add);
        assertEquals(3, calls.get()); assertEquals(java.util.List.of(20L, 20L), waits);
        assertEquals("new state", Files.readString(to)); assertFalse(Files.exists(from));
    }

    @Test void persistentDenialIsBoundedAndPreservesBothFiles() throws IOException {
        Path from = source(), to = destination(); var calls = new AtomicInteger(); var waits = new ArrayList<Long>();
        var failure = assertThrows(AccessDeniedException.class, () -> AtomicStateFiles.replace(from, to, (s, d, atomic) -> {
            calls.incrementAndGet(); throw new AccessDeniedException(d.toString());
        }, waits::add));
        assertEquals(3, calls.get()); assertEquals(2, waits.size()); assertEquals(2, failure.getSuppressed().length);
        assertEquals("old state", Files.readString(to)); assertEquals("new state", Files.readString(from));
    }

    @Test void unsupportedAtomicMoveUsesExistingFallbackOnly() throws IOException {
        Path from = source(), to = destination(); var modes = new ArrayList<Boolean>();
        AtomicStateFiles.replace(from, to, (s, d, atomic) -> {
            modes.add(atomic);
            if (atomic) throw new AtomicMoveNotSupportedException(s.toString(), d.toString(), "fixture");
            Files.move(s, d, StandardCopyOption.REPLACE_EXISTING);
        }, delay -> fail("No retry needed"));
        assertEquals(java.util.List.of(true, false), modes); assertEquals("new state", Files.readString(to));
    }

    @Test void unrelatedIoFailureDoesNotRetryOrOverwrite() throws IOException {
        Path from = source(), to = destination(); var calls = new AtomicInteger(); var original = new IOException("device failure");
        assertSame(original, assertThrows(IOException.class, () -> AtomicStateFiles.replace(from, to, (s, d, atomic) -> {
            calls.incrementAndGet(); throw original;
        }, delay -> fail("Unrelated IO must not retry"))));
        assertEquals(1, calls.get()); assertEquals("old state", Files.readString(to)); assertTrue(Files.exists(from));
    }

    @Test void interruptionStopsRetryAndPreservesOriginalAndInterruptFlag() throws IOException {
        Path from = source(), to = destination(); var calls = new AtomicInteger();
        try {
            assertThrows(InterruptedIOException.class, () -> AtomicStateFiles.replace(from, to, (s, d, atomic) -> {
                calls.incrementAndGet(); throw new AccessDeniedException(d.toString());
            }, delay -> { throw new InterruptedException("cancelled"); }));
            assertTrue(Thread.currentThread().isInterrupted()); assertEquals(1, calls.get());
        } finally { Thread.interrupted(); }
        assertEquals("old state", Files.readString(to)); assertEquals("new state", Files.readString(from));
    }

    @Test void anAlreadyAppliedMoveCannotBeReplayed() throws IOException {
        Path from = source(), to = destination(); var calls = new AtomicInteger();
        assertThrows(AccessDeniedException.class, () -> AtomicStateFiles.replace(from, to, (s, d, atomic) -> {
            calls.incrementAndGet(); Files.move(s, d, StandardCopyOption.REPLACE_EXISTING);
            throw new AccessDeniedException(d.toString());
        }, delay -> fail("Missing source cannot be retried")));
        assertEquals(1, calls.get()); assertEquals("new state", Files.readString(to));
    }

    @Test void existingDirectoryIsNeverDeletedOrRetried() throws IOException {
        Path from = source(), to = Files.createDirectory(directory.resolve("folder"));
        var calls = new AtomicInteger();
        assertThrows(AccessDeniedException.class, () -> AtomicStateFiles.replace(from, to, (s, d, atomic) -> {
            calls.incrementAndGet(); throw new AccessDeniedException(d.toString());
        }, delay -> fail("Directory is not a sharing conflict")));
        assertEquals(1, calls.get()); assertTrue(Files.isDirectory(to)); assertTrue(Files.exists(from));
    }
}
