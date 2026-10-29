package dev.genesis.fabric.industry;

import net.fabricmc.fabric.api.biome.v1.BiomeModifications;
import net.fabricmc.fabric.api.biome.v1.BiomeSelectors;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.fabricmc.fabric.api.object.builder.v1.block.entity.FabricBlockEntityTypeBuilder;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.MapColor;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemGroups;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.util.Identifier;
import net.minecraft.world.gen.GenerationStep;
import net.minecraft.world.gen.feature.PlacedFeature;

import java.util.LinkedHashMap;
import java.util.Map;

/** Original Genesis content. Assets reference the game's existing texture atlas. */
public final class IndustryContent {
    private static final Map<String, Block> BLOCKS = new LinkedHashMap<>();
    private static final Map<String, Item> ITEMS = new LinkedHashMap<>();

    public static final Block URANIUM_ORE = block("uranium_ore", new Block(AbstractBlock.Settings.create()
            .mapColor(MapColor.STONE_GRAY).strength(3.0F, 3.0F).requiresTool()));
    public static final Block DEEPSLATE_URANIUM_ORE = block("deepslate_uranium_ore", new Block(AbstractBlock.Settings.create()
            .mapColor(MapColor.DEEPSLATE_GRAY).strength(4.5F, 3.0F).sounds(BlockSoundGroup.DEEPSLATE).requiresTool()));
    public static final Block TIN_ORE = block("tin_ore", new Block(AbstractBlock.Settings.create()
            .mapColor(MapColor.STONE_GRAY).strength(3.0F, 3.0F).requiresTool()));
    public static final Block DEEPSLATE_TIN_ORE = block("deepslate_tin_ore", new Block(AbstractBlock.Settings.create()
            .mapColor(MapColor.DEEPSLATE_GRAY).strength(4.5F, 3.0F).sounds(BlockSoundGroup.DEEPSLATE).requiresTool()));
    public static final Block LEAD_ORE = block("lead_ore", new Block(AbstractBlock.Settings.create()
            .mapColor(MapColor.STONE_GRAY).strength(3.0F, 3.0F).requiresTool()));
    public static final Block DEEPSLATE_LEAD_ORE = block("deepslate_lead_ore", new Block(AbstractBlock.Settings.create()
            .mapColor(MapColor.DEEPSLATE_GRAY).strength(4.5F, 3.0F).sounds(BlockSoundGroup.DEEPSLATE).requiresTool()));
    public static final Block OIL_DEPOSIT = block("oil_deposit", new Block(AbstractBlock.Settings.create()
            .mapColor(MapColor.BLACK).strength(3.0F, 3.0F).requiresTool()));
    public static final OilReservoirBlock OIL_RESERVOIR = block("oil_reservoir", new OilReservoirBlock(AbstractBlock.Settings.create()
            .mapColor(MapColor.BLACK).strength(3.5F, 3.0F).requiresTool()));
    public static final ConveyorBlock CONVEYOR = block("conveyor", new ConveyorBlock(machineSettings().nonOpaque()));
    public static final CableBlock CABLE = block("cable", new CableBlock(machineSettings().strength(1.0F).nonOpaque()));
    public static final GeneratorBlock COAL_GENERATOR = block("coal_generator", new GeneratorBlock(machineSettings()));
    public static final IndustryDirectionalBlock ELECTRIC_FURNACE = block("electric_furnace", new IndustryDirectionalBlock(machineSettings()));
    public static final IndustryDirectionalBlock OIL_PUMP = block("oil_pump", new IndustryDirectionalBlock(machineSettings()));
    public static final IndustryDirectionalBlock REFINERY = block("refinery", new IndustryDirectionalBlock(machineSettings()));
    public static final BlockEntityType<GeneratorBlockEntity> GENERATOR_BLOCK_ENTITY = FabricBlockEntityTypeBuilder
            .create(GeneratorBlockEntity::new, COAL_GENERATOR).build();

    public static final Item RAW_URANIUM = item("raw_uranium", new Item(new Item.Settings()));
    public static final Item RAW_TIN = item("raw_tin", new Item(new Item.Settings()));
    public static final Item RAW_LEAD = item("raw_lead", new Item(new Item.Settings()));
    public static final Item URANIUM_INGOT = item("uranium_ingot", new Item(new Item.Settings()));
    public static final Item EMPTY_CANISTER = item("empty_canister", new Item(new Item.Settings().maxCount(16)));
    public static final Item CRUDE_OIL_CANISTER = item("crude_oil_canister", new Item(new Item.Settings().maxCount(16)));
    public static final Item FUEL_CANISTER = item("fuel_canister", new Item(new Item.Settings().maxCount(16)));
    public static final Item WRENCH = item("wrench", new WrenchItem(new Item.Settings().maxDamage(128)));

