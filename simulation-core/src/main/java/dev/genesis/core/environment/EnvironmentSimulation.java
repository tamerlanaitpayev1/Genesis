package dev.genesis.core.environment;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static dev.genesis.core.environment.EnvironmentState.*;

/**
 * Four aggregate regions with a conserved water/food budget and local resident decisions.
 * All rates are explicit experimental game rules, not real-world climate/health parameters.
 * The weather condition changes rainfall alone. There are no scripted disaster or migration events.
 */
public final class EnvironmentSimulation {
    private final long seed;
    private final Condition condition;
    private long tick, randomState, nextEventId;
    private final int[] water = new int[REGION_COUNT], food = new int[REGION_COUNT];
    private final Person[] people = new Person[POPULATION];
    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private final long initialFood, initialWater;
    private long generatedFood, generatedWater, consumedFood, consumedWater, lostFood, lostWater;
    private long rainfall, evaporation, growthWater, overflowWater, foodGrowth, foodSpoilage;
    private long migrations, hungerStressSteps, thirstStressSteps, deaths;

    private EnvironmentSimulation(EnvironmentState state) {
        seed = state.seed();
        condition = state.condition();
        tick = state.tick();
        randomState = state.randomState();
        nextEventId = state.nextEventId();
        for (Region region : state.regions()) {
            water[region.id()] = region.water();
            food[region.id()] = region.food();
        }
        for (Resident resident : state.residents()) people[resident.id()] = new Person(resident);
        events.addAll(state.events());
        Ledger ledger = state.ledger();
        initialFood = ledger.initialFood(); initialWater = ledger.initialWater();
        generatedFood = ledger.generatedFood(); generatedWater = ledger.generatedWater();
        consumedFood = ledger.consumedFood(); consumedWater = ledger.consumedWater();
        lostFood = ledger.lostFood(); lostWater = ledger.lostWater();
        Metrics metrics = state.metrics();
        rainfall = metrics.rainfall(); evaporation = metrics.evaporation();
        growthWater = metrics.growthWater(); overflowWater = metrics.overflowWater();
        foodGrowth = metrics.foodGrowth(); foodSpoilage = metrics.foodSpoilage();
        migrations = metrics.migrations(); hungerStressSteps = metrics.hungerStressSteps();
        thirstStressSteps = metrics.thirstStressSteps(); deaths = metrics.deaths();
    }

    public static EnvironmentSimulation create(long seed, Condition condition) {
        Objects.requireNonNull(condition, "condition");
        List<Region> regions = new ArrayList<>();
        long initialFood = 0, initialWater = 0;
        for (int id = 0; id < REGION_COUNT; id++) {
            Region region = new Region(id, 60 + id * 20, 40 + id * 10);
            regions.add(region);
            initialWater += region.water();
            initialFood += region.food();
        }
        List<Resident> residents = new ArrayList<>();
        for (int id = 0; id < POPULATION; id++)
            residents.add(new Resident(id, id % REGION_COUNT, .2, .2, 1,
                    Inventory.EMPTY, List.of(), Action.REST));
        return restore(new EnvironmentState(SCHEMA_VERSION, seed, 0, seed, 1, condition,
                regions, residents, new Ledger(initialFood, initialWater, 0, 0, 0, 0, 0, 0),
                new Metrics(0, 0, 0, 0, 0, 0, 0, 0, 0, 0), List.of()));
    }

    public static EnvironmentSimulation restore(EnvironmentState state) {
        return new EnvironmentSimulation(Objects.requireNonNull(state, "state"));
    }

    public EnvironmentState state() {
        List<Region> regions = new ArrayList<>();
        List<Resident> residents = new ArrayList<>();
        for (int id = 0; id < REGION_COUNT; id++) regions.add(new Region(id, water[id], food[id]));
        for (Person person : people) residents.add(person.snapshot());
        return new EnvironmentState(SCHEMA_VERSION, seed, tick, randomState, nextEventId,
                condition, regions, residents,
                new Ledger(initialFood, initialWater, generatedFood, generatedWater,
                        consumedFood, consumedWater, lostFood, lostWater),
                new Metrics(rainfall, evaporation, growthWater, overflowWater,
                        foodGrowth, foodSpoilage, migrations, hungerStressSteps, thirstStressSteps, deaths),
                List.copyOf(events));
    }

