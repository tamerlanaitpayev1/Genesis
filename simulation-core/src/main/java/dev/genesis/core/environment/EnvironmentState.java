package dev.genesis.core.environment;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable aggregate environment laboratory. Quantities and time are game units, not
 * calibrated hydrology or medical measurements. No diagnosis, epidemic or personality is modelled.
 */
public record EnvironmentState(
        int schemaVersion, long seed, long tick, long randomState, long nextEventId,
        Condition condition, List<Region> regions, List<Resident> residents,
        Ledger ledger, Metrics metrics, List<Event> events) {

    public static final int SCHEMA_VERSION = 1;
    public static final int REGION_COUNT = 4;
    public static final int POPULATION = 10;
    public static final int WATER_CAPACITY = 160;
    public static final int FOOD_CAPACITY = 120;
    public static final int INVENTORY_CAPACITY = 6;
    public static final int HISTORY_CAPACITY = 128;
    public static final long MAX_TICKS = 100_000_000L;
    private static final long COUNTER_LIMIT = 100_000_000_000L;

    public EnvironmentState {
        if (schemaVersion != SCHEMA_VERSION || tick < 0 || tick > MAX_TICKS
                || nextEventId < 1 || nextEventId > COUNTER_LIMIT || nextEventId > tick * 100 + 1)
            throw new IllegalArgumentException("Invalid environment state header");
        Objects.requireNonNull(condition, "condition");
        regions = List.copyOf(regions);
        residents = List.copyOf(residents);
        events = List.copyOf(events);
        Objects.requireNonNull(ledger, "ledger");
        Objects.requireNonNull(metrics, "metrics");
        if (regions.size() != REGION_COUNT || residents.size() != POPULATION
                || events.size() > HISTORY_CAPACITY)
            throw new IllegalArgumentException("Invalid bounded world size");
        long storedFood = 0, storedWater = 0, dead = 0;
        for (int i = 0; i < regions.size(); i++) {
            Region region = regions.get(i);
            if (region.id() != i) throw new IllegalArgumentException("Regions must be ordered");
            storedFood += region.food();
            storedWater += region.water();
        }
        for (int i = 0; i < residents.size(); i++) {
            Resident resident = residents.get(i);
            if (resident.id() != i) throw new IllegalArgumentException("Residents must be ordered");
            storedFood += resident.inventory().food();
            storedWater += resident.inventory().water();
            if (!resident.alive()) dead++;
            for (KnownRegion known : resident.knowledge()) {
                if (known.observedAt() > tick)
                    throw new IllegalArgumentException("Future region knowledge");
            }
        }
        if (ledger.initialFood() + ledger.generatedFood()
                != storedFood + ledger.consumedFood() + ledger.lostFood()
                || ledger.initialWater() + ledger.generatedWater()
                != storedWater + ledger.consumedWater() + ledger.lostWater())
            throw new IllegalArgumentException("Environment resource conservation violated");
        if (metrics.rainfall() != ledger.generatedWater()
                || metrics.foodGrowth() != ledger.generatedFood()
                || metrics.foodGrowth() != metrics.growthWater()
                || metrics.foodSpoilage() != ledger.lostFood()
                || metrics.evaporation() + metrics.growthWater() + metrics.overflowWater()
                != ledger.lostWater()
                || metrics.deaths() != dead
                || metrics.rainfall() > tick * REGION_COUNT * 3
                || metrics.foodGrowth() > (tick / 4) * REGION_COUNT
                || metrics.evaporation() > (tick / 8) * REGION_COUNT
                || metrics.foodSpoilage() > (tick / 40) * REGION_COUNT
                || ledger.consumedFood() + ledger.consumedWater() > tick * POPULATION
                || metrics.hungerStressSteps() > tick * POPULATION
                || metrics.thirstStressSteps() > tick * POPULATION
                || metrics.migrations() > tick * POPULATION)
            throw new IllegalArgumentException("Environment counters disagree");
        long previousId = nextEventId - events.size() - 1;
        long previousTick = 0;
        if (previousId < 0 || (events.isEmpty() && nextEventId != 1))
            throw new IllegalArgumentException("Invalid event sequence");
        for (Event event : events) {
            if (event.id() != previousId + 1 || event.tick() < previousTick || event.tick() > tick)
                throw new IllegalArgumentException("Invalid event history");
            previousId = event.id();
            previousTick = event.tick();
        }
        if (!events.isEmpty() && previousId != nextEventId - 1)
            throw new IllegalArgumentException("History does not end at event cursor");
    }

    public enum Condition { NORMAL, DRY }
    public enum Action { REST, GATHER_WATER, GATHER_FOOD, DRINK, EAT, MOVE, DEAD }
    public enum EventKind {
        RAIN, EVAPORATION, OVERFLOW, GROWTH, SPOILAGE,
        GATHER_WATER, GATHER_FOOD, DRINK, EAT, MOVE,
        HUNGER_STRESS, THIRST_STRESS, RECOVERY, DEATH
    }

    public record Region(int id, int water, int food) {
        public Region {
            regionId(id);
            bounded(water, WATER_CAPACITY, "regional water");
            bounded(food, FOOD_CAPACITY, "regional food");
        }
        public int x() { return id % 2; }
        public int z() { return id / 2; }
    }

    public record KnownRegion(int regionId, int water, int food, int livingResidents, long observedAt) {
        public KnownRegion {
            EnvironmentState.regionId(regionId);
            bounded(water, WATER_CAPACITY, "observed water");
            bounded(food, FOOD_CAPACITY, "observed food");
            bounded(livingResidents, POPULATION, "observed population");
            if (observedAt < 0 || observedAt > MAX_TICKS)
                throw new IllegalArgumentException("Invalid observation time");
        }
    }

    public record Inventory(int food, int water) {
        public static final Inventory EMPTY = new Inventory(0, 0);
        public Inventory {
            bounded(food, INVENTORY_CAPACITY, "carried food");
            bounded(water, INVENTORY_CAPACITY, "carried water");
        }
    }

    public record Resident(
            int id, int regionId, double hunger, double thirst, double health,
            Inventory inventory, List<KnownRegion> knowledge, Action lastAction) {
        public Resident {
            bounded(id, POPULATION - 1, "resident ID");
            EnvironmentState.regionId(regionId);
            unit(hunger);
            unit(thirst);
            unit(health);
            Objects.requireNonNull(inventory, "inventory");
            knowledge = List.copyOf(knowledge);
            Objects.requireNonNull(lastAction, "lastAction");
            if (knowledge.size() > REGION_COUNT || (health == 0) != (lastAction == Action.DEAD))
                throw new IllegalArgumentException("Invalid resident state");
            Set<Integer> seen = new HashSet<>();
            int previous = -1;
            for (KnownRegion known : knowledge) {
                if (!seen.add(known.regionId()) || known.regionId() <= previous)
                    throw new IllegalArgumentException("Knowledge must have ordered unique regions");
                previous = known.regionId();
            }
        }
        public boolean alive() { return health > 0; }
    }

    public record Ledger(
            long initialFood, long initialWater, long generatedFood, long generatedWater,
            long consumedFood, long consumedWater, long lostFood, long lostWater) {
        public Ledger {
            counters(initialFood, initialWater, generatedFood, generatedWater,
                    consumedFood, consumedWater, lostFood, lostWater);
        }
    }

    public record Metrics(
            long rainfall, long evaporation, long growthWater, long overflowWater,
            long foodGrowth, long foodSpoilage, long migrations,
            long hungerStressSteps, long thirstStressSteps, long deaths) {
        public Metrics {
            counters(rainfall, evaporation, growthWater, overflowWater, foodGrowth,
                    foodSpoilage, migrations, hungerStressSteps, thirstStressSteps, deaths);
        }
    }

    public record Event(long id, long tick, EventKind kind, int regionId, int residentId, int amount) {
        public Event {
            if (id < 1 || id >= COUNTER_LIMIT || tick < 1 || tick > MAX_TICKS)
                throw new IllegalArgumentException("Invalid event identity");
            Objects.requireNonNull(kind, "kind");
            EnvironmentState.regionId(regionId);
            if (residentId < -1 || residentId >= POPULATION || amount < 1 || amount > 1_000)
                throw new IllegalArgumentException("Invalid event participant or amount");
            boolean environmental = switch (kind) {
                case RAIN, EVAPORATION, OVERFLOW, GROWTH, SPOILAGE -> true;
                default -> false;
            };
            if (environmental != (residentId == -1))
                throw new IllegalArgumentException("Invalid event source");
        }
    }

    public static boolean neighbors(int first, int second) {
        regionId(first);
        regionId(second);
        return Math.abs(first % 2 - second % 2) + Math.abs(first / 2 - second / 2) == 1;
    }

    private static void regionId(int value) { bounded(value, REGION_COUNT - 1, "region ID"); }
    private static void bounded(int value, int maximum, String label) {
        if (value < 0 || value > maximum) throw new IllegalArgumentException("Invalid " + label);
    }
    private static void unit(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 1)
            throw new IllegalArgumentException("Invalid normalized need or health");
    }
    private static void counters(long... values) {
        for (long value : values) {
            if (value < 0 || value > COUNTER_LIMIT)
                throw new IllegalArgumentException("Invalid environment counter");
        }
    }
}
