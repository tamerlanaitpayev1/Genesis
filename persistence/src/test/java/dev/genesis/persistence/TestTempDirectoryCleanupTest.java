package dev.genesis.persistence;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class TestTempDirectoryCleanupTest {
    @TempDir Path directory;
    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    @Test void removesOwnedNestedFilesAndIsIdempotent() throws IOException {
        Files.createDirectory(directory.resolve("nested"));
        Files.writeString(directory.resolve("nested/journal.json"), "durable test contents");
        TestTempDirectoryCleanup.delete(directory);
        assertTrue(Files.notExists(directory));
        TestTempDirectoryCleanup.delete(directory);
    }

    @Test void refusesTempRootAndNonJunitNamesWithoutDeletingThem() throws IOException {
        Path child = Files.createDirectory(directory.resolve("preserve"));
        Path retained = Files.writeString(child.resolve("value.txt"), "keep");
        assertThrows(IOException.class, () -> TestTempDirectoryCleanup.delete(child));
        assertThrows(IOException.class, () -> TestTempDirectoryCleanup.delete(Path.of(System.getProperty("java.io.tmpdir"))));
        assertEquals("keep", Files.readString(retained));
    }

    @Test void refusesJunitNamedDirectoryThatIsNotDirectlyInTheSystemTempRoot() throws IOException {
        Path child = Files.createDirectory(directory.resolve("junit-123"));
        Path retained = Files.writeString(child.resolve("value.txt"), "keep");
        assertThrows(IOException.class, () -> TestTempDirectoryCleanup.delete(child));
        assertEquals("keep", Files.readString(retained));
    }

    @Test void retriesTransientWindowsDeletionAndReallyRemovesTheDirectory() throws IOException {
        Files.writeString(directory.resolve("journal.json"), "test");
        int[] attempts = {0}; var waits = new ArrayList<Long>();
        TestTempDirectoryCleanup.delete(directory, root -> {
            if (++attempts[0] == 1) throw new DirectoryNotEmptyException(root.toString());
            if (attempts[0] == 2) throw new AccessDeniedException(root.toString());
            TestTempDirectoryCleanup.deleteTree(root);
        }, waits::add, true);
        assertEquals(3, attempts[0]); assertEquals(List.of(25L, 50L), waits);
        assertTrue(Files.notExists(directory));
    }

    @Test void persistentDeletionFailureRemainsAFailureAfterABoundedWait() throws IOException {
        Path retained = Files.writeString(directory.resolve("journal.json"), "keep");
        int[] attempts = {0}; var waits = new ArrayList<Long>();
        IOException failure = assertThrows(DirectoryNotEmptyException.class, () -> TestTempDirectoryCleanup.delete(directory, root -> {
            attempts[0]++; throw new DirectoryNotEmptyException(root.toString());
        }, waits::add, true));
        assertEquals(6, attempts[0]); assertEquals(List.of(25L, 50L, 100L, 200L, 400L), waits);
        assertEquals(5, failure.getSuppressed().length); assertEquals("keep", Files.readString(retained));
    }

    @Test void unrelatedIoFailureIsNeverRetriedOrSuppressed() {
        int[] attempts = {0}; IOException original = new IOException("real device failure");
        IOException thrown = assertThrows(IOException.class, () -> TestTempDirectoryCleanup.delete(directory, root -> {
            attempts[0]++; throw original;
        }, millis -> fail("Unexpected retry"), true));
        assertSame(original, thrown); assertEquals(1, attempts[0]);
    }

    @Test void otherPlatformsRetainImmediateFailureSemantics() {
        int[] attempts = {0};
        assertThrows(AccessDeniedException.class, () -> TestTempDirectoryCleanup.delete(directory, root -> {
            attempts[0]++; throw new AccessDeniedException(root.toString());
        }, millis -> fail("Unexpected non-Windows retry"), false));
        assertEquals(1, attempts[0]);
    }

    @Test void interruptionIsPreservedAndDoesNotHideTheDeletionError() {
        try {
            IOException failure = assertThrows(IOException.class, () -> TestTempDirectoryCleanup.delete(directory,
                    root -> { throw new DirectoryNotEmptyException(root.toString()); },
                    millis -> { throw new InterruptedException("cancel test"); }, true));
            assertTrue(Thread.currentThread().isInterrupted());
            assertInstanceOf(InterruptedException.class, failure.getCause());
            assertInstanceOf(DirectoryNotEmptyException.class, failure.getSuppressed()[0]);
        } finally { Thread.interrupted(); }
    }
}
