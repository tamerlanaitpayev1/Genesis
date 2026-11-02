package dev.genesis.core.agent;

import dev.genesis.core.production.ToolCatalog;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Bounded, immutable messages between an agent and a world executor. This is not a policy:
 * it neither chooses an action nor grants permission to perform one. The executor must
 * check token freshness, sequence, local knowledge, reachability and resource ownership.
 */
public final class WorldAgentProtocol {
    public static final int MAX_BLOCKS = 64, MAX_CARGO_KINDS = 64;
    public static final int MAX_TOKEN_LENGTH = 128, MAX_RESIDENT_ID_LENGTH = 64;
    public static final int MAX_RESOURCE_ID_LENGTH = 128, MAX_TASK_LENGTH = 128, MAX_REASON_LENGTH = 128;
    public static final int MAX_BLOCK_PROPERTIES = 16, MAX_PROPERTY_LENGTH = 64, MAX_FEEDBACK_DETAIL_LENGTH = 256;
    public static final int MAX_WITHDRAW_COUNT = 64;
    private static final Pattern RESOURCE_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");

    private WorldAgentProtocol() { }

    /**
     * Minecraft horizontal world bounds and the signed 12-bit packed block Y range.
     * A particular world's build height, border and loaded area may be smaller.
     */
    public record Position(int x, int y, int z) {
        public Position {
            require(x >= -30_000_000 && x < 30_000_000 && z >= -30_000_000 && z < 30_000_000,
                    "Position is outside horizontal world bounds");
            require(y >= -2048 && y <= 2047, "Position is outside packed block height bounds");
        }
    }

    /** Values retain the executor's need semantics; this contract does not rank them. */
    public record Needs(double hunger, double thirst, double fatigue, double health) {
        public Needs {
            percentage(hunger, "hunger"); percentage(thirst, "thirst");
            percentage(fatigue, "fatigue"); percentage(health, "health");
        }
    }

    public record SeenBlock(Position position, String blockId, Map<String, String> properties) {
        public SeenBlock(Position position, String blockId) { this(position, blockId, Map.of()); }

        public SeenBlock {
            require(position != null, "Seen block needs a position");
            resourceId(blockId);
            require(properties != null && properties.size() <= MAX_BLOCK_PROPERTIES, "Too many or missing block properties");
            try {
                properties = Map.copyOf(properties);
            } catch (NullPointerException error) {
                throw new IllegalArgumentException("Block properties cannot contain null", error);
            }
            require(properties.size() <= MAX_BLOCK_PROPERTIES, "Block properties grew beyond their limit");
            for (var entry : properties.entrySet()) {
                boundedText(entry.getKey(), MAX_PROPERTY_LENGTH, false, "property name");
                boundedText(entry.getValue(), MAX_PROPERTY_LENGTH, false, "property value");
            }
        }
    }

    /** Local feedback from the executor; acknowledgement is distinct from completion. */
    public record Feedback(String source, long sequence, String status, String detail) {
        public Feedback {
            require("BASELINE".equals(source) || "AGENT".equals(source) || "OPERATOR".equals(source), "Unknown feedback source");
            require(sequence >= 0, "Feedback sequence must be nonnegative");
            require("NONE".equals(status) || "ACCEPTED".equals(status) || "COMPLETED".equals(status)
                    || "CANCELLED".equals(status) || "REJECTED".equals(status), "Unknown feedback status");
            boundedText(detail, MAX_FEEDBACK_DETAIL_LENGTH, true, "feedback detail");
        }
    }

