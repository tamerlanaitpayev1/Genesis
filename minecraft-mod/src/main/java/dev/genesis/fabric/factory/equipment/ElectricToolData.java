package dev.genesis.fabric.factory.equipment;

import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import java.util.Set;

/** Charge belongs to the actual single tool stack, including when it is dropped or stored. */
public final class ElectricToolData {
    public static final String KEY = "GenesisElectricTool";
    public static final int CAPACITY = 10_000, BLOCK_COST = 100;
    private ElectricToolData() { }

    public static boolean tool(ItemStack stack) {
        return !stack.isEmpty() && stack.getCount() == 1 && stack.getItem() instanceof ElectricToolItem;
    }

    public static int charge(ItemStack stack) {
        if (!tool(stack)) throw new IllegalArgumentException("Expected one electric tool");
        NbtCompound root = stack.getOrDefault(DataComponentTypes.CUSTOM_DATA, NbtComponent.DEFAULT).getNbt();
        if (!root.contains(KEY)) return 0;
        if (!root.contains(KEY, NbtElement.COMPOUND_TYPE)) throw new IllegalArgumentException("Invalid electric tool data");
        NbtCompound data = root.getCompound(KEY);
        if (!data.getKeys().equals(Set.of("version", "charge")) || !data.contains("version", NbtElement.INT_TYPE)
                || !data.contains("charge", NbtElement.INT_TYPE) || data.getInt("version") != 1
                || data.getInt("charge") < 0 || data.getInt("charge") > CAPACITY)
            throw new IllegalArgumentException("Invalid electric tool charge");
        return data.getInt("charge");
    }

    public static void charge(ItemStack stack, int charge) {
        if (!tool(stack) || charge < 0 || charge > CAPACITY) throw new IllegalArgumentException("Invalid electric tool charge");
        charge(stack); // Corrupt energy is rejected, never silently reset by the charger.
        NbtComponent.set(DataComponentTypes.CUSTOM_DATA, stack, root -> {
            var data = new NbtCompound(); data.putInt("version", 1); data.putInt("charge", charge); root.put(KEY, data);
        });
    }

    public static boolean ready(ItemStack stack) {
        try { return charge(stack) >= BLOCK_COST; }
        catch (IllegalArgumentException invalid) { return false; }
    }

    public static boolean spendBlock(ItemStack stack) {
        int charge = charge(stack);
        if (charge < BLOCK_COST) return false;
        charge(stack, charge - BLOCK_COST); return true;
    }
}
