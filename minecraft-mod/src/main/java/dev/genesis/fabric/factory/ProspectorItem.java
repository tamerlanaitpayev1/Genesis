package dev.genesis.fabric.factory;

import net.minecraft.entity.EquipmentSlot;
import net.minecraft.item.Item;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;

/** A paid, wearing field tool. Inspection never manufactures or reserves mined resources. */
public final class ProspectorItem extends Item {
    public ProspectorItem(Settings settings){super(settings.maxDamage(128));}
    @Override public ActionResult useOnBlock(ItemUsageContext context){
        if(context.getWorld().isClient())return ActionResult.SUCCESS;
        if(!(context.getPlayer() instanceof ServerPlayerEntity player)||!FactorySurvey.start(player,context.getBlockPos()))return ActionResult.FAIL;
        context.getStack().damage(1,player,context.getHand()==Hand.MAIN_HAND?EquipmentSlot.MAINHAND:EquipmentSlot.OFFHAND);
        return ActionResult.SUCCESS;
    }
}
