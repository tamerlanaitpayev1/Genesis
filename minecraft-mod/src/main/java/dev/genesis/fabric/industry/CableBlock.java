package dev.genesis.fabric.industry;

import com.mojang.serialization.MapCodec;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;

/** Static six-way cable junction: no entity, per-block ticker, or neighbor propagation. */
public final class CableBlock extends Block {
    public static final MapCodec<CableBlock> CODEC = createCodec(CableBlock::new);
    private static final VoxelShape SHAPE = VoxelShapes.union(
            createCuboidShape(0, 6, 6, 16, 10, 10),
            createCuboidShape(6, 0, 6, 10, 16, 10),
            createCuboidShape(6, 6, 0, 10, 10, 16));

    public CableBlock(Settings settings) {
        super(settings);
    }

    @Override
    protected MapCodec<CableBlock> getCodec() {
        return CODEC;
    }

    @Override
    protected VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return SHAPE;
    }
}
