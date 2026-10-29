package dev.genesis.fabric.industry;

import com.mojang.serialization.MapCodec;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.IntProperty;

/** New deposits only: eight finite pressure stages, no block entity or per-tick work. */
public final class OilReservoirBlock extends Block {
    public static final MapCodec<OilReservoirBlock> CODEC=createCodec(OilReservoirBlock::new);
    public static final IntProperty PRESSURE=IntProperty.of("pressure",1,8);
    public OilReservoirBlock(Settings settings){super(settings);setDefaultState(getStateManager().getDefaultState().with(PRESSURE,8));}
    @Override protected MapCodec<? extends Block> getCodec(){return CODEC;}
    @Override protected void appendProperties(StateManager.Builder<Block,BlockState> builder){builder.add(PRESSURE);}
    public static int yield(BlockState state){return state.get(PRESSURE)*125;}
    public static int remaining(BlockState state){int pressure=state.get(PRESSURE);return 125*pressure*(pressure+1)/2;}
}
