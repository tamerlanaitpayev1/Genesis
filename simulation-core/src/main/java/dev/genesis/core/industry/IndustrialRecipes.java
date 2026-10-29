package dev.genesis.core.industry;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/** Paid, single-item industry recipes. Physical access, finite deposits and atomic inventory writes belong to the adapter. */
public final class IndustrialRecipes {
    public static final int MAX_BUFFER = 32_000;
    public static final String ELECTRIC_FURNACE = "genesis:electric_furnace";
    public static final String REFINERY = "genesis:refinery";
    public static final String OIL_PUMP = "genesis:oil_pump";
    public static final String EMPTY_CANISTER = "genesis:empty_canister";
    public static final String CRUDE_OIL_CANISTER = "genesis:crude_oil_canister";
    public static final String FUEL_CANISTER = "genesis:fuel_canister";

    private static final Pattern ITEM_ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");

    /** Exactly one input item becomes exactly one output after paying the complete energy cost. */
    public record Recipe(String input, String output, int energy) {
        public Recipe {
            requireItem(input);
            requireItem(output);
            requireEnergy(energy);
            if (input.equals(output)) throw new IllegalArgumentException("An industrial recipe must transform its input");
        }
    }

    /** Burning one item returns one remainder when non-null; its slot must be reserved before consumption. */
    public record Fuel(int energy, String remainder) {
        public Fuel {
            requireEnergy(energy);
            if (remainder != null) requireItem(remainder);
        }
    }

    private static final Map<String, Map<String, Recipe>> RECIPES = createRecipes();
    private static final Map<String, Fuel> FUELS = Map.of(
            "minecraft:coal", new Fuel(8_000, null),
            "minecraft:charcoal", new Fuel(8_000, null),
            FUEL_CANISTER, new Fuel(16_000, EMPTY_CANISTER),
            "genesis:solid_fuel", new Fuel(12_000, null), "genesis:rocket_fuel", new Fuel(32_000, null));

    private IndustrialRecipes() { }

    public static Optional<Recipe> recipe(String machineId, String inputId) {
        if (machineId == null || inputId == null) return Optional.empty();
        Map<String, Recipe> machine = RECIPES.get(machineId);
        return machine == null ? Optional.empty() : Optional.ofNullable(machine.get(inputId));
    }

    public static Optional<Fuel> fuel(String itemId) {
        return itemId == null ? Optional.empty() : Optional.ofNullable(FUELS.get(itemId));
    }

    private static Map<String, Map<String, Recipe>> createRecipes() {
        Map<String, Recipe> furnace = new LinkedHashMap<>();
        for (String metal : new String[]{"iron", "copper", "gold"}) {
            add(furnace, new Recipe("minecraft:raw_" + metal, "minecraft:" + metal + "_ingot", 400));
        }
        add(furnace, new Recipe("minecraft:sand", "minecraft:glass", 400));
        add(furnace, new Recipe("minecraft:cobblestone", "minecraft:stone", 400));
        add(furnace, new Recipe("genesis:raw_uranium", "genesis:uranium_ingot", 800));
        return Map.of(ELECTRIC_FURNACE, Collections.unmodifiableMap(furnace),
                REFINERY, Map.of(CRUDE_OIL_CANISTER, new Recipe(CRUDE_OIL_CANISTER, FUEL_CANISTER, 800)),
                OIL_PUMP, Map.of(EMPTY_CANISTER, new Recipe(EMPTY_CANISTER, CRUDE_OIL_CANISTER, 400)));
    }

    private static void add(Map<String, Recipe> target, Recipe recipe) {
        if (target.putIfAbsent(recipe.input(), recipe) != null) throw new IllegalStateException("Duplicate industrial input");
    }

    private static void requireItem(String item) {
        Objects.requireNonNull(item, "item");
        if (!ITEM_ID.matcher(item).matches()) throw new IllegalArgumentException("Expected a namespaced item identifier: " + item);
    }

    private static void requireEnergy(int energy) {
        if (energy <= 0 || energy > MAX_BUFFER) throw new IllegalArgumentException("Energy must be between 1 and " + MAX_BUFFER);
    }
}
