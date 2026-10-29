package dev.genesis.fabric.factory;

import dev.genesis.core.runtime.TickBudget;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/** Finite inventory transfers only. A flight's real cargo waits in its port, never in an item entity. */
public final class FactoryLogistics {
    public static final int UNDERGROUND_REACH = 8;
    public static final int ROBOT_RADIUS = 16;
    public static final int ROBOT_SCAN_LIMIT = 64;
    public static final int ROBOT_CARGO = 8;
    public static final int ROBOT_ENERGY = 100;
    public static final int ROBOT_TICKS_PER_BLOCK = 10;
    private static final String ROBOT = "genesis:logistic_robot";
    private static final String SEARCH = "logistics/search/", DELIVER = "logistics/deliver/";
    private static final String ARM = "transport/held";
    private static final Set<String> PASSIVE = FactoryChestRoles.CHESTS;

    private FactoryLogistics() { }

    /** True means this block is handled, even if backpressure, missing energy or a busy robot made it idle. */
    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        String kind = batch.kind(pos);
        if (PASSIVE.contains(kind)) return true;
        return switch (kind) {
            case "transport_belt" -> belt(batch, pos, 1);
            case "fast_belt" -> belt(batch, pos, 2);
            case "express_belt" -> belt(batch, pos, 4);
            case "splitter" -> splitter(batch, pos);
            case "underground_belt" -> underground(batch, pos);
            case "inserter", "fast_inserter", "filter_inserter", "burner_inserter", "long_inserter", "stack_inserter" -> inserter(batch, pos, kind);
            case "roboport" -> robot(batch, pos);
            default -> false;
        };
    }

    private static boolean belt(FactorySession.Batch batch, BlockPos pos, int maximum) {
        BlockPos target = pos.offset(batch.facing(pos));
        for (int lane = 0; lane < 2; lane++) batch.moveBeltLane(pos, target, lane, maximum);
        batch.advanceBelt(pos, maximum);
        return true;
    }

    private static boolean splitter(FactorySession.Batch batch, BlockPos pos) {
        FactoryNodeState node = batch.node(pos);
        if (node == null) return true;
        Direction facing = batch.facing(pos);
        for (int lane = 0; lane < 2; lane++) {
            int policy = FactoryPorts.split(node, node.items.get(lane));
            Direction preferred = (policy < 0 ? (node.turn & (1 << lane)) == 0 : policy % 2 == 0) ? facing.rotateYCounterclockwise() : facing.rotateYClockwise();
            if (batch.moveBeltLane(pos, pos.offset(preferred), lane, 1) > 0
                    || policy < 2 && batch.moveBeltLane(pos, pos.offset(preferred.getOpposite()), lane, 1) > 0) { if (policy < 0) node.turn ^= 1 << lane; }
        }
        batch.advanceBelt(pos, 1);
        return true;
    }

    private static boolean underground(FactorySession.Batch batch, BlockPos pos) {
        Direction facing = batch.facing(pos);
        for (int distance = 1; distance <= UNDERGROUND_REACH; distance++) {
            if (!scan(batch)) return true;
            BlockPos candidate = pos.offset(facing, distance);
            if (!batch.world().isChunkLoaded(candidate) || !batch.world().isInBuildLimit(candidate)) return true;
            if (distance >= 2 && batch.kind(candidate).equals("underground_belt") && batch.facing(candidate) == facing) {
                for (int lane = 0; lane < 2; lane++) batch.moveBeltLane(pos, candidate, lane, 1);
                batch.advanceBelt(pos, 1);
                return true;
            }
        }
        // The last endpoint in a line releases its buffered cargo to the ordinary adjacent output.
        for (int lane = 0; lane < 2; lane++) batch.moveBeltLane(pos, pos.offset(facing), lane, 1);
        batch.advanceBelt(pos, 1);
        return true;
    }

    private static boolean inserter(FactorySession.Batch batch, BlockPos pos, String kind) {
        FactoryNodeState node = batch.node(pos);
        if (node == null) return true;
        if (node.job.equals(ARM)) {
            if (batch.world().getTime() < node.readyAt) return true;
            int held = 0; for (int slot : FactoryProduction.INPUT) held += node.items.get(slot).getCount();
            if (held == 0 || node.cursor == 0) { clearJob(node); return true; }
            if (node.cursor > 8) return true;
            BlockPos target;
            try { target = FactorySession.position(node.link); } catch (IllegalArgumentException invalid) { return true; }
            if (pos.getManhattanDistance(target) > 2 || !batch.world().isChunkLoaded(target)) return true;
            node.cursor -= batch.move(pos, target, Math.min(held, node.cursor), "");
            if (node.cursor == 0) clearJob(node);
            return true;
        }
        if (!node.job.isEmpty() || kind.equals("filter_inserter") && node.filter.isEmpty()) return true;
        // Player-supplied cargo is not silently assigned to a newly paid transport job.
        for (int slot : FactoryProduction.INPUT) if (!node.items.get(slot).isEmpty()) return true;
        Direction facing = batch.facing(pos);
        int reach = kind.equals("long_inserter") ? 2 : 1;
        BlockPos source = pos.offset(FactoryPorts.side(node, facing, true), reach), target = pos.offset(FactoryPorts.side(node, facing, false), reach);
        int maximum = kind.equals("stack_inserter") ? 8 : kind.equals("fast_inserter") ? 4 : 1;
        String filter = node.filter;
        var pickup = batch.planPickup(source, pos, target, maximum, filter);
        int count = pickup.amount();
        FactoryProduction.FuelPayment fuel = null;
        if (kind.equals("burner_inserter") && count > 0) fuel = FactoryProduction.payFuel(node, FactorySession.copy(node.items), count * 10);
        if (count > 0 && (kind.equals("burner_inserter") ? fuel != null : batch.spendEnergy(pos, Math.multiplyExact(count, 10)))) {
            if (fuel != null) { FactoryProduction.recordFuel(batch, node, fuel, count * 10); node.items = fuel.items(); node.energy = fuel.energy(); }
            int moved = batch.pickup(source, pos, pickup, filter);
            if (moved != count) throw new IllegalStateException("Inserter transfer changed after its energy preflight");
            node.job = ARM; node.link = FactorySession.key("node", target); node.cursor = moved;
            int duration = kind.equals("fast_inserter") ? 5 : kind.equals("long_inserter") || kind.equals("stack_inserter") || kind.equals("burner_inserter") ? 30 : 20;
            node.readyAt = Math.addExact(Math.max(0, batch.world().getTime()), duration);
        }
        return true;
    }

    private static boolean robot(FactorySession.Batch batch, BlockPos pos) {
        FactoryNodeState node = batch.node(pos);
        if (node == null || !hasRobot(node)) return true;
        FactoryRobotNetwork.Network network = FactoryRobotNetwork.resolve(batch, pos);
        if (network == null) return true;
        if (node.job.startsWith(DELIVER)) return deliver(batch, pos, node, network);
        if (!node.job.isEmpty() && !node.job.startsWith(SEARCH)) return true;
        // Untracked player-supplied cargo is never mistaken for a newly paid flight.
        if (hasCargo(node)) return true;
        List<BlockPos> known = batch.knownNodes();
        ScanCounter scans = new ScanCounter();
        if (node.job.isEmpty()) {
            var request = FactoryChestRoles.select(batch, pos, node, network, known);
            if (request == null) return true;
            Target target = new Target(request.position(), request.identity(), request.item());
            node.link = target.encode();
            node.job = SEARCH + target.filter;
            node.readyAt = 0;
            batch.scanCursor(pos, node, 0);
        }
        Target target = target(batch, node, SEARCH);
        if (target == null) {
            // An unloaded receiver is a wait; a removed/reconfigured receiver cancels only the empty job.
            if (!targetUnloaded(batch, node.link)) clearJob(node);
            return true;
        }
        if (!network.covers(target.pos)) { clearJob(node); return true; }
        int attempts = Math.min(ROBOT_SCAN_LIMIT, known.size() * FactoryChestRoles.PRIORITIES);
        for (int i = 0; i < attempts; i++) {
            if (!scans.acquire(batch)) break;
            int search = Math.floorMod(batch.scanCursor(pos, node), known.size() * FactoryChestRoles.PRIORITIES);
            int priority = search / known.size();
            BlockPos provider = known.get(search % known.size());
            batch.scanCursor(pos, node, (search + 1) % (known.size() * FactoryChestRoles.PRIORITIES));
            if (network.covers(provider) && batch.world().isChunkLoaded(provider)
                    && FactoryChestRoles.supplier(batch.kind(provider), batch.kind(target.pos), priority)) {
                var pickup = batch.planPickup(provider, pos, target.pos, ROBOT_CARGO, target.filter);
                int amount = pickup.amount();
                if (amount > 0) {
                    if (!batch.spendEnergy(pos, ROBOT_ENERGY)) return true;
                    int moved = batch.pickup(provider, pos, pickup, target.filter);
                    if (moved != amount) throw new IllegalStateException("Robot pickup changed after its energy preflight");
                    long distance = network.distance(provider).orElseThrow() + network.distance(target.pos).orElseThrow();
                    node.readyAt = Math.addExact(Math.max(0, batch.world().getTime()),
                            Math.max(20L, Math.multiplyExact(distance, ROBOT_TICKS_PER_BLOCK)));
                    node.job = DELIVER + target.filter;
                    node.cursor = moved; // Reserved flight quantity; later player inserts are not free cargo.
                    FactoryChestRoles.dispatched(batch, node);
                    return true;
                }
            }
            // An unsupplied receiver cannot monopolize the port forever; the next search rotates onward.
            if (search + 1 == known.size() * FactoryChestRoles.PRIORITIES) { clearJob(node); break; }
        }
        return true;
    }

    private static boolean deliver(FactorySession.Batch batch, BlockPos pos, FactoryNodeState node, FactoryRobotNetwork.Network network) {
        String filter = node.job.substring(DELIVER.length());
        if (filter.isEmpty()) return true;
        if (!hasCargo(node, filter) || node.cursor == 0) { clearJob(node); return true; }
        if (node.cursor > ROBOT_CARGO) return true;
        if (batch.world().getTime() < node.readyAt) return true;
        Target target = target(batch, node, DELIVER);
        // Replacing the receiver cannot redirect an already reserved flight to a new inventory.
        // The exact cargo stays recoverable in the port while its original destination is unavailable.
        if (target == null || !network.covers(target.pos)) return true;
        node.cursor -= batch.move(pos, target.pos, node.cursor, filter);
        if (node.cursor == 0 || !hasCargo(node, filter)) clearJob(node);
        return true;
    }

    private static Target findRequester(FactorySession.Batch batch, BlockPos origin, FactoryNodeState port,
                                        List<BlockPos> known, ScanCounter scans, FactoryRobotNetwork.Network network) {
        int attempts = Math.min(ROBOT_SCAN_LIMIT, known.size());
        for (int i = 0; i < attempts; i++) {
            if (!scans.acquire(batch)) return null;
            BlockPos candidate = next(known, port, batch, origin);
            if (!network.covers(candidate) || !batch.world().isChunkLoaded(candidate)
                    || !batch.kind(candidate).equals("requester_chest")) continue;
            FactoryNodeState receiver = batch.node(candidate);
            if (receiver == null || receiver.filter.isEmpty()) continue;
            return new Target(candidate, receiver.identity, receiver.filter);
        }
        return null;
    }

    private record Target(BlockPos pos, String identity, String filter) {
        private String encode() { return FactorySession.key("node", pos) + "#" + identity; }
    }

    private static Target target(FactorySession.Batch batch, FactoryNodeState port, String stage) {
        int split = port.link.indexOf('#');
        if (split < 0 || !port.job.startsWith(stage)) return null;
        try {
            BlockPos pos = FactorySession.position(port.link.substring(0, split));
            String identity = port.link.substring(split + 1);
            if (!UUID.fromString(identity).toString().equals(identity) || !batch.world().isChunkLoaded(pos)) return null;
            FactoryNodeState receiver = batch.node(pos);
            String filter = port.job.substring(stage.length());
            if (receiver == null || filter.isEmpty()
                    || !receiver.identity.equals(identity) || !FactoryChestRoles.receiver(batch.kind(pos), receiver, filter)) return null;
            return new Target(pos, identity, filter);
        } catch (IllegalArgumentException ignored) { return null; }
    }

    private static boolean targetUnloaded(FactorySession.Batch batch, String link) {
        int split = link.indexOf('#');
        if (split < 0) return false;
        try { return !batch.world().isChunkLoaded(FactorySession.position(link.substring(0, split))); }
        catch (IllegalArgumentException ignored) { return false; }
    }

    private static BlockPos next(List<BlockPos> known, FactoryNodeState node, FactorySession.Batch batch, BlockPos pos) {
        int index = Math.floorMod(batch.scanCursor(pos, node), known.size());
        batch.scanCursor(pos, node, (index + 1) % known.size());
        return known.get(index);
    }

    private static boolean hasRobot(FactoryNodeState node) {
        for (int slot = 18; slot < 27; slot++) if (id(node.items.get(slot)).equals(ROBOT)) return true;
        return false;
    }

    private static boolean hasCargo(FactoryNodeState node) {
        for (int slot = 0; slot < 9; slot++) {
            if (!node.items.get(slot).isEmpty()) return true;
        }
        return false;
    }

    private static boolean hasCargo(FactoryNodeState node, String filter) {
        for (int slot = 0; slot < 9; slot++) if (id(node.items.get(slot)).equals(filter)) return true;
        return false;
    }

    private static String id(ItemStack item) { return item.isEmpty() ? "" : Registries.ITEM.getId(item.getItem()).toString(); }
    private static boolean near(BlockPos first, BlockPos second) { return distance(first, second) <= ROBOT_RADIUS; }
    private static long distance(BlockPos first, BlockPos second) {
        return Math.abs((long) first.getX() - second.getX()) + Math.abs((long) first.getY() - second.getY())
                + Math.abs((long) first.getZ() - second.getZ());
    }
    private static boolean scan(FactorySession.Batch batch) {
        return batch.runtime == null || batch.runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL);
    }
    private static final class ScanCounter {
        private int scanned;
        private boolean acquire(FactorySession.Batch batch) {
            if (scanned == ROBOT_SCAN_LIMIT || !scan(batch)) return false;
            scanned++; return true;
        }
    }
    private static void clearJob(FactoryNodeState node) { node.job = ""; node.link = ""; node.readyAt = 0; }
}
