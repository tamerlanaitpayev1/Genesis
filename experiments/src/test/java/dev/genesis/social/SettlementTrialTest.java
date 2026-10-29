package dev.genesis.social;

import dev.genesis.persistence.SocialStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SettlementTrialTest {
    @TempDir Path directory;

    private void run(Path output, String... args) {
        var arguments = new ArrayList<>(List.of(args));
        arguments.addAll(List.of("--out", output.toString()));
        var errors = new ByteArrayOutputStream();
        assertEquals(0, SettlementTrial.run(arguments.toArray(String[]::new),
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors)),
                errors.toString(StandardCharsets.UTF_8));
    }

    @Test
    void diskResumeIsExactlyEquivalentToAnUninterruptedIntegratedTrial() throws Exception {
        Path whole = directory.resolve("whole"), first = directory.resolve("first"), second = directory.resolve("second");
        run(whole, "--ticks", "2000", "--seed", "2", "--regime", "NORMAL");
        run(first, "--ticks", "700", "--seed", "2", "--regime", "NORMAL", "--checkpoint-every", "200");
        byte[] original = Files.readAllBytes(first.resolve("snapshot.json"));
        run(second, "--ticks", "1300", "--resume", first.resolve("snapshot.json").toString(), "--checkpoint-every", "300");
        assertEquals(SocialStateStore.load(whole.resolve("snapshot.json")), SocialStateStore.load(second.resolve("snapshot.json")));
        assertArrayEquals(original, Files.readAllBytes(first.resolve("snapshot.json")), "Resume must preserve the source");
        var state = SocialStateStore.load(second.resolve("snapshot.json"));
        assertTrue(state.dynamics().foodGenerated() > 0);
        assertTrue(state.dynamics().waterGenerated() > 0);
        assertTrue(state.dynamics().familyChecks() > 0);
        assertTrue(Files.readString(second.resolve("summary.json")).contains("\"disk_replay_checked_steps\":1300"));
        assertTrue(Files.readString(second.resolve("summary.json")).contains("\"status\":\"COMPLETED\""));
        assertTrue(Files.readString(second.resolve("summary.json")).contains("\"foraging_policy\":\"" + state.foragingPolicy() + "\""));
        assertTrue(Files.readString(second.resolve("run.json")).contains("\"foraging_policy\":\"" + state.foragingPolicy() + "\""));
        var wholeEvents = Files.readAllLines(whole.resolve("events.csv"));
        var concatenated = new ArrayList<>(Files.readAllLines(first.resolve("events.csv")));
        concatenated.addAll(Files.readAllLines(second.resolve("events.csv")).subList(1,
                Files.readAllLines(second.resolve("events.csv")).size()));
        assertEquals(wholeEvents, concatenated, "Resumed stream must contain neither lost nor duplicated pre-resume events");
        assertEquals(state.nextEventId(), wholeEvents.size(), "Header plus every event from ID 1");
        assertTrue(wholeEvents.size() > dev.genesis.core.social.SocialState.MAX_EVENTS);
        var boundary = SocialStateStore.load(first.resolve("snapshot.json")).nextEventId();
        var summary = Files.readString(second.resolve("summary.json"));
        assertTrue(summary.contains("\"event_log_first_id_inclusive\":" + boundary));
        assertTrue(summary.contains("\"event_log_start_tick_exclusive\":700"));
        assertTrue(summary.contains("\"event_log_rows\":" + (state.nextEventId() - boundary)));
        assertTrue(summary.contains("\"event_log_prior_history_included\":false"));
        assertArrayEquals(Files.readAllBytes(whole.resolve("decision-trace.csv")), Files.readAllBytes(second.resolve("decision-trace.csv")));
    }

    @Test
    void stopCreatesAResumableSnapshotAndExistingOutputIsNeverOverwritten() throws Exception {
        Path output = directory.resolve("stop");
        Files.createDirectories(output);
        Files.createFile(output.resolve("STOP"));
        run(output, "--ticks", "1000");
        assertEquals(0, SocialStateStore.load(output.resolve("snapshot.json")).tick());
        assertTrue(Files.readString(output.resolve("summary.json")).contains("\"status\":\"STOPPED\""));
        assertEquals(1, Files.readAllLines(output.resolve("events.csv")).size());
        byte[] snapshot = Files.readAllBytes(output.resolve("snapshot.json"));
        byte[] summary = Files.readAllBytes(output.resolve("summary.json"));
        assertEquals(2, SettlementTrial.run(new String[]{"--out", output.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream())));
        assertArrayEquals(snapshot, Files.readAllBytes(output.resolve("snapshot.json")));
        assertArrayEquals(summary, Files.readAllBytes(output.resolve("summary.json")));
        run(directory.resolve("after-stop"), "--ticks", "100", "--resume", output.resolve("snapshot.json").toString());
    }

    @Test
    void stopDuringARunPublishesTheFinalVerifiedState() throws Exception {
        Path output = directory.resolve("during");
        PrintStream control = new PrintStream(new ByteArrayOutputStream()) {
            @Override public void println(String line) {
                if (line.startsWith("checkpoint t=100 ")) {
                    try { Files.writeString(output.resolve("STOP"), ""); }
                    catch (IOException exception) { throw new IllegalStateException(exception); }
                }
            }
        };
        assertEquals(0, SettlementTrial.run(new String[]{"--out", output.toString(), "--ticks", "2000", "--checkpoint-every", "100"},
                control, System.err));
        var finalState = SocialStateStore.load(output.resolve("snapshot.json"));
        assertEquals(100, finalState.tick());
        assertTrue(Files.readString(output.resolve("summary.json")).contains("\"disk_replay_checked_steps\":100"));
        assertEquals(finalState.nextEventId(), Files.readAllLines(output.resolve("events.csv")).size());
    }

    @Test
    void observerHistoryAndRuntimeStatisticsStayBounded() throws Exception {
        Path output = directory.resolve("history");
        run(output, "--ticks", "3300", "--checkpoint-every", "100");
        String summary = Files.readString(output.resolve("summary.json"));
        assertTrue(summary.contains("\"observer_frames\":32"));
        assertTrue(summary.contains("\"timing_samples\":3300"));
        assertEquals(35, Files.readAllLines(output.resolve("metrics.csv")).size());
        String observer = Files.readString(output.resolve("observer.html"));
        assertTrue(observer.contains("t=0 ·"));
        assertTrue(observer.contains("t=3300 ·"));
        assertFalse(observer.contains("t=100 ·"));
    }

    @Test
    void extinctionDoesNotWaitForALargeCheckpointInterval() throws Exception {
        var simulation = dev.genesis.core.social.SocialSimulation.create(1, 10);
        simulation.configureLifecycle(new dev.genesis.core.biology.LifecycleState.Config(1, 9, 216));
        simulation.configureDynamics(dev.genesis.core.social.SettlementDynamics.Config.normal(false));
        Path initial = directory.resolve("near-age-limit.json");
        SocialStateStore.save(initial, simulation.state());
        Path output = directory.resolve("extinction");
        run(output, "--resume", initial.toString(), "--ticks", "100000", "--checkpoint-every", "100000");
        var state = SocialStateStore.load(output.resolve("snapshot.json"));
        assertEquals(25, state.tick(), "An empty population must stop within 25 steps even with a large save interval");
        assertTrue(state.residents().stream().noneMatch(dev.genesis.core.social.SocialState.Resident::alive));
        assertTrue(Files.readString(output.resolve("summary.json")).contains("\"status\":\"EXTINCT\""));
    }

    @Test
    void invalidInputsAndUnsupportedResumeFailBeforeCreatingResults() throws Exception {
        for (String[] args : List.of(new String[]{"--ticks=0"}, new String[]{"--ticks=1000001"},
                new String[]{"--checkpoint-every=0"}, new String[]{"--pace-ms=1001"}, new String[]{"--seed=1", "--seed=2"},
                new String[]{"--resume=x", "--regime=NORMAL"}, new String[]{"--resume=x", "--seed=1"},
                new String[]{"--regime=DISABLED"}, new String[]{"--out"}, new String[]{"--unknown=1"}))
            assertThrows(IllegalArgumentException.class, () -> SettlementTrial.Options.parse(args));
        Path output = directory.resolve("invalid");
        assertEquals(2, SettlementTrial.run(new String[]{"--out", output.toString(), "--resume", "missing-save.json"},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream())));
        assertFalse(Files.exists(output));
        Path legacy = directory.resolve("legacy.json");
        SocialStateStore.save(legacy, dev.genesis.core.social.SocialSimulation.create(1, 10).state());
        assertEquals(2, SettlementTrial.run(new String[]{"--out", output.toString(), "--resume", legacy.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream())));
        assertFalse(Files.exists(output));
    }
}