    public void advance(int steps) {
        if (steps < 0 || steps > MAX_TICKS - tick)
            throw new IllegalArgumentException("Requested duration exceeds environment limit");
        for (int i = 0; i < steps; i++) step();
    }

    public void step() {
        if (tick >= MAX_TICKS) throw new IllegalStateException("Environment duration limit reached");
        tick++;
        updateRegions();
        // Rotate access order so resident zero is not always first at a scarce shared source.
        for (int offset = 0; offset < POPULATION; offset++) {
            Person person = people[(int) ((tick + offset) % POPULATION)];
            if (person.health == 0) continue;
            person.hunger = Math.min(1, person.hunger + .025);
            person.thirst = Math.min(1, person.thirst + .03);
            observe(person);
            act(person);
            updateHealth(person);
        }
    }

    private void updateRegions() {
        for (int id = 0; id < REGION_COUNT; id++) {
            int weather = nextInt(4); // Identical four draws per step in both interventions.
            int rain = condition == Condition.NORMAL ? weather : (id == 3 ? weather / 2 : 0);
            if (rain > 0) {
                water[id] += rain;
                generatedWater += rain;
                rainfall += rain;
                emit(EventKind.RAIN, id, -1, rain);
            }
            if (water[id] > WATER_CAPACITY) {
                int overflow = water[id] - WATER_CAPACITY;
                water[id] = WATER_CAPACITY;
                lostWater += overflow;
                overflowWater += overflow;
                emit(EventKind.OVERFLOW, id, -1, overflow);
            }
            if (tick % 8 == 0 && water[id] > 0) {
                water[id]--;
                lostWater++;
                evaporation++;
                emit(EventKind.EVAPORATION, id, -1, 1);
            }
            // Plant water is charged as a loss from accessible water, not silently created food.
            if (tick % 4 == 0 && water[id] >= 10 && food[id] < FOOD_CAPACITY) {
                water[id]--;
                food[id]++;
                generatedFood++;
                foodGrowth++;
                lostWater++;
                growthWater++;
                emit(EventKind.GROWTH, id, -1, 1);
            }
            if (tick % 40 == 0 && food[id] > 0) {
                food[id]--;
                lostFood++;
                foodSpoilage++;
                emit(EventKind.SPOILAGE, id, -1, 1);
            }
        }
    }

    private void observe(Person person) {
        // This coarse laboratory exposes a survey of one's region and adjacent regions only.
        // Distant observations persist with their timestamp, but cannot be chosen as a move.
        for (int id = 0; id < REGION_COUNT; id++) {
            if (id == person.regionId || neighbors(id, person.regionId))
                person.knowledge[id] = new KnownRegion(id, water[id], food[id], population(id), tick);
        }
    }

    private void act(Person person) {
        if (person.thirst >= .35 && person.carriedWater > 0
                && (person.thirst >= person.hunger || person.carriedFood == 0)) {
            person.carriedWater--;
            person.thirst = Math.max(0, person.thirst - .32);
            consumedWater++;
            person.lastAction = Action.DRINK;
            emit(EventKind.DRINK, person.regionId, person.id, 1);
            return;
        }
        if (person.hunger >= .35 && person.carriedFood > 0) {
            person.carriedFood--;
            person.hunger = Math.max(0, person.hunger - .30);
            consumedFood++;
            person.lastAction = Action.EAT;
            emit(EventKind.EAT, person.regionId, person.id, 1);
            return;
        }
        boolean wantsWater = person.thirst >= person.hunger;
        if (person.carriedWater >= 3) wantsWater = false;
        if (person.carriedFood >= 3) wantsWater = true;
        boolean stocked = person.carriedWater >= 3 && person.carriedFood >= 3;
        if (stocked) { person.lastAction = Action.REST; return; }

        int stock = wantsWater ? water[person.regionId] : food[person.regionId];
        int destination = chooseNeighbor(person, wantsWater);
        int carried = wantsWater ? person.carriedWater : person.carriedFood;
        if (destination >= 0 && carried < 2 && stock < Math.max(3, population(person.regionId) * 2)) {
            person.regionId = destination;
            person.lastAction = Action.MOVE;
            migrations++;
            emit(EventKind.MOVE, destination, person.id, 1);
            return;
        }
        if (stock > 0) {
            int amount = Math.min(2, Math.min(stock, INVENTORY_CAPACITY - carried));
            if (wantsWater) {
                water[person.regionId] -= amount;
                person.carriedWater += amount;
                person.lastAction = Action.GATHER_WATER;
                emit(EventKind.GATHER_WATER, person.regionId, person.id, amount);
            } else {
                food[person.regionId] -= amount;
                person.carriedFood += amount;
                person.lastAction = Action.GATHER_FOOD;
                emit(EventKind.GATHER_FOOD, person.regionId, person.id, amount);
            }
        } else {
            person.lastAction = Action.REST;
        }
    }

