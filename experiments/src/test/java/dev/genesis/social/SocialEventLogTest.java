package dev.genesis.social;

import dev.genesis.core.social.PersonalMemory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SocialEventLogTest {
    @TempDir Path directory;

    @Test
    void anEvictedUnwrittenEventCausesAnErrorInsteadOfAFalseCompleteReport() throws Exception {
        try (var log = new SocialEventLog(directory.resolve("events.csv"))) {
            log.begin("trial", 1);
            log.append(List.of(event(1)));
            assertThrows(IOException.class, () -> log.append(List.of(event(1), event(3))));
            assertThrows(IOException.class, () -> log.verifyThrough(4));
            assertEquals(1, log.rows());
        }
    }

    @Test
    void resumeBoundaryAndRepeatedTailReadsCannotDuplicateAnEvent() throws Exception {
        Path path = directory.resolve("events.csv");
        try (var log = new SocialEventLog(path)) {
            log.begin("resume", 4);
            log.append(List.of(event(2), event(3), event(4)));
            log.append(List.of(event(3), event(4), event(5)));
            log.verifyThrough(6);
            assertEquals(2, log.rows());
        }
        assertEquals(3, Files.readAllLines(path).size());
        byte[] previous = Files.readAllBytes(path);
        assertThrows(IOException.class, () -> new SocialEventLog(path));
        assertArrayEquals(previous, Files.readAllBytes(path));
    }

    private static PersonalMemory.Event event(long id) {
        return new PersonalMemory.Event(id, id, PersonalMemory.Kind.GATHER, 0, -1, 1, 0, List.of());
    }
}
