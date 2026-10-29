package dev.genesis.fabric.factory;

import com.mojang.serialization.MapCodec;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.HorizontalFacingBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.state.StateManager;
import net.minecraft.util.ItemScatterer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;

/** Static model and unticked inventory; the shared factory scheduler performs bounded work. */
public final class FactoryNodeBlock extends HorizontalFacingBlock implements BlockEntityProvider {
    public static final MapCodec<FactoryNodeBlock> CODEC = createCodec(FactoryNodeBlock::new);
    public FactoryNodeBlock(Settings settings) {
        super(settings);
        setDefaultState(stateManager.getDefaultState().with(FACING, Direction.NORTH));
    }
    @Override protected MapCodec<FactoryNodeBlock> getCodec() { return CODEC; }
    @Override protected void appendProperties(StateManager.Builder<Block, BlockState> builder) { builder.add(FACING); }
    @Override public BlockState getPlacementState(ItemPlacementContext context) {
        return getDefaultState().with(FACING, context.getHorizontalPlayerFacing());
    }
    @Override public BlockEntity createBlockEntity(BlockPos pos, BlockState state) { return new FactoryNodeEntity(pos, state); }
    @Override protected boolean hasComparatorOutput(BlockState state) { return true; }
    @Override protected int getComparatorOutput(BlockState state, World world, BlockPos pos) {
        // A saved belt can still hold stacks of 64 while new insertions are capped at eight.
        // Vanilla's fullness formula may then exceed the redstone range.
        return Math.min(15, net.minecraft.screen.ScreenHandler.calculateComparatorOutput(world.getBlockEntity(pos)));
    }
    @Override protected net.minecraft.util.shape.VoxelShape getOutlineShape(BlockState state, net.minecraft.world.BlockView world,
            BlockPos pos, net.minecraft.block.ShapeContext context) {
        String kind = FactoryContent.kind(state);
        if (FactorySession.isBelt(kind)) return Block.createCuboidShape(0, 0, 0, 16, 4, 16);
        if (kind.contains("inserter")) return state.get(FACING).getAxis() == Direction.Axis.X
                ? Block.createCuboidShape(0, 0, 4, 16, 12, 12) : Block.createCuboidShape(4, 0, 0, 12, 12, 16);
        if (kind.equals("power_pole")) return state.get(FACING).getAxis() == Direction.Axis.X
                ? Block.createCuboidShape(5, 0, 2, 11, 16, 14) : Block.createCuboidShape(2, 0, 5, 14, 16, 11);
        if (kind.equals("pipe") || FactoryVoltage.isCable(kind)) return net.minecraft.util.shape.VoxelShapes.union(
                Block.createCuboidShape(5, 5, 0, 11, 11, 16), Block.createCuboidShape(0, 5, 5, 16, 11, 11), Block.createCuboidShape(5, 0, 5, 11, 16, 11));
        return net.minecraft.util.shape.VoxelShapes.fullCube();
    }
    @Override protected void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState previous, boolean notify) {
        super.onBlockAdded(state, world, pos, previous, notify);
        if (!previous.isOf(this) && world instanceof ServerWorld server) {
            FactoryRuntime.placed(server, pos);
            if (FactoryContent.kind(state).equals("train_station")) dev.genesis.fabric.factory.rail.RailRuntime.placed(server, pos);
        }
    }
    @Override protected void onStateReplaced(BlockState state, World world, BlockPos pos, BlockState next, boolean moved) {
        // Converter ports and other directional connections depend on facing even when the block
        // identity/inventory is retained by a wrench rotation.
        if ((!state.isOf(next.getBlock()) || state.get(FACING) != next.get(FACING))
                && world instanceof ServerWorld server) FactoryRuntime.topologyChanged(server);
        if (!state.isOf(next.getBlock()) && world.getBlockEntity(pos) instanceof FactoryNodeEntity node) {
            ItemScatterer.spawn(world, pos, node);
            world.updateComparators(pos, this);
        }
        super.onStateReplaced(state, world, pos, next, moved);
    }
}
