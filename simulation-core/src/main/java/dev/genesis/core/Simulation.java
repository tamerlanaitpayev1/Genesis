package dev.genesis.core;

import dev.genesis.core.WorldState.*;
import dev.genesis.core.ai.DecisionPolicy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Random;
import java.util.Set;

/**
 * Single-threaded, deterministic settlement engine. A tick is one simulation step,
 * not a Minecraft tick or a real-world second. There is no wall-clock or network input.
 */
public final class Simulation {
    public static final int MAX_STALLED_TICKS = 6;
    private static final double HUNGER_RATE = 0.16;
    private static final double THIRST_RATE = 0.23;
    private static final double FATIGUE_RATE = 0.12;
    private static final int FOOD_PER_BATCH = 3;
    private static final int FARM_LABOR = 6;

    private final long seed;
    private final DecisionPolicy policy;
    private final DecisionPolicy.Observer observer;
    private long tick;
    private long nextEventId;
    private final int width;
    private final int height;
    private final List<Position> blockedCells;
    private final boolean[] blocked;
    private final List<Agent> agents = new ArrayList<>();
    private final List<Node> nodes = new ArrayList<>();
    private final String settlementId;
    private final String settlementName;
    private final Position center;
    private int wood;
    private int food;
    private int water;
    private final List<BuildingState> buildings = new ArrayList<>();
    private Project project;
    private final List<HistoryEvent> history = new ArrayList<>();
    private final long initialWood;
    private final long initialFood;
    private final long initialWater;
    private long woodHarvested;
    private long foodHarvested;
    private long waterCollected;
    private long woodUsedForConstruction;
    private long foodProduced;
    private long foodConsumed;
    private long waterConsumed;
    private long waterUsedForFarming;

    private Simulation(WorldState state, DecisionPolicy policy, DecisionPolicy.Observer observer) {
        this.policy = policy;
        this.observer = observer;
        seed = state.seed();
        tick = state.tick();
        nextEventId = state.nextEventId();
        width = state.width();
        height = state.height();
        blockedCells = state.blockedCells();
        blocked = new boolean[width * height];
        blockedCells.forEach(position -> blocked[index(position)] = true);
        state.agents().forEach(agent -> agents.add(new Agent(agent)));
        state.resourceNodes().forEach(node -> nodes.add(new Node(node)));
        SettlementState settlement = state.settlement();
        settlementId = settlement.id();
        settlementName = settlement.name();
        center = settlement.position();
        wood = settlement.stock().wood();
        food = settlement.stock().food();
        water = settlement.stock().water();
        buildings.addAll(settlement.buildings());
        if (settlement.construction() != null) project = new Project(settlement.construction());
        history.addAll(state.history());
        ResourceLedger ledger = state.ledger();
        initialWood = ledger.initialWood();
        initialFood = ledger.initialFood();
        initialWater = ledger.initialWater();
        woodHarvested = ledger.woodHarvested();
        foodHarvested = ledger.foodHarvested();
        waterCollected = ledger.waterCollected();
        woodUsedForConstruction = ledger.woodUsedForConstruction();
        foodProduced = ledger.foodProduced();
        foodConsumed = ledger.foodConsumed();
        waterConsumed = ledger.waterConsumed();
        waterUsedForFarming = ledger.waterUsedForFarming();
    }

    /** Create residents with individual starting needs, no jobs, and no buildings. */
    public static Simulation create(long seed, int population) {
        return create(seed, population, null, null);
    }