    private int chooseNeighbor(Person person, boolean wantsWater) {
        KnownRegion local = person.knowledge[person.regionId];
        double localSupply = (wantsWater ? local.water() : local.food())
                / (double) Math.max(1, local.livingResidents());
        double best = localSupply + 2;
        int destination = -1;
        // Stable region ID breaks ties; there is no hidden preference for the rainy region.
        for (KnownRegion known : person.knowledge) {
            if (known == null || !neighbors(known.regionId(), person.regionId)
                    || known.observedAt() != tick) continue;
            double supply = (wantsWater ? known.water() : known.food())
                    / (double) (known.livingResidents() + 1);
            if (supply > best) { best = supply; destination = known.regionId(); }
        }
        return destination;
    }

    private void updateHealth(Person person) {
        double damage = 0;
        if (person.hunger >= .9) {
            damage += .005;
            hungerStressSteps++;
            emit(EventKind.HUNGER_STRESS, person.regionId, person.id, 1);
        }
        if (person.thirst >= .9) {
            damage += .008;
            thirstStressSteps++;
            emit(EventKind.THIRST_STRESS, person.regionId, person.id, 1);
        }
        if (damage > 0) person.health = Math.max(0, person.health - damage);
        else if (person.hunger < .5 && person.thirst < .5 && person.health < 1) {
            person.health = Math.min(1, person.health + .002);
            emit(EventKind.RECOVERY, person.regionId, person.id, 1);
        }
        if (person.health == 0) {
            person.lastAction = Action.DEAD;
            deaths++;
            emit(EventKind.DEATH, person.regionId, person.id, 1);
        }
    }

    private int population(int region) {
        int result = 0;
        for (Person person : people) if (person.regionId == region && person.health > 0) result++;
        return result;
    }

    private void emit(EventKind kind, int region, int resident, int amount) {
        if (events.size() == HISTORY_CAPACITY) events.removeFirst();
        events.addLast(new Event(nextEventId++, tick, kind, region, resident, amount));
    }

    private int nextInt(int bound) {
        long value = (randomState += 0x9e3779b97f4a7c15L);
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return (int) Long.remainderUnsigned(value ^ (value >>> 31), bound);
    }

    private static final class Person {
        final int id;
        int regionId, carriedFood, carriedWater;
        double hunger, thirst, health;
        Action lastAction;
        final KnownRegion[] knowledge = new KnownRegion[REGION_COUNT];
        Person(Resident resident) {
            id = resident.id(); regionId = resident.regionId();
            hunger = resident.hunger(); thirst = resident.thirst(); health = resident.health();
            carriedFood = resident.inventory().food(); carriedWater = resident.inventory().water();
            lastAction = resident.lastAction();
            for (KnownRegion known : resident.knowledge()) knowledge[known.regionId()] = known;
        }
        Resident snapshot() {
            List<KnownRegion> known = new ArrayList<>();
            for (KnownRegion region : knowledge) if (region != null) known.add(region);
            return new Resident(id, regionId, hunger, thirst, health,
                    new Inventory(carriedFood, carriedWater), known, lastAction);
        }
    }
}
