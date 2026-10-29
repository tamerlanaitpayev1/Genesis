package dev.genesis.social;

import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.SocialState;
import dev.genesis.persistence.SocialStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class SocialExperimentTest {
    @TempDir Path directory;

    @Test
    void boundsAndUniqueArgumentsPreventAccidentalLongOrAmbiguousRuns() {
        for (String[] args : List.of(new String[]{"--ticks", "0"}, new String[]{"--ticks", "10001"},
                new String[]{"--ticks", "10000", "--seeds", "1,2,3,4,5"},
                new String[]{"--seeds", "1,1"}, new String[]{"--seeds", "1,"},
                new String[]{"--seeds", "1,2,3,4,5,6,7,8,9"}, new String[]{"--ticks"},
                new String[]{"--out="}, new String[]{"--unknown", "1"},
                new String[]{"--foraging-policy", "unknown"}, new String[]{"--foraging-policy="},
                new String[]{"--foraging-policy", "legacy", "--foraging-policy", "known-reserve"},
                new String[]{"--ticks", "10", "--ticks=20"})) {
            assertThrows(IllegalArgumentException.class, () -> SocialExperiment.Options.parse(args));
        }
        assertEquals(List.of(-1L, 2L), SocialExperiment.Options.parse(new String[]{"--seeds=-1,2"}).seeds());
        assertEquals(1000, SocialExperiment.Options.parse(new String[0]).ticks());
        assertEquals(SocialState.ForagingPolicy.KNOWN_RESERVE_V1,
                SocialExperiment.Options.parse(new String[0]).foragingPolicy());
        assertEquals(SocialState.ForagingPolicy.LEGACY_WANTED_ONLY,
                SocialExperiment.Options.parse(new String[]{"--foraging-policy=legacy"}).foragingPolicy());
    }

    @Test
    void explicitPoliciesProducePairedOneStepEvidenceWithMatchingProvenance() throws Exception {
        SocialState previousInitial = null;
        for (String option : List.of("legacy", "known-reserve")) {
            SocialState.ForagingPolicy policy = option.equals("legacy")
                    ? SocialState.ForagingPolicy.LEGACY_WANTED_ONLY : SocialState.ForagingPolicy.KNOWN_RESERVE_V1;
            Path output = directory.resolve(option);
            ByteArrayOutputStream errors = new ByteArrayOutputStream();
            assertEquals(0, SocialExperiment.run(new String[]{"--ticks", "1", "--seeds", "1", "--out",
                    output.toString(), "--foraging-policy", option}, new PrintStream(new ByteArrayOutputStream()),
                    new PrintStream(errors)), errors.toString(StandardCharsets.UTF_8));
            String name = "seed-1-abundant-memory-on";
            SocialState initial = SocialStateStore.load(output.resolve(name + "-initial.json"));
            SocialState finalState = SocialStateStore.load(output.resolve(name + "-final.json"));
            assertEquals(policy, initial.foragingPolicy());
            assertEquals(policy, finalState.foragingPolicy());
            assertTrue(Files.readString(output.resolve("manifest.properties")).contains("foraging_policy=" + policy));
            List<String> metrics = Files.readAllLines(output.resolve("metrics.csv"));
            assertTrue(metrics.getFirst().contains("foraging_policy"));
            assertTrue(metrics.stream().skip(1).allMatch(row -> row.contains("\"" + policy + "\"")));
            assertTrue(Files.readString(output.resolve("observer.html")).contains("\"foragingPolicy\":\"" + policy + "\""));
            assertTrue(Files.readString(output.resolve("experiment.html")).contains("Добыча: " + policy));
            if (option.equals("legacy")) assertEquals(0, finalState.ledger().foodHarvested());
            else assertTrue(finalState.ledger().foodHarvested() > 0, "Visible food is gathered before blind exploration");
            if (previousInitial != null) {
                assertEquals(previousInitial.residents(), initial.residents());
                assertEquals(previousInitial.patches(), initial.patches());
                assertEquals(previousInitial.ledger(), initial.ledger());
                assertEquals(previousInitial.randomState(), initial.randomState());
            }
            previousInitial = initial;
        }
    }

    @Test
    void pairedScenariosProduceReproducibleHonestArtifactsAndResumableSnapshots() throws Exception {
        // 250 steps do not overflow the retained event history for this seed.
        // Exercise actual eviction, not just two identical short CSV exports.
        int ticks = 1000;
        Path first = directory.resolve("first");
        Path second = directory.resolve("second");
        for (Path output : List.of(first, second)) {
            ByteArrayOutputStream error = new ByteArrayOutputStream();
            int result = SocialExperiment.run(new String[]{"--ticks", Integer.toString(ticks), "--seeds", "3", "--out", output.toString()},
                    new PrintStream(new ByteArrayOutputStream()), new PrintStream(error, true, StandardCharsets.UTF_8));
            assertEquals(0, result, error.toString(StandardCharsets.UTF_8));
        }
        List<String> artifacts = List.of("manifest.properties", "experiment.html", "initial-observer.html", "observer.html", "metrics.csv", "residents.csv", "profiles.csv", "decisions.csv", "opinions.csv",
                "decision-trace.csv", "relationships.csv", "knowledge.csv", "known-patches.csv", "memories.csv", "events.csv");
        for (String artifact : artifacts) {
            assertArrayEquals(Files.readAllBytes(first.resolve(artifact)), Files.readAllBytes(second.resolve(artifact)), artifact);
        }
        String manifest = Files.readString(first.resolve("manifest.properties"));
        assertTrue(manifest.startsWith("status=complete\n"));
        assertTrue(manifest.contains("controller=hand-coded-local-decision-rules"));
        assertTrue(manifest.contains("neural_network=false\nllm=false\nreinforcement_learning=false"));
        assertTrue(manifest.contains("event_report=complete-meaningful-events-from-start-contiguous-ids-verified"));
        assertTrue(manifest.contains("decision_trace_used_by_policy=false"));
        assertTrue(manifest.contains("initial_snapshot=actual-state-written-and-read-before-first-step"));
        assertTrue(manifest.contains("replay_path=initial-file-to-midpoint-file-to-final-exact-state-comparison"));
        assertTrue(Files.readString(first.resolve("initial-observer.html")).contains("\"tick\":0"));
        List<String> metrics = Files.readAllLines(first.resolve("metrics.csv"));
        assertEquals(5, metrics.size());
        assertTrue(metrics.stream().skip(1).allMatch(row -> row.endsWith("\"true\",\"true\"")));
        Set<String> scenarios = metrics.stream().skip(1).map(row -> row.split(",")[0].replace("\"", ""))
                .collect(Collectors.toSet());
        assertEquals(Set.of("seed-3-abundant-memory-on", "seed-3-abundant-memory-off",
                "seed-3-scarce-memory-on", "seed-3-scarce-memory-off"), scenarios);
        assertEquals(41, Files.readAllLines(first.resolve("residents.csv")).size());
        assertEquals(41, Files.readAllLines(first.resolve("profiles.csv")).size());
        assertEquals(41, Files.readAllLines(first.resolve("decisions.csv")).size());
        var allEvents = Files.readAllLines(first.resolve("events.csv")).stream().skip(1).map(SocialExperimentTest::cells).toList();
        var allTraces = Files.readAllLines(first.resolve("decision-trace.csv")).stream().skip(1).map(SocialExperimentTest::cells).toList();
        boolean exceededSnapshotTail = false;
        for (String scenario : scenarios) {
            Path initialPath = first.resolve(scenario + "-initial.json");
            byte[] initialBytes = Files.readAllBytes(initialPath);
            assertArrayEquals(initialBytes, Files.readAllBytes(second.resolve(scenario + "-initial.json")));
            var initial = SocialStateStore.load(initialPath);
            var checkpoint = SocialStateStore.load(first.resolve(scenario + "-checkpoint.json"));
            var expected = SocialStateStore.load(first.resolve(scenario + "-final.json"));
            assertEquals(0, initial.tick());
            assertEquals(10, initial.residents().size());
            assertEquals(SocialSimulation.create(3, 10, expected.condition(), expected.memoryEnabled()).state(), initial);
            assertFalse(initial.lifecycle().config().enabled());
            assertFalse(initial.dynamics().config().enabled());
            for (var resident : initial.residents()) {
                assertTrue(resident.alive() && resident.biology().isAdult());
                assertEquals(SocialState.Inventory.EMPTY, resident.inventory());
                assertTrue(resident.memory().entries().isEmpty());
                assertTrue(resident.knowledge().claims().isEmpty());
                assertTrue(resident.knownPatches().isEmpty());
                assertTrue(resident.relationships().relationships().isEmpty());
                assertEquals(dev.genesis.core.social.BeliefSystem.empty(), resident.beliefs());
                assertTrue(resident.decisionTrace().entries().isEmpty());
            }
            SocialSimulation resumed = SocialSimulation.restore(initial);
            resumed.advance(ticks / 2);
            assertEquals(checkpoint, resumed.state(), "Initial disk snapshot must reproduce the real midpoint file");
            resumed = SocialSimulation.restore(SocialStateStore.load(first.resolve(scenario + "-checkpoint.json")));
            resumed.advance(ticks - ticks / 2);
            assertEquals(expected, resumed.state());
            assertArrayEquals(initialBytes, Files.readAllBytes(initialPath), "Replay must preserve the observed initial state");
            assertEquals(ticks, expected.tick());
            var events = allEvents.stream().filter(row -> row[0].equals(scenario)).toList();
            assertEquals(expected.nextEventId() - 1, events.size(), "Every event must be streamed, including evicted snapshot history");
            for (int index = 0; index < events.size(); index++) assertEquals(index + 1L, Long.parseLong(events.get(index)[1]));
            exceededSnapshotTail |= events.size() > SocialState.MAX_EVENTS;
            for (var resident : expected.residents()) {
                var traces = allTraces.stream().filter(row -> row[0].equals(scenario)
                        && row[1].equals(String.valueOf(resident.id()))).toList();
                assertEquals(resident.decisionTrace().entries().size(), traces.size());
                assertFalse(traces.isEmpty());
                assertTrue(traces.size() <= DecisionTrace.CAPACITY);
                for (int index = 0; index < traces.size(); index++) {
                    var entry = resident.decisionTrace().entries().get(index);
                    var row = traces.get(index);
                    assertEquals(entry.sequence(), Long.parseLong(row[2]));
                    assertEquals(entry.action().name(), row[5]);
                    assertEquals(entry.context().needs().hunger(), Double.parseDouble(row[12]));
                    assertEquals(entry.context().inventory().food(), Integer.parseInt(row[16]));
                    assertEquals(entry.context().patchObservedAt(), Long.parseLong(row[25]));
                }
            }
            if (!expected.memoryEnabled()) {
                assertTrue(expected.residents().stream().allMatch(v -> v.memory().entries().isEmpty()));
            }
        }
        assertTrue(exceededSnapshotTail, "Regression must exercise a history larger than the retained 256 events");
    }

    @Test
    void singleStepKeepsInitialAndZeroTickMidpointAsSeparateReadableFiles() throws Exception {
        Path output = directory.resolve("single-step");
        assertEquals(0, SocialExperiment.run(new String[]{"--ticks=1", "--seeds=1", "--out", output.toString()},
                new PrintStream(new ByteArrayOutputStream()), System.err));
        for (String condition : List.of("abundant", "scarce")) for (String memory : List.of("on", "off")) {
            String scenario = "seed-1-" + condition + "-memory-" + memory;
            var initial = SocialStateStore.load(output.resolve(scenario + "-initial.json"));
            var midpoint = SocialStateStore.load(output.resolve(scenario + "-checkpoint.json"));
            var expected = SocialStateStore.load(output.resolve(scenario + "-final.json"));
            assertEquals(0, initial.tick());
            assertEquals(initial, midpoint);
            var replay = SocialSimulation.restore(initial);
            replay.tick();
            assertEquals(expected, replay.state());
        }
        assertTrue(Files.readString(output.resolve("experiment.html")).contains("Дисковый checkpoint t=0"));
    }

    @Test
    void existingUserFilesAndCompletedResultsAreNeverOverwritten() throws Exception {
        Path occupied = directory.resolve("occupied");
        Files.createDirectories(occupied);
        Files.writeString(occupied.resolve("notes.txt"), "keep these observations");
        assertEquals(2, SocialExperiment.run(new String[]{"--ticks=1", "--seeds=1", "--out", occupied.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream())));
        assertEquals("keep these observations", Files.readString(occupied.resolve("notes.txt")));
        assertFalse(Files.exists(occupied.resolve("manifest.properties")));
        Path completed = directory.resolve("completed");
        String[] args = {"--ticks=1", "--seeds=1", "--out", completed.toString()};
        assertEquals(0, SocialExperiment.run(args, new PrintStream(new ByteArrayOutputStream()), System.err));
        byte[] manifest = Files.readAllBytes(completed.resolve("manifest.properties"));
        byte[] events = Files.readAllBytes(completed.resolve("events.csv"));
        byte[] snapshot = Files.readAllBytes(completed.resolve("seed-1-abundant-memory-on-final.json"));
        byte[] initial = Files.readAllBytes(completed.resolve("seed-1-abundant-memory-on-initial.json"));
        assertEquals(2, SocialExperiment.run(args, new PrintStream(new ByteArrayOutputStream()), new PrintStream(new ByteArrayOutputStream())));
        assertArrayEquals(manifest, Files.readAllBytes(completed.resolve("manifest.properties")));
        assertArrayEquals(events, Files.readAllBytes(completed.resolve("events.csv")));
        assertArrayEquals(snapshot, Files.readAllBytes(completed.resolve("seed-1-abundant-memory-on-final.json")));
        assertArrayEquals(initial, Files.readAllBytes(completed.resolve("seed-1-abundant-memory-on-initial.json")));
    }

    private static String[] cells(String line) {
        return line.substring(1, line.length() - 1).split("\",\"", -1);
    }

    @Test
    void helpAndBadArgumentsDoNotCreateAnExperiment() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertEquals(0, SocialExperiment.run(new String[]{"--help"}, new PrintStream(out), new PrintStream(err)));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("hand-coded"));
        Path output = directory.resolve("not-created");
        assertEquals(2, SocialExperiment.run(new String[]{"--out", output.toString(), "--ticks=-1"},
                new PrintStream(out), new PrintStream(err)));
        assertFalse(Files.exists(output));
    }
}
