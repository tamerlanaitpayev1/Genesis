package dev.genesis.ai;

import dev.genesis.core.agent.*;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Function;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Separate bounded walking approximation with one-block steps; not native Minecraft collision or jump physics. */
final class SyntheticStepWorld {
    static final String WORLD_REVISION = "corrected-grass-vertical-v1";
    static final String OWNER = "synthetic-r", BERRY = "minecraft:sweet_berries", COAL = "minecraft:coal", PICK = "minecraft:wooden_pickaxe", SEED = "minecraft:wheat_seeds";
    static final String GRASS_LOOT_CONTRACT = "synthetic-short-grass-empty-tool-seeds-1-in-8-cell-keyed-java-random-v1";
    static final List<String> FAMILIES = List.of("nine_cell_branch", "dead_ends", "sparse_resources");
    private final Map<Position, String> special = new HashMap<>();
    private final Set<Position> floorPlan = new HashSet<>();
    private final Map<String, Integer> cargo = new HashMap<>(), tools = new HashMap<>(), store = new HashMap<>(), produced = new HashMap<>(), consumed = new HashMap<>(), credited = new HashMap<>();
    private final Set<Position> endpoints = new HashSet<>();
    final long seed; final int family; final Position origin, barrel, bush;
    private final int rotation;
    private long tick, sequence, regrowAt = -1;
    private Position position;
    private Needs needs;
    private String result = "NONE", detail = "Declared synthetic initial state";
    private AgentExperience.State experience = AgentExperience.empty(OWNER);
    private AgentSpatialMemory.State spatial = AgentSpatialMemory.empty(OWNER);
    private final Map<String, Integer> actions = new TreeMap<>();
    private int harvested, delivered, eaten, drinks, completedMoves, repeatMoves, cancelled;
    private int grassBlocksRemoved, grassEmptyDrops;
    private double returnSum;
    private Diagnostic lastDiagnostic;

    /** All maps come from immutable snapshots. These evaluator-only facts never enter observe(). */
    private record Diagnostic(AgentExperience.Episode episode, String workReason, String deathReason,
                              Map<String, Object> before, Map<String, Object> after,
                              Map<String, Map<String, Integer>> resourceDeltas) { }

