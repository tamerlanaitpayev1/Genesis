package dev.genesis.core.agent;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/**
 * A bounded personal record of accepted actions and confirmed outcomes, not a policy or reward.
 * Stored scenes deliberately contain no observation lease, command token or other resident's state.
 */
public final class AgentExperience {
    public static final int MAX_EPISODES = 8, MAX_CONTEXT_BLOCKS = 8, MAX_CONTROLLER_ID_LENGTH = 96;
    public static final int MAX_CONTEXT_PEOPLE = 4, MAX_CONTEXT_EVENTS = 4;

    private AgentExperience() { }

    /** The resident's own body and carried items at one particular active settlement tick. */
    public record Body(long tick, Position position, Needs needs, Map<String, Integer> cargo, AgentEquipment.Snapshot equipment) {
        public Body(long tick, Position position, Needs needs, Map<String, Integer> cargo) {
            this(tick, position, needs, cargo, AgentEquipment.unknown());
        }

        public Body {
            require(tick >= 0 && position != null && needs != null && equipment != null, "Incomplete or invalid experience body");
            require(cargo != null && cargo.size() <= MAX_CARGO_KINDS, "Too many or missing experience cargo entries");
            try { cargo = Map.copyOf(cargo); }
            catch (NullPointerException error) { throw new IllegalArgumentException("Experience cargo cannot contain null", error); }
            require(cargo.size() <= MAX_CARGO_KINDS, "Experience cargo grew beyond its bound");
            for (var entry : cargo.entrySet()) {
                WorldAgentProtocol.resourceId(entry.getKey());
                require(entry.getValue() > 0, "Experience cargo counts must be positive");
            }
        }
    }

    /** Retained cells are sampled only from the issued view; the count makes truncation explicit. */
    public record Scene(Body body, List<SeenBlock> blocks, int observedBlockCount,
                        List<AgentPerception.SeenPerson> localPeople, int observedPeopleCount,
                        List<AgentPerception.LocalEvent> localEvents, int observedEventCount) {
        public Scene(Body body, List<SeenBlock> blocks, int observedBlockCount) {
            this(body, blocks, observedBlockCount, List.of(), 0, List.of(), 0);
        }

        public Scene {
            require(body != null && blocks != null && blocks.size() <= MAX_CONTEXT_BLOCKS,
                    "Missing or excessive scene context");
            try { blocks = List.copyOf(blocks); }
            catch (NullPointerException error) { throw new IllegalArgumentException("Scene cannot contain null cells", error); }
            require(observedBlockCount >= 0 && observedBlockCount <= MAX_BLOCKS
                    && blocks.size() == Math.min(observedBlockCount, MAX_CONTEXT_BLOCKS), "Invalid retained scene count");
            var positions = new HashSet<Position>();
            for (SeenBlock block : blocks) require(positions.add(block.position()), "Duplicate scene position");
            localPeople = AgentPerception.people(localPeople);
            require(observedPeopleCount >= 0 && observedPeopleCount <= AgentPerception.MAX_PEOPLE
                            && localPeople.size() == Math.min(observedPeopleCount, MAX_CONTEXT_PEOPLE),
                    "Invalid retained people count");
            require(localEvents != null && observedEventCount >= 0 && observedEventCount <= AgentPerception.MAX_EVENTS
                            && localEvents.size() == Math.min(observedEventCount, MAX_CONTEXT_EVENTS),
                    "Invalid retained event count");
            try { localEvents = List.copyOf(localEvents); }
            catch (NullPointerException bad) { throw new IllegalArgumentException("Scene events cannot contain null", bad); }
            require(localEvents.size() == Math.min(observedEventCount, MAX_CONTEXT_EVENTS), "Retained event list grew beyond its bound");
            if (!localEvents.isEmpty())
                localEvents = AgentPerception.eventsFor(localEvents.getFirst().witnessId(), body.tick(), localEvents);
        }
    }

    /** The selected action's data, with no reusable authority to dispatch it. */
    public record Action(Kind kind, Position target, String resourceId, int count) {
        public Action {
            // Reuse exactly the protocol's shape checks without retaining this temporary token.
            new Intent("experience-shape", 1, kind, target, resourceId, count);
        }
    }

    public record Episode(long sequence, String controllerId, Scene before, Action action,
                          Body accepted, Body after, String result) {
        public Episode {
            require(sequence > 0 && sequence < Long.MAX_VALUE, "Invalid accepted experience sequence");
            require(controllerId != null && controllerId.length() <= MAX_CONTROLLER_ID_LENGTH
                    && controllerId.matches("[A-Za-z0-9_.:-]+"), "Invalid experience controller identifier");
            require(before != null && action != null && accepted != null, "Incomplete accepted experience");
            require(before.body().tick() <= accepted.tick() && before.body().needs().health() > 0
                    && accepted.needs().health() > 0, "Experience acceptance requires a living observed body in time order");
            require(action.target() == null || before.blocks().stream().anyMatch(block -> block.position().equals(action.target())),
                    "Action target was not retained from the issued observation");
            require("ACCEPTED".equals(result) || finalResult(result), "Unknown experience result");
            if ("ACCEPTED".equals(result)) require(after == null, "An accepted action has no confirmed outcome yet");
            else {
                require(after != null && after.tick() >= accepted.tick(), "Outcome precedes its acceptance");
                if ("DIED".equals(result)) require(after.needs().health() == 0, "Death outcome requires a dead body");
            }
        }
    }

