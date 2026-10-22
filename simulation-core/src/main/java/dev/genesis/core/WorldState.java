package dev.genesis.core;

import java.util.List;
import java.util.Objects;

/** Complete, immutable simulation snapshot; contains no Minecraft or persistence types. */
public record WorldState(
        int schemaVersion, long seed, long tick, long nextEventId,
        int width, int height, List<Position> blockedCells,
        List<AgentState> agents, SettlementState settlement,
        List<ResourceNode> resourceNodes, ResourceLedger ledger,
        List<HistoryEvent> history) {

    public static final int SCHEMA_VERSION = 1;

    public WorldState {
        blockedCells = List.copyOf(blockedCells);
        agents = List.copyOf(agents);
        Objects.requireNonNull(settlement, "settlement");
        resourceNodes = List.copyOf(resourceNodes);
        Objects.requireNonNull(ledger, "ledger");
        history = List.copyOf(history);
    }

    public record Position(int x, int z) { }

    public enum Resource { WOOD, FOOD, WATER }

    /** Tasks are temporary decisions, not assigned professions. */
    public enum Task {
        IDLE, GATHER_WOOD, GATHER_FOOD, FETCH_WATER, PRODUCE_FOOD,
        DEPOSIT, BUILD, EAT, DRINK, REST
    }

    public enum BuildingType {
        FARM(12, 20, 0), HOUSE(20, 28, 4);

        private final int woodCost;
        private final int laborCost;
        private final int capacity;

        BuildingType(int woodCost, int laborCost, int capacity) {
            this.woodCost = woodCost;
            this.laborCost = laborCost;
            this.capacity = capacity;
        }

        public int woodCost() { return woodCost; }
        public int laborCost() { return laborCost; }
        public int capacity() { return capacity; }
    }

    public record Inventory(int wood, int food, int water) {
        public static final Inventory EMPTY = new Inventory(0, 0, 0);

        public int quantity(Resource resource) {
            return switch (resource) {
                case WOOD -> wood;
                case FOOD -> food;
                case WATER -> water;
            };
        }

        public int total() { return Math.addExact(Math.addExact(wood, food), water); }
    }

    public record AgentState(
            String id, String name, Position position,
            double hunger, double thirst, double fatigue, double health,
            Task task, String targetId, int taskProgress, int stalledTicks,
            Inventory carrying, long decisions, String lastDecision) {
        public AgentState {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(task, "task");
            Objects.requireNonNull(targetId, "targetId");
            Objects.requireNonNull(carrying, "carrying");
            Objects.requireNonNull(lastDecision, "lastDecision");
        }
    }

    public record SettlementState(
            String id, String name, Position position, Inventory stock,
            List<BuildingState> buildings, ConstructionState construction) {
        public SettlementState {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(position, "position");
            Objects.requireNonNull(stock, "stock");
            buildings = List.copyOf(buildings);
        }

        public int housingCapacity() {
            return buildings.stream().mapToInt(building -> building.type().capacity()).sum();
        }
    }

    public record BuildingState(String id, BuildingType type, Position position, long completedAtTick) {
        public BuildingState {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(position, "position");
        }
    }

    public record ConstructionState(
            String id, BuildingType type, Position position, int woodReserved, int laborDone) {
        public ConstructionState {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(position, "position");
        }
    }

    public record ResourceNode(String id, Resource type, Position position, int amount) {
        public ResourceNode {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(position, "position");
        }
    }

    /** Sources and sinks are persisted together with the physical resources. */
    public record ResourceLedger(
            long initialWood, long initialFood, long initialWater,
            long woodHarvested, long foodHarvested, long waterCollected,
            long woodUsedForConstruction, long foodProduced, long foodConsumed,
            long waterConsumed, long waterUsedForFarming) { }

    public record HistoryEvent(long id, long tick, String type, String agentId, String details) {
        public HistoryEvent {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(agentId, "agentId");
            Objects.requireNonNull(details, "details");
        }
    }
}
