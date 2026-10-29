package dev.genesis.social;

import dev.genesis.core.biology.LifecycleState;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.persistence.SocialStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class LifecycleExperimentTest {
    @TempDir Path directory;

    private static void run(Path output) {
        var errors = new ByteArrayOutputStream();
        int code = LifecycleExperiment.run(new String[]{"--out", output.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors));
        assertEquals(0, code, errors.toString(StandardCharsets.UTF_8));
    }

    @Test
    void controlledGenerationsProduceReproducibleReportsAndRealResumablePopulation() throws Exception {
        Path first = directory.resolve("first"), second = directory.resolve("second");
        run(first); run(second);
        for (String artifact : List.of("summary.json", "observer.html", "metrics.csv", "families.csv", "plans.csv"))
            assertArrayEquals(Files.readAllBytes(first.resolve(artifact)), Files.readAllBytes(second.resolve(artifact)), artifact);
        String summary = Files.readString(first.resolve("summary.json"));
        assertTrue(summary.contains("\"status\":\"complete\""));
        assertTrue(summary.contains("\"autonomous_partner_selection\":false"));
        assertTrue(summary.contains("\"foraging_policy\":\"KNOWN_RESERVE_V1\""));
        assertTrue(summary.contains("\"clinical_model\":false"));
        assertTrue(summary.contains("TWO_GENETIC_GENERATIONS"),
                "At least one bounded case must demonstrate a born resident becoming a genetic parent");
        long births = 0;
        for (long seed = 1; seed <= 4; seed++) {
            var finalState = SocialStateStore.load(first.resolve("seed-" + seed + "-final.json"));
            assertTrue(finalState.tick() <= 600);
            var current = SocialSimulation.restore(finalState);
            for (var plan : finalState.lifecycle().plans()) {
                assertEquals(LifecycleState.Submission.DUPLICATE, current.submitFamily(plan.proposal()));
                assertEquals(finalState, current.state());
            }
            long born = finalState.lifecycle().plans().stream()
                    .filter(plan -> plan.status() == LifecycleState.Status.BORN).count();
            births += born;
            assertEquals(10 + born, finalState.residents().size());
            assertTrue(finalState.lifecycle().month() > 0);
            for (var family : finalState.lifecycle().families()) {
                assertEquals(2, family.geneticContributorIds().size());
                assertTrue(family.childId() >= 10);
            }
        }
        assertTrue(births > 0, "The demonstration must contain real births, not just accepted proposals");
    }

    @Test
    void pendingCheckpointResumesWithoutRepeatingTheFamilyOperation() throws Exception {
        Path output = directory.resolve("checkpoint");
        run(output);
        var files = Files.list(output);
        Path checkpoint;
        try (files) {
            checkpoint = files.filter(path -> path.getFileName().toString().endsWith("-first-pending.json"))
                    .findFirst().orElseThrow();
        }
        var state = SocialStateStore.load(checkpoint);
        assertTrue(state.lifecycle().plans().stream().anyMatch(plan -> plan.status() == LifecycleState.Status.PENDING));
        var uninterrupted = SocialSimulation.restore(state);
        var restored = SocialSimulation.restore(SocialStateStore.load(checkpoint));
        var before = restored.state();
        assertEquals(LifecycleState.Submission.DUPLICATE, restored.submitFamily(state.lifecycle().plans().getFirst().proposal()));
        assertEquals(before, restored.state());
        uninterrupted.advance(12); restored.advance(12);
        assertEquals(uninterrupted.state(), restored.state());
    }

    @Test
    void boundsHelpAndInvalidOptionsPreventUnboundedOrAmbiguousRuns() {
        for (String[] args : List.of(new String[]{"--seeds", "1,2,3,4,5"}, new String[]{"--seeds", "1,1"},
                new String[]{"--seeds", "1,"}, new String[]{"--seeds"}, new String[]{"--out="},
                new String[]{"--seeds=1", "--seeds=2"}, new String[]{"--ticks=1000000"}))
            assertThrows(IllegalArgumentException.class, () -> LifecycleExperiment.Options.parse(args));
        assertEquals(List.of(-8L), LifecycleExperiment.Options.parse(new String[]{"--seeds=-8"}).seeds());
        var output = new ByteArrayOutputStream();
        assertEquals(0, LifecycleExperiment.run(new String[]{"--help"}, new PrintStream(output), System.err));
        assertTrue(output.toString(StandardCharsets.UTF_8).contains("not human physiology"));
        Path absent = directory.resolve("absent");
        assertEquals(2, LifecycleExperiment.run(new String[]{"--out", absent.toString(), "--unknown=1"},
                new PrintStream(output), new PrintStream(new ByteArrayOutputStream())));
        assertFalse(Files.exists(absent));
    }
}
