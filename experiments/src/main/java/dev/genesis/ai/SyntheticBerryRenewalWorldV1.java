package dev.genesis.ai;

import dev.genesis.core.agent.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Small accelerated-growth contract fixture. No training entry point, behaviour fallback or natural-growth claim. */
final class SyntheticBerryRenewalWorldV1 {
    static final String WORLD_REVISION = "berry-renewal-v1-one-plot-r2-native-long-targeted-growth20-body-return";
    static final String BERRY = "minecraft:sweet_berries", OWNER = "berry-renewal-resident";
    static final int MAX_ACTION_TICKS = 4096, DECISION_TICKS = 10;
    final long seed;
    final int family;
    private final Config config;
    private final String tokenIdentity;
    private final Set<Position> floorPlan;
    private final Position plot, barrel, water;
    private Position position = new Position(0, 64, 0);
    private Needs needs;
    private int cargo, store, age;
    private long tick, sequence, activeDeadline = BerryGrowthClockV1.MAX_WORLD_TICKS;
    private boolean horizonReached;
    private String pendingKind = "", result = "NONE", reason = "NONE";
    private final Map<String, Integer> actions = new HashMap<>();
    private RenewalFoodLedgerV1 ledger;
    private AgentExperience.State experience = AgentExperience.empty(OWNER);
    private AgentSpatialMemory.State spatial = AgentSpatialMemory.empty(OWNER);
    private Observation issued;
    private Transition last;
    private ElapsedBodyRewardV1 reward;
    private double hungerArea, thirstArea, fatigueArea;

