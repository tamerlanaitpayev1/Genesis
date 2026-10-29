package dev.genesis.fabric.factory.equipment;

import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ContainerComponent;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.registry.Registries;
import net.minecraft.util.collection.DefaultedList;
import java.util.HashSet;
import java.util.Set;

/** Native ItemStack components own charge and the actual three module items. No player UUID ledger is required. */
public final class EquipmentData {
    public static final int CAPACITY = 10_000, SLOTS = 3;
    public static final String KEY = "GenesisEquipment";
    public static final String SHIELD = "genesis:energy_shield_module", SPEED = "genesis:exoskeleton_module", VISION = "genesis:night_vision_module";
    private static final Set<String> MODULES = Set.of(SHIELD, SPEED, VISION);
    private EquipmentData() { }
    public static boolean armor(ItemStack stack) { return !stack.isEmpty() && stack.getCount() == 1 && stack.getItem() instanceof ModularArmorItem; }
    public static String module(ItemStack stack) {
        if (stack.isEmpty()) return "";
        String id = Registries.ITEM.getId(stack.getItem()).toString();
        return MODULES.contains(id) && ItemStack.areItemsAndComponentsEqual(stack, new ItemStack(stack.getItem())) ? id : "";
    }
    public static int charge(ItemStack armor) {
        if (!armor(armor)) throw new IllegalArgumentException("Expected one modular armor item");
        NbtCompound root = armor.getOrDefault(DataComponentTypes.CUSTOM_DATA, NbtComponent.DEFAULT).getNbt();
        if (!root.contains(KEY)) return 0;
        if (!root.contains(KEY, NbtElement.COMPOUND_TYPE)) throw new IllegalArgumentException("Invalid equipment data");
        NbtCompound data = root.getCompound(KEY);
        if (!data.getKeys().equals(Set.of("version", "charge")) || !data.contains("version", NbtElement.INT_TYPE)
                || !data.contains("charge", NbtElement.INT_TYPE) || data.getInt("version") != 1
                || data.getInt("charge") < 0 || data.getInt("charge") > CAPACITY) throw new IllegalArgumentException("Invalid equipment charge");
        return data.getInt("charge");
    }
    public static void charge(ItemStack armor, int charge) {
        if (!armor(armor) || charge < 0 || charge > CAPACITY) throw new IllegalArgumentException("Invalid equipment charge");
        charge(armor); // Reject corrupt stored energy instead of silently resetting it.
        NbtComponent.set(DataComponentTypes.CUSTOM_DATA, armor, root -> {
            var data = new NbtCompound(); data.putInt("version", 1); data.putInt("charge", charge); root.put(KEY, data);
        });
    }
    public static boolean spend(ItemStack armor, int amount) {
        if (amount < 0) throw new IllegalArgumentException("Negative equipment cost");
        int charge = charge(armor); if (amount > charge) return false;
        if (amount > 0) charge(armor, charge - amount); return true;
    }
    public static DefaultedList<ItemStack> modules(ItemStack armor) {
        if (!armor(armor)) throw new IllegalArgumentException("Expected modular armor");
        var component = armor.getOrDefault(DataComponentTypes.CONTAINER, ContainerComponent.DEFAULT);
        var saved = component.stream().limit(SLOTS + 1L).toList();
        if (saved.size() > SLOTS) throw new IllegalArgumentException("Oversized module inventory");
        var result = DefaultedList.ofSize(SLOTS, ItemStack.EMPTY); var kinds = new HashSet<String>();
        for (int i = 0; i < saved.size(); i++) {
            ItemStack stack = saved.get(i); if (stack.isEmpty()) continue;
            String id = module(stack);
            if (id.isEmpty() || stack.getCount() != 1 || !kinds.add(id)) throw new IllegalArgumentException("Invalid or duplicate equipment module");
            result.set(i, stack.copy());
        }
        return result;
    }
    public static boolean has(ItemStack armor, String id) { return modules(armor).stream().anyMatch(stack -> module(stack).equals(id)); }
}
