package dev.genesis.fabric.live;

import dev.genesis.core.mechanics.MechanicalNetwork;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/** Sawmill-facing view of the physical transmission component. Every call observes the world afresh. */
public final class LiveSawmill {
    public static final long WATER_CAPACITY = MechanicalNetwork.WATER_CAPACITY;
    public static final long SAWMILL_LOAD = MechanicalNetwork.SAWMILL_LOAD;

    private LiveSawmill() { }

    public record Report(boolean assembled, boolean powered, long capacity, long load, String reason,
                         int nodes, int sources, int machines, boolean complete) { }

    /**
     * Supports the original flowing-water--stonecutter--oak-shaft layout and longer connected shafts,
     * gearboxes and consumers. The controller must recheck before work and the journaled conversion.
     */
    public static Report inspect(ServerWorld world, BlockPos position) {
        var observation = LiveMechanicalNetwork.inspect(world, position);
        var network = observation.network();
        return new Report(network.assembled(), network.powered(), network.capacity(), network.load(), observation.reason(),
                network.connected().size(), network.sourceCells().size(), network.machines().size(), network.complete());
    }
}
