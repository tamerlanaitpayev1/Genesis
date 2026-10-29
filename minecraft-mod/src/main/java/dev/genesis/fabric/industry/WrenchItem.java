package dev.genesis.fabric.industry;

import net.minecraft.block.Block;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.item.tooltip.TooltipType;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.Formatting;

import java.util.List;

/** Rotates the existing block state without replacing its placement identity or inventory. */
public final class WrenchItem extends Item {
    public WrenchItem(Settings settings) {
        super(settings);
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        var world = context.getWorld();
        var pos = context.getBlockPos();
        var state = world.getBlockState(pos);
        if (!(state.getBlock() instanceof IndustryDirectionalBlock)
                && !(state.getBlock() instanceof dev.genesis.fabric.factory.FactoryNodeBlock)) return ActionResult.PASS;
        var player = context.getPlayer();
        if (player == null || !player.canModifyBlocks() || !world.canPlayerModifyAt(player, pos)) return ActionResult.FAIL;
        if (world.isClient) return ActionResult.SUCCESS;
        if (!world.setBlockState(pos, state.rotate(BlockRotation.CLOCKWISE_90), Block.NOTIFY_ALL)) return ActionResult.FAIL;
        context.getStack().damage(1, player, LivingEntity.getSlotForHand(context.getHand()));
        return ActionResult.CONSUME;
    }

    @Override
    public void appendTooltip(ItemStack stack, TooltipContext context, List<Text> tooltip, TooltipType type) {
        tooltip.add(Text.translatable("item.genesis.wrench.tooltip").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("item.genesis.wrench.durability").formatted(Formatting.DARK_GRAY));
    }
}
