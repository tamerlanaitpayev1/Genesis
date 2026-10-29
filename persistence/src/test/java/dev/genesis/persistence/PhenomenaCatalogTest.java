package dev.genesis.persistence;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class PhenomenaCatalogTest {
    @TempDir Path directory;
    @AfterEach void cleanup() throws IOException { TestTempDirectoryCleanup.delete(directory); }

    private Path projectCatalog() {
        Path direct = Path.of("content/world/phenomena.json");
        return Files.exists(direct) ? direct : Path.of("../content/world/phenomena.json");
    }

    @Test void checkedInCatalogDistinguishesNoninfectiousConditionsAndPlannedProcesses() throws IOException {
        var catalog = PhenomenaCatalog.load(projectCatalog());
        assertTrue(catalog.entries().size() >= 30);
        assertTrue(catalog.entries().stream().allMatch(entry -> entry.status().equals("PLANNED")));
        var diabetes = catalog.entries().stream().filter(entry -> entry.id().contains("diabetes")).toList();
        assertEquals(2, diabetes.size());
        assertTrue(diabetes.stream().allMatch(entry -> entry.transmission() == PhenomenaCatalog.Transmission.NONE));
        assertTrue(catalog.entries().stream().anyMatch(entry -> entry.domain() == PhenomenaCatalog.Domain.NATURE));
        assertThrows(UnsupportedOperationException.class, () -> catalog.entries().clear());
    }

    @Test void rejectsDuplicateIdsUnknownFieldsFalseReadinessAndUnsafeSourceSchemes() throws IOException {
        List<Consumer<JsonObject>> mutations = List.of(
                root -> root.addProperty("extra", 1),
                root -> root.addProperty("schema_version", "1"),
                root -> root.getAsJsonArray("entries").add(root.getAsJsonArray("entries").get(0).deepCopy()),
                root -> first(root).addProperty("status", "IMPLEMENTED"),
                root -> first(root).addProperty("domain", "UNKNOWN"),
                root -> first(root).remove("effects"),
                root -> first(root).getAsJsonArray("sources").set(0, JsonParser.parseString("\"javascript:alert(1)\"")),
                root -> first(root).addProperty("transmission", "CONTAGIOUS_DIABETES"));
        String original = Files.readString(projectCatalog());
        for (var mutation : mutations) {
            var root = JsonParser.parseString(original).getAsJsonObject();
            mutation.accept(root);
            Path path = directory.resolve("invalid.json");
            Files.writeString(path, root.toString());
            assertThrows(IOException.class, () -> PhenomenaCatalog.load(path));
        }
    }

    @Test void parserIsBoundedStrictAndDoesNotDownloadSources() throws IOException {
        Path path = directory.resolve("invalid.json");
        for (String value : List.of("{\"entries\":[],\"entries\":[]}", "{}{}", "[", "null",
                " ".repeat(PhenomenaCatalog.MAX_BYTES + 1))) {
            Files.writeString(path, value);
            assertThrows(IOException.class, () -> PhenomenaCatalog.load(path));
        }
        Files.write(path, new byte[]{'{', '"', (byte) 0xff, '"', ':', '1', '}'});
        assertThrows(IOException.class, () -> PhenomenaCatalog.load(path));
    }

    private static JsonObject first(JsonObject root) {
        return root.getAsJsonArray("entries").get(0).getAsJsonObject();
    }
}
