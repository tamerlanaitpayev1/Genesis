package dev.genesis.fabric.industry;

import com.mojang.serialization.MapCodec;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;

/** A directional transfer segment. Transfers run in the bounded server scheduler. */
public final class ConveyorBlock extends IndustryDirectionalBlock {
    public static final MapCodec<ConveyorBlock> CODEC = createCodec(ConveyorBlock::new);
    private static final VoxelShape SHAPE = createCuboidShape(0, 0, 0, 16, 4, 16);

    public ConveyorBlock(Settings settings) {
        super(settings);
    }

    @Override
    protected MapCodec<ConveyorBlock> getCodec() {
        return CODEC;
    }

    @Override
    protected VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return SHAPE;
    }
}
