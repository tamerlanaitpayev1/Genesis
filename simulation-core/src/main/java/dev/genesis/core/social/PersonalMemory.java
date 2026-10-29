package dev.genesis.core.social;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/**
 * Bounded autobiographical evidence. A fact may only be observed by a participant
 * or an explicitly recorded witness. A story remains hearsay however often repeated.
 * Event IDs for direct observations come from the world's monotonic event counter.
 */
public record PersonalMemory(int ownerId, long nextSequence, long lastDirectEventId, List<Entry> entries) {
    public static final int CAPACITY = 64;
    public static final int MAX_RESIDENTS = 100;

    public enum Provenance { DIRECT, HEARSAY }
    public enum Kind {
        GATHER, CONSUME, REQUEST, GIFT, TRADE, REFUSAL, PRESSURED_TRANSFER, PROMISE, PROMISE_KEPT, PROMISE_BROKEN
    }

    public record Event(long id, long tick, Kind kind, int actor, int target,
                        int food, int water, List<Integer> witnesses) {
        public Event {
            if (id < 0 || tick < 0 || food < 0 || water < 0) {
                throw new IllegalArgumentException("Negative event ID, tick or quantity");
            }
            resident(actor);
            if (target != -1) resident(target);
            Objects.requireNonNull(kind, "kind");
            witnesses = List.copyOf(witnesses);
            if (witnesses.size() > MAX_RESIDENTS
                    || new HashSet<>(witnesses).size() != witnesses.size()) {
                throw new IllegalArgumentException("Invalid witnesses");
            }
            witnesses.forEach(PersonalMemory::resident);
            if (actor == target) throw new IllegalArgumentException("Self-directed social event");
        }

        public boolean visibleTo(int residentId) {
            return actor == residentId || target == residentId || witnesses.contains(residentId);
        }
    }

    public record Entry(long sequence, Event event, Provenance provenance, int source, long observedAt) {
        public Entry {
            Objects.requireNonNull(event, "event");
            Objects.requireNonNull(provenance, "provenance");
            resident(source);
            if (sequence < 1 || observedAt < event.tick()) {
                throw new IllegalArgumentException("Invalid memory sequence or observation time");
            }
        }
    }

    public PersonalMemory {
        resident(ownerId);
        entries = List.copyOf(entries);
        if (nextSequence < 1 || nextSequence <= entries.size() || lastDirectEventId < -1 || entries.size() > CAPACITY) {
            throw new IllegalArgumentException("Invalid memory bounds");
        }
        long previous = nextSequence - entries.size() - 1;
        long previousDirectId = -1;
        for (Entry entry : entries) {
            if (entry.sequence() != previous + 1) {
                throw new IllegalArgumentException("Retained memory sequences must be contiguous");
            }
            if (entry.provenance() == Provenance.DIRECT
                    && (entry.source() != ownerId || !entry.event().visibleTo(ownerId)
                    || entry.event().id() > lastDirectEventId || entry.event().id() <= previousDirectId
                    || entry.observedAt() != entry.event().tick())) {
                throw new IllegalArgumentException("Unwitnessed direct memory");
            }
            if (entry.provenance() == Provenance.HEARSAY && entry.source() == ownerId) {
                throw new IllegalArgumentException("Hearsay requires another source");
            }
            if (entry.provenance() == Provenance.DIRECT) previousDirectId = entry.event().id();
            previous = entry.sequence();
        }
    }

    public static PersonalMemory empty(int ownerId) {
        return new PersonalMemory(ownerId, 1, -1, List.of());
    }

    public PersonalMemory observe(Event event) {
        Objects.requireNonNull(event, "event");
        if (!event.visibleTo(ownerId)) {
            throw new IllegalArgumentException("Resident neither participated nor witnessed this event");
        }
        // Persisted independently of the ring: an evicted event cannot earn credit again.
        if (event.id() <= lastDirectEventId) return this;
        return append(event, Provenance.DIRECT, ownerId, event.tick(), event.id());
    }

    public PersonalMemory hear(Event event, int source, long heardAt) {
        resident(source);
        if (source == ownerId) throw new IllegalArgumentException("Cannot hear own rumor");
        if (heardAt < event.tick()) throw new IllegalArgumentException("Story predates event");
        for (Entry entry : entries) {
            if (entry.event().id() == event.id()) {
                if (!entry.event().equals(event)) throw new IllegalArgumentException("Conflicting event identity");
                return this;
            }
        }
        return append(event, Provenance.HEARSAY, source, heardAt, lastDirectEventId);
    }

    private PersonalMemory append(Event event, Provenance provenance, int source, long observedAt, long directId) {
        if (nextSequence == Long.MAX_VALUE) throw new IllegalStateException("Memory sequence exhausted");
        ArrayList<Entry> result = new ArrayList<>(entries);
        if (result.size() == CAPACITY) result.removeFirst();
        result.add(new Entry(nextSequence, event, provenance, source, observedAt));
        return new PersonalMemory(ownerId, nextSequence + 1, directId, result);
    }

    static void resident(int id) {
        if (id < 0 || id >= MAX_RESIDENTS) throw new IllegalArgumentException("Resident ID outside 0..99");
    }
}
