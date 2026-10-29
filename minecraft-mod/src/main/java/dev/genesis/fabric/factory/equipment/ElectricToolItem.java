package dev.genesis.fabric.factory.equipment;

import net.minecraft.block.BlockState;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ToolMaterials;
import net.minecraft.item.tooltip.TooltipType;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import java.util.List;

/** One ordinary player block break at a time: vanilla permissions, loot tables and Fabric callbacks remain in charge. */
public final class ElectricToolItem extends Item {
    public ElectricToolItem(boolean chainsaw, Settings settings) {
        super(settings.maxCount(1).component(DataComponentTypes.TOOL,
                ToolMaterials.IRON.createComponent(chainsaw ? BlockTags.AXE_MINEABLE : BlockTags.PICKAXE_MINEABLE)));
    }

    @Override public boolean canMine(BlockState state, World world, BlockPos pos, PlayerEntity player) {
        ItemStack stack = player.getMainHandStack();
        return stack.getItem() == this && ElectricToolData.ready(stack) && !state.isAir()
                && world.isChunkLoaded(pos) && world.isInBuildLimit(pos) && world.canPlayerModifyAt(player, pos)
                && state.getHardness(world, pos) >= 0
                && (!state.isToolRequired() || super.isCorrectForDrops(stack, state));
    }

    @Override public float getMiningSpeed(ItemStack stack, BlockState state) {
        if (!ElectricToolData.ready(stack)) return 0;
        float speed = super.getMiningSpeed(stack, state);
        return speed > 1 ? speed * 1.5f : speed;
    }

    @Override public boolean isCorrectForDrops(ItemStack stack, BlockState state) {
        return ElectricToolData.ready(stack) && super.isCorrectForDrops(stack, state);
    }

    @Override public boolean postMine(ItemStack stack, World world, BlockState state, BlockPos pos, LivingEntity miner) {
        // Vanilla calls this after removal, even if removal failed. Failed/protected work must not be billed.
        if (world.isClient || state.isAir() || world.getBlockState(pos).equals(state)) return false;
        try {
            if (!ElectricToolData.spendBlock(stack)) return false;
            if (miner instanceof PlayerEntity player) player.getInventory().markDirty();
            return true;
        } catch (IllegalArgumentException invalid) { return false; }
    }

    @Override public boolean isItemBarVisible(ItemStack stack) { return true; }
    @Override public int getItemBarStep(ItemStack stack) {
        try { return Math.round(13f * ElectricToolData.charge(stack) / ElectricToolData.CAPACITY); }
        catch (IllegalArgumentException invalid) { return 0; }
    }
    @Override public int getItemBarColor(ItemStack stack) { return 0x4AC7DB; }
    @Override public void appendTooltip(ItemStack stack, TooltipContext context, List<Text> tooltip, TooltipType type) {
        super.appendTooltip(stack, context, tooltip, type);
        try {
            tooltip.add(Text.translatable("item.genesis.powered_tool.charge", ElectricToolData.charge(stack), ElectricToolData.CAPACITY).formatted(Formatting.AQUA));
            tooltip.add(Text.translatable("item.genesis.powered_tool.hint", ElectricToolData.BLOCK_COST).formatted(Formatting.GRAY));
        } catch (IllegalArgumentException invalid) {
            tooltip.add(Text.translatable("item.genesis.powered_tool.invalid").formatted(Formatting.RED));
        }
    }
}