    record Config(Needs initialNeeds, int initialCargo, int initialStore, int initialAge, int lightAbove, boolean sheltered) {
        Config {
            Objects.requireNonNull(initialNeeds);
            if (initialCargo < 0 || initialCargo > 64 || initialStore < 0 || initialStore > 64 || initialCargo + initialStore > 64 || initialAge < -1 || initialAge > 3
                    || lightAbove < 0 || lightAbove > 15) throw new IllegalArgumentException("Invalid bounded berry fixture config");
        }
        static Config emptyPlot() { return new Config(new Needs(85, 35, 20, 100), 1, 0, -1, 15, false); }
    }
    SyntheticBerryRenewalWorldV1(long seed, int family) { this(seed, family, Config.emptyPlot()); }
    SyntheticBerryRenewalWorldV1(long seed, int family, Config config) {
        if (family < 0 || family > 2) throw new IllegalArgumentException("Only three bounded rotations");
        this.seed = seed; this.family = family; this.config = Objects.requireNonNull(config);
        tokenIdentity = UUID.nameUUIDFromBytes((WORLD_REVISION + ":" + seed + ":" + family).getBytes(StandardCharsets.UTF_8)).toString();
        plot = rotate(new Position(2, 64, 0)); barrel = rotate(new Position(0, 64, -2)); water = rotate(new Position(-2, 63, 0));
        var columns = new HashSet<Position>(); for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++) columns.add(new Position(x, 64, z));
        floorPlan = Set.copyOf(columns); needs = config.initialNeeds(); cargo = config.initialCargo(); store = config.initialStore(); age = config.initialAge();
        ledger = new RenewalFoodLedgerV1(plot, cargo + store, age >= 0);
        if (!alive()) spatial = AgentSpatialMemory.terminate(spatial);
        assertBalance();
    }
    private Position rotate(Position p) { return switch (family) { case 0 -> p; case 1 -> new Position(-p.z(), p.y(), p.x()); default -> new Position(-p.x(), p.y(), -p.z()); }; }
    private String block(Position p) {
        if (p == null) return "minecraft:air";
        if (p.equals(barrel)) return "minecraft:barrel";
        if (p.equals(water)) return "minecraft:water";
        if (p.equals(plot) && age >= 0) return "minecraft:sweet_berry_bush";
        if (p.equals(plus(plot, 0, -1, 0))) return "minecraft:dirt";
        if (p.y() == 63 && floorPlan.contains(new Position(p.x(), 64, p.z()))) return "minecraft:bedrock";
        return "minecraft:air";
    }
    private SeenBlock cell(Position p) { return new SeenBlock(p, block(p), p.equals(plot) && age >= 0 ? Map.of("age", Integer.toString(age)) : Map.of()); }
    Observation observe() {
        if (!alive()) throw new IllegalStateException("Permanent death: no further observations");
        var blocks = new ArrayList<SeenBlock>(); for (var p : AgentSensorV3.targets(position)) if (visible(position, p)) blocks.add(cell(p));
        issued = new Observation("berry-renewal-v1-" + tokenIdentity + "-" + sequence, OWNER, tick, sequence + 1,
                position, needs, items(cargo), AgentContainerAccess.decorate(blocks, barrel), pendingKind.isEmpty() ? "IDLE" : pendingKind,
                new Feedback("AGENT", sequence, result, reason), experience, AgentEquipment.observed(Map.of()), List.of(), List.of(), spatial);
        return issued;
    }
    /** Pure declared vocabulary. No stock, ripeness, fixture coordinates or future growth consulted here. */
    static boolean supportedIntent(Intent intent) {
        return switch (intent.kind()) {
            case PLACE, WITHDRAW, EAT_CARRIED -> intent.resourceId().equals(BERRY);
            case WAIT, CANCEL, MOVE, HARVEST, EAT, DEPOSIT, REST, DRINK -> true;
            default -> false;
        };
    }
    boolean alive() { return needs.health() > 0; }
    long tick() { return tick; }
    boolean cutoffReached() { return horizonReached || tick >= activeDeadline; }
    AgentExperience.Episode lastOutcome() { return last == null ? null : last.outcome(); }
    Transition lastTransition() { return last; }
    RenewalFoodLedgerV1.Snapshot ledgerSnapshot() { return ledger.snapshot(); } // Evaluator only, never an actor feature.

    double executeUntil(Observation before, Intent intent, String controller, long deadline) {
        check(); Objects.requireNonNull(intent);
        if (!alive() || !pendingKind.isEmpty() || issued == null || !issued.equals(before) || before.tick() != tick
                || intent.sequence() != sequence + 1 || !intent.token().equals(before.token())) throw new IllegalArgumentException("Stale, pending or dead actor");
        if (deadline <= tick || deadline > BerryGrowthClockV1.MAX_WORLD_TICKS) throw new IllegalArgumentException("Bounded later deadline required");
        if (!supportedIntent(intent)) throw new IllegalArgumentException("Unsupported fixture action must be masked before collection");
        if (intent.target() != null && before.blocks().stream().noneMatch(b -> b.position().equals(intent.target()))) throw new IllegalArgumentException("Unobserved target");
        if (intent.kind() == Kind.EAT_CARRIED && cargo < 1) throw new IllegalArgumentException("Unowned berry");
        if (intent.kind() == Kind.PLACE && (!plot.equals(intent.target()) || age >= 0 || cargo < 1 || position.equals(plot)
                || before.blocks().stream().noneMatch(b -> b.position().equals(plus(plot, 0, -1, 0)) && b.blockId().equals("minecraft:dirt")))) throw new IllegalArgumentException("Unobserved or blocked planting pair");
        if ((intent.kind() == Kind.EAT || intent.kind() == Kind.DEPOSIT || intent.kind() == Kind.WITHDRAW) && !barrel.equals(intent.target())) throw new IllegalArgumentException("Wrong container");
        if (intent.kind() == Kind.WITHDRAW && cargo + intent.count() > 64) throw new IllegalArgumentException("Cargo capacity");
        if (intent.kind() == Kind.MOVE && !standable(intent.target())) throw new IllegalArgumentException("Blocked endpoint");
        if (intent.kind() == Kind.HARVEST && (!plot.equals(intent.target()) || age != 3 || cargo > 62)) throw new IllegalArgumentException("Not ripe or no capacity");
        activeDeadline = deadline; horizonReached = false; long started = tick;
        var ledgerBefore = ledger.snapshot(); reward = new ElapsedBodyRewardV1(needs);
        experience = AgentExperience.begin(experience, before, intent, controller, body()); sequence = intent.sequence(); issued = null;
        actions.merge(intent.kind().name(), 1, Integer::sum);
        List<Position> path = intent.target() == null ? List.of() : intent.kind() == Kind.MOVE ? pathTo(intent.target()) : approachPath(intent.target());
        boolean success = path != null; reason = success ? intent.kind() + "_COMPLETED" : "NO_ROUTE";
        if (success) for (Position endpoint : path) {
            success = advanceTicks(12, false); if (!success) break; position = endpoint;
        }
        if (success && intent.kind() == Kind.REST) {
            int work = 0;
            do { if (++work > MAX_ACTION_TICKS) throw new IllegalStateException("REST duration bound"); success = advanceTicks(1, true); }
            while (success && needs.fatigue() > 10);
        } else if (success) {
            int work = switch (intent.kind()) { case WAIT, CANCEL, MOVE -> 0; case EAT_CARRIED -> AgentFood.WORK_TICKS; default -> 12; };
            success = advanceTicks(work, false);
        }
        double mealRelief = 0;
        if (success) switch (intent.kind()) {
            case PLACE -> {
                success = age == -1 && cargo > 0 && !position.equals(plot);
                if (success) { ledger.plant(plot, sequence); cargo--; age = 0; } else reason = "PLANTING_SITE_CHANGED";
            }
            case HARVEST -> {
                success = age == 3 && cargo <= 62;
                if (success) { ledger.harvest(plot, sequence); cargo += 2; age = BerryGrowthClockV1.harvestAge(age); } else reason = "HARVEST_SITE_CHANGED";
            }
            case EAT, EAT_CARRIED -> {
                boolean own = intent.kind() == Kind.EAT_CARRIED;
                success = (own ? cargo : store) > 0;
                if (success) {
                    mealRelief = Math.min(35, needs.hunger()); ledger.eat(sequence, mealRelief);
                    if (own) cargo--; else store--;
                    changeBody(new Needs(needs.hunger() - mealRelief, needs.thirst(), needs.fatigue(), needs.health()));
                } else reason = own ? "OWN_FOOD_UNAVAILABLE" : "NO_AVAILABLE_FOOD";
            }
            case DRINK -> {
                success = water.equals(intent.target());
                if (success) changeBody(new Needs(needs.hunger(), Math.max(0, needs.thirst() - 55), needs.fatigue(), needs.health()));
                else reason = "WATER_SOURCE_CHANGED";
            }
            case DEPOSIT -> {
                success = cargo + store <= 27 * 64;
                if (success) { store += cargo; cargo = 0; } else reason = "BARREL_FULL";
            }
            case WITHDRAW -> {
                success = store >= intent.count();
                if (success) { store -= intent.count(); cargo += intent.count(); } else reason = "EMPTY_STOCK";
            }
            case WAIT, CANCEL, MOVE, REST -> { }
            default -> throw new IllegalStateException("Mask contract violated");
        }
        if (tick - started > MAX_ACTION_TICKS) throw new IllegalStateException("Finite action duration exceeded");
        if (!alive()) reason = "DIED_BEFORE_COMPLETION";
        if (horizonReached) { pendingKind = intent.kind().name(); reason = "ACTIVE_HORIZON"; }
        result = !alive() ? "DIED" : horizonReached ? "ACCEPTED" : success && intent.kind() != Kind.CANCEL ? "COMPLETED" : "CANCELLED";
        if (!horizonReached) experience = AgentExperience.finish(experience, sequence, body(), result);
        spatial = AgentSpatialMemory.resolve(spatial, experience, tick, sequence);
        if (!alive()) spatial = AgentSpatialMemory.terminate(spatial);
        if (alive() && !horizonReached) {
            long next = ((tick + DECISION_TICKS - 1) / DECISION_TICKS) * DECISION_TICKS;
            if (next <= started) next = started + DECISION_TICKS;
            advanceTicks((int) (next - tick), false);
            if (!alive()) spatial = AgentSpatialMemory.terminate(spatial);
        }
        assertBalance();
        last = new Transition(experience.episodes().getLast(), reason, tick - started, reward.reward(), mealRelief,
                ledgerBefore, ledger.snapshot(), !alive(), cutoffReached(), body());
        reward = null; return last.reward();
    }
    /** Growth occurs before work effects, so a plant created on an opportunity does not grow immediately. */
    private boolean advanceTicks(int amount, boolean resting) {
        if (amount < 0 || amount > MAX_ACTION_TICKS) throw new IllegalArgumentException("Tick advance bound");
        for (int n = 0; n < amount && alive(); n++) {
            check(); if (tick >= activeDeadline) { horizonReached = true; return false; }
            tick++;
            if (tick % BerryGrowthClockV1.INTERVAL_TICKS == 0) age = BerryGrowthClockV1.nextAge(age, config.lightAbove(),
                    BerryGrowthClockV1.draw(seed, plot, tick / BerryGrowthClockV1.INTERVAL_TICKS));
            double h = Math.min(100, needs.hunger() + .012 / 20), t = Math.min(100, needs.thirst() + .015 / 20), f = Math.min(100, needs.fatigue() + .008 / 20);
            double health = h >= 95 || t >= 95 ? Math.max(0, needs.health() - .1 / 20) : Math.min(100, needs.health() + .02 / 20);
            if (resting && health > 0) f = Math.max(0, f - (config.sheltered() ? 1.0 : .5) / 20);
            needs = new Needs(h, t, f, health); reward.tick(needs); hungerArea += h; thirstArea += t; fatigueArea += f;
        }
        return alive();
    }
    private void changeBody(Needs after) {
        hungerArea += after.hunger() - needs.hunger(); thirstArea += after.thirst() - needs.thirst(); fatigueArea += after.fatigue() - needs.fatigue();
        needs = after; reward.effectAtCurrentTick(after);
    }
    record Transition(AgentExperience.Episode outcome, String reason, long elapsedTicks, double reward, double mealRelief,
                      RenewalFoodLedgerV1.Snapshot beforeLedger, RenewalFoodLedgerV1.Snapshot afterLedger,
                      boolean diedAtDecisionBoundary, boolean cutoffReached, AgentExperience.Body nextDecisionBody) { }
    record Snapshot(long seed, int family, Config config, Position position, Needs needs, int cargo, int store, int age,
                    long tick, long sequence, long activeDeadline, boolean horizonReached, String pendingKind,
                    String result, String reason, Map<String, Integer> actions, RenewalFoodLedgerV1.Snapshot ledger,
                    AgentExperience.State experience, AgentSpatialMemory.State spatial, Transition last,
                    double hungerArea, double thirstArea, double fatigueArea) {
        Snapshot { actions = Map.copyOf(actions); }
    }
    Snapshot snapshot() {
        if (reward != null) throw new IllegalStateException("Cannot snapshot during a synchronous work call");
        return new Snapshot(seed, family, config, position, needs, cargo, store, age, tick, sequence, activeDeadline,
                horizonReached, pendingKind, result, reason, actions, ledger.snapshot(), experience, spatial, last, hungerArea, thirstArea, fatigueArea);
    }
    /** In-memory contract replay only. This is not Minecraft disk persistence or a resumable partial task. */
    static SyntheticBerryRenewalWorldV1 restore(Snapshot state) {
        var world = new SyntheticBerryRenewalWorldV1(state.seed(), state.family(), state.config());
        world.position = Objects.requireNonNull(state.position()); world.needs = Objects.requireNonNull(state.needs());
        world.cargo = state.cargo(); world.store = state.store(); world.age = state.age(); world.tick = state.tick(); world.sequence = state.sequence();
        world.activeDeadline = state.activeDeadline(); world.horizonReached = state.horizonReached(); world.pendingKind = Objects.requireNonNull(state.pendingKind());
        world.result = Objects.requireNonNull(state.result()); world.reason = Objects.requireNonNull(state.reason()); world.actions.putAll(state.actions());
        world.ledger = RenewalFoodLedgerV1.restore(state.ledger()); world.experience = Objects.requireNonNull(state.experience()); world.spatial = Objects.requireNonNull(state.spatial());
        world.last = state.last(); world.hungerArea = state.hungerArea(); world.thirstArea = state.thirstArea(); world.fatigueArea = state.fatigueArea();
        if (world.tick < 0 || world.tick > BerryGrowthClockV1.MAX_WORLD_TICKS || world.sequence < 0 || world.sequence > 1_000_000
                || world.activeDeadline < world.tick || world.activeDeadline > BerryGrowthClockV1.MAX_WORLD_TICKS || world.age < -1 || world.age > 3
                || !world.ledger.snapshot().plot().equals(world.plot) || world.ledger.snapshot().plantPresent() != (world.age >= 0)
                || world.ledger.snapshot().initial() != world.config.initialCargo() + world.config.initialStore()
                || world.ledger.snapshot().lastMutation() > world.sequence
                || !world.standable(world.position) || state.actions().size() > Kind.values().length
                || state.actions().values().stream().anyMatch(x -> x == null || x < 0) || state.actions().values().stream().mapToLong(Integer::longValue).sum() != world.sequence
                || !Double.isFinite(world.hungerArea) || !Double.isFinite(world.thirstArea) || !Double.isFinite(world.fatigueArea)
                || world.hungerArea < 0 || world.thirstArea < 0 || world.fatigueArea < 0
                || world.hungerArea > 100 * world.tick + 1e-7 || world.thirstArea > 100 * world.tick + 1e-7
                || world.fatigueArea > 100 * world.tick + 1e-7) throw new IllegalArgumentException("Invalid bounded fixture snapshot");
        for (String action : state.actions().keySet()) Kind.valueOf(action);
        AgentExperience.validate(world.experience, OWNER, world.tick, world.sequence); AgentSpatialMemory.validate(world.spatial, OWNER, world.tick, world.sequence);
        if (world.sequence > 0) {
            var episode = world.experience.episodes().getLast();
            if (episode.sequence() != world.sequence || (episode.after() == null) != !world.pendingKind.isEmpty()
                    || !world.pendingKind.isEmpty() && (!world.result.equals("ACCEPTED") || !episode.action().kind().name().equals(world.pendingKind)))
                throw new IllegalArgumentException("Pending task and observation history differ");
        } else if (!world.pendingKind.isEmpty()) throw new IllegalArgumentException("Pending task without a sequence");
        if (!world.alive()) world.spatial = AgentSpatialMemory.terminate(world.spatial);
        world.assertBalance(); return world;
    }
    Map<String, Object> metrics() {
        var m = new LinkedHashMap<String, Object>(); m.put("worldRevision", WORLD_REVISION); m.put("growthProfile", BerryGrowthClockV1.CONTRACT);
        m.put("seed", seed); m.put("family", family); m.put("ticks", tick); m.put("alive", alive()); m.put("health", needs.health());
        m.put("hunger", needs.hunger()); m.put("thirst", needs.thirst()); m.put("fatigue", needs.fatigue());
        m.put("hungerArea", hungerArea); m.put("thirstArea", thirstArea); m.put("fatigueArea", fatigueArea);
        m.put("cargo", items(cargo)); m.put("store", items(store)); m.put("ledger", ledger.snapshot()); m.put("age", age);
        m.put("actions", Map.copyOf(actions)); m.put("pendingKind", pendingKind); m.put("cutoffReached", cutoffReached()); return Map.copyOf(m);
    }
    private AgentExperience.Body body() { return new AgentExperience.Body(tick, position, needs, items(cargo), AgentEquipment.observed(Map.of())); }
    private static Map<String, Integer> items(int count) { return count == 0 ? Map.of() : Map.of(BERRY, count); }
    private void assertBalance() { ledger.verifyStock(cargo, store); }
    private static Position plus(Position p, int x, int y, int z) { return new Position(p.x() + x, p.y() + y, p.z() + z); }
    private static void check() { if (Thread.currentThread().isInterrupted()) throw new CancellationException("Bounded renewal fixture interrupted"); }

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


}
