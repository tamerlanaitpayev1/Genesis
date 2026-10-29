package dev.genesis.fabric.live;

import dev.genesis.core.agent.WorldAgentProtocol.Position;
import dev.genesis.core.agent.WorldAgentProtocol.SeenBlock;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/** Bounded local sensing. No container contents, world index, other minds or chunk loading. */
final class LiveAgentView {
    static final int MAX_TARGETS = 64;
    static final double RANGE = 6;
    private LiveAgentView() { }

    static List<Position> nearby(LiveResident entity) {
        List<BlockPos> positions = new ArrayList<>();
        BlockPos origin = entity.getBlockPos();
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) for (int y = -1; y <= 1; y++)
            positions.add(origin.add(x, y, z));
        positions.sort(Comparator.comparingDouble(pos -> pos.getSquaredDistance(origin)));
        return positions.stream().limit(MAX_TARGETS).map(LiveAgentView::position).toList();
    }

    static List<SeenBlock> observe(ServerWorld world, LiveResident entity, List<Position> targets) {
        if (targets == null || targets.size() > MAX_TARGETS) throw new IllegalArgumentException("At most 64 observation targets");
        List<SeenBlock> result = new ArrayList<>();
        var unique = new java.util.LinkedHashSet<>(targets);
        if (unique.contains(null)) throw new IllegalArgumentException("Null observation target");
        for (Position point : unique) {
            BlockPos pos = block(point);
            // near() checks loaded chunks along the entire ray before inspecting visibility.
            if (!world.isInBuildLimit(pos) || !world.isChunkLoaded(pos) || !entity.near(pos, RANGE)) continue;
            var state = world.getBlockState(pos);
            var properties = new LinkedHashMap<String, String>();
            state.getEntries().forEach((key, value) -> properties.put(key.getName(), value.toString()));
            result.add(new SeenBlock(point, Registries.BLOCK.getId(state.getBlock()).toString(), properties));
        }
        return List.copyOf(result);
    }

    static BlockPos block(Position position) { return new BlockPos(position.x(), position.y(), position.z()); }
    static Position position(BlockPos pos) { return new Position(pos.getX(), pos.getY(), pos.getZ()); }
}