    SyntheticStepWorld(long seed, int family) {
        if (family < 0 || family >= FAMILIES.size()) throw new IllegalArgumentException("Unknown synthetic map family");
        this.seed = seed; this.family = family; Random random = new Random(seed * 31 + family);
        rotation = random.nextInt(4); origin = new Position(random.nextInt(201) - 100, 64, random.nextInt(201) - 100);
        position = origin; endpoints.add(position);
        needs = new Needs(35 + random.nextInt(41), 20 + random.nextInt(41), 5 + random.nextInt(36), 100);
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) open(x, z);
        if (family == 0) {
            for (int x = 0; x <= 2; x++) for (int z = 0; z <= 2; z++) open(x, z);
            for (int x = 3; x <= 6; x++) open(x, 1);
            bush = point(6, 0, 1); special.put(point(5, 0, 2), "minecraft:coal_ore");
        } else if (family == 1) {
            for (int x = 0; x <= 5; x++) open(x, 0);
            for (int z = -4; z <= 4; z++) open(2, z);
            bush = point(2, 0, 4); special.put(point(5, 0, 1), "minecraft:coal_ore");
        } else {
            for (int x = -5; x <= 5; x++) for (int z = -5; z <= 5; z++) open(x, z);
            for (int i = 0; i < 8; i++) {
                int x = random.nextInt(9) - 4, z = random.nextInt(9) - 4;
                if (Math.abs(x) + Math.abs(z) > 3) floorPlan.remove(point(x, 0, z));
            }
            bush = point(4, 0, 4); open(4, 3); open(3, 4); open(4, 4);
            special.put(point(-4, 0, -3), "minecraft:coal_ore");
        }
        barrel = point(0, 0, -1); special.put(barrel, "minecraft:barrel"); special.put(bush, "minecraft:sweet_berry_bush");
        special.put(point(-1, -1, 0), "minecraft:water");
        cargo.put(PICK, 1); assertBalance();
        for (var entry : special.entrySet())
            if (!hasVisibleApproach(entry.getKey())) throw new IllegalArgumentException("Synthetic resource lacks a declared sensor-visible approach: " + entry.getValue());
    }

    private void open(int x, int z) { floorPlan.add(point(x, 0, z)); }
    private Position point(int x, int dy, int z) {
        for (int i = 0; i < rotation; i++) { int next = -z; z = x; x = next; }
        return new Position(origin.x() + x, origin.y() + dy, origin.z() + z);
    }
    private String block(Position p) {
        String specific = special.get(p); if (specific != null) return specific;
        if (p.y() == 63) return "minecraft:dirt";
        if (p.y() >= 64 && p.y() <= 66 && !floorPlan.contains(new Position(p.x(), 64, p.z()))) return "minecraft:bedrock";
        if (p.y() == 64 && floorPlan.contains(p) && Math.floorMod(p.x() * 17 + p.z(), 7) == 0) return "minecraft:short_grass";
        return "minecraft:air";
    }
    private SeenBlock cell(Position p) {
        String id = block(p); Map<String, String> properties = id.equals("minecraft:sweet_berry_bush")
                ? Map.of("age", regrowAt < 0 ? "3" : "1") : Map.of();
        return new SeenBlock(p, id, properties);
    }
    Observation observe(boolean oldSensor) {
        List<SeenBlock> blocks = new ArrayList<>();
        for (Position p : oldSensor ? oldTargets(position) : AgentSensorV3.targets(position))
            if (visible(position, p)) blocks.add(cell(p));
        return new Observation("synthetic-" + seed + "-" + sequence, OWNER, tick, sequence + 1, position, needs,
                cargo, blocks, "IDLE", new Feedback("AGENT", sequence, result, detail), experience,
                AgentEquipment.observed(tools), List.of(), List.of(), spatial);
    }
    private static List<Position> oldTargets(Position origin) {
        var targets = new ArrayList<Position>();
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) for (int y = -1; y <= 1; y++) targets.add(plus(origin, x, y, z));
        for (int r = 2; r <= 4; r++) for (int y = -1; y <= 1; y++) {
            targets.add(plus(origin, r, y, 0)); targets.add(plus(origin, -r, y, 0));
            targets.add(plus(origin, 0, y, r)); targets.add(plus(origin, 0, y, -r));
        }
        targets.add(plus(origin, 0, 2, 0)); return List.copyOf(targets);
    }
    private boolean hasVisibleApproach(Position target) {
        for (Position p : floorPlan) if (standable(p) && AgentSensorV3.targets(p).contains(target) && visible(p, target)) return true;
        return false;
    }

    /** Full unit cubes only; native fractional body offsets/shapes/chunk bounds are not simulated. */
    boolean visible(Position from, Position target) {
        double dx = (double) target.x() - from.x(), dy = target.y() + .5 - from.y(), dz = (double) target.z() - from.z();
        if (dx * dx + dy * dy + dz * dz > 36) return false;
        for (double height : new double[]{.5, .15, .85}) {
            double[] a = {from.x() + .5, from.y() + 1.62, from.z() + .5}, b = {target.x() + .5, target.y() + height, target.z() + .5};
            boolean blocked = false;
            for (int x = (int) Math.floor(Math.min(a[0], b[0])); x <= Math.floor(Math.max(a[0], b[0])) && !blocked; x++)
                for (int y = (int) Math.floor(Math.min(a[1], b[1])); y <= Math.floor(Math.max(a[1], b[1])) && !blocked; y++)
                    for (int z = (int) Math.floor(Math.min(a[2], b[2])); z <= Math.floor(Math.max(a[2], b[2])); z++) {
                        Position p = new Position(x, y, z);
                        if (!p.equals(target) && fullCube(block(p)) && intersects(a, b, p)) { blocked = true; break; }
                    }
            if (!blocked) return true;
        }
        return false;
    }
    private static boolean intersects(double[] a, double[] b, Position cell) {
        double lo = 0, hi = 1; int[] c = {cell.x(), cell.y(), cell.z()};
        for (int axis = 0; axis < 3; axis++) {
            double delta = b[axis] - a[axis];
            if (Math.abs(delta) < 1e-12) { if (a[axis] <= c[axis] || a[axis] >= c[axis] + 1) return false; continue; }
            double enter = (c[axis] - a[axis]) / delta, exit = (c[axis] + 1 - a[axis]) / delta;
            lo = Math.max(lo, Math.min(enter, exit)); hi = Math.min(hi, Math.max(enter, exit));
            if (hi - lo <= 1e-10) return false;
        }
        return hi > 1e-9 && lo < 1 - 1e-9;
    }
    private static boolean fullCube(String id) { return Set.of("minecraft:dirt", "minecraft:bedrock", "minecraft:coal_ore", "minecraft:barrel").contains(id); }
    private boolean standable(Position p) {
        return standableAt(p, floorPlan, this::block);
    }
    private int route(Position goal) {
        return routeDistance(position, goal, floorPlan, this::block);
    }

    /** Pure executor geometry over finite original columns; neither columns nor sampled cells are policy inputs. */
    static int routeDistance(Position from, Position goal, Set<Position> columns, Function<Position, String> blockAt) {
        Objects.requireNonNull(from); Objects.requireNonNull(goal); Objects.requireNonNull(columns); Objects.requireNonNull(blockAt);
        if (columns.size() > 225 || columns.stream().anyMatch(p -> p.y() != 64))
            throw new IllegalArgumentException("Step navigation requires at most 225 original y64 columns");
        if (!standableAt(from, columns, blockAt) || !standableAt(goal, columns, blockAt)) return -1;
        var seen = new HashMap<Position, Integer>(); var queue = new ArrayDeque<Position>(); seen.put(from, 0); queue.add(from);
        while (!queue.isEmpty()) {
            check(); Position here = queue.remove(); int distance = seen.get(here); if (here.equals(goal)) return distance;
            // Preserve the original same-level neighbor order, then consider cardinal one-block steps.
            for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
                if (x == 0 && z == 0) continue;
                Position next = routeNeighbor(here, x, 0, z);
                if (next == null || seen.containsKey(next) || !edgeClear(here, next, columns, blockAt)) continue;
                seen.put(next, distance + 1); queue.add(next);
            }
            for (int y = -1; y <= 1; y += 2) for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
                if (Math.abs(x) + Math.abs(z) != 1) continue;
                Position next = routeNeighbor(here, x, y, z);
                if (next == null || seen.containsKey(next) || !edgeClear(here, next, columns, blockAt)) continue;
                seen.put(next, distance + 1); queue.add(next);
            }
            // With feet only 64/65 and full support, a column cannot be standable at both heights.
            if (seen.size() > 225) throw new IllegalStateException("Synthetic route exceeded finite world bound");
        }
        return -1;
    }

    static boolean stepAllowed(Position from, Position to, Set<Position> columns, Function<Position, String> blockAt) {
        return standableAt(from, columns, blockAt) && edgeClear(from, to, columns, blockAt);
    }
    private static boolean standableAt(Position p, Set<Position> columns, Function<Position, String> blockAt) {
        return p.y() >= 64 && p.y() <= 65 && columns.contains(new Position(p.x(), 64, p.z()))
                && fullCube(blockAt.apply(plus(p, 0, -1, 0))) && bodyClear(p, blockAt) && bodyClear(plus(p, 0, 1, 0), blockAt);
    }
    private static boolean bodyClear(Position p, Function<Position, String> blockAt) {
        return AgentMovementV3.bodySafe(new SeenBlock(p, blockAt.apply(p)));
    }
    private static boolean edgeClear(Position from, Position to, Set<Position> columns, Function<Position, String> blockAt) {
        int dx = to.x() - from.x(), dy = to.y() - from.y(), dz = to.z() - from.z();
        if (Math.abs(dx) > 1 || Math.abs(dz) > 1 || Math.abs(dy) > 1 || dx == 0 && dz == 0
                || !standableAt(to, columns, blockAt)) return false;
        if (dy == 0) return dx == 0 || dz == 0 || standableAt(plus(from, dx, 0, 0), columns, blockAt)
                && standableAt(plus(from, 0, 0, dz), columns, blockAt);
        if (Math.abs(dx) + Math.abs(dz) != 1) return false;
        // Raise before crossing a ledge; descend only with clearance at the outgoing upper body height.
        return bodyClear(plus(dy > 0 ? from : to, 0, 2, 0), blockAt);
    }
    private static Position routeNeighbor(Position from, int dx, int dy, int dz) {
        long x = (long) from.x() + dx, z = (long) from.z() + dz; int y = from.y() + dy;
        if (x < -30_000_000 || x >= 30_000_000 || z < -30_000_000 || z >= 30_000_000 || y < 64 || y > 65) return null;
        return new Position((int) x, y, (int) z);
    }
    private int approach(Position target) {
        Position best = null; int length = Integer.MAX_VALUE;
        // The executor can navigate to the selected known target; it cannot select a different resource for the model.
        for (Position p : floorPlan.stream().sorted(Comparator.comparingInt(Position::x).thenComparingInt(Position::z)).toList()) {
            double dx = p.x() - target.x(), dy = p.y() - target.y() - .5, dz = p.z() - target.z();
            if (dx * dx + dy * dy + dz * dz > 2.5 * 2.5 || !visible(p, target)) continue;
            int candidate = route(p); if (candidate >= 0 && candidate < length) { length = candidate; best = p; }
        }
        if (best == null) return -1; position = best; return length * 12;
    }

    double execute(Observation before, Intent action, String controller) {
        check();
        var metricsBefore = metrics(); var resourcesBefore = diagnosticResources();
        AgentExperience.Body accepted = body();
        experience = AgentExperience.begin(experience, before, action, controller, accepted); sequence = action.sequence();
        Needs previousNeeds = needs; int beforeHarvest = harvested, beforeDelivery = delivered;
        boolean success = true; int duration = 20;
        String workReason = action.kind().name() + "_COMPLETED";
        actions.merge(action.kind().name(), 1, Integer::sum);
        if (action.kind() != Kind.WAIT && action.kind() != Kind.REST && action.kind() != Kind.CANCEL && action.kind() != Kind.EQUIP && action.target() != null) {
            if (action.kind() == Kind.MOVE) {
                int length = route(action.target()); success = length >= 0;
                if (!success) workReason = "NO_ROUTE";
                if (success) { position = action.target(); duration = Math.max(1, length) * 12; completedMoves++; if (!endpoints.add(position)) repeatMoves++; }
            } else { int travel = approach(action.target()); success = travel >= 0; duration = Math.max(0, travel) + 12; if (!success) workReason = "NO_ROUTE"; }
        }
        if (success) switch (action.kind()) {
            case HARVEST -> {
                if (block(action.target()).equals("minecraft:sweet_berry_bush") && regrowAt < 0 && total(cargo) + 2 <= 64) {
                    add(cargo, BERRY, 2); add(produced, BERRY, 2); harvested += 2; regrowAt = tick + duration + 600;
                } else if (block(action.target()).equals("minecraft:coal_ore") && tools.getOrDefault(PICK, 0) > 0 && total(cargo) < 64) {
                    special.put(action.target(), "minecraft:air"); add(cargo, COAL, 1); add(produced, COAL, 1); harvested++; duration += 88;
                    int remaining = tools.get(PICK) - 1; if (remaining == 0) { tools.remove(PICK); add(consumed, PICK, 1); } else tools.put(PICK, remaining);
                } else if (block(action.target()).equals("minecraft:short_grass")) {
                    int drop = shortGrassDrop(seed, family, action.target());
                    if (total(cargo) + drop > 64) { success = false; workReason = "NO_CAPACITY"; }
                    else {
                        // A cell is removed even when its loot is empty. No regrowth or second roll is fabricated.
                        special.put(action.target(), "minecraft:air"); grassBlocksRemoved++;
                        add(cargo, SEED, drop); add(produced, SEED, drop); harvested += drop;
                        if (drop == 0) { grassEmptyDrops++; workReason = "HARVEST_COMPLETED_EMPTY_DROP"; }
                    }
                } else {
                    success = false;
                    String targetBlock = block(action.target());
                    if (targetBlock.equals("minecraft:sweet_berry_bush")) workReason = regrowAt >= 0 ? "NOT_RIPE" : "NO_CAPACITY";
                    else if (targetBlock.equals("minecraft:coal_ore")) workReason = tools.getOrDefault(PICK, 0) <= 0 ? "TOOL_MISSING" : "NO_CAPACITY";
                    else workReason = "UNSUPPORTED_HARVEST";
                }
            }
            case DEPOSIT -> {
                success = action.target().equals(barrel) && !cargo.isEmpty();
                if (!success) workReason = !action.target().equals(barrel) ? "UNSUPPORTED_CONTAINER" : "EMPTY_CARGO";
                if (success) for (var entry : Map.copyOf(cargo).entrySet()) {
                    int credit = Math.min(entry.getValue(), Math.max(0, produced.getOrDefault(entry.getKey(), 0) - credited.getOrDefault(entry.getKey(), 0)));
                    delivered += credit; add(credited, entry.getKey(), credit); add(store, entry.getKey(), entry.getValue()); cargo.remove(entry.getKey());
                }
            }
            case EAT -> {
                success = action.target().equals(barrel) && store.getOrDefault(BERRY, 0) > 0;
                if (!success) workReason = !action.target().equals(barrel) ? "UNSUPPORTED_CONTAINER" : "EMPTY_STOCK";
                if (success) { add(store, BERRY, -1); add(consumed, BERRY, 1); eaten++; needs = new Needs(Math.max(0, needs.hunger() - 30), needs.thirst(), needs.fatigue(), needs.health()); }
            }
            case DRINK -> {
                success = block(action.target()).equals("minecraft:water");
                if (!success) workReason = "UNSUPPORTED_DRINK_TARGET";
                if (success) { drinks++; needs = new Needs(needs.hunger(), Math.max(0, needs.thirst() - 30), needs.fatigue(), needs.health()); }
            }
            case REST -> { duration = 40; needs = new Needs(needs.hunger(), needs.thirst(), Math.max(0, needs.fatigue() - 15), needs.health()); }
            case EQUIP -> {
                success = action.resourceId().equals(PICK) && cargo.getOrDefault(PICK, 0) > 0 && !tools.containsKey(PICK);
                if (!success) workReason = !action.resourceId().equals(PICK) ? "UNSUPPORTED_TOOL"
                        : cargo.getOrDefault(PICK, 0) <= 0 ? "MISSING_CARGO" : "TOOL_ALREADY_EQUIPPED";
                if (success) { add(cargo, PICK, -1); tools.put(PICK, 59); duration = 1; }
            }
            case WITHDRAW -> {
                success = action.target().equals(barrel) && store.getOrDefault(action.resourceId(), 0) >= action.count() && total(cargo) + action.count() <= 64;
                if (!success) workReason = !action.target().equals(barrel) ? "UNSUPPORTED_CONTAINER"
                        : store.getOrDefault(action.resourceId(), 0) < action.count() ? "EMPTY_STOCK" : "NO_CAPACITY";
                if (success) { add(store, action.resourceId(), -action.count()); add(cargo, action.resourceId(), action.count()); }
            }
            case MOVE, WAIT -> { }
            default -> { success = false; workReason = "UNSUPPORTED_ACTION"; } // Same unsupported vocabulary as the original fixture.
        }
        if (!success) { cancelled++; detail = "Synthetic executor could not perform selected work"; }
        else detail = "Completed selected synthetic action";
        tick += duration;
        double hunger = Math.min(100, needs.hunger() + duration * .0006), thirst = Math.min(100, needs.thirst() + duration * .00075), fatigue = Math.min(100, needs.fatigue() + duration * .0004);
        double health = Math.max(0, needs.health() - (Math.max(hunger, thirst) >= 100 ? duration * .001 : 0));
        needs = new Needs(hunger, thirst, fatigue, health);
        if (regrowAt >= 0 && tick >= regrowAt) regrowAt = -1;
        result = health == 0 ? "DIED" : success ? "COMPLETED" : "CANCELLED";
        experience = AgentExperience.finish(experience, sequence, body(), result);
        spatial = AgentSpatialMemory.resolve(spatial, experience, tick, sequence);
        if (health == 0) spatial = AgentSpatialMemory.terminate(spatial);
        // Actual state deltas only. No reward for position, new cells, staying idle, or following a prescribed route.
        double reward = 4 * (sq(previousNeeds.hunger() / 100) - sq(hunger / 100)) + 5 * (sq(previousNeeds.thirst() / 100) - sq(thirst / 100))
                + 3 * (sq(previousNeeds.fatigue() / 100) - sq(fatigue / 100)) + .08 * (health - previousNeeds.health())
                + .30 * (harvested - beforeHarvest) + .25 * (delivered - beforeDelivery) - .03 - duration * .0005 - (success ? 0 : .08);
        reward = Math.max(-8, Math.min(8, reward)); returnSum += reward; assertBalance();
        lastDiagnostic = new Diagnostic(experience.episodes().getLast(), workReason, health == 0 ? "DEPRIVATION" : "NONE",
                metricsBefore, metrics(), diagnosticDeltas(resourcesBefore, diagnosticResources()));
        return reward;
    }

    /**
     * Bounded empty-tool approximation of cached vanilla 1.21.1 short-grass loot: 0.125 chance of one seed.
     * This is not Minecraft's random_sequence RNG, shears, Fortune or explosion simulation.
     * Independent cell-keyed randomness leaves initial layout/needs RNG and all non-grass actions unchanged.
     */
    static int shortGrassDrop(long seed, int family, Position cell) {
        long mixed = seed ^ (long) family * 0xD6E8FEB86659FD93L ^ (long) cell.x() * 0x9E3779B97F4A7C15L
                ^ (long) cell.y() * 0x165667B19E3779F9L ^ (long) cell.z() * 0xC2B2AE3D27D4EB4FL;
        return new Random(mixed).nextInt(8) == 0 ? 1 : 0;
    }

    /** Null only before the first normally returned execute(); the actual immutable terminal episode, never reconstructed. */
    AgentExperience.Episode lastOutcome() { return lastDiagnostic == null ? null : lastDiagnostic.episode(); }
    /** Actual work branch, separate from terminal DIED: a paid operation can finish before deprivation kills its owner. */
    String lastReason() { return lastDiagnostic == null ? "NONE" : lastDiagnostic.workReason(); }
    String lastDeathReason() { return lastDiagnostic == null ? "NONE" : lastDiagnostic.deathReason(); }
    Map<String, Object> lastBeforeMetrics() { return lastDiagnostic == null ? Map.of() : lastDiagnostic.before(); }
    Map<String, Object> lastAfterMetrics() { return lastDiagnostic == null ? Map.of() : lastDiagnostic.after(); }
    Map<String, Map<String, Integer>> lastResourceDeltas() { return lastDiagnostic == null ? Map.of() : lastDiagnostic.resourceDeltas(); }

    private Map<String, Map<String, Integer>> diagnosticResources() {
        return Map.of("cargo", Map.copyOf(cargo), "store", Map.copyOf(store), "produced", Map.copyOf(produced),
                "consumed", Map.copyOf(consumed), "toolsRemainingUses", Map.copyOf(tools), "creditedFirstDelivery", Map.copyOf(credited));
    }
    private static Map<String, Map<String, Integer>> diagnosticDeltas(Map<String, Map<String, Integer>> before,
                                                                    Map<String, Map<String, Integer>> after) {
        var result = new TreeMap<String, Map<String, Integer>>();
        for (String ledger : before.keySet()) {
            var keys = new TreeSet<>(before.get(ledger).keySet()); keys.addAll(after.get(ledger).keySet());
            var changes = new TreeMap<String, Integer>();
            for (String item : keys) {
                int delta = after.get(ledger).getOrDefault(item, 0) - before.get(ledger).getOrDefault(item, 0);
                if (delta != 0) changes.put(item, delta);
            }
            result.put(ledger, Map.copyOf(changes));
        }
        return Map.copyOf(result);
    }

    private AgentExperience.Body body() { return new AgentExperience.Body(tick, position, needs, cargo, AgentEquipment.observed(tools)); }
    boolean alive() { return needs.health() > 0; }
    Map<String, Object> metrics() {
        var result = new LinkedHashMap<String, Object>(); result.put("seed", seed); result.put("family", FAMILIES.get(family)); result.put("steps", sequence);
        result.put("ticks", tick); result.put("harvested", harvested); result.put("firstDelivered", delivered); result.put("eaten", eaten); result.put("drinks", drinks);
        result.put("alive", alive()); result.put("health", needs.health()); result.put("hunger", needs.hunger()); result.put("thirst", needs.thirst()); result.put("fatigue", needs.fatigue());
        result.put("completedMoves", completedMoves); result.put("repeatMoveEndpoints", repeatMoves); result.put("uniqueMoveEndpointsIncludingStart", endpoints.size());
        result.put("cancelled", cancelled); result.put("return", returnSum); result.put("actions", Map.copyOf(actions));
        result.put("grassBlocksRemoved", grassBlocksRemoved); result.put("grassEmptyDrops", grassEmptyDrops);
        result.put("produced", Map.copyOf(produced)); result.put("consumed", Map.copyOf(consumed)); result.put("store", Map.copyOf(store)); result.put("cargo", Map.copyOf(cargo)); result.put("tools", Map.copyOf(tools));
        return Map.copyOf(result);
    }
    void assertBalance() {
        var expected = new HashMap<>(produced); add(expected, PICK, 1); var actual = new HashMap<>(cargo);
        store.forEach((key, value) -> add(actual, key, value)); consumed.forEach((key, value) -> add(actual, key, value)); tools.keySet().forEach(key -> add(actual, key, 1));
        if (!expected.equals(actual)) throw new IllegalStateException("Synthetic resource imbalance: " + expected + " versus " + actual);
    }
    private static int total(Map<String, Integer> values) { return values.values().stream().mapToInt(Integer::intValue).sum(); }
    private static void add(Map<String, Integer> values, String key, int change) { int next = values.getOrDefault(key, 0) + change; if (next < 0) throw new IllegalStateException("Negative synthetic inventory"); if (next == 0) values.remove(key); else values.put(key, next); }
    private static double sq(double value) { return value * value; }
    private static Position plus(Position p, int x, int y, int z) { return new Position(p.x() + x, p.y() + y, p.z() + z); }
    private static void check() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("Synthetic rollout interrupted"); }
}