    /**
     * Counts describe carried items, not a grant of inventory access. An empty activeTask
     * means idle. The caller supplies the bounded local observation; no world is scanned here.
     */
    public record Observation(String token, String residentId, long tick, long nextSequence,
                              Position position, Needs needs, Map<String, Integer> cargo,
                              List<SeenBlock> blocks, String activeTask, Feedback feedback, AgentExperience.State memory,
                              AgentEquipment.Snapshot equipment, List<AgentPerception.SeenPerson> localPeople,
                              List<AgentPerception.LocalEvent> localEvents, AgentSpatialMemory.State spatialMemory) {
        /** Older callers carry no inferred spatial history. Frozen v1/v2 ignore this new field. */
        public Observation(String token, String residentId, long tick, long nextSequence,
                           Position position, Needs needs, Map<String, Integer> cargo,
                           List<SeenBlock> blocks, String activeTask, Feedback feedback, AgentExperience.State memory,
                           AgentEquipment.Snapshot equipment, List<AgentPerception.SeenPerson> localPeople,
                           List<AgentPerception.LocalEvent> localEvents) {
            this(token, residentId, tick, nextSequence, position, needs, cargo, blocks, activeTask, feedback, memory,
                    equipment, localPeople, localEvents, AgentSpatialMemory.empty(residentId, nextSequence - 1));
        }
        public Observation(String token, String residentId, long tick, long nextSequence,
                           Position position, Needs needs, Map<String, Integer> cargo,
                           List<SeenBlock> blocks, String activeTask) {
            this(token, residentId, tick, nextSequence, position, needs, cargo, blocks, activeTask,
                    new Feedback("BASELINE", 0, "NONE", ""));
        }

        public Observation(String token, String residentId, long tick, long nextSequence,
                           Position position, Needs needs, Map<String, Integer> cargo,
                           List<SeenBlock> blocks, String activeTask, Feedback feedback) {
            this(token, residentId, tick, nextSequence, position, needs, cargo, blocks, activeTask,
                    feedback, AgentExperience.empty(residentId));
        }

        /** Source-compatible old views do not invent past tool observations or witnessed events. */
        public Observation(String token, String residentId, long tick, long nextSequence,
                           Position position, Needs needs, Map<String, Integer> cargo,
                           List<SeenBlock> blocks, String activeTask, Feedback feedback, AgentExperience.State memory) {
            this(token, residentId, tick, nextSequence, position, needs, cargo, blocks, activeTask, feedback, memory,
                    AgentEquipment.unknown(), List.of(), List.of());
        }

        public Observation(String token, String residentId, long tick, long nextSequence,
                           Position position, Needs needs, Map<String, Integer> cargo,
                           List<SeenBlock> blocks, String activeTask, Feedback feedback, AgentExperience.State memory,
                           AgentEquipment.Snapshot equipment) {
            this(token, residentId, tick, nextSequence, position, needs, cargo, blocks, activeTask, feedback, memory,
                    equipment, List.of(), List.of());
        }

        public Observation {
            boundedText(token, MAX_TOKEN_LENGTH, false, "token");
            boundedText(residentId, MAX_RESIDENT_ID_LENGTH, false, "residentId");
            require(tick >= 0, "Observation tick must be nonnegative");
            positiveSequence(nextSequence);
            require(position != null && needs != null && feedback != null && equipment != null,
                    "Observation needs a position, needs, feedback and equipment knowledge");
            require(cargo != null && cargo.size() <= MAX_CARGO_KINDS, "Too many or missing cargo entries");
            require(blocks != null && blocks.size() <= MAX_BLOCKS, "Too many or missing observed blocks");
            try {
                cargo = Map.copyOf(cargo);
                blocks = List.copyOf(blocks);
            } catch (NullPointerException error) {
                throw new IllegalArgumentException("Observation collections cannot contain null", error);
            }
            require(cargo.size() <= MAX_CARGO_KINDS && blocks.size() <= MAX_BLOCKS, "Observation grew beyond its limits");
            for (var entry : cargo.entrySet()) {
                resourceId(entry.getKey());
                require(entry.getValue() > 0, "Cargo counts must be positive");
            }
            boundedText(activeTask, MAX_TASK_LENGTH, true, "activeTask");
            AgentExperience.validate(memory, residentId, tick, nextSequence - 1);
            AgentSpatialMemory.validate(spatialMemory, residentId, tick, nextSequence - 1);
            localPeople = AgentPerception.people(localPeople);
            localEvents = AgentPerception.eventsFor(residentId, tick, localEvents);
        }
    }

