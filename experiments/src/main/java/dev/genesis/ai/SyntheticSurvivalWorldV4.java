package dev.genesis.ai;

import dev.genesis.core.agent.*;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.Function;

import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** New bounded survival fixture. Native-long physiology/work ordering; approximate finite navigation and explicit growth mode. */
final class SyntheticSurvivalWorldV4 {
    static final String WORLD_REVISION = "survival-v4-native-long-per-tick-food1-finite-growth-v1";
    static final String PHYSIOLOGY_CONTRACT = "native-long-v1-no-pollution-h0.012/20-t0.015/20-f0.008/20-damage0.1/20-at95-recovery0.02/20-before-work";
    static final String CLOCK_CONTRACT = "native-work12-equip1-coal100-rest-to10-before-decision-cadence-configured-edge12-approx-v1";
    static final int MAX_ACTION_TICKS = 4096;
    static final long MAX_WORLD_TICKS = 1_000_000;
    private long activeDeadline = MAX_WORLD_TICKS;
    private boolean horizonReached;
    private String pendingKind = "";
    private final Config config;
    private double foodRelief, lastFoodRelief;
    private int usefulMeals, wastedMeals;
    private String lastFoodItem = "";
    private final Map<String, Integer> initialItems = new HashMap<>();
    private Observation issued;

    record Config(Needs initialNeeds, Map<String, Integer> initialCargo, Map<String, Integer> initialStore,
                  boolean sheltered, int berryRegrowthTicks, int decisionIntervalTicks) {
        Config {
            initialCargo = Map.copyOf(initialCargo); initialStore = Map.copyOf(initialStore);
            if (berryRegrowthTicks < 0 || berryRegrowthTicks > 24000 || decisionIntervalTicks < 1 || decisionIntervalTicks > 20)
                throw new IllegalArgumentException("Invalid bounded world clock configuration");
            for (var inventory : List.of(initialCargo, initialStore)) for (var entry : inventory.entrySet())
                if (!supportedItem(entry.getKey()) || entry.getValue() < 1 || entry.getValue() > 1728)
                    throw new IllegalArgumentException("Unsupported initial item or quantity");
            if (total(initialCargo) > 64 || !fitsBarrel(initialStore)) throw new IllegalArgumentException("Initial inventory exceeds capacity");
        }
        static Config defaults() { return new Config(null, Map.of(PICK, 1), Map.of(), false, 0, 10); }
    }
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

