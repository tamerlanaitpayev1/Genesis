package dev.genesis.fabric.factory;

import com.mojang.serialization.JsonOps;
import dev.genesis.core.factory.MiningCatalog;
import dev.genesis.core.industry.IndustrialRecipes;
import dev.genesis.fabric.industry.IndustryContent;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.loot.context.LootContextParameterSet;
import net.minecraft.loot.context.LootContextParameters;
import net.minecraft.loot.context.LootContextTypes;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.biome.BiomeKeys;
import net.minecraft.world.gen.feature.OreFeatureConfig;
import net.minecraft.world.gen.placementmodifier.PlacementModifier;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Native Genesis ore loot, bounded world generation and finite paid extraction; no external mod code. */
public final class ResourceExpansionGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void nativeTinAndLeadRespectToolTiersSilkTouchAndSeededFortune(TestContext context) {
        var world = context.getWorld();
        var pos = context.getAbsolutePos(new BlockPos(1, 1, 1));
        for (var ore : List.of(IndustryContent.TIN_ORE, IndustryContent.DEEPSLATE_TIN_ORE,
                IndustryContent.LEAD_ORE, IndustryContent.DEEPSLATE_LEAD_ORE)) {
            boolean tin = ore == IndustryContent.TIN_ORE || ore == IndustryContent.DEEPSLATE_TIN_ORE;
            Item raw = tin ? IndustryContent.RAW_TIN : IndustryContent.RAW_LEAD;
            var state = ore.getDefaultState();
            String id = Registries.BLOCK.getId(ore).toString();
            context.assertTrue(id.startsWith("genesis:") && Registries.ITEM.getId(ore.asItem()).toString().equals(id),
                    "Ore block/item registration mismatch: " + id);
            context.assertTrue(!new ItemStack(Items.WOODEN_PICKAXE).isSuitableFor(state)
                            && new ItemStack(Items.STONE_PICKAXE).isSuitableFor(state) == tin
                            && new ItemStack(Items.IRON_PICKAXE).isSuitableFor(state), "Wrong native mining tier: " + id);
            var pick = new ItemStack(Items.IRON_PICKAXE);
            var drops = Block.getDroppedStacks(state, world, pos, null, null, pick);
            context.assertTrue(drops.size() == 1 && drops.getFirst().isOf(raw) && drops.getFirst().getCount() == 1,
                    "Unenchanted ore must return exactly one raw mineral: " + id);
            var catalog = MiningCatalog.ore(id).orElseThrow();
            context.assertTrue(catalog.minTier() == (tin ? 1 : 2)
                            && catalog.drops().equals(Map.of(Registries.ITEM.getId(raw).toString(), 1)),
                    "Drill catalog differs from conservative native drops: " + id);
            var silk = pick.copy();
            silk.addEnchantment(world.getRegistryManager().get(RegistryKeys.ENCHANTMENT).getEntry(Enchantments.SILK_TOUCH).orElseThrow(), 1);
            var preserved = Block.getDroppedStacks(state, world, pos, null, null, silk);
            context.assertTrue(preserved.size() == 1 && preserved.getFirst().isOf(ore.asItem()) && preserved.getFirst().getCount() == 1,
                    "Silk Touch must preserve this precise ore variant: " + id);
            var fortune = pick.copy();
            fortune.addEnchantment(world.getRegistryManager().get(RegistryKeys.ENCHANTMENT).getEntry(Enchantments.FORTUNE).orElseThrow(), 3);
            var parameters = new LootContextParameterSet.Builder(world).add(LootContextParameters.ORIGIN, Vec3d.ofCenter(pos))
                    .add(LootContextParameters.BLOCK_STATE, state).add(LootContextParameters.TOOL, fortune).build(LootContextTypes.BLOCK);
            var table = world.getServer().getReloadableRegistries().getLootTable(ore.getLootTableKey());
            int bonusResults = 0;
            for (long seed = 1; seed <= 32; seed++) {
                var enriched = table.generateLoot(parameters, seed); // Local fixed loot seeds, never the shared world's RNG.
                context.assertTrue(enriched.size() == 1 && enriched.getFirst().isOf(raw)
                                && enriched.getFirst().getCount() >= 1 && enriched.getFirst().getCount() <= 4,
                        "Fortune changed item or exceeded native ore-drop bounds: " + id);
                if (enriched.getFirst().getCount() > 1) bonusResults++;
            }
            context.assertTrue(bonusResults > 0, "Fortune function never applied for fixed seeds: " + id);
        }
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void tinyNativeOreFeaturesHaveExactHeightRangesAndOnlyOverworldBiomes(TestContext context) {
        var world = context.getWorld();
        var features = world.getRegistryManager().get(RegistryKeys.PLACED_FEATURE);
        var biomes = world.getRegistryManager().get(RegistryKeys.BIOME);
        for (var key : List.of(IndustryContent.TIN_FEATURE, IndustryContent.LEAD_FEATURE)) {
            boolean tin = key.equals(IndustryContent.TIN_FEATURE);
            var placed = features.getOrThrow(key);
            context.assertTrue(placed.feature().value().config() instanceof OreFeatureConfig, "Resource must use bounded native ore generation");
            var config = (OreFeatureConfig) placed.feature().value().config();
            var expected = tin ? List.of(IndustryContent.TIN_ORE, IndustryContent.DEEPSLATE_TIN_ORE)
                    : List.of(IndustryContent.LEAD_ORE, IndustryContent.DEEPSLATE_LEAD_ORE);
            context.assertTrue(config.size == 4 && config.targets.size() == 2
                            && expected.stream().allMatch(block -> config.targets.stream().anyMatch(target -> target.state.isOf(block))),
                    "Ore size or stone/deepslate targets changed: " + key);
            boolean height = false, count = false, square = false, biome = false;
            for (var modifier : placed.placementModifiers()) {
                var json = PlacementModifier.CODEC.encodeStart(JsonOps.INSTANCE, modifier).getOrThrow().getAsJsonObject();
                switch (json.get("type").getAsString()) {
                    case "minecraft:height_range" -> {
                        var range = json.getAsJsonObject("height");
                        context.assertTrue(range.get("type").getAsString().equals("minecraft:uniform")
                                        && range.getAsJsonObject("min_inclusive").get("absolute").getAsInt() == (tin ? 0 : -48)
                                        && range.getAsJsonObject("max_inclusive").get("absolute").getAsInt() == (tin ? 64 : 24),
                                "Ore escaped its declared native height range");
                        height = true;
                    }
                    case "minecraft:count" -> { context.assertTrue(json.get("count").getAsInt() == 2, "Ore density no longer bounded at two attempts"); count = true; }
                    case "minecraft:in_square" -> square = true;
                    case "minecraft:biome" -> biome = true;
                    default -> throw new AssertionError("Unexpected placement modifier: " + json);
                }
            }
            context.assertTrue(placed.placementModifiers().size() == 4 && height && count && square && biome, "Incomplete ore placement chain");
            context.assertTrue(biomes.getOrThrow(BiomeKeys.PLAINS).getGenerationSettings().isFeatureAllowed(placed)
                            && !biomes.getOrThrow(BiomeKeys.NETHER_WASTES).getGenerationSettings().isFeatureAllowed(placed)
                            && !biomes.getOrThrow(BiomeKeys.THE_END).getGenerationSettings().isFeatureAllowed(placed),
                    "Genesis ore is missing from Overworld or leaked to another dimension");
        }
        context.complete();
    }

    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void burnerPaysForFiniteTinAndCannotMineLeadOrRepeatAfterReload(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = base(context); machine(world, pos, "burner_drill");
        var tin = pos.west().down(); var lead = pos.east().down();
        world.setBlockState(tin, IndustryContent.TIN_ORE.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        world.setBlockState(lead, IndustryContent.LEAD_ORE.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        Path journal = path(context, "burner");
        try (var session = FactorySession.open(world, journal)) {
            session.configure(pos, node -> { node.filter = "genesis:raw_lead"; node.items.set(18, new ItemStack(Items.COAL)); });
            for (int i = 0; i < 20; i++) process(session, pos);
            context.assertTrue(snapshot(world, pos).completed == 0 && count(world, pos, "minecraft:coal") == 1
                            && world.getBlockState(lead).isOf(IndustryContent.LEAD_ORE), "Stone-tier burner spent fuel or bypassed lead tier");
            session.configure(pos, node -> node.filter = "genesis:raw_tin");
            for (int i = 0; i < 20 && snapshot(world, pos).completed == 0; i++) { process(session, pos); finish(session, pos); }
            context.assertTrue(world.getBlockState(tin).isAir() && count(world, pos, "genesis:raw_tin") == 1
                            && count(world, pos, "minecraft:coal") == 0 && snapshot(world, pos).completed == 1,
                    "Burner failed to consume one physical tin source and finite fuel");
        }
        int paidEnergy = IndustrialRecipes.fuel("minecraft:coal").orElseThrow().energy() - MiningCatalog.Drill.BURNER.energyPerBlock();
        try (var session = FactorySession.open(world, journal)) {
            for (int i = 0; i < 20; i++) process(session, pos);
            context.assertTrue(count(world, pos, "genesis:raw_tin") == 1 && snapshot(world, pos).energy == paidEnergy
                            && snapshot(world, pos).completed == 1 && world.getBlockState(lead).isOf(IndustryContent.LEAD_ORE),
                    "Reopening duplicated depleted tin or spent additional fuel");
        }
        context.complete();
    }

    @GameTest(templateName = "genesis-gametest:settlement", tickLimit = 100)
    public void electricDrillConsumesBothOreVariantsAndExactPowerAcrossReopening(TestContext context) throws Exception {
        var world = context.getWorld(); var pos = base(context); var generator = pos.north();
        machine(world, pos, "electric_drill"); machine(world, generator, "factory_generator");
        var sources = List.of(pos.west().down(), pos.east().down(), pos.south().down(), pos.south(2).down());
        var ores = List.of(IndustryContent.TIN_ORE, IndustryContent.DEEPSLATE_TIN_ORE, IndustryContent.LEAD_ORE, IndustryContent.DEEPSLATE_LEAD_ORE);
        for (int i = 0; i < ores.size(); i++) world.setBlockState(sources.get(i), ores.get(i).getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        Path journal = path(context, "electric");
        try (var session = FactorySession.open(world, journal)) {
            session.configure(generator, node -> node.energy = 10_000);
            session.configure(pos, node -> node.filter = "genesis:raw_tin");
            for (int i = 0; i < 40 && snapshot(world, pos).completed < 2; i++) { process(session, pos); finish(session, pos); }
            context.assertTrue(snapshot(world, pos).completed == 2 && count(world, pos, "genesis:raw_tin") == 2
                            && snapshot(world, generator).energy == 9200, "Tin drill skipped real sources or exact electricity payment");
        }
        try (var session = FactorySession.open(world, journal)) {
            session.configure(pos, node -> node.filter = "genesis:raw_lead");
            for (int i = 0; i < 40 && snapshot(world, pos).completed < 4; i++) { process(session, pos); finish(session, pos); }
            context.assertTrue(snapshot(world, pos).completed == 4 && count(world, pos, "genesis:raw_lead") == 2
                            && count(world, pos, "genesis:raw_tin") == 2 && snapshot(world, generator).energy == 8400
                            && sources.stream().allMatch(source -> world.getBlockState(source).isAir()),
                    "Lead drill lost earlier cargo, duplicated a source or bypassed electricity");
            for (int i = 0; i < 20; i++) process(session, pos);
            context.assertTrue(snapshot(world, pos).completed == 4 && snapshot(world, generator).energy == 8400,
                    "Exhausted resource continued to produce after mining");
        }
        context.complete();
    }

    // The 48x12x48 template contains both the fixtures and the electric drill's complete nine-block depth.
    private static BlockPos base(TestContext context) { return context.getAbsolutePos(new BlockPos(20, 10, 20)); }
    private static void machine(ServerWorld world, BlockPos pos, String kind) {
        world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
    }
    private static FactoryNodeState snapshot(ServerWorld world, BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot(); }
    private static int count(ServerWorld world, BlockPos pos, String item) { return FactorySession.count(snapshot(world, pos).items, FactorySession.range(0, 27), item); }
    private static void process(FactorySession session, BlockPos pos) throws Exception { var batch = session.new Batch(null); FactoryProduction.process(batch, pos); batch.commit(); }
    private static void finish(FactorySession session, BlockPos pos) throws Exception { session.configure(pos, node -> node.readyAt = 0); }
    private static Path path(TestContext context, String kind) {
        return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest/resource-" + kind + "-" + UUID.randomUUID() + ".json");
    }
}
