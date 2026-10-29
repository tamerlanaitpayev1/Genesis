package dev.genesis.fabric.factory;

import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.fabricmc.fabric.api.object.builder.v1.block.entity.FabricBlockEntityTypeBuilder;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.MapColor;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroups;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.resource.featuretoggle.FeatureFlags;
import net.minecraft.screen.ScreenHandlerType;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.util.Identifier;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Independent Genesis factory content. Registration alone makes no claim about runtime capabilities. */
public final class FactoryContent {
    public static final Map<String, FactoryNodeBlock> NODES = createNodes();
    public static final BlockEntityType<FactoryNodeEntity> NODE_ENTITY = FabricBlockEntityTypeBuilder
            .create(FactoryNodeEntity::new, allBlocks()).build();
    public static final Map<String, Item> ITEMS = createItems();
    public static final ScreenHandlerType<FactoryBeltScreenHandler> BELT_SCREEN = new ScreenHandlerType<>(
            FactoryBeltScreenHandler::new, FeatureFlags.VANILLA_FEATURES);
    public static final ScreenHandlerType<FactoryMachineScreenHandler> MACHINE_SCREEN = new ScreenHandlerType<>(
            FactoryMachineScreenHandler::new, FeatureFlags.VANILLA_FEATURES);
    private static boolean registered;

    private FactoryContent() { }

    public static FactoryNodeBlock block(String name) {
        FactoryNodeBlock block = NODES.get(name);
        if (block == null) throw new IllegalArgumentException("Unknown Genesis factory block: " + name);
        return block;
    }

    public static String kind(BlockState state) {
        return state.getBlock() instanceof FactoryNodeBlock ? Registries.BLOCK.getId(state.getBlock()).getPath() : "";
    }

    public static Block[] allBlocks() { return NODES.values().toArray(Block[]::new); }
    public static Identifier id(String name) { return Identifier.of("genesis", name); }

    public static void register() {
        if (registered) return;
        NODES.forEach((name, block) -> Registry.register(Registries.BLOCK, id(name), block));
        ITEMS.forEach((name, item) -> Registry.register(Registries.ITEM, id(name), item));
        Registry.register(Registries.BLOCK_ENTITY_TYPE, id("factory_node"), NODE_ENTITY);
        Registry.register(Registries.BLOCK_TYPE, id("factory_node"), FactoryNodeBlock.CODEC);
        Registry.register(Registries.SCREEN_HANDLER, id("belt_inventory"), BELT_SCREEN);
        Registry.register(Registries.SCREEN_HANDLER, id("machine_inventory"), MACHINE_SCREEN);
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.FUNCTIONAL).register(entries -> NODES.values().forEach(entries::add));
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.INGREDIENTS).register(entries ->
                ITEMS.forEach((name, item) -> { if (!NODES.containsKey(name) && !name.equals("blueprint")) entries.add(item); }));
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.TOOLS).register(entries -> entries.add(ITEMS.get("blueprint")));
        registered = true;
    }

    private static Map<String, FactoryNodeBlock> createNodes() {
        var nodes = new LinkedHashMap<String, FactoryNodeBlock>();
        for (String name : List.of("burner_drill", "electric_drill", "quarry", "transport_belt", "fast_belt", "express_belt",
                "splitter", "underground_belt", "inserter", "fast_inserter", "filter_inserter", "factory_furnace",
                "assembler", "chemical_plant", "centrifuge", "lab", "pipe", "fluid_tank", "fluid_pump", "offshore_pump",
                "boiler", "steam_engine", "solar_panel", "accumulator", "nuclear_reactor", "oil_refinery",
                "factory_generator", "power_pole", "provider_chest", "requester_chest", "roboport", "train_station",
                "circuit_controller", "blueprint_builder")) {
            boolean stone = name.equals("burner_drill");
            nodes.put(name, new FactoryNodeBlock(AbstractBlock.Settings.create().nonOpaque()
                    .mapColor(stone ? MapColor.STONE_GRAY : MapColor.IRON_GRAY).strength(stone ? 3.0F : 3.5F, 6.0F)
                    .sounds(stone ? BlockSoundGroup.STONE : BlockSoundGroup.METAL).requiresTool()));
        }
        for (var device : dev.genesis.core.factory.FactoryExpansion.DEVICES)
            nodes.put(device.name(), new FactoryNodeBlock(AbstractBlock.Settings.create().nonOpaque().mapColor(MapColor.IRON_GRAY)
                    .strength(3.5F, 6.0F).sounds(BlockSoundGroup.METAL).requiresTool()));
        return Collections.unmodifiableMap(nodes);
    }

    private static Map<String, Item> createItems() {
        var items = new LinkedHashMap<String, Item>();
        NODES.forEach((name, block) -> items.put(name, new BlockItem(block, new Item.Settings())));
        for (String name : List.of("iron_plate", "copper_plate", "steel_plate", "gear", "copper_wire", "copper_coil",
                "machine_frame", "circuit", "advanced_circuit", "electric_motor", "plastic", "sulfur", "battery",
                "science_red", "science_green", "science_blue", "uranium_fuel_cell", "spent_fuel_cell",
                "speed_module", "efficiency_module", "productivity_module", "logistic_robot", "construction_robot", "blueprint")) {
            items.put(name, new Item(new Item.Settings().maxCount(name.equals("blueprint") ? 1 : 64)));
        }
        for (String name : dev.genesis.core.factory.FactoryExpansion.ITEMS) items.put(name,
                name.equals("powered_drill") || name.equals("powered_chainsaw")
                        ? new dev.genesis.fabric.factory.equipment.ElectricToolItem(name.equals("powered_chainsaw"), new Item.Settings())
                        : name.equals("utility_vehicle") ? new dev.genesis.fabric.factory.vehicle.VehiclePlacementItem(new Item.Settings()) : name.equals("prospector") ? new ProspectorItem(new Item.Settings()) : name.equals("modular_armor")
                        ? new dev.genesis.fabric.factory.equipment.ModularArmorItem(new Item.Settings()) : new Item(new Item.Settings()));
        return Collections.unmodifiableMap(items);
    }
}