    SyntheticSurvivalWorldV4(long seed, int family) { this(seed, family, Config.defaults()); }
    SyntheticSurvivalWorldV4(long seed, int family, Config config) {
        this.config = Objects.requireNonNull(config);
        if (family < 0 || family >= FAMILIES.size()) throw new IllegalArgumentException("Unknown synthetic map family");
        this.seed = seed; this.family = family; Random random = new Random(seed * 31 + family);
        rotation = random.nextInt(4); origin = new Position(random.nextInt(201) - 100, 64, random.nextInt(201) - 100);
        position = origin; endpoints.add(position);
        var sampledNeeds = new Needs(35 + random.nextInt(41), 20 + random.nextInt(41), 5 + random.nextInt(36), 100);
        needs = config.initialNeeds() == null ? sampledNeeds : config.initialNeeds();
        if (needs.health() <= 0) throw new IllegalArgumentException("Fixture begins with a living resident");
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
        cargo.putAll(config.initialCargo()); store.putAll(config.initialStore());
        cargo.forEach((item, count) -> add(initialItems, item, count));
        store.forEach((item, count) -> add(initialItems, item, count)); assertBalance();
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
        if (!alive()) throw new IllegalStateException("A dead fixture cannot observe or decide");
        issued = new Observation("synthetic-survival-v4-" + seed + "-" + sequence, OWNER, tick, sequence + 1, position, needs,
                cargo, AgentContainerAccess.decorate(blocks, barrel), pendingKind.isEmpty() ? "IDLE" : pendingKind, new Feedback("AGENT", sequence, result, detail), experience,
                AgentEquipment.observed(tools), List.of(), List.of(), spatial);
        return issued;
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
    /** A discrete edge route, not native fractional position or collision integration. */
    private List<Position> pathTo(Position goal) {
        if (!standable(position) || !standable(goal)) return null;
        var previous = new HashMap<Position, Position>(); var queue = new ArrayDeque<Position>();
        previous.put(position, position); queue.add(position);
        while (!queue.isEmpty()) {
            check(); Position here = queue.remove();
            if (here.equals(goal)) {
                var path = new ArrayList<Position>(); Position cursor = goal;
                while (!cursor.equals(position)) { path.add(cursor); cursor = previous.get(cursor); }
                Collections.reverse(path); return List.copyOf(path);
            }
            for (int dy : new int[]{0, -1, 1}) for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0 || dy != 0 && Math.abs(dx) + Math.abs(dz) != 1) continue;
                Position next = routeNeighbor(here, dx, dy, dz);
                if (next == null || previous.containsKey(next) || !edgeClear(here, next, floorPlan, this::block)) continue;
                previous.put(next, here); queue.add(next);
            }
            if (previous.size() > 225) throw new IllegalStateException("Finite route bound exceeded");
        }
        return null;
    }

    private List<Position> approachPath(Position target) {
        List<Position> best = null;
        for (Position p : floorPlan.stream().sorted(Comparator.comparingInt(Position::x).thenComparingInt(Position::z)).toList()) {
            double dx = p.x() - target.x(), dy = p.y() - target.y() - .5, dz = p.z() - target.z();
            if (dx * dx + dy * dy + dz * dz > 2.5 * 2.5 || !visible(p, target)) continue;
            var candidate = pathTo(p);
            if (candidate != null && (best == null || candidate.size() < best.size())) best = candidate;
        }
        return best;
    }

    /** Physiology precedes work exactly as the no-pollution native-long body loop does. */
    private boolean advanceTicks(int amount, boolean resting) {
        if (amount < 0 || amount > MAX_ACTION_TICKS) throw new IllegalArgumentException("Tick advance outside action bound");
        for (int n = 0; n < amount && alive(); n++) {
            check();
            if (tick >= activeDeadline) { horizonReached = true; return false; }
            tick++;
            double hunger = Math.min(100, needs.hunger() + .012 / 20);
            double thirst = Math.min(100, needs.thirst() + .015 / 20);
            double fatigue = Math.min(100, needs.fatigue() + .008 / 20);
            double health = hunger >= 95 || thirst >= 95 ? Math.max(0, needs.health() - .1 / 20)
                    : Math.min(100, needs.health() + .02 / 20);
            needs = new Needs(hunger, thirst, fatigue, health);
            if (regrowAt >= 0 && regrowAt != Long.MAX_VALUE && tick >= regrowAt) regrowAt = -1;
            if (!alive()) return false;
            if (resting) needs = new Needs(hunger, thirst, Math.max(0, fatigue - (config.sheltered() ? 1.0 : .5) / 20), health);
        }
        return alive();
    }

    private boolean travel(List<Position> path) {
        for (Position point : path) {
            if (!advanceTicks(12, false)) return false;
            position = point; // Death during an edge retains the last completed endpoint, never the requested target.
        }
        return alive();
    }

    static boolean supportedAction(Kind kind) {
        return switch (kind) {
            case WAIT, CANCEL, MOVE, HARVEST, DRINK, EAT, EAT_CARRIED, DEPOSIT, REST, WITHDRAW, EQUIP -> true;
            default -> false;
        };
    }

    /** Pure fixture vocabulary, never a peek at stocks or body state. */
    static boolean supportedIntent(Intent action) {
        if (action == null || !supportedAction(action.kind())) return false;
        return switch (action.kind()) {
            case WITHDRAW -> supportedItem(action.resourceId());
            case EQUIP -> action.resourceId().equals(PICK);
            default -> true;
        };
    }

    long tick() { return tick; }
    boolean cutoffReached() { return horizonReached || tick >= activeDeadline; }
    double lastFoodRelief() { return lastFoodRelief; }
    String lastFoodItem() { return lastFoodItem; }
    int lastFoodCompletedMeals() { return lastFoodItem.isEmpty() ? 0 : 1; }

    double execute(Observation before, Intent action, String controller) {
        return executeUntil(before, action, controller, MAX_WORLD_TICKS);
    }

    double executeUntil(Observation before, Intent action, String controller, long deadline) {
        check(); Objects.requireNonNull(action);
        if (!alive() || !pendingKind.isEmpty() || issued == null || !issued.equals(before) || before.tick() != tick
                || action.sequence() != sequence + 1 || !action.token().equals(before.token()))
            throw new IllegalArgumentException("Missing, stale or postmortem observation");
        if (deadline <= tick || deadline > MAX_WORLD_TICKS) throw new IllegalArgumentException("Deadline must be later and within the world tick bound");
        if (!supportedIntent(action)) throw new IllegalArgumentException("Action/item not implemented by this declared V4 fixture: " + action.kind() + " " + action.resourceId());
        if (action.target() != null && before.blocks().stream().noneMatch(cell -> cell.position().equals(action.target())))
            throw new IllegalArgumentException("Target was not observed");
        if (action.kind() == Kind.EAT_CARRIED && (!AgentFood.supported(action.resourceId()) || cargo.getOrDefault(action.resourceId(), 0) < 1))
            throw new IllegalArgumentException("Own food unavailable at submission");
        if (action.kind() == Kind.WITHDRAW && (!supportedItem(action.resourceId()) || total(cargo) + action.count() > 64))
            throw new IllegalArgumentException("Unsupported withdrawal or unavailable cargo capacity");
        if (action.kind() == Kind.EQUIP && (!action.resourceId().equals(PICK) || cargo.getOrDefault(PICK, 0) < 1 || tools.containsKey(PICK)))
            throw new IllegalArgumentException("Equipment unavailable at submission");
        if ((action.kind() == Kind.EAT || action.kind() == Kind.DEPOSIT || action.kind() == Kind.WITHDRAW) && !barrel.equals(action.target()))
            throw new IllegalArgumentException("Unsupported container at submission");
        if (action.kind() == Kind.HARVEST && (total(cargo) >= 64
                || !Set.of("minecraft:sweet_berry_bush", "minecraft:short_grass", "minecraft:coal_ore").contains(block(action.target()))
                || block(action.target()).equals("minecraft:coal_ore") && tools.getOrDefault(PICK, 0) <= 0))
            throw new IllegalArgumentException("Harvest unavailable at submission");
        if (action.kind() == Kind.MOVE && !standable(action.target())) throw new IllegalArgumentException("MOVE target blocked at submission");
        activeDeadline = deadline; horizonReached = false; lastFoodRelief = 0; lastFoodItem = "";
        var metricsBefore = metrics(); var resourcesBefore = diagnosticResources();
        Needs previousNeeds = needs; int beforeHarvest = harvested, beforeDelivery = delivered; long startTick = tick;
        experience = AgentExperience.begin(experience, before, action, controller, body()); sequence = action.sequence(); issued = null;
        actions.merge(action.kind().name(), 1, Integer::sum);
        boolean success = true; String workReason = action.kind() + "_COMPLETED";
        List<Position> path = List.of();
        if (action.target() != null) path = action.kind() == Kind.MOVE ? pathTo(action.target()) : approachPath(action.target());
        if (path == null) { success = false; workReason = "NO_ROUTE"; }
        else success = travel(path);
        if (!alive()) workReason = "DIED_BEFORE_WORK";
        if (success && action.kind() == Kind.REST) {
            int work = 0;
            do {
                if (++work > MAX_ACTION_TICKS) throw new IllegalStateException("REST exceeded native-long bound");
                success = advanceTicks(1, true);
            } while (success && needs.fatigue() > 10);
            if (!success) workReason = horizonReached ? "ACTIVE_HORIZON" : "DIED_WHILE_RESTING";
        } else if (success) {
            int work = switch (action.kind()) {
                case WAIT, CANCEL, MOVE -> 0;
                case EQUIP -> 1;
                case EAT_CARRIED -> AgentFood.WORK_TICKS;
                case HARVEST -> block(action.target()).equals("minecraft:coal_ore") ? 100 : 12;
                default -> 12;
            };
            success = advanceTicks(work, false);
            if (!success) workReason = horizonReached ? "ACTIVE_HORIZON" : "DIED_BEFORE_WORK";
        }
        if (success) switch (action.kind()) {
            case HARVEST -> {
                if (block(action.target()).equals("minecraft:sweet_berry_bush") && regrowAt < 0 && total(cargo) + 2 <= 64) {
                    add(cargo, BERRY, 2); add(produced, BERRY, 2); harvested += 2;
                    regrowAt = config.berryRegrowthTicks() == 0 ? Long.MAX_VALUE : tick + config.berryRegrowthTicks();
                } else if (block(action.target()).equals("minecraft:coal_ore") && tools.getOrDefault(PICK, 0) > 0 && total(cargo) < 64) {
                    special.put(action.target(), "minecraft:air"); add(cargo, COAL, 1); add(produced, COAL, 1); harvested++;
                    int remaining = tools.get(PICK) - 1;
                    if (remaining == 0) { tools.remove(PICK); add(consumed, PICK, 1); } else tools.put(PICK, remaining);
                } else if (block(action.target()).equals("minecraft:short_grass")) {
                    int drop = shortGrassDrop(seed, family, action.target());
                    if (total(cargo) + drop > 64) { success = false; workReason = "NO_CAPACITY"; }
                    else {
                        special.put(action.target(), "minecraft:air"); grassBlocksRemoved++;
                        add(cargo, SEED, drop); add(produced, SEED, drop); harvested += drop;
                        if (drop == 0) { grassEmptyDrops++; workReason = "HARVEST_COMPLETED_EMPTY_DROP"; }
                    }
                } else { success = false; workReason = regrowAt >= 0 && block(action.target()).equals("minecraft:sweet_berry_bush") ? "NOT_RIPE" : "HARVEST_UNAVAILABLE"; }
            }
            case DEPOSIT -> {
                var proposed = new HashMap<>(store); cargo.forEach((item, count) -> add(proposed, item, count));
                success = action.target().equals(barrel) && fitsBarrel(proposed);
                if (!success) workReason = action.target().equals(barrel) ? "BARREL_FULL" : "UNSUPPORTED_CONTAINER";
                if (success) for (var entry : Map.copyOf(cargo).entrySet()) {
                    int credit = Math.min(entry.getValue(), Math.max(0, produced.getOrDefault(entry.getKey(), 0) - credited.getOrDefault(entry.getKey(), 0)));
                    delivered += credit; add(credited, entry.getKey(), credit); add(store, entry.getKey(), entry.getValue()); cargo.remove(entry.getKey());
                }
            }
            case EAT -> {
                String food = store.getOrDefault("minecraft:bread", 0) > 0 ? "minecraft:bread"
                        : store.getOrDefault(BERRY, 0) > 0 ? BERRY : "minecraft:apple";
                success = action.target().equals(barrel) && store.getOrDefault(food, 0) > 0;
                if (success) consumeFood(store, food); else workReason = "NO_AVAILABLE_FOOD";
            }
            case EAT_CARRIED -> {
                success = cargo.getOrDefault(action.resourceId(), 0) > 0;
                if (success) consumeFood(cargo, action.resourceId()); else workReason = "OWN_FOOD_UNAVAILABLE";
            }
            case DRINK -> {
                success = block(action.target()).equals("minecraft:water");
                if (success) { drinks++; needs = new Needs(needs.hunger(), Math.max(0, needs.thirst() - 55), needs.fatigue(), needs.health()); }
                else workReason = "WATER_SOURCE_CHANGED";
            }
            case EQUIP -> { add(cargo, PICK, -1); tools.put(PICK, 59); }
            case WITHDRAW -> {
                success = action.target().equals(barrel) && store.getOrDefault(action.resourceId(), 0) >= action.count();
                if (success) { add(store, action.resourceId(), -action.count()); add(cargo, action.resourceId(), action.count()); }
                else workReason = "EMPTY_STOCK";
            }
            case MOVE -> { completedMoves++; if (!endpoints.add(position)) repeatMoves++; }
            case WAIT, CANCEL, REST -> { }
            default -> throw new IllegalStateException("Unsupported action passed contract check");
        }
        if (tick - startTick > MAX_ACTION_TICKS) throw new IllegalStateException("Action exceeded finite time bound");
        if (horizonReached) { pendingKind = action.kind().name(); workReason = "ACTIVE_HORIZON"; }
        result = !alive() ? "DIED" : horizonReached ? "ACCEPTED" : success && action.kind() != Kind.CANCEL ? "COMPLETED" : "CANCELLED";
        if (result.equals("CANCELLED")) cancelled++;
        detail = workReason;
        if (!horizonReached) experience = AgentExperience.finish(experience, sequence, body(), result);
        spatial = AgentSpatialMemory.resolve(spatial, experience, tick, sequence);
        if (!alive()) spatial = AgentSpatialMemory.terminate(spatial);
        // Native dispatch opportunities may be coarser than work completion. WAIT must still consume time.
        if (alive() && !horizonReached) {
            long nextOpportunity = ((tick + config.decisionIntervalTicks() - 1) / config.decisionIntervalTicks()) * config.decisionIntervalTicks();
            if (nextOpportunity <= startTick) nextOpportunity = startTick + config.decisionIntervalTicks();
            advanceTicks((int) (nextOpportunity - tick), false);
            if (!alive()) spatial = AgentSpatialMemory.terminate(spatial);
        }
        int elapsed = Math.toIntExact(tick - startTick);
        double reward = 4 * (sq(previousNeeds.hunger() / 100) - sq(needs.hunger() / 100))
                + 5 * (sq(previousNeeds.thirst() / 100) - sq(needs.thirst() / 100))
                + 3 * (sq(previousNeeds.fatigue() / 100) - sq(needs.fatigue() / 100)) + .08 * (needs.health() - previousNeeds.health())
                + .30 * (harvested - beforeHarvest) + .25 * (delivered - beforeDelivery) - .03 - elapsed * .0005 - (success || horizonReached ? 0 : .08);
        reward = Math.max(-8, Math.min(8, reward)); returnSum += reward; assertBalance();
        lastDiagnostic = new Diagnostic(experience.episodes().getLast(), workReason,
                alive() ? "NONE" : "DEPRIVATION", metricsBefore, metrics(), diagnosticDeltas(resourcesBefore, diagnosticResources()));
        return reward;
    }

    private void consumeFood(Map<String, Integer> source, String item) {
        add(source, item, -1); add(consumed, item, 1); eaten++;
        double hungerAfter = Math.max(0, needs.hunger() - AgentFood.hungerReduction(item));
        lastFoodRelief = needs.hunger() - hungerAfter; lastFoodItem = item; foodRelief += lastFoodRelief;
        if (lastFoodRelief >= 5) usefulMeals++; else wastedMeals++;
        needs = new Needs(hungerAfter, needs.thirst(), needs.fatigue(), needs.health());
    }
    private static boolean supportedItem(String item) { return AgentFood.supported(item) || Set.of(PICK, COAL, SEED).contains(item); }
    private static boolean fitsBarrel(Map<String, Integer> items) {
        long slots = 0;
        for (var entry : items.entrySet()) { int stack = entry.getKey().equals(PICK) ? 1 : 64; slots += (entry.getValue() + (long) stack - 1) / stack; }
        return slots <= 27;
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
        result.put("initialItems", Map.copyOf(initialItems)); result.put("worldRevision", WORLD_REVISION);
        result.put("foodRelief", foodRelief); result.put("usefulMeals", usefulMeals); result.put("wastedMeals", wastedMeals);
        result.put("decisionIntervalTicks", config.decisionIntervalTicks()); result.put("berryRegrowthTicks", config.berryRegrowthTicks());
        result.put("activeDeadline", activeDeadline); result.put("cutoffReached", cutoffReached()); result.put("pendingKind", pendingKind);
        result.put("shelteredFixture", config.sheltered());
        result.put("cancelled", cancelled); result.put("return", returnSum); result.put("actions", Map.copyOf(actions));
        result.put("grassBlocksRemoved", grassBlocksRemoved); result.put("grassEmptyDrops", grassEmptyDrops);
        result.put("produced", Map.copyOf(produced)); result.put("consumed", Map.copyOf(consumed)); result.put("store", Map.copyOf(store)); result.put("cargo", Map.copyOf(cargo)); result.put("tools", Map.copyOf(tools));
        return Map.copyOf(result);
    }
    void assertBalance() {
        var expected = new HashMap<>(produced); initialItems.forEach((item, count) -> add(expected, item, count)); var actual = new HashMap<>(cargo);
        store.forEach((key, value) -> add(actual, key, value)); consumed.forEach((key, value) -> add(actual, key, value)); tools.keySet().forEach(key -> add(actual, key, 1));
        if (!expected.equals(actual)) throw new IllegalStateException("Synthetic resource imbalance: " + expected + " versus " + actual);
    }
    private static int total(Map<String, Integer> values) { return values.values().stream().mapToInt(Integer::intValue).sum(); }
    private static void add(Map<String, Integer> values, String key, int change) { int next = values.getOrDefault(key, 0) + change; if (next < 0) throw new IllegalStateException("Negative synthetic inventory"); if (next == 0) values.remove(key); else values.put(key, next); }
    private static double sq(double value) { return value * value; }
    private static Position plus(Position p, int x, int y, int z) { return new Position(p.x() + x, p.y() + y, p.z() + z); }
    private static void check() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("Synthetic rollout interrupted"); }
}
