package dev.genesis.fabric.live;

import dev.genesis.core.exchange.StockpileExchange;
import dev.genesis.core.production.ToolCatalog;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.collection.DefaultedList;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Plans one exact stack transfer. Inventory mutation and persistence belong to LiveSettlement. */
public final class LiveItemExchange {
    private LiveItemExchange() { }

    public record Plan(String item, int amount, DefaultedList<ItemStack> stock,
                       DefaultedList<ItemStack> external) { }

    public static Optional<Plan> planImport(DefaultedList<ItemStack> stock, DefaultedList<ItemStack> external) {
        for (int slot = 0; slot < external.size(); slot++) {
            if (!acceptableImport(external.get(slot))) continue;
            var plan = plan(stock, external, true, slot, 0);
            if (plan.isPresent()) return plan;
        }
        return Optional.empty();
    }

    public static Optional<Plan> planExport(DefaultedList<ItemStack> stock, DefaultedList<ItemStack> external,
                                             String item, int reserve) {
        for (int slot = 0; slot < stock.size(); slot++) {
            ItemStack stack = stock.get(slot);
            if (stack.isEmpty() || !Registries.ITEM.getId(stack.getItem()).toString().equals(item)) continue;
            var plan = plan(stock, external, false, slot, reserve);
            if (plan.isPresent()) return plan;
        }
        return Optional.empty();
    }

    /** Cargo is counted by item ID, so do not admit variants whose components residents cannot retain. */
    public static boolean acceptableImport(ItemStack stack) {
        if (stack.isEmpty() || !StockpileExchange.supportedItems().contains(Registries.ITEM.getId(stack.getItem()).toString())) {
            return false;
        }
        ItemStack standard = new ItemStack(stack.getItem());
        if (ToolCatalog.find(Registries.ITEM.getId(stack.getItem()).toString()).isPresent()) {
            if (stack.getDamage() < 0 || stack.getDamage() >= standard.getMaxDamage()) return false;
            standard.setDamage(stack.getDamage());
        }
        return stack.getComponents().equals(standard.getComponents());
    }

    private static Optional<Plan> plan(DefaultedList<ItemStack> stock, DefaultedList<ItemStack> external,
                                       boolean importing, int sourceSlot, int reserve) {
        var source = importing ? external : stock;
        var target = importing ? stock : external;
        ItemStack original = source.get(sourceSlot);
        String item = Registries.ITEM.getId(original.getItem()).toString();
        var quantities = StockpileExchange.plan(importing ? StockpileExchange.Direction.IMPORT : StockpileExchange.Direction.EXPORT,
                counts(stock), counts(external), item, Math.min(64, original.getCount()), capacity(target, original), reserve);
        if (quantities.amount() == 0) return Optional.empty();
        var sourceAfter = copy(source);
        var targetAfter = copy(target);
        sourceAfter.get(sourceSlot).decrement(quantities.amount());
        insert(targetAfter, original, quantities.amount());
        return Optional.of(new Plan(item, quantities.amount(), importing ? targetAfter : sourceAfter,
                importing ? sourceAfter : targetAfter));
    }

    private static int capacity(DefaultedList<ItemStack> target, ItemStack item) {
        int result = 0;
        int limit = Math.min(64, item.getMaxCount());
        for (ItemStack stack : target) {
            if (stack.isEmpty()) result += limit;
            else if (ItemStack.areItemsAndComponentsEqual(stack, item)) result += Math.max(0, limit - stack.getCount());
        }
        return result;
    }

    private static void insert(DefaultedList<ItemStack> target, ItemStack item, int count) {
        int limit = Math.min(64, item.getMaxCount());
        for (ItemStack stack : target) {
            if (stack.isEmpty() || !ItemStack.areItemsAndComponentsEqual(stack, item)) continue;
            int moved = Math.min(count, Math.max(0, limit - stack.getCount()));
            stack.increment(moved);
            count -= moved;
        }
        for (int slot = 0; slot < target.size() && count > 0; slot++) {
            if (!target.get(slot).isEmpty()) continue;
            int moved = Math.min(count, limit);
            target.set(slot, item.copyWithCount(moved));
            count -= moved;
        }
        if (count != 0) throw new IllegalStateException("Exchange capacity changed inside a transfer plan");
    }

    private static DefaultedList<ItemStack> copy(DefaultedList<ItemStack> input) {
        var result = DefaultedList.ofSize(input.size(), ItemStack.EMPTY);
        for (int slot = 0; slot < input.size(); slot++) result.set(slot, input.get(slot).copy());
        return result;
    }

    private static Map<String, Integer> counts(DefaultedList<ItemStack> items) {
        Map<String, Integer> result = new LinkedHashMap<>();
        for (ItemStack stack : items) if (!stack.isEmpty()) {
            result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Math::addExact);
        }
        return result;
    }
}
