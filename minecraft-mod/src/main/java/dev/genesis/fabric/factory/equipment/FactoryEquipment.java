package dev.genesis.fabric.factory.equipment;

import dev.genesis.fabric.factory.FactorySession;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;

/** Charger input and battery components are edited inside one normal factory WAL, before the player withdraws the item. */
public final class FactoryEquipment {
    public static final int CHARGE_PER_CYCLE = 1000;
    private FactoryEquipment() { }
    public static boolean process(FactorySession.Batch batch, BlockPos pos) {
        if (!batch.kind(pos).equals("equipment_charger")) return false;
        var node = batch.node(pos); if (node == null || node.readyAt > batch.world().getTime()) return true;
        Candidate selected = selectInput(node.items);
        if (selected == null) return true;
        ItemStack input = selected.stack();
        boolean electricTool = selected.electricTool();
        try {
            int charge = selected.charge();
            int capacity = electricTool ? ElectricToolData.CAPACITY : EquipmentData.CAPACITY;
            // Refuse to charge against a blocked output, retaining every exact component in its original slot.
            int output = -1;
            for (int i = 9; i < 18; i++) if (node.items.get(i).isEmpty()) { output = i; break; }
            if (output < 0) return true;
            if (charge == capacity) {
                node.items.set(output, input.copy()); node.items.set(selected.slot(), ItemStack.EMPTY); node.readyAt = batch.world().getTime() + 20; batch.operation(); return true;
            }
            int amount = Math.min(CHARGE_PER_CYCLE, capacity - charge);
            ItemStack charged = input.copy();
            if (electricTool) ElectricToolData.charge(charged, charge + amount);
            else EquipmentData.charge(charged, charge + amount);
            if (!batch.spendEnergy(pos, amount)) return true;
            node.items.set(selected.slot(), charged); node.readyAt = batch.world().getTime() + 20; batch.operation();
        } catch (IllegalArgumentException invalid) { /* Malformed player components stay untouched and consume no energy. */ }
        return true;
    }

    /** Nine actual input slots, one selected item per cycle; unrelated/corrupt stacks are left untouched. */
    private static Candidate selectInput(java.util.List<ItemStack> items) {
        for (int slot = 0; slot < 9; slot++) {
            ItemStack input = items.get(slot);
            boolean electricTool = ElectricToolData.tool(input);
            if (!electricTool && !EquipmentData.armor(input)) continue;
            try {
                if (!electricTool) EquipmentData.modules(input);
                int charge = electricTool ? ElectricToolData.charge(input) : EquipmentData.charge(input);
                return new Candidate(slot, input, electricTool, charge);
            } catch (IllegalArgumentException invalid) { /* A bad earlier slot cannot hide a later valid item. */ }
        }
        return null;
    }

    private record Candidate(int slot, ItemStack stack, boolean electricTool, int charge) { }
}
