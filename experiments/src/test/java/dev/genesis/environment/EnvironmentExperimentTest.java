package dev.genesis.environment;

import dev.genesis.core.environment.EnvironmentSimulation;
import dev.genesis.persistence.EnvironmentStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EnvironmentExperimentTest {
    @TempDir Path directory;

    @Test void boundedArgumentsRejectAccidentalLongOrAmbiguousRuns() {
        for (String[] args : List.of(new String[]{"--ticks=0"}, new String[]{"--ticks=5001"},
                new String[]{"--seeds=1,1"}, new String[]{"--seeds=1,"}, new String[]{"--ticks"},
                new String[]{"--ticks=1", "--ticks=2"}, new String[]{"--out="}, new String[]{"--unknown=1"}))
            assertThrows(IllegalArgumentException.class, () -> EnvironmentExperiment.Options.parse(args));
        assertEquals(400, EnvironmentExperiment.Options.parse(new String[0]).ticks());
    }

    @Test void pairedArtifactsAndRealCheckpointsAreReproducible() throws Exception {
        Path catalog = Path.of("../content/world/phenomena.json");
        if (!Files.exists(catalog)) catalog = Path.of("content/world/phenomena.json");
        Path first = directory.resolve("first"), second = directory.resolve("second");
        for (Path output : List.of(first, second)) {
            ByteArrayOutputStream errors = new ByteArrayOutputStream();
            assertEquals(0, EnvironmentExperiment.run(new String[]{"--ticks=80", "--seeds=5",
                            "--catalog", catalog.toString(), "--out", output.toString()},
                    new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors)), errors.toString());
        }
        for (String name : List.of("metrics.csv", "history.csv", "events.csv", "manifest.properties", "observer.html"))
            assertArrayEquals(Files.readAllBytes(first.resolve(name)), Files.readAllBytes(second.resolve(name)), name);
        assertEquals(3, Files.readAllLines(first.resolve("metrics.csv")).size());
        for (String condition : List.of("normal", "dry")) {
            var checkpoint = EnvironmentStateStore.load(first.resolve("seed-5-" + condition + "-checkpoint.json"));
            var expected = EnvironmentStateStore.load(first.resolve("seed-5-" + condition + "-final.json"));
            var continued = EnvironmentSimulation.restore(checkpoint);
            continued.advance(40);
            assertEquals(expected, continued.state());
        }
        String html = Files.readString(first.resolve("observer.html"));
        assertTrue(html.contains("Шаги не равны дням"));
        assertTrue(html.contains("type=\"application/json\""));
        assertFalse(html.contains("__FRAMES__"));
        assertFalse(html.contains("fetch("));
        assertFalse(html.contains("<script src="));
        assertTrue(Files.readString(first.resolve("manifest.properties")).contains("clinical_model=false"));
    }

    @Test void badArgumentsAndMissingCatalogDoNotCreateOutputs() {
        Path output = directory.resolve("missing");
        PrintStream sink = new PrintStream(new ByteArrayOutputStream());
        assertEquals(2, EnvironmentExperiment.run(new String[]{"--ticks=-1", "--out", output.toString()}, sink, sink));
        assertEquals(2, EnvironmentExperiment.run(new String[]{"--catalog", directory.resolve("absent.json").toString(),
                "--out", output.toString()}, sink, sink));
        assertFalse(Files.exists(output));
    }
}
