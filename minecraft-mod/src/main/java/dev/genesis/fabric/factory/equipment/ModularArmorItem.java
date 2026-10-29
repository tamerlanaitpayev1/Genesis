package dev.genesis.fabric.factory.equipment;

import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ArmorItem;
import net.minecraft.item.ArmorMaterials;
import net.minecraft.item.ItemStack;
import net.minecraft.item.tooltip.TooltipType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.world.World;
import java.util.List;

/** Ordinary iron-material chest armor with paid modules stored as real nested items. */
public final class ModularArmorItem extends ArmorItem {
    public ModularArmorItem(Settings settings) { super(ArmorMaterials.IRON, Type.CHESTPLATE, settings.maxDamage(480)); }
    @Override public TypedActionResult<ItemStack> use(World world, PlayerEntity player, Hand hand) {
        if (!player.isSneaking() || hand != Hand.MAIN_HAND) return super.use(world, player, hand);
        ItemStack armor = player.getMainHandStack();
        if (world.isClient) return TypedActionResult.success(armor);
        try {
            EquipmentData.charge(armor); var slots = EquipmentData.modules(armor); ItemStack held = player.getOffHandStack();
            if (!held.isEmpty()) {
                String module = EquipmentData.module(held);
                if (module.isEmpty()) throw new IllegalArgumentException("Use one plain Genesis equipment module in the offhand");
                int empty = -1;
                for (int i = 0; i < slots.size(); i++) {
                    if (EquipmentData.module(slots.get(i)).equals(module)) throw new IllegalArgumentException("This module is already installed");
                    if (slots.get(i).isEmpty() && empty < 0) empty = i;
                }
                if (empty < 0) throw new IllegalArgumentException("All three module slots are occupied");
                slots.set(empty, held.copyWithCount(1)); var component = ContainerComponent.fromStacks(slots);
                armor.set(DataComponentTypes.CONTAINER, component); held.decrement(1);
            } else {
                int selected = -1;
                for (int i = slots.size() - 1; i >= 0; i--) if (!slots.get(i).isEmpty()) { selected = i; break; }
                if (selected < 0) throw new IllegalArgumentException("No installed modules");
                ItemStack removed = slots.get(selected).copy();
                boolean room = player.getInventory().main.stream().anyMatch(stack -> stack.isEmpty()
                        || ItemStack.areItemsAndComponentsEqual(stack, removed) && stack.getCount() < Math.min(64, stack.getMaxCount()));
                if (!room) throw new IllegalArgumentException("Make one inventory slot available before removing a module");
                slots.set(selected, ItemStack.EMPTY); var component = ContainerComponent.fromStacks(slots);
                if (!player.getInventory().insertStack(removed)) throw new IllegalStateException("Inventory rejected the module");
                armor.set(DataComponentTypes.CONTAINER, component);
            }
            player.getInventory().markDirty(); return TypedActionResult.success(armor);
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            player.sendMessage(Text.literal(invalid.getMessage()), true); return TypedActionResult.fail(armor);
        }
    }
    @Override public void appendTooltip(ItemStack stack, TooltipContext context, List<Text> tooltip, TooltipType type) {
        super.appendTooltip(stack, context, tooltip, type);
        try {
            tooltip.add(Text.translatable("item.genesis.modular_armor.charge", EquipmentData.charge(stack), EquipmentData.CAPACITY).formatted(Formatting.AQUA));
            for (ItemStack module : EquipmentData.modules(stack)) if (!module.isEmpty()) tooltip.add(Text.literal("+ ").append(module.getName()).formatted(Formatting.GRAY));
            tooltip.add(Text.translatable("item.genesis.modular_armor.configure").formatted(Formatting.DARK_GRAY));
        } catch (IllegalArgumentException invalid) { tooltip.add(Text.translatable("item.genesis.modular_armor.invalid").formatted(Formatting.RED)); }
    }
}
