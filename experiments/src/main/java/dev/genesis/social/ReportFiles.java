package dev.genesis.social;

import dev.genesis.persistence.AtomicStateFiles;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Readers see the old complete report or the new one on filesystems supporting atomic moves. */
final class ReportFiles {
    private ReportFiles() { }

    static void write(Path path, String text) throws IOException {
        Path destination = path.toAbsolutePath().normalize();
        Files.createDirectories(destination.getParent());
        Path temporary = Files.createTempFile(destination.getParent(), ".genesis-report-", ".tmp");
        Files.writeString(temporary, text, StandardCharsets.UTF_8);
        // A successful move consumes the temporary; retain unpublished bytes when writing or replacement fails.
        AtomicStateFiles.replace(temporary, destination);
    }
}
