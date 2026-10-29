package dev.genesis.social;

import dev.genesis.core.social.PersonalMemory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.Collectors;

/** Streams observer events without retaining the history in memory or replaying it into policy. */
final class SocialEventLog implements AutoCloseable {
    private final BufferedWriter writer;
    private String scenario;
    private long nextEventId;
    private long rows;

    SocialEventLog(Path path) throws IOException {
        writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        try {
            writer.write("scenario,event_id,tick,kind,actor,target,food,water,witnesses\n");
        } catch (IOException failure) {
            try { writer.close(); } catch (IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    void begin(String scenario, long nextEventId) {
        if (nextEventId < 1) throw new IllegalArgumentException("Invalid event stream boundary");
        this.scenario = scenario;
        this.nextEventId = nextEventId;
    }

    void append(List<PersonalMemory.Event> recentEvents) throws IOException {
        if (scenario == null) throw new IllegalStateException("No event scenario started");
        for (var event : recentEvents) {
            if (event.id() < nextEventId) continue; // Already written, or before the resume boundary.
            if (event.id() != nextEventId)
                throw new IOException("Event history gap in " + scenario + ": expected " + nextEventId + ", got " + event.id());
            writeRow(writer, scenario, event.id(), event.tick(), event.kind(), event.actor(), event.target(),
                    event.food(), event.water(), event.witnesses().stream().map(String::valueOf).collect(Collectors.joining("|")));
            nextEventId++;
            rows++;
        }
    }

    void verifyThrough(long expectedNextEventId) throws IOException {
        if (nextEventId != expectedNextEventId)
            throw new IOException("Incomplete event history in " + scenario + ": expected cursor "
                    + expectedNextEventId + ", got " + nextEventId);
        writer.flush();
    }

    long rows() { return rows; }

    static void writeRow(BufferedWriter writer, Object... fields) throws IOException {
        for (int index = 0; index < fields.length; index++) {
            if (index > 0) writer.write(',');
            writer.write('"');
            writer.write(String.valueOf(fields[index]).replace("\"", "\"\""));
            writer.write('"');
        }
        writer.newLine();
    }

    @Override public void close() throws IOException { writer.close(); }
}