    public static final RegistryKey<PlacedFeature> URANIUM_FEATURE = RegistryKey.of(RegistryKeys.PLACED_FEATURE, id("ore_uranium"));
    public static final RegistryKey<PlacedFeature> TIN_FEATURE = RegistryKey.of(RegistryKeys.PLACED_FEATURE, id("ore_tin"));
    public static final RegistryKey<PlacedFeature> LEAD_FEATURE = RegistryKey.of(RegistryKeys.PLACED_FEATURE, id("ore_lead"));
    public static final RegistryKey<PlacedFeature> OIL_FEATURE = RegistryKey.of(RegistryKeys.PLACED_FEATURE, id("oil_deposit"));
    public static final RegistryKey<PlacedFeature> RESERVOIR_FEATURE = RegistryKey.of(RegistryKeys.PLACED_FEATURE, id("oil_reservoir"));
    private static boolean registered;

    private IndustryContent() { }

    public static void register() {
        if (registered) return;
        BLOCKS.forEach((name, block) -> Registry.register(Registries.BLOCK, id(name), block));
        ITEMS.forEach((name, item) -> Registry.register(Registries.ITEM, id(name), item));
        Registry.register(Registries.BLOCK_ENTITY_TYPE, id("generator"), GENERATOR_BLOCK_ENTITY);
        Registry.register(Registries.BLOCK_TYPE, id("industry_directional"), IndustryDirectionalBlock.CODEC);
        Registry.register(Registries.BLOCK_TYPE, id("conveyor"), ConveyorBlock.CODEC);
        Registry.register(Registries.BLOCK_TYPE, id("cable"), CableBlock.CODEC);
        Registry.register(Registries.BLOCK_TYPE, id("generator"), GeneratorBlock.CODEC);
        Registry.register(Registries.BLOCK_TYPE, id("oil_reservoir"), OilReservoirBlock.CODEC);
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.NATURAL).register(entries -> {
            entries.add(URANIUM_ORE);
            entries.add(DEEPSLATE_URANIUM_ORE);
            entries.add(TIN_ORE);
            entries.add(DEEPSLATE_TIN_ORE);
            entries.add(LEAD_ORE);
            entries.add(DEEPSLATE_LEAD_ORE);
            entries.add(OIL_DEPOSIT);
            entries.add(OIL_RESERVOIR);
        });
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.FUNCTIONAL).register(entries -> {
            entries.add(CONVEYOR);
            entries.add(CABLE);
            entries.add(COAL_GENERATOR);
            entries.add(ELECTRIC_FURNACE);
            entries.add(OIL_PUMP);
            entries.add(REFINERY);
        });
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.INGREDIENTS).register(entries -> {
            entries.add(RAW_URANIUM);
            entries.add(RAW_TIN);
            entries.add(RAW_LEAD);
            entries.add(URANIUM_INGOT);
            entries.add(EMPTY_CANISTER);
            entries.add(CRUDE_OIL_CANISTER);
            entries.add(FUEL_CANISTER);
        });
        ItemGroupEvents.modifyEntriesEvent(ItemGroups.TOOLS).register(entries -> entries.add(WRENCH));
        BiomeModifications.addFeature(BiomeSelectors.foundInOverworld(), GenerationStep.Feature.UNDERGROUND_ORES, URANIUM_FEATURE);
        BiomeModifications.addFeature(BiomeSelectors.foundInOverworld(), GenerationStep.Feature.UNDERGROUND_ORES, TIN_FEATURE);
        BiomeModifications.addFeature(BiomeSelectors.foundInOverworld(), GenerationStep.Feature.UNDERGROUND_ORES, LEAD_FEATURE);
        BiomeModifications.addFeature(BiomeSelectors.foundInOverworld(), GenerationStep.Feature.UNDERGROUND_ORES, OIL_FEATURE);
        BiomeModifications.addFeature(BiomeSelectors.foundInOverworld(), GenerationStep.Feature.UNDERGROUND_ORES, RESERVOIR_FEATURE);
        registered = true;
    }

    public static Identifier id(String path) {
        return Identifier.of("genesis", path);
    }

    private static AbstractBlock.Settings machineSettings() {
        return AbstractBlock.Settings.create().mapColor(MapColor.IRON_GRAY)
                .strength(3.5F, 6.0F).sounds(BlockSoundGroup.METAL).requiresTool();
    }

    private static <T extends Block> T block(String name, T block) {
        BLOCKS.put(name, block);
        ITEMS.put(name, new BlockItem(block, new Item.Settings()));
        return block;
    }

    private static Item item(String name, Item item) {
        ITEMS.put(name, item);
        return item;
    }
}
