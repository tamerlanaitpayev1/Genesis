package dev.genesis.cli;

import dev.genesis.core.Simulation;
import dev.genesis.persistence.StateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class GenesisCliTest {
    @TempDir Path directory;

    @Test
    void helpDescribesDefaultsAndResumeSemantics() {
        Result result = run("--help");
        assertEquals(0, result.exitCode());
        assertTrue(result.output().contains("Additional simulation ticks"));
        assertTrue(result.output().contains("default 10"));
        assertTrue(result.error().isEmpty());
    }

    @Test
    void saveResumeAndCsvReflectTheRealSimulation() throws IOException {
        Path save = directory.resolve("save/world.json");
        Path csv = directory.resolve("reports/metrics.csv");
        Result first = run("--seed", "17", "--ticks", "80", "--save", save.toString(), "--report", csv.toString());
        assertEquals(0, first.exitCode(), first.error());
        assertTrue(first.output().contains("tick=80 (+80)"));
        assertTrue(first.output().contains("Residents and current decisions"));
        assertTrue(first.output().contains("Resource ledger:"));
        List<String> rows = Files.readAllLines(csv, StandardCharsets.UTF_8);
        assertEquals(82, rows.size());
        assertTrue(rows.get(1).startsWith("0,10,10,"));
        assertTrue(rows.getLast().startsWith("80,10,"));

        Result resumed = run("--load", save.toString(), "--ticks", "120", "--save", save.toString());
        assertEquals(0, resumed.exitCode(), resumed.error());
        assertTrue(resumed.output().contains("tick=200 (+120)"));
        Simulation expected = Simulation.create(17, 10);
        expected.advance(200);
        assertEquals(expected.state(), StateStore.load(save));
    }

    @Test
    void zeroTicksProducesInitialStateAndOneMetricsRow() throws IOException {
        Path save = directory.resolve("initial.json");
        Path csv = directory.resolve("initial.csv");
        Result result = run("--seed=-8", "--ticks=0", "--save=" + save, "--report=" + csv);
        assertEquals(0, result.exitCode(), result.error());
        assertEquals(0, StateStore.load(save).tick());
        assertEquals(-8, StateStore.load(save).seed());
        assertEquals(2, Files.readAllLines(csv).size());
    }

    @Test
    void invalidArgumentsFailClearlyWithoutStartingARun() {
        for (String[] arguments : List.of(
                new String[]{"--wat"}, new String[]{"--ticks"}, new String[]{"--ticks", "--save", "file.json"},
                new String[]{"--ticks", "-1"}, new String[]{"--ticks", "1.5"},
                new String[]{"--population", "0"}, new String[]{"--population", "2147483648"},
                new String[]{"--seed", "9223372036854775808"}, new String[]{"--ticks", "0", "--ticks", "0"},
                new String[]{"--load", "world.json", "--seed", "42"},
                new String[]{"--load", "world.json", "--population", "10"}, new String[]{"--save="})) {
            Result result = run(arguments);
            assertEquals(2, result.exitCode(), String.join(" ", arguments));
            assertTrue(result.error().startsWith("Genesis:"));
            assertTrue(result.output().isEmpty());
        }
    }

    @Test
    void reportCannotOverwriteASnapshot() throws IOException {
        Path save = directory.resolve("world.json");
        StateStore.save(save, Simulation.create(42, 10).state());
        String before = Files.readString(save);
        Result result = run("--load", save.toString(), "--ticks", "0", "--report", save.toString());
        assertEquals(2, result.exitCode());
        assertEquals(before, Files.readString(save));
    }

    @Test
    void failedLoadPreservesTheCorruptFileAndDoesNotCreateASaveOrReport() throws IOException {
        Path corrupt = directory.resolve("corrupt.json");
        Path save = directory.resolve("new.json");
        Path report = directory.resolve("new.csv");
        Files.writeString(corrupt, "{broken", StandardCharsets.UTF_8);
        Result result = run("--load", corrupt.toString(), "--ticks", "1", "--save", save.toString(),
                "--report", report.toString());
        assertEquals(2, result.exitCode());
        assertEquals("{broken", Files.readString(corrupt));
        assertFalse(Files.exists(save));
        assertFalse(Files.exists(report));
    }

    private static Result run(String... args) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        int result;
        try (PrintStream out = new PrintStream(output, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(error, true, StandardCharsets.UTF_8)) {
            result = GenesisCli.run(args, out, err);
        }
        return new Result(result, output.toString(StandardCharsets.UTF_8), error.toString(StandardCharsets.UTF_8));
    }

    private record Result(int exitCode, String output, String error) { }
}