    /** Optional experimental work selector and recorder; default gameplay remains rule-based. */
    public static Simulation create(long seed, int population, DecisionPolicy policy, DecisionPolicy.Observer observer) {
        require(population > 0 && population <= 100, "population must be between 1 and 100");
        Random random = new Random(seed); // Randomness is confined to world creation.
        Position center = new Position(12, 12);
        List<AgentState> agents = new ArrayList<>();
        for (int i = 0; i < population; i++) {
            agents.add(new AgentState("agent-" + (i + 1), "Resident " + (i + 1), center,
                    12 + random.nextInt(18), 10 + random.nextInt(15), random.nextInt(20), 100,
                    Task.IDLE, "", 0, 0, Inventory.EMPTY, 0, "Arrived; no task assigned"));
        }
        List<Position> locations = new ArrayList<>(List.of(
                new Position(5, 9), new Position(18, 8), new Position(7, 18),
                new Position(7, 12), new Position(17, 14), new Position(12, 6),
                new Position(11, 19), new Position(19, 11)));
        Collections.shuffle(locations, random);
        List<ResourceNode> nodes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            nodes.add(new ResourceNode("wood-" + (i + 1), Resource.WOOD, locations.get(i), population * 12));
            nodes.add(new ResourceNode("food-" + (i + 1), Resource.FOOD, locations.get(i + 3), population * 2));
        }
        nodes.add(new ResourceNode("water-1", Resource.WATER, locations.get(6), 10_000));
        nodes.add(new ResourceNode("water-2", Resource.WATER, locations.get(7), 10_000));
        // A short obstacle creates a real routing choice without enclosing resources.
        List<Position> obstacles = List.of(new Position(9, 8), new Position(9, 9), new Position(9, 10));
        WorldState state = new WorldState(WorldState.SCHEMA_VERSION, seed, 0, 2,
                25, 25, obstacles, agents,
                new SettlementState("settlement-1", "Genesis", center, Inventory.EMPTY, List.of(), null),
                nodes, new ResourceLedger(population * 36L, population * 6L, 20_000,
                0, 0, 0, 0, 0, 0, 0, 0),
                List.of(new HistoryEvent(1, 0, "SETTLEMENT_FOUNDED", "",
                        population + " residents arrived with no buildings or assigned professions")));
        return restore(state, policy, observer);
    }

    /** Validate all references, progress and conservation equations before accepting a snapshot. */
    public static Simulation restore(WorldState state) {
        return restore(state, null, null);
    }

    /** Policy/recorder are external configuration; a snapshot alone always restores the rules. */
    public static Simulation restore(WorldState state, DecisionPolicy policy, DecisionPolicy.Observer observer) {
        validate(Objects.requireNonNull(state, "state"));
        return new Simulation(state, policy, observer);
    }

    /** A deep immutable snapshot. Mutating the engine never changes an earlier snapshot. */
    public WorldState state() {
        return new WorldState(WorldState.SCHEMA_VERSION, seed, tick, nextEventId,
                width, height, blockedCells, agents.stream().map(Agent::snapshot).toList(),
                new SettlementState(settlementId, settlementName, center, new Inventory(wood, food, water),
                        buildings, project == null ? null : project.snapshot()),
                nodes.stream().map(Node::snapshot).toList(),
                new ResourceLedger(initialWood, initialFood, initialWater,
                        woodHarvested, foodHarvested, waterCollected, woodUsedForConstruction,
                        foodProduced, foodConsumed, waterConsumed, waterUsedForFarming), history);
    }

    public void advance(int ticks) {
        require(ticks >= 0, "ticks must not be negative");
        require(tick <= Long.MAX_VALUE - ticks, "simulation time overflow");
        for (int i = 0; i < ticks; i++) tick();
    }

    public void tick() {
        tick = Math.incrementExact(tick);
        beginConstruction();
        // Rotate priority without random state so the first resident cannot monopolize supplies.
        int start = (int) (tick % agents.size());
        for (int offset = 0; offset < agents.size(); offset++) {
            Agent agent = agents.get((start + offset) % agents.size());
            if (agent.health <= 0) continue;
            updateNeeds(agent);
            if (agent.health <= 0) continue;
            interruptForUrgentNeed(agent);
            if (agent.task == Task.IDLE) chooseTask(agent);
            perform(agent);
        }
    }

    private void updateNeeds(Agent agent) {
        agent.hunger = Math.min(100, agent.hunger + HUNGER_RATE);
        agent.thirst = Math.min(100, agent.thirst + THIRST_RATE);
        if (agent.task != Task.REST) agent.fatigue = Math.min(100, agent.fatigue + FATIGUE_RATE);
        double damage = (agent.hunger >= 95 ? 0.25 : 0) + (agent.thirst >= 95 ? 0.5 : 0);
        if (agent.fatigue >= 99) damage += 0.1;
        agent.health = Math.max(0, agent.health - damage);
        if (damage == 0 && agent.hunger < 60 && agent.thirst < 60) {
            agent.health = Math.min(100, agent.health + 0.05);
        }
        if (agent.health == 0) {
            clearTask(agent);
            agent.lastDecision = "Died after unmet needs; carried resources remain accounted for";
            event("RESIDENT_DIED", agent.id, agent.lastDecision);
        }
    }

    private void interruptForUrgentNeed(Agent agent) {
        if (agent.thirst >= 72 && agent.task != Task.DRINK && agent.task != Task.FETCH_WATER) {
            if (agent.carriedWater > 0 || water > 0) {
                assign(agent, Task.DRINK, settlementId, "Thirst requires drinking before work");
            } else {
                assignNearest(agent, Resource.WATER, "Thirst requires finding water");
            }
        } else if (agent.hunger >= 72 && agent.task != Task.EAT && agent.task != Task.GATHER_FOOD
                && agent.task != Task.PRODUCE_FOOD && agent.task != Task.FETCH_WATER) {
            if (agent.carriedFood > 0 || food > 0) {
                assign(agent, Task.EAT, settlementId, "Hunger requires eating before work");
            } else {
                chooseFoodTask(agent, "Hunger requires obtaining food");
            }
        } else if (agent.fatigue >= 84 && agent.task != Task.REST
                && agent.thirst < 80 && agent.hunger < 80) {
            assign(agent, Task.REST, settlementId, "Fatigue requires recovery before work");
        }
    }

    private void chooseTask(Agent agent) {
        if (agent.thirst >= 58 && (water > 0 || agent.carriedWater > 0)) {
            assign(agent, Task.DRINK, settlementId, "Drink available water to satisfy thirst");
        } else if (agent.hunger >= 58 && (food > 0 || agent.carriedFood > 0)) {
            assign(agent, Task.EAT, settlementId, "Eat available food to satisfy hunger");
        } else if ((long) agent.carriedWood + agent.carriedFood + agent.carriedWater > 0) {
            assign(agent, Task.DEPOSIT, settlementId, "Bring gathered resources to the common store");
        } else if (agent.fatigue >= 65) {
            assign(agent, Task.REST, settlementId, "Rest to recover energy");
        } else {
            if (policy != null || observer != null) {
                chooseObservedWork(agent);
                return;
            }
            int population = (int) agents.stream().filter(other -> other.health > 0).count();
            int desiredWood = nextBuildingType() == null ? 12 : nextBuildingType().woodCost() + 4;
            if (projected(Resource.WOOD) < desiredWood
                    && assignNearest(agent, Resource.WOOD, "Construction and repair reserve needs wood")) return;
            if (projected(Resource.WATER) < Math.max(12, population * 3)
                    && assignNearest(agent, Resource.WATER, "Drinking and farming reserve needs water")) return;
            if (projected(Resource.FOOD) < Math.max(12, population * 3)
                    && chooseFoodTask(agent, "Food reserve is below the settlement target")) return;
            if (project != null) {
                assign(agent, Task.BUILD, project.id, "Contribute labor to the funded " + project.type);
            } else {
                assign(agent, Task.REST, settlementId, "Supplies are sufficient; recover while watching needs");
            }
        }
    }

    private record WorkCandidate(Task task, String targetId, String reason) { }

    /** Pure proposals first: collecting alternatives must never assign a task or spend resources. */
    private void chooseObservedWork(Agent agent) {
        int population = (int) agents.stream().filter(other -> other.health > 0).count();
        int desiredWood = nextBuildingType() == null ? 12 : nextBuildingType().woodCost() + 4;
        int reserve = Math.max(12, population * 3);
        long projectedWood = projected(Resource.WOOD), projectedFood = projected(Resource.FOOD), projectedWater = projected(Resource.WATER);
        var candidates = new EnumMap<Task, WorkCandidate>(Task.class);
        Node woodNode = nearestNode(agent, Resource.WOOD), waterNode = nearestNode(agent, Resource.WATER), foodNode = nearestNode(agent, Resource.FOOD);
        if (woodNode != null) candidates.put(Task.GATHER_WOOD, new WorkCandidate(Task.GATHER_WOOD, woodNode.id, "Construction and repair reserve needs wood"));
        if (waterNode != null) candidates.put(Task.FETCH_WATER, new WorkCandidate(Task.FETCH_WATER, waterNode.id, "Drinking and farming reserve needs water"));
        String foodReason = "Food reserve is below the settlement target";
        if (foodNode != null) candidates.put(Task.GATHER_FOOD, new WorkCandidate(Task.GATHER_FOOD, foodNode.id, foodReason + "; forage finite edible plants"));
        BuildingState farm = buildings.stream().filter(building -> building.type() == BuildingType.FARM).findFirst().orElse(null);
        boolean farmReachable = farm != null && route(agent.position, farm.position()) != null;
        if (farmReachable && water > 0) candidates.put(Task.PRODUCE_FOOD,
                new WorkCandidate(Task.PRODUCE_FOOD, farm.id(), foodReason + "; cultivate using water and labor"));
        if (project != null) candidates.put(Task.BUILD, new WorkCandidate(Task.BUILD, project.id, "Contribute labor to the funded " + project.type));
        candidates.put(Task.REST, new WorkCandidate(Task.REST, settlementId, "Supplies are sufficient; recover while watching needs"));

        WorkCandidate teacher = projectedWood < desiredWood ? candidates.get(Task.GATHER_WOOD) : null;
        if (teacher == null && projectedWater < reserve) teacher = candidates.get(Task.FETCH_WATER);
        if (teacher == null && projectedFood < reserve) {
            if (farmReachable && water > 0) teacher = candidates.get(Task.PRODUCE_FOOD);
            else if (farmReachable && waterNode != null) teacher = new WorkCandidate(Task.FETCH_WATER, waterNode.id, foodReason + "; farming needs water first");
            else teacher = candidates.get(Task.GATHER_FOOD);
        }
        if (teacher == null) teacher = candidates.get(project == null ? Task.REST : Task.BUILD);
        // A food prerequisite can use the same water action with a different rule explanation.
        candidates.put(teacher.task(), teacher);
        int housing = buildings.stream().mapToInt(building -> building.type().capacity()).sum();
        var observation = new DecisionPolicy.Observation(tick, agent.id, List.of(
                ratio(agent.hunger, 100), ratio(agent.thirst, 100), ratio(agent.fatigue, 100), ratio(agent.health, 100),
                ratio(wood, desiredWood), ratio(food, reserve), ratio(water, reserve),
                ratio(projectedWood, desiredWood), ratio(projectedFood, reserve), ratio(projectedWater, reserve),
                ratio(population, 100), project == null ? 0.0 : 1.0,
                project == null ? 0.0 : ratio(project.type.laborCost() - project.labor, project.type.laborCost()),
                ratio(housing, population), farmReachable ? 1.0 : 0.0, farmReachable && water > 0 ? 1.0 : 0.0), candidates.keySet());
        Task selected = teacher.task();
        boolean fallback = false;
        if (policy != null) {
            try {
                Task proposed = policy.choose(observation);
                if (proposed != null && candidates.containsKey(proposed)) selected = proposed;
                else fallback = true;
            } catch (RuntimeException ignored) { fallback = true; }
        }
        if (observer != null) observer.observe(new DecisionPolicy.Decision(observation, teacher.task(), selected, fallback));
        WorkCandidate choice = candidates.get(selected);
        String reason = selected == teacher.task() ? teacher.reason()
                : "Policy selected " + selected + " (rule recommendation: " + teacher.task() + ")";
        assign(agent, choice.task(), choice.targetId(), reason);
    }

    private static double ratio(double amount, double target) {
        return Math.max(0, Math.min(1, amount / Math.max(1, target)));
    }

    private boolean chooseFoodTask(Agent agent, String reason) {
        BuildingState farm = buildings.stream().filter(building -> building.type() == BuildingType.FARM)
                .findFirst().orElse(null);
        if (farm != null && route(agent.position, farm.position()) != null) {
            if (water > 0) {
                assign(agent, Task.PRODUCE_FOOD, farm.id(), reason + "; cultivate using water and labor");
                return true;
            }
            if (assignNearest(agent, Resource.WATER, reason + "; farming needs water first")) return true;
        }
        return assignNearest(agent, Resource.FOOD, reason + "; forage finite edible plants");
    }

    private long projected(Resource resource) {
        long total = switch (resource) { case WOOD -> wood; case FOOD -> food; case WATER -> water; };
        for (Agent agent : agents) {
            if (agent.health <= 0) continue;
            total += switch (resource) {
                case WOOD -> (long) agent.carriedWood + (agent.task == Task.GATHER_WOOD ? 4 : 0);
                case FOOD -> (long) agent.carriedFood + (agent.task == Task.GATHER_FOOD ? 4
                        : agent.task == Task.PRODUCE_FOOD ? FOOD_PER_BATCH : 0);
                case WATER -> (long) agent.carriedWater + (agent.task == Task.FETCH_WATER ? 6 : 0);
            };
        }
        return total;
    }

    private boolean assignNearest(Agent agent, Resource resource, String reason) {
        Node nearest = nearestNode(agent, resource);
        if (nearest == null) return false;
        Task task = switch (resource) {
            case WOOD -> Task.GATHER_WOOD;
            case FOOD -> Task.GATHER_FOOD;
            case WATER -> Task.FETCH_WATER;
        };
        assign(agent, task, nearest.id, reason);
        return true;
    }

    private Node nearestNode(Agent agent, Resource resource) {
        Node nearest = null;
        int distance = Integer.MAX_VALUE;
        for (Node node : nodes) {
            if (node.type != resource || node.amount == 0) continue;
            Route route = route(agent.position, node.position);
            if (route != null && route.distance < distance) {
                distance = route.distance;
                nearest = node;
            }
        }
        return nearest;
    }

    private void assign(Agent agent, Task task, String targetId, String reason) {
        if (agent.task == task && agent.targetId.equals(targetId)) return;
        boolean repeatedRest = agent.task == Task.IDLE && task == Task.REST && agent.lastDecision.equals(reason);
        agent.task = task;
        agent.targetId = targetId;
        agent.progress = 0;
        agent.stalled = 0;
        if (!repeatedRest) agent.decisions++;
        agent.lastDecision = reason;
        if (!repeatedRest) event("DECISION", agent.id, task + ": " + reason);
    }

    private void perform(Agent agent) {
        if (agent.task == Task.IDLE) return;
        if (agent.task == Task.EAT && agent.carriedFood > 0) {
            agent.carriedFood--;
            eat(agent);
            return;
        }
        if (agent.task == Task.DRINK && agent.carriedWater > 0) {
            agent.carriedWater--;
            drink(agent);
            return;
        }
        Position destination = destination(agent);
        if (destination == null) {
            cancel(agent, "Task target is unavailable; choose another task");
            return;
        }
        if (!agent.position.equals(destination)) {
            Route route = route(agent.position, destination);
            if (route == null) {
                agent.stalled++;
                if (agent.stalled >= MAX_STALLED_TICKS) {
                    cancel(agent, "No reachable route after " + MAX_STALLED_TICKS + " attempts");
                }
            } else {
                agent.position = route.next;
                agent.stalled = 0;
            }
            return;
        }
        agent.stalled = 0;
        switch (agent.task) {
            case GATHER_WOOD, GATHER_FOOD, FETCH_WATER -> harvest(agent);
            case PRODUCE_FOOD -> farm(agent);
            case DEPOSIT -> {
                wood = Math.addExact(wood, agent.carriedWood);
                food = Math.addExact(food, agent.carriedFood);
                water = Math.addExact(water, agent.carriedWater);
                agent.carriedWood = agent.carriedFood = agent.carriedWater = 0;
                clearTask(agent);
            }
            case BUILD -> build(agent);
            case EAT -> {
                if (food > 0) { food--; eat(agent); }
                else cancel(agent, "Food was consumed by another resident; replan");
            }
            case DRINK -> {
                if (water > 0) { water--; drink(agent); }
                else cancel(agent, "Water was consumed by another resident; replan");
            }
            case REST -> {
                boolean housed = buildings.stream().mapToInt(building -> building.type().capacity()).sum()
                        >= agents.stream().filter(other -> other.health > 0).count();
                agent.fatigue = Math.max(0, agent.fatigue - (housed ? 12 : 7));
                // Re-evaluate idle demand every tick; rest is not an indefinite assigned role.
                clearTask(agent);
            }
            case IDLE -> { }
        }
    }

    private Position destination(Agent agent) {
        return switch (agent.task) {
            case GATHER_WOOD, GATHER_FOOD, FETCH_WATER -> nodes.stream()
                    .filter(node -> node.id.equals(agent.targetId) && node.amount > 0)
                    .map(node -> node.position).findFirst().orElse(null);
            case PRODUCE_FOOD -> buildings.stream()
                    .filter(building -> building.id().equals(agent.targetId) && building.type() == BuildingType.FARM)
                    .map(BuildingState::position).findFirst().orElse(null);
            case BUILD -> project != null && project.id.equals(agent.targetId) ? project.position : null;
            case EAT, DRINK, REST, DEPOSIT -> center;
            case IDLE -> null;
        };
    }

    private void harvest(Agent agent) {
        Node node = nodes.stream().filter(candidate -> candidate.id.equals(agent.targetId)).findFirst().orElseThrow();
        int labor = switch (node.type) { case WOOD -> 4; case FOOD -> 3; case WATER -> 2; };
        if (++agent.progress < labor) return;
        int amount = Math.min(node.amount, node.type == Resource.WATER ? 6 : 4);
        node.amount -= amount;
        switch (node.type) {
            case WOOD -> { agent.carriedWood += amount; woodHarvested += amount; }
            case FOOD -> { agent.carriedFood += amount; foodHarvested += amount; }
            case WATER -> { agent.carriedWater += amount; waterCollected += amount; }
        }
        clearTask(agent);
    }

    private void farm(Agent agent) {
        if (++agent.progress < FARM_LABOR) return;
        if (water == 0) {
            cancel(agent, "Cultivation cannot finish without one unit of stored water");
            return;
        }
        water--;
        waterUsedForFarming++;
        agent.carriedFood += FOOD_PER_BATCH;
        foodProduced += FOOD_PER_BATCH;
        event("FOOD_PRODUCED", agent.id, "Consumed 1 stored water and 6 work steps to produce 3 food");
        clearTask(agent);
    }

    private void eat(Agent agent) {
        foodConsumed++;
        agent.hunger = Math.max(0, agent.hunger - 45);
        clearTask(agent);
    }

    private void drink(Agent agent) {
        waterConsumed++;
        agent.thirst = Math.max(0, agent.thirst - 55);
        clearTask(agent);
    }

    private BuildingType nextBuildingType() {
        if (project != null && project.type == BuildingType.FARM) return BuildingType.HOUSE;
        if (buildings.stream().noneMatch(building -> building.type() == BuildingType.FARM)) return BuildingType.FARM;
        long residents = agents.stream().filter(agent -> agent.health > 0).count();
        int capacity = buildings.stream().mapToInt(building -> building.type().capacity()).sum();
        if (project != null) capacity += project.type.capacity();
        return capacity < residents ? BuildingType.HOUSE : null;
    }

    private void beginConstruction() {
        if (project != null || agents.stream().noneMatch(agent -> agent.health > 0)) return;
        BuildingType type = nextBuildingType();
        if (type == null || wood < type.woodCost()) return;
        Position site = constructionSite();
        if (site == null) return;
        wood -= type.woodCost();
        project = new Project(new ConstructionState(nextBuildingId(), type,
                site, type.woodCost(), 0));
        event("CONSTRUCTION_STARTED", "", type + ": reserved " + type.woodCost() + " wood");
    }

    private String nextBuildingId() {
        Set<String> usedIds = new HashSet<>();
        usedIds.add(settlementId);
        agents.forEach(agent -> usedIds.add(agent.id));
        nodes.forEach(node -> usedIds.add(node.id));
        buildings.forEach(building -> usedIds.add(building.id()));
        int suffix = buildings.size() + 1;
        while (usedIds.contains("building-" + suffix)) suffix++;
        return "building-" + suffix;
    }

    private Position constructionSite() {
        List<Position> sites = new ArrayList<>();
        for (int z = 1; z < height - 1; z++) {
            for (int x = 1; x < width - 1; x++) {
                Position position = new Position(x, z);
                int distance = Math.abs(x - center.x()) + Math.abs(z - center.z());
                if (distance < 3 || blocked[index(position)] || (x + z) % 2 != 0) continue;
                if (buildings.stream().anyMatch(building -> building.position().equals(position))) continue;
                if (nodes.stream().anyMatch(node -> node.position.equals(position))) continue;
                sites.add(position);
            }
        }
        sites.sort(Comparator.comparingInt((Position site) -> Math.abs(site.x() - center.x())
                        + Math.abs(site.z() - center.z()))
                .thenComparingInt(Position::z).thenComparingInt(Position::x));
        return sites.stream().filter(site -> route(center, site) != null).findFirst().orElse(null);
    }

    private void build(Agent agent) {
        if (project == null) { clearTask(agent); return; }
        project.labor++;
        if (project.labor < project.type.laborCost()) return;
        String id = project.id;
        buildings.add(new BuildingState(id, project.type, project.position, tick));
        woodUsedForConstruction += project.woodReserved;
        event("BUILDING_COMPLETED", agent.id, project.type + ": used " + project.woodReserved
                + " wood and " + project.labor + " work steps");
        project = null;
        for (Agent worker : agents) {
            if (worker.task == Task.BUILD && worker.targetId.equals(id)) clearTask(worker);
        }
    }

    private void cancel(Agent agent, String reason) {
        event("TASK_CANCELLED", agent.id, agent.task + ": " + reason);
        clearTask(agent);
        agent.lastDecision = reason;
    }

    private void clearTask(Agent agent) {
        agent.task = Task.IDLE;
        agent.targetId = "";
        agent.progress = 0;
        agent.stalled = 0;
    }

    private void event(String type, String agentId, String details) {
        history.add(new HistoryEvent(nextEventId, tick, type, agentId, details));
        nextEventId = Math.incrementExact(nextEventId);
    }

    /** Breadth-first search gives a bounded, deterministic shortest cardinal route. */
    private Route route(Position from, Position destination) {
        if (from.equals(destination)) return new Route(from, 0);
        int[] previous = new int[width * height];
        Arrays.fill(previous, -1);
        int source = index(from);
        int target = index(destination);
        if (blocked[source] || blocked[target]) return null;
        int[] queue = new int[width * height];
        int head = 0;
        int tail = 0;
        queue[tail++] = source;
        previous[source] = source;
        while (head < tail && previous[target] == -1) {
            int current = queue[head++];
            int x = current % width;
            int z = current / width;
            int[] neighbors = { x + 1 < width ? current + 1 : -1,
                    z + 1 < height ? current + width : -1,
                    x > 0 ? current - 1 : -1, z > 0 ? current - width : -1 };
            for (int neighbor : neighbors) {
                if (neighbor < 0 || blocked[neighbor] || previous[neighbor] != -1) continue;
                previous[neighbor] = current;
                queue[tail++] = neighbor;
            }
        }
        if (previous[target] == -1) return null;
        int next = target;
        int distance = 1;
        while (previous[next] != source) { next = previous[next]; distance++; }
        return new Route(new Position(next % width, next / width), distance);
    }

    private int index(Position position) { return position.z() * width + position.x(); }

    private record Route(Position next, int distance) { }

    private static void validate(WorldState state) {
        require(state.schemaVersion() == WorldState.SCHEMA_VERSION, "unsupported world schema version");
        require(state.tick() >= 0 && state.nextEventId() > 0, "invalid simulation clock or event sequence");
        require(state.width() > 0 && state.width() <= 256 && state.height() > 0 && state.height() <= 256,
                "grid dimensions must be between 1 and 256");
        require(!state.agents().isEmpty() && state.agents().size() <= 1_000, "invalid resident count");
        Set<Position> blocked = new HashSet<>();
        for (Position position : state.blockedCells()) {
            position(state, position);
            require(blocked.add(position), "duplicate blocked cell");
        }
        Set<String> ids = new HashSet<>();
        SettlementState settlement = state.settlement();
        id(ids, settlement.id());
        passable(state, settlement.position(), blocked);
        inventory(settlement.stock());
        long storedWood = settlement.stock().wood();
        long storedFood = settlement.stock().food();
        long storedWater = settlement.stock().water();
        long nodeWood = 0, nodeFood = 0, nodeWater = 0;
        for (ResourceNode node : state.resourceNodes()) {
            id(ids, node.id());
            passable(state, node.position(), blocked);
            require(node.amount() >= 0, "negative resource node reserve");
            switch (node.type()) {
                case WOOD -> nodeWood += node.amount();
                case FOOD -> nodeFood += node.amount();
                case WATER -> nodeWater += node.amount();
            }
        }
        long buildingWood = 0;
        Set<Position> buildingSites = new HashSet<>();
        for (BuildingState building : settlement.buildings()) {
            id(ids, building.id());
            passable(state, building.position(), blocked);
            require(buildingSites.add(building.position()), "duplicate building site");
            require(building.completedAtTick() >= 0 && building.completedAtTick() <= state.tick(),
                    "invalid construction completion time");
            buildingWood += building.type().woodCost();
        }
        ConstructionState project = settlement.construction();
        if (project != null) {
            id(ids, project.id());
            passable(state, project.position(), blocked);
            require(buildingSites.add(project.position()), "construction site already occupied");
            require(project.woodReserved() == project.type().woodCost(), "construction must reserve its full material cost");
            require(project.laborDone() >= 0 && project.laborDone() < project.type().laborCost(),
                    "invalid construction progress");
            storedWood += project.woodReserved();
        }
        Set<String> agentIds = new HashSet<>();
        for (AgentState agent : state.agents()) {
            id(ids, agent.id());
            agentIds.add(agent.id());
            passable(state, agent.position(), blocked);
            need(agent.hunger()); need(agent.thirst()); need(agent.fatigue()); need(agent.health());
            require(agent.decisions() >= 0, "negative decision count");
            require(agent.stalledTicks() >= 0 && agent.stalledTicks() < MAX_STALLED_TICKS, "invalid stuck counter");
            int maxProgress = switch (agent.task()) {
                case GATHER_WOOD -> 3;
                case GATHER_FOOD -> 2;
                case FETCH_WATER -> 1;
                case PRODUCE_FOOD -> FARM_LABOR - 1;
                default -> 0;
            };
            require(agent.taskProgress() >= 0 && agent.taskProgress() <= maxProgress, "invalid task progress");
            require(agent.health() > 0 || agent.task() == Task.IDLE, "dead resident has an active task");
            validateTarget(agent, state);
            inventory(agent.carrying());
            storedWood += agent.carrying().wood();
            storedFood += agent.carrying().food();
            storedWater += agent.carrying().water();
        }
        ResourceLedger ledger = state.ledger();
        long[] amounts = { ledger.initialWood(), ledger.initialFood(), ledger.initialWater(), ledger.woodHarvested(),
                ledger.foodHarvested(), ledger.waterCollected(), ledger.woodUsedForConstruction(), ledger.foodProduced(),
                ledger.foodConsumed(), ledger.waterConsumed(), ledger.waterUsedForFarming() };
        for (long amount : amounts) require(amount >= 0 && amount <= Long.MAX_VALUE / 8, "invalid resource ledger amount");
        require(ledger.initialWood() == nodeWood + ledger.woodHarvested(), "wood harvesting ledger mismatch");
        require(ledger.initialFood() == nodeFood + ledger.foodHarvested(), "food gathering ledger mismatch");
        require(ledger.initialWater() == nodeWater + ledger.waterCollected(), "water collection ledger mismatch");
        require(ledger.initialWood() == nodeWood + storedWood + ledger.woodUsedForConstruction(), "wood conservation failed");
        require(ledger.initialFood() + ledger.foodProduced() == nodeFood + storedFood + ledger.foodConsumed(),
                "food conservation failed");
        require(ledger.initialWater() == nodeWater + storedWater + ledger.waterConsumed() + ledger.waterUsedForFarming(),
                "water conservation failed");
        require(nodeWood + storedWood <= Integer.MAX_VALUE && nodeFood + storedFood <= Integer.MAX_VALUE
                && nodeWater + storedWater <= Integer.MAX_VALUE, "physical resource pool exceeds supported capacity");
        require(ledger.woodUsedForConstruction() == buildingWood, "building costs do not match ledger");
        require(ledger.foodProduced() == ledger.waterUsedForFarming() * FOOD_PER_BATCH, "food production inputs do not balance");
        require(ledger.foodProduced() == 0 || settlement.buildings().stream().anyMatch(building -> building.type() == BuildingType.FARM),
                "food production requires a completed farm");
        long previousId = 0, previousTick = 0;
        for (HistoryEvent event : state.history()) {
            require(event.id() == previousId + 1, "history event IDs must be consecutive");
            require(event.tick() >= previousTick && event.tick() <= state.tick(), "history time is inconsistent");
            require(event.agentId().isEmpty() || agentIds.contains(event.agentId()), "history refers to missing resident");
            previousId = event.id();
            previousTick = event.tick();
        }
        require(state.nextEventId() == previousId + 1, "event sequence does not follow history");
    }

    private static void validateTarget(AgentState agent, WorldState state) {
        boolean valid = switch (agent.task()) {
            case IDLE -> agent.targetId().isEmpty() && agent.stalledTicks() == 0;
            case EAT, DRINK, REST, DEPOSIT -> agent.targetId().equals(state.settlement().id());
            case BUILD -> state.settlement().construction() != null
                    && agent.targetId().equals(state.settlement().construction().id());
            case PRODUCE_FOOD -> state.settlement().buildings().stream().anyMatch(building ->
                    building.type() == BuildingType.FARM && building.id().equals(agent.targetId()));
            case GATHER_WOOD, GATHER_FOOD, FETCH_WATER -> state.resourceNodes().stream().anyMatch(node ->
                    node.id().equals(agent.targetId()) && node.type() == switch (agent.task()) {
                        case GATHER_WOOD -> Resource.WOOD;
                        case GATHER_FOOD -> Resource.FOOD;
                        default -> Resource.WATER;
                    });
        };
        require(valid, "task refers to an invalid target: " + agent.id());
    }

    private static void inventory(Inventory inventory) {
        require(inventory.wood() >= 0 && inventory.food() >= 0 && inventory.water() >= 0, "negative inventory");
    }

    private static void id(Set<String> ids, String id) {
        require(!id.isBlank() && ids.add(id), "blank or duplicate entity ID: " + id);
    }

    private static void position(WorldState state, Position position) {
        require(position.x() >= 0 && position.x() < state.width() && position.z() >= 0 && position.z() < state.height(),
                "position outside world bounds");
    }

    private static void passable(WorldState state, Position position, Set<Position> blocked) {
        position(state, position);
        require(!blocked.contains(position), "entity occupies a blocked cell");
    }

    private static void need(double value) {
        require(Double.isFinite(value) && value >= 0 && value <= 100, "need/health value outside 0..100");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    private static final class Agent {
        final String id;
        final String name;
        Position position;
        double hunger, thirst, fatigue, health;
        Task task;
        String targetId;
        int progress, stalled;
        int carriedWood, carriedFood, carriedWater;
        long decisions;
        String lastDecision;

        Agent(AgentState state) {
            id = state.id(); name = state.name(); position = state.position();
            hunger = state.hunger(); thirst = state.thirst(); fatigue = state.fatigue(); health = state.health();
            task = state.task(); targetId = state.targetId(); progress = state.taskProgress(); stalled = state.stalledTicks();
            carriedWood = state.carrying().wood(); carriedFood = state.carrying().food(); carriedWater = state.carrying().water();
            decisions = state.decisions(); lastDecision = state.lastDecision();
        }

        AgentState snapshot() {
            return new AgentState(id, name, position, hunger, thirst, fatigue, health, task, targetId, progress,
                    stalled, new Inventory(carriedWood, carriedFood, carriedWater), decisions, lastDecision);
        }
    }

    private static final class Node {
        final String id;
        final Resource type;
        final Position position;
        int amount;

        Node(ResourceNode state) { id = state.id(); type = state.type(); position = state.position(); amount = state.amount(); }
        ResourceNode snapshot() { return new ResourceNode(id, type, position, amount); }
    }

    private static final class Project {
        final String id;
        final BuildingType type;
        final Position position;
        final int woodReserved;
        int labor;

        Project(ConstructionState state) {
            id = state.id(); type = state.type(); position = state.position(); woodReserved = state.woodReserved(); labor = state.laborDone();
        }
        ConstructionState snapshot() { return new ConstructionState(id, type, position, woodReserved, labor); }
    }
}
