package dev.genesis.social;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ReportFilesTest {
    @TempDir Path directory;

    @Test
    void publishesAndReplacesExactUtf8ReportsWithoutLeavingSuccessfulTemporaries() throws IOException {
        Path destination = directory.resolve("reports/nested/decision-trace.csv");
        ReportFiles.write(destination, "tick,decision\n1,старое решение\n");
        String replacement = "tick,decision\n2,дерево → склад 🌳\n";

        ReportFiles.write(destination, replacement);

        assertArrayEquals(replacement.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(destination));
        try (var children = Files.list(destination.getParent())) {
            assertEquals(java.util.List.of(destination), children.toList(), "Successful publication must consume its temporary");
        }
    }

    @Test
    void rejectedDirectoryDestinationPreservesOldContentsAndUnpublishedUtf8Report() throws IOException {
        Path destination = Files.createDirectory(directory.resolve("decision-trace.csv"));
        String original = "unchanged previous content\n";
        Path marker = Files.writeString(destination.resolve("previous-report.txt"), original, StandardCharsets.UTF_8);
        String candidate = "tick,decision\n2000,сохранённый кандидат 🌳\n";

        assertThrows(IOException.class, () -> ReportFiles.write(destination, candidate));

        assertTrue(Files.isDirectory(destination), "A directory is not a temporary sharing conflict");
        assertEquals(original, Files.readString(marker, StandardCharsets.UTF_8));
        try (var children = Files.list(destination)) {
            assertEquals(java.util.List.of(marker), children.toList(), "Existing destination contents must remain unchanged");
        }
        java.util.List<Path> retained;
        try (var children = Files.list(directory)) {
            retained = children.filter(path -> path.getFileName().toString().startsWith(".genesis-report-")
                    && path.getFileName().toString().endsWith(".tmp")).toList();
        }
        assertEquals(1, retained.size(), "The failed publication must retain one inspectable candidate");
        assertArrayEquals(candidate.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(retained.getFirst()));
    }
}
