package dev.genesis.fabric.factory.vehicle;

import net.minecraft.item.Item;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.ActionResult;
import net.minecraft.util.math.BlockPos;

/** Placement consumes one ordinary chassis only after the real entity is accepted by the world. */
public final class VehiclePlacementItem extends Item {
    public VehiclePlacementItem(Settings settings) { super(settings.maxCount(1)); }
    @Override public ActionResult useOnBlock(ItemUsageContext context) {
        if (context.getWorld().isClient) return ActionResult.SUCCESS;
        if (!(context.getWorld() instanceof ServerWorld world) || context.getPlayer() == null) return ActionResult.PASS;
        BlockPos feet = context.getBlockPos().offset(context.getSide());
        var vehicle = new GroundVehicleEntity(VehicleContent.VEHICLE, world);
        vehicle.setPosition(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5);
        vehicle.setYaw(context.getPlayerYaw());
        if (context.getStack().contains(net.minecraft.component.DataComponentTypes.CUSTOM_NAME))
            vehicle.setCustomName(context.getStack().get(net.minecraft.component.DataComponentTypes.CUSTOM_NAME));
        if (!VehicleRuntime.driveable(world, vehicle, feet) || !world.isSpaceEmpty(vehicle, vehicle.getBoundingBox())) return ActionResult.FAIL;
        if (!world.spawnEntity(vehicle)) return ActionResult.FAIL;
        if (!context.getPlayer().isCreative()) context.getStack().decrement(1);
        return ActionResult.CONSUME;
    }
}
