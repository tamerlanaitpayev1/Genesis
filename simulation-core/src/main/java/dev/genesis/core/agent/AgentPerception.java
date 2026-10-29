package dev.genesis.core.agent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

/**
 * Bounded facts that a particular resident actually perceived. The producer must check
 * visibility/loading at event time; these DTOs cannot turn global history into a witness.
 * No other person's needs, inventory, thoughts, relationship scores or unseen attacker appear.
 */
public final class AgentPerception {
    public static final int MAX_PEOPLE = 16, MAX_EVENTS = 16, MAX_PERSON_ID_LENGTH = 80;
    private AgentPerception() { }

    public record SeenPerson(String id, String entityTypeId, WorldAgentProtocol.Position position,
                             boolean hurt, boolean onFire) {
        public SeenPerson {
            personId(id);
            WorldAgentProtocol.resourceId(entityTypeId);
            if (position == null) throw new IllegalArgumentException("Observed person needs a position");
        }
    }

    public enum EventKind { INJURY, DEATH }

    /** Sequence belongs only to witnessId; actorId is empty unless independently perceived. */
    public record LocalEvent(String witnessId, long sequence, long tick, EventKind kind,
                             WorldAgentProtocol.Position position, String subjectId, String actorId) {
        public LocalEvent {
            owner(witnessId);
            if (sequence < 1 || sequence >= Long.MAX_VALUE || tick < 0 || kind == null || position == null)
                throw new IllegalArgumentException("Invalid local event clock, kind or position");
            personId(subjectId);
            if (actorId == null) throw new IllegalArgumentException("Use empty actor ID for an unseen/unknown cause");
            if (!actorId.isEmpty()) personId(actorId);
        }
    }

    /** A separate bounded, durable ring per witness; global incident sequence numbers are never copied. */
    public record WitnessMemory(String ownerId, long nextSequence, List<LocalEvent> events) {
        public WitnessMemory {
            owner(ownerId);
            if (nextSequence < 1) throw new IllegalArgumentException("Invalid next witness sequence");
            events = eventsFor(ownerId, Long.MAX_VALUE, events);
            if (events.size() != Math.min((long) MAX_EVENTS, nextSequence - 1)
                    || !events.isEmpty() && events.getLast().sequence() != nextSequence - 1)
                throw new IllegalArgumentException("Witness counter must follow its latest retained event");
        }
    }

    public static WitnessMemory empty(String ownerId) { return new WitnessMemory(ownerId, 1, List.of()); }

    /** Records one already-verified perception; this helper does not inspect or infer the world. */
    public static WitnessMemory remember(WitnessMemory memory, long tick, EventKind kind,
                                         WorldAgentProtocol.Position position, String subjectId, String actorId) {
        if (memory == null || memory.nextSequence() >= Long.MAX_VALUE)
            throw new IllegalArgumentException("Missing memory or exhausted witness sequence");
        var events = new ArrayList<>(memory.events());
        events.add(new LocalEvent(memory.ownerId(), memory.nextSequence(), tick, kind, position, subjectId, actorId));
        if (events.size() > MAX_EVENTS) events.removeFirst();
        return new WitnessMemory(memory.ownerId(), memory.nextSequence() + 1, events);
    }

    public static List<SeenPerson> people(List<SeenPerson> input) {
        if (input == null || input.size() > MAX_PEOPLE) throw new IllegalArgumentException("Too many or missing local people");
        final List<SeenPerson> result;
        try { result = List.copyOf(input); }
        catch (NullPointerException bad) { throw new IllegalArgumentException("Local people cannot contain null", bad); }
        if (result.size() > MAX_PEOPLE) throw new IllegalArgumentException("Local people grew beyond their bound");
        var ids = new HashSet<String>();
        for (SeenPerson person : result) if (!ids.add(person.id())) throw new IllegalArgumentException("Duplicate locally seen person");
        return result;
    }

    /** Validates provenance, strictly increasing owner-local IDs, nondecreasing time and no future event. */
    public static List<LocalEvent> eventsFor(String ownerId, long observedTick, List<LocalEvent> input) {
        owner(ownerId);
        if (observedTick < 0 || input == null || input.size() > MAX_EVENTS)
            throw new IllegalArgumentException("Too many or missing local events or invalid observation clock");
        final List<LocalEvent> result;
        try { result = List.copyOf(input); }
        catch (NullPointerException bad) { throw new IllegalArgumentException("Local events cannot contain null", bad); }
        if (result.size() > MAX_EVENTS) throw new IllegalArgumentException("Local events grew beyond their bound");
        long sequence = 0, tick = 0;
        for (LocalEvent event : result) {
            if (!event.witnessId().equals(ownerId) || event.sequence() <= sequence
                    || sequence > 0 && event.sequence() != sequence + 1 || event.tick() < tick || event.tick() > observedTick)
                throw new IllegalArgumentException("Events must be this witness's ordered past perceptions");
            sequence = event.sequence(); tick = event.tick();
        }
        return result;
    }

    private static void owner(String id) {
        WorldAgentProtocol.boundedText(id, WorldAgentProtocol.MAX_RESIDENT_ID_LENGTH, false, "witness owner");
    }

    private static void personId(String value) {
        WorldAgentProtocol.boundedText(value, MAX_PERSON_ID_LENGTH, false, "local person ID");
        if (value.startsWith("resident:")) { owner(value.substring("resident:".length())); return; }
        String raw;
        if (value.startsWith("player:")) raw = value.substring("player:".length());
        else if (value.startsWith("mob:")) raw = value.substring("mob:".length());
        else throw new IllegalArgumentException("Unknown locally observed person ID namespace");
        try {
            if (!UUID.fromString(raw).toString().equals(raw)) throw new IllegalArgumentException("Person UUID must be canonical");
        } catch (IllegalArgumentException bad) { throw new IllegalArgumentException("Person UUID must be canonical", bad); }
    }
}
