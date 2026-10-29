package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.inventory.Inventories;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.registry.RegistryWrapper;
import net.minecraft.util.collection.DefaultedList;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Bounded exact machine snapshot, included in the same WAL as every participating endpoint. */
public final class FactoryNodeState {
    public static final int ENERGY_CAPACITY = 128_000;
    public static final int FLUID_CAPACITY = 16_000;
    public static final int MAX_SNAPSHOT_CHARS = 1_048_576;
    private static final Set<String> FLUIDS = Set.of("genesis:water", "genesis:steam", "genesis:crude_oil",
            "genesis:heavy_oil", "genesis:light_oil", "genesis:petroleum", "genesis:lubricant", "genesis:sulfuric_acid");
    private static final Set<String> FIELDS = Set.of("version", "identity", "items", "energy", "fluids", "recipe",
            "filter", "job", "readyAt", "cursor", "turn", "completed", "conditionItem", "conditionBelow", "link", "productivityProgress");
    public String identity = UUID.randomUUID().toString();
    public DefaultedList<ItemStack> items = DefaultedList.ofSize(27, ItemStack.EMPTY);
    public int energy;
    public Map<String, Integer> fluids = new LinkedHashMap<>();
    public String recipe = "", filter = "", job = "", conditionItem = "", link = "";
    public long readyAt, completed;
    public int cursor, turn, conditionBelow, productivityProgress;
    /** Bounded versioned module state. Empty data keeps legacy version-one WAL bytes unchanged. */
    public JsonObject data = new JsonObject();
    public FactoryNodeState copy() {
        var result = new FactoryNodeState();
        result.identity = identity;
        for (int i = 0; i < items.size(); i++) result.items.set(i, items.get(i).copy());
        result.energy = energy; result.fluids = new LinkedHashMap<>(fluids);
        result.recipe = recipe; result.filter = filter; result.job = job; result.readyAt = readyAt;
        result.cursor = cursor; result.turn = turn; result.completed = completed; result.productivityProgress = productivityProgress;
        result.conditionItem = conditionItem; result.conditionBelow = conditionBelow; result.link = link;
        result.data = data.deepCopy();
        return result;
    }
    public int fluidAmount() { return fluids.values().stream().mapToInt(Integer::intValue).sum(); }
    /** Avoid NBT/JSON allocation for the common idle-machine path. Exact components remain significant. */
    public boolean sameAs(FactoryNodeState other) {
        if (!identity.equals(other.identity) || energy != other.energy || !fluids.equals(other.fluids)
                || !recipe.equals(other.recipe) || !filter.equals(other.filter) || !job.equals(other.job)
                || !conditionItem.equals(other.conditionItem) || !link.equals(other.link)
                || readyAt != other.readyAt || completed != other.completed || cursor != other.cursor
                || turn != other.turn || conditionBelow != other.conditionBelow || productivityProgress != other.productivityProgress
                || !data.equals(other.data)) return false;
        return sameItems(items, other.items);
    }
    public static boolean sameItems(DefaultedList<ItemStack> first, DefaultedList<ItemStack> second) {
        if (first.size() != second.size()) return false;
        for (int i = 0; i < first.size(); i++) if (!ItemStack.areEqual(first.get(i), second.get(i))) return false;
        return true;
    }
    public void validate() {
        FactoryModuleData.validate(data);
        if (!UUID.fromString(identity).toString().equals(identity) || items.size() != 27 || energy < 0 || energy > ENERGY_CAPACITY
                || readyAt < 0 || completed < 0 || cursor < 0 || cursor > 65535 || turn < 0 || turn > 3
                || conditionBelow < 0 || conditionBelow > 1_000_000 || productivityProgress < 0 || productivityProgress > 9) throw new IllegalArgumentException("Invalid factory machine state");
        for (String value : new String[]{recipe, filter, job, conditionItem, link})
            if (value == null || value.length() > 160) throw new IllegalArgumentException("Factory configuration is too long");
        for (ItemStack item : items) if (!item.isEmpty() && (item.getCount() < 1 || item.getCount() > Math.min(64, item.getMaxCount())))
            throw new IllegalArgumentException("Invalid factory stack size");
        int amount = 0;
        for (var fluid : fluids.entrySet()) {
            if (!FLUIDS.contains(fluid.getKey()) || fluid.getValue() == null || fluid.getValue() <= 0)
                throw new IllegalArgumentException("Invalid factory fluid");
            amount = Math.addExact(amount, fluid.getValue());
        }
        if (amount > FLUID_CAPACITY) throw new IllegalArgumentException("Factory fluid capacity exceeded");
    }
    public String encode(RegistryWrapper.WrapperLookup registries) {
        return encode(registries, true);
    }
    public String encodeMetadata(RegistryWrapper.WrapperLookup registries) {
        return encode(registries, false);
    }
    private String encode(RegistryWrapper.WrapperLookup registries, boolean includeItems) {
        validate();
        var json = new JsonObject(); json.addProperty("version", data.isEmpty() ? 1 : 2); json.addProperty("identity", identity);
        NbtCompound inventory = new NbtCompound(); Inventories.writeNbt(inventory, includeItems ? items : DefaultedList.of(), registries);
        json.addProperty("items", inventory.toString()); json.addProperty("energy", energy);
        var values = new JsonObject(); fluids.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> values.addProperty(e.getKey(), e.getValue()));
        json.add("fluids", values); json.addProperty("recipe", recipe); json.addProperty("filter", filter);
        json.addProperty("job", job); json.addProperty("readyAt", readyAt); json.addProperty("cursor", cursor);
        json.addProperty("turn", turn); json.addProperty("completed", completed); json.addProperty("conditionItem", conditionItem);
        json.addProperty("conditionBelow", conditionBelow); json.addProperty("link", link);
        json.addProperty("productivityProgress", productivityProgress);
        if (!data.isEmpty()) json.add("data", data.deepCopy());
        String encoded = json.toString();
        if (encoded.length() > MAX_SNAPSHOT_CHARS) throw new IllegalArgumentException("Factory inventory metadata exceeds the 1 MiB transaction limit; remove large items before resuming");
        return encoded;
    }
    public static FactoryNodeState decode(String value, RegistryWrapper.WrapperLookup registries) {
        if (value == null || value.length() > MAX_SNAPSHOT_CHARS) throw new IllegalArgumentException("Oversized factory state");
        try {
            var json = JsonParser.parseString(value).getAsJsonObject();
            long version = integer(json, "version");
            var expected = new java.util.HashSet<>(FIELDS);
            if (version == 2) expected.add("data");
            if (!json.keySet().equals(expected) || version != 1 && version != 2) throw new IllegalArgumentException("Unknown factory node schema");
            var result = new FactoryNodeState(); result.identity = string(json, "identity");
            String stacks = string(json, "items");
            Inventories.readNbt(StringNbtReader.parse(stacks), result.items, registries);
            NbtCompound canonical = new NbtCompound(); Inventories.writeNbt(canonical, result.items, registries);
            if (!canonical.toString().equals(stacks)) throw new IllegalArgumentException("Noncanonical factory inventory");
            result.energy = Math.toIntExact(integer(json, "energy"));
            for (String fluid : json.getAsJsonObject("fluids").keySet()) result.fluids.put(fluid, Math.toIntExact(integer(json.getAsJsonObject("fluids"), fluid)));
            result.recipe = string(json, "recipe"); result.filter = string(json, "filter"); result.job = string(json, "job");
            result.readyAt = integer(json, "readyAt"); result.cursor = Math.toIntExact(integer(json, "cursor"));
            result.turn = Math.toIntExact(integer(json, "turn")); result.completed = integer(json, "completed");
            result.conditionItem = string(json, "conditionItem"); result.conditionBelow = Math.toIntExact(integer(json, "conditionBelow"));
            result.link = string(json, "link"); result.productivityProgress = Math.toIntExact(integer(json, "productivityProgress"));
            if (version == 2) {
                result.data = json.getAsJsonObject("data");
                if (result.data.isEmpty()) throw new IllegalArgumentException("Empty module state must use schema one");
            }
            result.validate(); return result;
        } catch (Exception exception) { throw new IllegalArgumentException("Invalid factory machine data", exception); }
    }
    public static long integer(JsonObject json, String key) {
        var value = json.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
                || !value.getAsString().matches("0|[1-9][0-9]*")) throw new IllegalArgumentException("Expected nonnegative integer: " + key);
        return Long.parseLong(value.getAsString());
    }
    public static String string(JsonObject json, String key) {
        var value = json.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("Expected string: " + key);
        return value.getAsString();
    }
}
