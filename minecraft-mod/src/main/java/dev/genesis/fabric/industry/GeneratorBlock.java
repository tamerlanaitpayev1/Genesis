package dev.genesis.fabric.industry;

import com.mojang.serialization.MapCodec;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.util.math.BlockPos;

/** Ordinary static model; its unticked block entity stores only placement identity. */
public final class GeneratorBlock extends IndustryDirectionalBlock implements BlockEntityProvider {
    public static final MapCodec<GeneratorBlock> CODEC = createCodec(GeneratorBlock::new);

    public GeneratorBlock(Settings settings) {
        super(settings);
    }

    @Override
    protected MapCodec<GeneratorBlock> getCodec() {
        return CODEC;
    }

    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return new GeneratorBlockEntity(pos, state);
    }
}