    public enum Kind { WAIT, CANCEL, MOVE, HARVEST, DRINK, EAT, DEPOSIT, REST, WITHDRAW, CRAFT, PLACE, EQUIP, TILL, EAT_CARRIED }

    /**
     * The token and positive sequence are interpreted by the executor, not by this DTO.
     * WITHDRAW names an item and a quantity; CRAFT names one recipe execution; PLACE names
     * one block or supported plant in its air cell. TILL targets soil and carries no
     * resource/count. Farming requires both soil and its air cell to be observed.
     * EAT_CARRIED names exactly one own food item, count=1 and no world target.
     * EAT retains its original observed-container meaning and takes no item parameters.
     * A null CRAFT target requests hand crafting, never an exemption from a
     * recipe's workbench, furnace or powered-machine requirement. The executor resolves
     * supported IDs and validates the physical target, paid inputs and available capacity.
     */
    public record Intent(String token, long sequence, Kind kind, Position target, String resourceId, int count) {
        /** Source-compatible constructor for actions without item, recipe or block parameters. */
        public Intent(String token, long sequence, Kind kind, Position target) {
            this(token, sequence, kind, target, "", 0);
        }

        public Intent {
            boundedText(token, MAX_TOKEN_LENGTH, false, "token");
            positiveSequence(sequence);
            require(kind != null, "Intent needs a kind");
            switch (kind) {
                case MOVE, HARVEST, DRINK, EAT, DEPOSIT, WITHDRAW, PLACE, TILL ->
                        require(target != null, "Intent kind requires a target");
                case WAIT, CANCEL, REST, EQUIP, EAT_CARRIED -> require(target == null, "Intent kind cannot have a target");
                case CRAFT -> { /* The executor distinguishes hand crafting from a physical station. */ }
            }
            switch (kind) {
                case WITHDRAW -> {
                    WorldAgentProtocol.resourceId(resourceId);
                    require(count >= 1 && count <= MAX_WITHDRAW_COUNT, "Withdrawal count must be within 1..64");
                }
                case CRAFT, PLACE, EQUIP, EAT_CARRIED -> {
                    WorldAgentProtocol.resourceId(resourceId);
                    require(count == 1, "Crafting, placing, equipping or carried eating requests exactly one operation");
                    if (kind == Kind.EQUIP) require(ToolCatalog.find(resourceId).isPresent(), "Equipping requires a supported tool");
                    if (kind == Kind.EAT_CARRIED) require(AgentFood.supported(resourceId), "Carried eating requires a supported food");
                }
                default -> require("".equals(resourceId) && count == 0, "Unexpected parameters for an unparameterized action");
            }
        }
    }

    /** An acknowledgement of submission, not a claim that the action has completed. */
    public record Submission(boolean accepted, String reason, long sequence) {
        public Submission {
            boundedText(reason, MAX_REASON_LENGTH, false, "reason");
            require(sequence >= 0 && (!accepted || sequence > 0), "Invalid acknowledged sequence");
        }
    }

    private static void percentage(double value, String name) {
        require(Double.isFinite(value) && value >= 0 && value <= 100, name + " must be finite and within 0..100");
    }

    private static void positiveSequence(long value) {
        require(value > 0, "Sequence must be positive");
    }

    static void resourceId(String value) {
        require(value != null && value.length() <= MAX_RESOURCE_ID_LENGTH && RESOURCE_ID.matcher(value).matches(),
                "Resource ID must be a bounded namespaced identifier");
    }

    static void boundedText(String value, int maximum, boolean allowEmpty, String name) {
        require(value != null && value.length() <= maximum && (allowEmpty && value.isEmpty() || !value.isBlank())
                && value.equals(value.strip()), "Invalid or unbounded " + name);
        require(value.codePoints().noneMatch(code -> Character.isISOControl(code)
                || Character.getType(code) == Character.FORMAT || Character.getType(code) == Character.SURROGATE),
                "Control characters are not permitted in " + name);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }
}