    public record State(String ownerId, List<Episode> episodes) {
        public State {
            WorldAgentProtocol.boundedText(ownerId, MAX_RESIDENT_ID_LENGTH, false, "experience owner");
            require(episodes != null && episodes.size() <= MAX_EPISODES, "Too many or missing experience episodes");
            try { episodes = List.copyOf(episodes); }
            catch (NullPointerException error) { throw new IllegalArgumentException("Experience cannot contain null episodes", error); }
            require(episodes.size() <= MAX_EPISODES, "Experience grew beyond its bound");
            Episode previous = null;
            for (Episode episode : episodes) {
                AgentPerception.eventsFor(ownerId, episode.before().body().tick(), episode.before().localEvents());
                if (previous != null) {
                    require(previous.sequence() < episode.sequence(), "Experience sequences must increase");
                    require(previous.after() != null && !"DIED".equals(previous.result()), "Only the last episode can remain pending or end a life");
                    require(previous.after().tick() <= episode.accepted().tick(), "Experience actions overlap or go backwards");
                }
                previous = episode;
            }
        }
    }

    public static State empty(String ownerId) { return new State(ownerId, List.of()); }

    /** Validate against the enclosing durable resident, including migration with an empty past. */
    public static void validate(State state, String ownerId, long tick, long lastSequence) {
        require(state != null && state.ownerId().equals(ownerId), "Experience belongs to another resident");
        require(tick >= 0 && lastSequence >= 0 && lastSequence < Long.MAX_VALUE, "Invalid enclosing experience clock or sequence");
        require(state.episodes().isEmpty() || state.episodes().getLast().sequence() == lastSequence,
                "Latest experience must describe the resident's latest accepted action");
        for (Episode episode : state.episodes()) {
            require(episode.sequence() <= lastSequence, "Experience sequence is newer than its resident");
            require(episode.accepted().tick() <= tick && (episode.after() == null || episode.after().tick() <= tick),
                    "Experience contains a future body");
        }
    }

    /** Called only after the world executor accepts the intention; it does not itself authorize it. */
    public static State begin(State state, Observation observation, Intent intent, String controllerId, Body accepted) {
        require(state != null && observation != null && intent != null && accepted != null, "Missing accepted experience input");
        require(state.ownerId().equals(observation.residentId()), "Cannot copy another resident's observation");
        require(observation.token().equals(intent.token()) && observation.nextSequence() == intent.sequence(),
                "Intent does not belong to the issued observation");
        validate(state, observation.residentId(), accepted.tick(), intent.sequence() - 1);
        if (!state.episodes().isEmpty()) {
            Episode previous = state.episodes().getLast();
            require(previous.after() != null && !"DIED".equals(previous.result()), "Finish pending work before starting a new episode");
        }
        var cells = new LinkedHashMap<Position, SeenBlock>();
        for (SeenBlock block : observation.blocks())
            require(cells.putIfAbsent(block.position(), block) == null, "Issued observation contains duplicate cells");
        var retained = new ArrayList<SeenBlock>();
        if (intent.target() != null) {
            SeenBlock target = cells.get(intent.target());
            require(target != null, "Cannot remember an unobserved action target");
            retained.add(target);
        }
        // New farming actions prove the chosen support/air pair, even in a crowded 64-cell observation.
        // V1/v2 model vocabularies and ordinary PLACE scene ordering remain unchanged.
        Position companion = null;
        if (intent.kind() == Kind.TILL)
            companion = new Position(intent.target().x(), intent.target().y() + 1, intent.target().z());
        else if (intent.kind() == Kind.PLACE && java.util.Set.of("minecraft:wheat_seeds", "minecraft:sweet_berries", "minecraft:oak_sapling")
                .contains(intent.resourceId()))
            companion = new Position(intent.target().x(), intent.target().y() - 1, intent.target().z());
        if (companion != null) {
            SeenBlock paired = cells.get(companion);
            require(paired != null, "Cannot remember farming without its observed support/air pair");
            retained.add(paired);
        }
        for (SeenBlock block : cells.values()) {
            if (retained.size() == MAX_CONTEXT_BLOCKS) break;
            if (!block.position().equals(intent.target()) && !block.position().equals(companion)) retained.add(block);
        }
        var people = observation.localPeople().subList(0, Math.min(observation.localPeople().size(), MAX_CONTEXT_PEOPLE));
        var events = observation.localEvents().subList(Math.max(0, observation.localEvents().size() - MAX_CONTEXT_EVENTS),
                observation.localEvents().size());
        var before = new Scene(new Body(observation.tick(), observation.position(), observation.needs(), observation.cargo(), observation.equipment()),
                retained, cells.size(), people, observation.localPeople().size(), events, observation.localEvents().size());
        var action = new Action(intent.kind(), intent.target(), intent.resourceId(), intent.count());
        var episodes = new ArrayList<>(state.episodes());
        episodes.add(new Episode(intent.sequence(), controllerId, before, action, accepted, null, "ACCEPTED"));
        if (episodes.size() > MAX_EPISODES) episodes.removeFirst();
        return new State(state.ownerId(), episodes);
    }

    /** A terminal episode is never rewritten; an unrelated old result cannot finish current work. */
    public static State finish(State state, long sequence, Body after, String result) {
        require(state != null && after != null && sequence > 0 && sequence < Long.MAX_VALUE && finalResult(result),
                "Invalid confirmed experience outcome");
        if (state.episodes().isEmpty()) return state;
        Episode pending = state.episodes().getLast();
        if (pending.sequence() != sequence || !"ACCEPTED".equals(pending.result())) return state;
        var episodes = new ArrayList<>(state.episodes());
        episodes.set(episodes.size() - 1, new Episode(pending.sequence(), pending.controllerId(), pending.before(),
                pending.action(), pending.accepted(), after, result));
        return new State(state.ownerId(), episodes);
    }

    private static boolean finalResult(String result) {
        return "COMPLETED".equals(result) || "CANCELLED".equals(result) || "DIED".equals(result);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
