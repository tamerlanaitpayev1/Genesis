package dev.genesis.persistence;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Locale;

/** Test-only cleanup for briefly delayed Windows deletions; permanent I/O errors still fail the test. */
final class TestTempDirectoryCleanup {
    private static final int ATTEMPTS = 6;
    private TestTempDirectoryCleanup() { }

    static void delete(Path directory) throws IOException {
        delete(directory, TestTempDirectoryCleanup::deleteTree, Thread::sleep,
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows"));
    }

    @FunctionalInterface interface Deletion { void run(Path root) throws IOException; }
    @FunctionalInterface interface Pause { void sleep(long milliseconds) throws InterruptedException; }

    static void delete(Path directory, Deletion deletion, Pause pause, boolean windows) throws IOException {
        if (directory == null) return; // A failed @TempDir injection created nothing owned by this test.
        var earlier = new ArrayList<IOException>();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            Path root = verifiedRoot(directory);
            if (root == null) return;
            try {
                deletion.run(root);
                if (!Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) throw new DirectoryNotEmptyException(root.toString());
                return;
            } catch (IOException failure) {
                boolean transientDelete = failure instanceof AccessDeniedException || failure instanceof DirectoryNotEmptyException;
                if (!windows || !transientDelete || attempt == ATTEMPTS - 1) {
                    earlier.stream().filter(previous -> previous != failure).forEach(failure::addSuppressed);
                    throw failure;
                }
                earlier.add(failure);
                try { pause.sleep(25L << attempt); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    IOException failureToWait = new IOException("Interrupted while deleting the test temporary directory", interrupted);
                    earlier.forEach(failureToWait::addSuppressed);
                    throw failureToWait;
                }
            }
        }
    }

    private static Path verifiedRoot(Path directory) throws IOException {
        Path requested = directory.toAbsolutePath().normalize();
        if (requested.getFileName() == null || !requested.getFileName().toString().matches("junit-[0-9]+")) {
            throw new IOException("Refusing cleanup outside a JUnit-owned temporary directory: " + requested);
        }
        Path tempRoot = Path.of(System.getProperty("java.io.tmpdir")).toRealPath();
        // Canonical parents also handle Windows short-name aliases. Check even if the child is gone.
        if (requested.getParent() == null || !requested.getParent().toRealPath().equals(tempRoot)) {
            throw new IOException("Refusing cleanup outside java.io.tmpdir: " + requested);
        }
        if (Files.notExists(requested, LinkOption.NOFOLLOW_LINKS)) return null;
        if (Files.isSymbolicLink(requested)) throw new IOException("Refusing a linked temporary root: " + requested);
        Path real = requested.toRealPath();
        if (!real.getParent().equals(tempRoot)) throw new IOException("Temporary root resolves outside java.io.tmpdir: " + requested);
        return real;
    }

    static void deleteTree(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) throws IOException {
                // Do not follow a Windows junction/reparse point into a sibling or external tree.
                if (!directory.toRealPath().startsWith(root)) throw new IOException("Refusing to traverse outside test directory: " + directory);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                if (!file.toAbsolutePath().normalize().startsWith(root)) throw new IOException("File escaped test directory: " + file);
                Files.deleteIfExists(file); // A symlink is deleted as an entry; its target is never traversed.
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path directory, IOException failure) throws IOException {
                if (failure != null) throw failure;
                Files.deleteIfExists(directory);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
