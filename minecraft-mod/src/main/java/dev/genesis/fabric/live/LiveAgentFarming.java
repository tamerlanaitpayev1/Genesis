package dev.genesis.fabric.live;

import dev.genesis.core.production.ToolCatalog;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CropBlock;
import net.minecraft.block.SaplingBlock;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Exact locally observed farming primitives. No search, policy, mutation, growth tick, inventory access or loot roll. */
public final class LiveAgentFarming {
    public static final String WHEAT_SEEDS = "minecraft:wheat_seeds";
    public static final String BERRIES = "minecraft:sweet_berries";
    public static final String OAK_SAPLING = "minecraft:oak_sapling";

    private LiveAgentFarming() { }

    /** One exact block mutation and one paid material or tool-use obligation for the root's existing WAL. */
    public record Plan(LiveEcology.Change change, Map<String, Integer> itemCost, Map<String, Integer> toolWear) {
        public Plan {
            Objects.requireNonNull(change);
            itemCost = Map.copyOf(itemCost); toolWear = Map.copyOf(toolWear);
            if (itemCost.size() + toolWear.size() != 1
                    || itemCost.values().stream().anyMatch(value -> value != 1)
                    || toolWear.values().stream().anyMatch(value -> value != 1))
                throw new IllegalArgumentException("A farming primitive must pay exactly one item or one tool use");
        }
    }

    /**
     * Soil is the chosen solid block, with its air cell also observed. The equipped tool and remaining
     * uses must come from authoritative resident state, never from an agent's asserted inventory.
     * This is native hoe behaviour for ordinary dirt/grass/path and coarse dirt. Dry tilling is allowed:
     * farmland starts at native moisture zero; normal water, rain and random ticks determine its future.
     * Rooted dirt is deliberately unsupported here because its separate roots-drop path needs a loot plan.
     */
    public static Optional<Plan> planTill(ServerWorld world, BlockPos soil, String equippedHoe, int remainingUses,
                                         Set<BlockPos> observed, Set<BlockPos> excluded) {
        if (!knownPair(world, soil, observed, excluded) || equippedHoe == null) return Optional.empty();
        var tool = ToolCatalog.find(equippedHoe).filter(candidate -> candidate.kind() == ToolCatalog.Kind.HOE);
        if (tool.isEmpty() || remainingUses < 1 || remainingUses > tool.get().maxUses()) return Optional.empty();
        if (!world.getBlockState(soil.up()).isAir()) return Optional.empty();
        BlockState before = world.getBlockState(soil);
        BlockState after;
        if (before.isOf(Blocks.COARSE_DIRT)) after = Blocks.DIRT.getDefaultState();
        else if (before.isOf(Blocks.DIRT) || before.isOf(Blocks.GRASS_BLOCK) || before.isOf(Blocks.DIRT_PATH))
            after = Blocks.FARMLAND.getDefaultState();
        else return Optional.empty();
        if (!after.canPlaceAt(world, soil)) return Optional.empty();
        return Optional.of(new Plan(new LiveEcology.Change(soil, before, after), Map.of(), Map.of(equippedHoe, 1)));
    }

    /**
     * Soil is chosen explicitly; the plant goes into its observed air cell above. ownedPlainItems is the
     * count of this exact ordinary item in the worker's cargo. Native canPlaceAt supplies support/light
     * rules. The seed/berry/sapling is consumed only if the caller commits this fresh plan atomically.
     */
    public static Optional<Plan> planPlant(ServerWorld world, BlockPos soil, String itemId, int ownedPlainItems,
                                          Set<BlockPos> observed, Set<BlockPos> excluded) {
        if (!knownPair(world, soil, observed, excluded) || itemId == null || ownedPlainItems < 1) return Optional.empty();
        BlockPos plant = soil.up();
        BlockState before = world.getBlockState(plant);
        if (!before.isAir()) return Optional.empty();
        BlockState after = switch (itemId) {
            case WHEAT_SEEDS -> Blocks.WHEAT.getDefaultState().with(CropBlock.AGE, 0);
            case BERRIES -> Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 0);
            case OAK_SAPLING -> Blocks.OAK_SAPLING.getDefaultState().with(SaplingBlock.STAGE, 0);
            default -> null;
        };
        if (after == null || !after.canPlaceAt(world, plant)) return Optional.empty();
        return Optional.of(new Plan(new LiveEcology.Change(plant, before, after), Map.of(itemId, 1), Map.of()));
    }

    private static boolean knownPair(ServerWorld world, BlockPos soil, Set<BlockPos> observed, Set<BlockPos> excluded) {
        if (world == null || soil == null || observed == null || excluded == null || !world.isInBuildLimit(soil)) return false;
        BlockPos plant = soil.up();
        return permittedObservedCell(world, soil, observed, excluded) && permittedObservedCell(world, plant, observed, excluded);
    }

    private static boolean permittedObservedCell(ServerWorld world, BlockPos pos, Set<BlockPos> observed, Set<BlockPos> excluded) {
        // Membership and bounds precede all native block/light/support reads. No neighbor search is needed.
        return observed.contains(pos) && !excluded.contains(pos) && world.isInBuildLimit(pos)
                && world.getWorldBorder().contains(pos) && world.isChunkLoaded(pos)
                && !WorldMutationProtection.isProtected(world, pos);
    }
}
