package dev.genesis.fabric.factory.rail;

import dev.genesis.core.runtime.TickBudget;
import net.minecraft.entity.vehicle.ChestMinecartEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import java.util.List;

/** At most four native inventories, one paid slot probe at a time, revalidated by their mutation revisions. */
public final class RailCargoObservation {
    public record Result(int count, int matching, boolean full, long signature) { }
    private final List<ChestMinecartEntity> cars;
    private final String item;
    private final long[] revisions;
    private int cursor, count, matching;
    private boolean full;
    private long signature;
    public RailCargoObservation(List<ChestMinecartEntity> cars, String item) {
        if (cars.size() > 4) throw new IllegalArgumentException("At most four cargo wagons");
        this.cars = List.copyOf(cars); this.item = item; revisions = new long[cars.size()]; reset();
    }
    public boolean matches(List<ChestMinecartEntity> cars, String item) { return this.cars.equals(cars) && this.item.equals(item); }
    private long revision(int index) {
        return cars.get(index) instanceof RailCargoRevision observed ? observed.genesis$cargoRevision() : Long.MIN_VALUE;
    }
    private boolean changed() {
        for (int i = 0; i < cars.size(); i++) if (cars.get(i).isRemoved() || revision(i) == Long.MIN_VALUE || revision(i) != revisions[i]) return true;
        return false;
    }
    private void reset() {
        cursor = 0; count = matching = 0; full = !cars.isEmpty(); signature = 1;
        for (int i = 0; i < cars.size(); i++) revisions[i] = revision(i);
    }
    /** Null means pending/unavailable. A completed result is reused only while all native revisions remain unchanged. */
    public Result advance(TickBudget budget) {
        for (var car : cars) if (car.isRemoved() || car.getLootTable() != null || !(car instanceof RailCargoRevision)) return null;
        if (changed()) reset();
        while (cursor < cars.size() * 27) {
            if (!budget.tryAcquire(TickBudget.Kind.SCAN_CELL)) return null;
            var car = cars.get(cursor / 27); ItemStack stack = car.getStack(cursor % 27); cursor++;
            count += stack.getCount();
            if (!stack.isEmpty() && Registries.ITEM.getId(stack.getItem()).toString().equals(item)) matching += stack.getCount();
            full &= !stack.isEmpty() && stack.getCount() >= Math.min(car.getMaxCountPerStack(), stack.getMaxCount());
            signature = 31 * signature + stack.getCount();
            signature = 31 * signature + (stack.isEmpty() ? 0 : Registries.ITEM.getId(stack.getItem()).hashCode());
            signature = 31 * signature + stack.getComponentChanges().hashCode();
        }
        if (changed()) { reset(); return null; }
        return new Result(count, matching, full, signature);
    }
}
