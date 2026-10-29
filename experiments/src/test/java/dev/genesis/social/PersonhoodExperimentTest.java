package dev.genesis.social;

import dev.genesis.core.social.SocialInteraction;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.core.social.power.AutonomySystem;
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

class PersonhoodExperimentTest {
    @TempDir Path directory;

    private static void run(Path output) {
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        assertEquals(0, PersonhoodExperiment.run(new String[]{"--out", output.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(errors)),
                errors.toString(StandardCharsets.UTF_8));
    }

    @Test
    void controlledReportsReplayExactlyAndStateTheirScope() throws Exception {
        Path first = directory.resolve("first");
        Path second = directory.resolve("second");
        run(first);
        run(second);
        for (String filename : List.of("runtime.csv", "family.csv", "genetics.csv", "oratory.csv", "summary.json"))
            assertArrayEquals(Files.readAllBytes(first.resolve(filename)), Files.readAllBytes(second.resolve(filename)));
        assertEquals(6, Files.readAllLines(first.resolve("runtime.csv")).size());
        assertEquals(7, Files.readAllLines(first.resolve("family.csv")).size());
        assertEquals(17, Files.readAllLines(first.resolve("genetics.csv")).size());
        List<String> speeches = Files.readAllLines(first.resolve("oratory.csv"));
        assertEquals(4, speeches.size());
        assertTrue(speeches.stream().anyMatch(row -> row.contains("\"SUPPORT\"")));
        assertTrue(speeches.stream().anyMatch(row -> row.contains("\"OBJECT\"")));
        assertTrue(speeches.stream().anyMatch(row -> row.contains("\"UNDECIDED\"")));
        String summary = Files.readString(first.resolve("summary.json"));
        assertTrue(summary.contains("\"status\":\"complete\""));
        assertTrue(summary.contains("\"spontaneous_emergence_test\":false"));
        assertTrue(summary.contains("\"foraging_policy\":\"LEGACY_WANTED_ONLY\""));
        assertTrue(summary.contains("\"births_simulated\":0"));
        assertTrue(summary.contains("\"clinical_model\":false"));
        assertTrue(summary.contains("\"cloud_spend_usd\":0"));
    }

    @Test
    void everyRuntimeCheckpointRetainsMotiveAndRejectsReplayAfterActualDiskReload() throws Exception {
        Path output = directory.resolve("runtime");
        run(output);
        List<String> cases = List.of("safe-refusal", "voluntary-help", "pressured-transfer",
                "support-under-pressure", "beneficial-barter-under-threat");
        for (String scenario : cases) {
            var checkpoint = SocialStateStore.load(output.resolve(scenario + "-checkpoint.json"));
            var expected = SocialStateStore.load(output.resolve(scenario + "-final.json"));
            SocialSimulation resumed = SocialSimulation.restore(checkpoint);
            boolean barter = scenario.equals("beneficial-barter-under-threat");
            var proposal = new SocialInteraction.Proposal(1, 0, 1,
                    barter ? new SocialState.Inventory(1, 0) : SocialState.Inventory.EMPTY,
                    barter ? new SocialState.Inventory(0, 1) : new SocialState.Inventory(1, 0));
            assertEquals(SocialInteraction.Outcome.DUPLICATE, resumed.interact(proposal), scenario);
            assertEquals(checkpoint, resumed.state(), scenario);
            resumed.advance(PersonhoodExperiment.CONTINUATION_TICKS);
            assertEquals(expected, resumed.state(), scenario);
            assertEquals(checkpoint.residents().get(1).lastDecision(), expected.residents().get(1).lastDecision());
            assertEquals(checkpoint.residents().get(1).biology(), expected.residents().get(1).biology());
        }
        var coerced = SocialStateStore.load(output.resolve("pressured-transfer-checkpoint.json"));
        assertEquals(AutonomySystem.Choice.PRESSURED_COMPLIANCE, coerced.residents().get(1).lastDecision().choice());
        assertFalse(coerced.residents().get(1).lastDecision().economicallyWilling());
        assertEquals(1, coerced.metrics().pressuredTransfers());
        assertEquals(0, coerced.metrics().gifts());
        var supported = SocialStateStore.load(output.resolve("support-under-pressure-checkpoint.json"));
        assertEquals(AutonomySystem.Choice.SEEK_SUPPORT, supported.residents().get(1).lastDecision().choice());
        assertEquals(new SocialState.Inventory(2, 0), supported.residents().get(1).inventory());
        var beneficial = SocialStateStore.load(output.resolve("beneficial-barter-under-threat-checkpoint.json"));
        assertTrue(beneficial.residents().get(1).lastDecision().economicallyWilling());
        assertEquals(1, beneficial.metrics().pressuredTransfers());
        assertEquals(0, beneficial.metrics().trades());
    }

    @Test
    void helpAndInvalidArgumentsDoNotStartAnExperiment() {
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        assertEquals(0, PersonhoodExperiment.run(new String[]{"--help"}, new PrintStream(out), new PrintStream(err)));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("controlled"));
        Path destination = directory.resolve("must-not-exist");
        assertEquals(2, PersonhoodExperiment.run(new String[]{"--out", destination.toString(), "--ticks", "10"},
                new PrintStream(out), new PrintStream(err)));
        assertFalse(Files.exists(destination));
        assertThrows(IllegalArgumentException.class, () -> PersonhoodExperiment.output(new String[]{"--out="}));
        assertThrows(IllegalArgumentException.class,
                () -> PersonhoodExperiment.output(new String[]{"--out", "a", "--out", "b"}));
        assertEquals(Path.of("runs/personhood/demo"), PersonhoodExperiment.output(new String[0]));
        assertEquals(Path.of("a b"), PersonhoodExperiment.output(new String[]{"--out=a b"}));
    }
}
