package dev.genesis.fabric.factory;

import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.live.CheckedWorldFlush;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceConfig;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.Heightmap;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Real inventories, block entities, terrain and WAL recovery; no test-only item grants inside production. */
public final class FactoryProductionGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void assemblerKeepsIngredientsUntilCompletionAndReloadDoesNotRepeatThePaidBatch(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = base(context), power = pos.west();
        machine(world, pos, "assembler"); machine(world, power, "factory_generator");
        Path path = path(context, "assembler");
        var session = FactorySession.open(world, path);
        session.configure(pos, node -> { node.recipe = "genesis:gear"; node.items.set(0, item("genesis:iron_plate", 2)); });
        session.configure(power, node -> node.energy = 1_000);
        process(session, pos);
        context.assertTrue(snapshot(world, pos).readyAt > world.getTime() && count(world, pos, "genesis:iron_plate") == 2
                        && snapshot(world, power).energy == 1_000, "Starting work consumed resources before its completion");
        session.close(); session = FactorySession.open(world, path);
        process(session, pos);
        context.assertTrue(count(world, pos, "genesis:gear") == 0, "Reload ignored an unfinished work deadline");
        finish(session, pos); process(session, pos);
        context.assertTrue(count(world, pos, "genesis:iron_plate") == 0 && count(world, pos, "genesis:gear") == 1
                        && snapshot(world, power).energy == 900, "Paid assembler did not transform exactly two plates and 100 energy");
        session.close(); session = FactorySession.open(world, path); process(session, pos);
        context.assertTrue(count(world, pos, "genesis:gear") == 1 && snapshot(world, power).energy == 900,
                "Reopening repeated a completed batch");
        session.close(); context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void blockedOutputAndMissingIngredientNeverConsumeElectricity(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = base(context), power = pos.west();
        machine(world, pos, "assembler"); machine(world, power, "factory_generator");
        try (var session = FactorySession.open(world, path(context, "blocked"))) {
            unlock(session);
            session.configure(power, node -> node.energy = 10_000);
            session.configure(pos, node -> {
                node.recipe = "genesis:advanced_circuit";
                node.items.set(0, item("genesis:circuit", 2)); node.items.set(1, item("genesis:plastic", 2));
                node.items.set(2, item("genesis:copper_wire", 3));
            });
            process(session, pos);
            context.assertTrue(snapshot(world, pos).job.isEmpty() && snapshot(world, power).energy == 10_000,
                    "Missing fourth wire authorized a partial multi-input recipe");
            session.configure(pos, node -> {
                node.items.set(2, item("genesis:copper_wire", 4));
                for (int slot = 9; slot < 18; slot++) node.items.set(slot, new ItemStack(Items.STONE, 64));
            });
            process(session, pos); finish(session, pos); process(session, pos);
            context.assertTrue(count(world, pos, "genesis:advanced_circuit") == 0 && count(world, pos, "genesis:circuit") == 2
                    && snapshot(world, power).energy == 10_000, "Full physical output slots lost input or power");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void realDrillConsumesFuelAndOneFiniteOreWhileUraniumRequiresPaidAcid(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos burner = base(context), electric = burner.east(5), power = electric.east();
        machine(world, burner, "burner_drill"); machine(world, electric, "electric_drill"); machine(world, power, "factory_generator");
        world.setBlockState(burner.down(), Blocks.IRON_ORE.getDefaultState());
        world.setBlockState(electric.down(), IndustryContent.URANIUM_ORE.getDefaultState());
        try (var session = FactorySession.open(world, path(context, "mining"))) {
            session.configure(burner, node -> { node.cursor = 12; node.items.set(18, new ItemStack(Items.COAL)); node.filter = "minecraft:raw_iron"; });
            session.configure(electric, node -> { node.cursor = 40; node.filter = "genesis:raw_uranium"; });
            session.configure(power, node -> node.energy = 2_000);
            process(session, burner, electric); finish(session, burner); finish(session, electric); process(session, burner, electric);
            context.assertTrue(world.getBlockState(burner.down()).isAir() && count(world, burner, "minecraft:raw_iron") == 1
                    && count(world, burner, "minecraft:coal") == 0 && snapshot(world, burner).energy == 7_800,
                    "Burner drill did not spend one coal and remove exactly one ore");
            context.assertTrue(world.getBlockState(electric.down()).isOf(IndustryContent.URANIUM_ORE)
                    && snapshot(world, power).energy == 2_000, "Uranium mining ran without sulfuric acid");
            session.configure(electric, node -> node.fluids.put("genesis:sulfuric_acid", 20)); process(session, electric);
            context.assertTrue(world.getBlockState(electric.down()).isAir() && count(world, electric, "genesis:raw_uranium") == 1
                    && snapshot(world, electric).fluids.isEmpty() && snapshot(world, power).energy == 1_600,
                    "Electric uranium extraction failed its finite ore/acid/energy balance");
            process(session, burner, electric);
            context.assertTrue(count(world, burner, "minecraft:raw_iron") == 1 && count(world, electric, "genesis:raw_uranium") == 1,
                    "Removed ore was mined again");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void refineryReturnsCanisterAndItsThreeFractionsRouteThroughTypedFilters(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = base(context), power = pos.west();
        machine(world, pos, "oil_refinery"); machine(world, power, "factory_generator");
        machine(world, pos.north(), "pipe"); machine(world, pos.east(), "pipe"); machine(world, pos.south(), "pipe");
        try (var session = FactorySession.open(world, path(context, "oil"))) {
            unlock(session);
            session.configure(power, node -> node.energy = 5_000);
            session.configure(pos, node -> { node.recipe = "genesis:oil_refining"; node.items.set(0, new ItemStack(IndustryContent.CRUDE_OIL_CANISTER)); });
            session.configure(pos.north(), node -> node.filter = "genesis:heavy_oil");
            session.configure(pos.east(), node -> node.filter = "genesis:light_oil");
            session.configure(pos.south(), node -> node.filter = "genesis:petroleum");
            process(session, pos); finish(session, pos); process(session, pos);
            var refined = snapshot(world, pos);
            context.assertTrue(count(world, pos, "genesis:crude_oil_canister") == 0 && count(world, pos, "genesis:empty_canister") == 1
                    && refined.fluids.equals(Map.of("genesis:crude_oil", 900, "genesis:heavy_oil", 30, "genesis:light_oil", 30, "genesis:petroleum", 40))
                    && snapshot(world, power).energy == 4_200, "Refinery created oil or lost a canister/fraction/payment");
            process(session, pos.north(), pos.east(), pos.south());
            context.assertTrue(snapshot(world, pos.north()).fluids.equals(Map.of("genesis:heavy_oil", 15))
                    && snapshot(world, pos.east()).fluids.equals(Map.of("genesis:light_oil", 15))
                    && snapshot(world, pos.south()).fluids.equals(Map.of("genesis:petroleum", 20)),
                    "Filtered pipes mixed refinery fractions or moved an input fluid backwards");
            int total = snapshot(world, pos).fluidAmount() + snapshot(world, pos.north()).fluidAmount()
                    + snapshot(world, pos.east()).fluidAmount() + snapshot(world, pos.south()).fluidAmount();
            context.assertTrue(total == 1_000, "Pipe transfer created or destroyed fluid");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void fluidTransportDoesNotMixOrCrossTwoEdgesInOneBatch(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos first = base(context), second = first.east(), third = first.east(2);
        machine(world, first, "pipe"); machine(world, second, "pipe"); machine(world, third, "pipe");
        try (var session = FactorySession.open(world, path(context, "flow"))) {
            session.configure(first, node -> node.fluids.put("genesis:water", 100));
            process(session, first, second, third);
            context.assertTrue(snapshot(world, first).fluids.get("genesis:water") == 50
                    && snapshot(world, second).fluids.get("genesis:water") == 50 && snapshot(world, third).fluids.isEmpty(),
                    "One scheduled batch moved fluid through more than one edge");
            session.configure(third, node -> { node.fluids.put("genesis:steam", 100); node.readyAt = 0; });
            finish(session, second); process(session, second, third);
            context.assertTrue(snapshot(world, second).fluids.equals(Map.of("genesis:water", 50))
                    && snapshot(world, third).fluids.equals(Map.of("genesis:steam", 100)), "Incompatible pipes mixed water and steam");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void pumpRemovesOneOilDepositAndCannotSynthesizeMoreOnReload(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pump = base(context), power = pump.south();
        machine(world, pump, "fluid_pump"); machine(world, power, "factory_generator");
        world.setBlockState(pump.down(), IndustryContent.OIL_DEPOSIT.getDefaultState());
        Path path = path(context, "pump"); var session = FactorySession.open(world, path);
        session.configure(power, node -> node.energy = 1_000); process(session, pump); finish(session, pump); process(session, pump);
        context.assertTrue(world.getBlockState(pump.down()).isAir() && snapshot(world, pump).fluids.equals(Map.of("genesis:crude_oil", 1_000))
                && snapshot(world, power).energy == 600, "Oil pump did not atomically remove its finite deposit");
        session.close(); session = FactorySession.open(world, path); finish(session, pump); process(session, pump);
        context.assertTrue(snapshot(world, pump).fluids.equals(Map.of("genesis:crude_oil", 1_000))
                && snapshot(world, power).energy == 600, "Pump recreated oil after reopening");
        session.close(); context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void productivityCountsOnlyPaidBatchesAndModulesKeepTheirItems(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = base(context), power = pos.west();
        machine(world, pos, "assembler"); machine(world, power, "factory_generator");
        try (var session = FactorySession.open(world, path(context, "modules"))) {
            session.configure(power, node -> node.energy = 1_000);
            session.configure(pos, node -> {
                node.recipe = "genesis:gear"; node.items.set(0, item("genesis:iron_plate", 10));
                node.items.set(18, item("genesis:productivity_module", 2));
            });
            for (int batch = 0; batch < 5; batch++) { process(session, pos); finish(session, pos); process(session, pos); }
            context.assertTrue(count(world, pos, "genesis:gear") == 6 && count(world, pos, "genesis:iron_plate") == 0
                    && count(world, pos, "genesis:productivity_module") == 2 && snapshot(world, pos).productivityProgress == 0
                    && snapshot(world, power).energy == 300, "Productivity did not require five paid cycles with two modules");
            session.configure(pos, node -> { node.productivityProgress = 9; node.recipe = "genesis:copper_wire"; });
            context.assertTrue(snapshot(world, pos).productivityProgress == 0, "Switching recipes retained transferable productivity credit");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void speedAndEfficiencyModulesChangeTheirPaidTimingWithoutRetroactiveFreeSpeed(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = base(context), power = pos.west();
        machine(world, pos, "assembler"); machine(world, power, "factory_generator");
        try (var session = FactorySession.open(world, path(context, "speed"))) {
            session.configure(power, node -> node.energy = 1_000);
            session.configure(pos, node -> { node.recipe = "genesis:gear"; node.items.set(0, item("genesis:iron_plate", 4)); });
            process(session, pos);
            context.assertTrue(snapshot(world, pos).readyAt == world.getTime() + 20, "Baseline work duration changed");
            session.configure(pos, node -> { node.items.set(18, item("genesis:speed_module", 1)); node.readyAt = 0; });
            process(session, pos);
            context.assertTrue(snapshot(world, pos).readyAt == world.getTime() + 16 && snapshot(world, power).energy == 1_000,
                    "Changing modules reused the former deadline or failed to accelerate work");
            finish(session, pos); process(session, pos);
            context.assertTrue(count(world, pos, "genesis:gear") == 1 && snapshot(world, power).energy == 875,
                    "Speed module failed to pay its higher energy cost");
            session.configure(pos, node -> node.items.set(18, item("genesis:efficiency_module", 4)));
            process(session, pos); finish(session, pos); process(session, pos);
            context.assertTrue(count(world, pos, "genesis:gear") == 2 && snapshot(world, power).energy == 855,
                    "Four efficiency modules did not retain the bounded positive energy cost");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void passivePipeCannotBypassPumpEnergyOrReverseItsDirection(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pump = base(context), back = pump.west(), front = pump.east(), power = pump.south();
        machine(world, pump, "fluid_pump"); machine(world, back, "pipe"); machine(world, front, "pipe"); machine(world, power, "factory_generator");
        try (var session = FactorySession.open(world, path(context, "pump-direction"))) {
            session.configure(back, node -> node.fluids.put("genesis:water", 1_000));
            process(session, back);
            context.assertTrue(snapshot(world, pump).fluids.isEmpty() && snapshot(world, back).fluidAmount() == 1_000,
                    "A passive pipe filled a powered pump with no electricity");
            session.configure(power, node -> node.energy = 100);
            world.setBlockState(pump.up(), Blocks.REDSTONE_BLOCK.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            process(session, back);
            context.assertTrue(snapshot(world, pump).fluids.isEmpty() && snapshot(world, power).energy == 100,
                    "A passive pipe bypassed the pump's redstone stop");
            world.setBlockState(pump.up(), Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            process(session, back);
            context.assertTrue(snapshot(world, pump).fluidAmount() == 100 && snapshot(world, back).fluidAmount() == 900
                    && snapshot(world, power).energy == 80, "Passive edge did not pay the pump's energy charge");
            finish(session, pump); finish(session, front); process(session, front);
            context.assertTrue(snapshot(world, front).fluidAmount() == 50 && snapshot(world, pump).fluidAmount() == 50
                    && snapshot(world, power).energy == 60, "Passive outlet did not pay its second pump edge");
            session.configure(pump, node -> { node.fluids.clear(); node.readyAt = 0; });
            session.configure(front, node -> { node.fluids.put("genesis:water", 1_000); node.readyAt = 0; });
            process(session, front);
            context.assertTrue(snapshot(world, front).fluidAmount() == 1_000 && snapshot(world, pump).fluids.isEmpty()
                    && snapshot(world, power).energy == 60, "A pipe pushed fluid backwards into a pump outlet");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void generatorReactorSteamAndAccumulatorConserveTheirPaidSources(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos generator = base(context), accumulator = generator.east(), second = generator.east(2);
        BlockPos reactor = generator.south(4), boiler = generator.west(4), engine = boiler.north();
        machine(world, generator, "factory_generator"); machine(world, accumulator, "accumulator"); machine(world, second, "accumulator");
        machine(world, reactor, "nuclear_reactor"); machine(world, boiler, "boiler"); machine(world, engine, "steam_engine");
        try (var session = FactorySession.open(world, path(context, "energy"))) {
            unlock(session);
            session.configure(generator, node -> node.items.set(18, new ItemStack(IndustryContent.FUEL_CANISTER)));
            process(session, generator); finish(session, generator); process(session, generator);
            context.assertTrue(snapshot(world, generator).energy == 16_000 && count(world, generator, "genesis:fuel_canister") == 0
                    && count(world, generator, "genesis:empty_canister") == 1, "Generator did not return its paid fuel container");
            process(session, accumulator, second);
            context.assertTrue(snapshot(world, generator).energy + snapshot(world, accumulator).energy + snapshot(world, second).energy == 16_000,
                    "Accumulator charging duplicated electricity");
            session.configure(generator, node -> node.energy = 0);
            finish(session, accumulator); finish(session, second);
            int stored = snapshot(world, accumulator).energy + snapshot(world, second).energy; process(session, accumulator, second);
            context.assertTrue(snapshot(world, accumulator).energy + snapshot(world, second).energy == stored,
                    "Accumulators generated energy through their own loop");
            session.configure(reactor, node -> node.items.set(18, item("genesis:uranium_fuel_cell", 1)));
            process(session, reactor); finish(session, reactor); process(session, reactor);
            context.assertTrue(FactoryThermal.storedHeat(snapshot(world, reactor)) == 64_000 && count(world, reactor, "genesis:spent_fuel_cell") == 1
                    && count(world, reactor, "genesis:uranium_fuel_cell") == 0, "Game reactor failed to retain the spent fuel cell");
            session.configure(boiler, node -> { node.fluids.put("genesis:water", 100); node.items.set(18, new ItemStack(Items.COAL)); });
            process(session, boiler); finish(session, boiler); process(session, boiler);
            context.assertTrue(snapshot(world, boiler).fluids.equals(Map.of("genesis:steam", 100)) && snapshot(world, boiler).energy == 7_600
                    && count(world, boiler, "minecraft:coal") == 0, "Boiler made steam without consuming coal and water");
            session.configure(engine, node -> node.fluids.put("genesis:steam", 100));
            process(session, engine); finish(session, engine); process(session, engine);
            context.assertTrue(snapshot(world, engine).fluids.isEmpty() && snapshot(world, engine).energy == 600,
                    "Steam engine did not consume its steam");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void solarRequiresDaylightAndOffshorePumpRequiresAnActualWaterSource(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos anchor = base(context), pump = anchor.east(5);
        // GameTest structures/markers may put an opaque roof above their fixture floor.
        BlockPos solar = new BlockPos(anchor.getX(), Math.max(anchor.getY(),
                world.getTopY(Heightmap.Type.MOTION_BLOCKING, anchor.getX(), anchor.getZ()) + 1), anchor.getZ());
        context.assertTrue(world.isInBuildLimit(solar.up(2)), "Solar fixture has no room above its existing roof");
        machine(world, solar, "solar_panel"); machine(world, pump, "offshore_pump");
        long previousDay = world.getTimeOfDay();
        try (var session = FactorySession.open(world, path(context, "renewables"))) {
            world.setTimeOfDay(6_000); world.calculateAmbientDarkness(); process(session, solar);
            context.assertTrue(snapshot(world, solar).energy == 100, "Uncovered daytime solar panel did not produce bounded energy: topY="
                    + world.getTopY(Heightmap.Type.MOTION_BLOCKING, solar.getX(), solar.getZ()) + ", panelY=" + solar.getY() + ", day=" + world.isDay());
            world.setBlockState(solar.up(2), Blocks.STONE.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            finish(session, solar); process(session, solar);
            context.assertTrue(snapshot(world, solar).energy == 100, "Covered solar panel generated electricity");
            world.setBlockState(solar.up(2), Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            world.setTimeOfDay(18_000); world.calculateAmbientDarkness(); finish(session, solar); process(session, solar);
            context.assertTrue(snapshot(world, solar).energy == 100, "Solar panel generated electricity at night");
            process(session, pump);
            context.assertTrue(snapshot(world, pump).fluids.isEmpty(), "Offshore pump created water without a physical source");
            world.setBlockState(pump.down(), Blocks.WATER.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            finish(session, pump); process(session, pump);
            context.assertTrue(snapshot(world, pump).fluids.equals(Map.of("genesis:water", 100))
                    && world.getFluidState(pump.down()).isStill(), "Offshore intake did not use its real renewable water source");
            world.setBlockState(pump.down(), Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            finish(session, pump); process(session, pump);
            context.assertTrue(snapshot(world, pump).fluids.equals(Map.of("genesis:water", 100)), "Removing the water intake left an invisible water source");
        } finally {
            world.setTimeOfDay(previousDay); world.calculateAmbientDarkness();
            world.setBlockState(solar.up(2), Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            world.setBlockState(solar, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void interruptedCraftRecoveryCannotDropOrDuplicateItsPendingInventory(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos pos = base(context), power = pos.west();
        machine(world, pos, "assembler"); machine(world, power, "factory_generator");
        Path path = path(context, "recovery");
        try (var initial = FactorySession.open(world, path)) {
            initial.configure(pos, node -> { node.recipe = "genesis:gear"; node.items.set(0, item("genesis:iron_plate", 2)); });
            initial.configure(power, node -> node.energy = 1_000);
        }
        CheckedWorldFlush.flush(world, List.of(pos, power));
        var before = snapshot(world, pos); var paid = snapshot(world, power); var after = before.copy();
        after.items.set(0, ItemStack.EMPTY); after.items.set(9, item("genesis:gear", 1)); after.completed = 1;
        var energyAfter = paid.copy(); energyAfter.energy = 900;
        String itemKey = FactorySession.key("node", pos), powerKey = FactorySession.key("node", power);
        var store = WorldTransactionStore.open(path); var state = store.state(); state.addProperty("operations", 1);
        boolean interrupted = false;
        try {
            store.transact(state, List.of(new WorldTransactionStore.Change(itemKey, before.encode(world.getRegistryManager()), after.encode(world.getRegistryManager())),
                    new WorldTransactionStore.Change(powerKey, paid.encode(world.getRegistryManager()), energyAfter.encode(world.getRegistryManager()))),
                    new WorldTransactionStore.WorldAccess() {
                        public String read(String key) { return snapshot(world, key.equals(itemKey) ? pos : power).encode(world.getRegistryManager()); }
                        public void write(String key, String value) throws IOException {
                            if (key.equals(powerKey)) throw new IOException("Injected stop before power write");
                            ((FactoryNodeEntity) world.getBlockEntity(pos)).restore(FactoryNodeState.decode(value, world.getRegistryManager()));
                        }
                        public void flush() { }
                    });
        } catch (IOException expected) { interrupted = true; }
        context.assertTrue(interrupted && count(world, pos, "genesis:gear") == 1 && snapshot(world, power).energy == 1_000,
                "Fixture failed to interrupt its multi-node write");
        var session = FactorySession.open(world, path);
        var field = net.minecraft.server.MinecraftServer.class.getDeclaredField("genesis$chunkSaveFailure"); field.setAccessible(true);
        @SuppressWarnings("unchecked") var failures = (AtomicReference<IOException>) field.get(world.getServer());
        IOException previous = failures.get(); boolean stopped = false;
        failures.set(new IOException("Injected factory checkpoint failure"));
        try { session.recover(); } catch (IOException expected) { stopped = true; } finally { failures.set(previous); }
        context.assertTrue(stopped && session.pending() && WorldMutationProtection.isProtected(world, pos)
                && !world.breakBlock(pos, true), "Failed factory checkpoint exposed its recoverable output as drops");
        for (int reload = 0; reload < 2; reload++) {
            var reopened = FactorySession.open(world, path);
            context.assertTrue(reopened.recover() && !reopened.pending() && count(world, pos, "genesis:gear") == 1
                    && count(world, pos, "genesis:iron_plate") == 0 && snapshot(world, power).energy == 900,
                    "Recovery repeated output or failed to deduct its exact electricity");
            reopened.close();
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void unloadedMiningFrontierNeverForcesAChunkLoad(TestContext context) throws Exception {
        var world = context.getWorld(); int chunkX = 61_000, chunkZ = 61_000;
        world.getChunk(chunkX, chunkZ);
        int boundary = chunkX + 1;
        while (boundary < chunkX + 9 && world.isChunkLoaded(boundary, chunkZ)) boundary++;
        context.assertTrue(boundary < chunkX + 9, "No unloaded mining frontier");
        // Keep the machine's vanilla comparator/redstone footprint (±2) inside the loaded chunk.
        // The quarry still reaches eight blocks away, including the unknown chunk three blocks east.
        BlockPos pos = new BlockPos(boundary * 16 - 3, 80, chunkZ * 16 + 8);
        BlockPos unknown = pos.east(3);
        context.assertTrue(FactorySession.neighborhoodLoaded(world, pos), "Mining fixture lacks its loaded machine neighbourhood");
        context.assertTrue(!world.isChunkLoaded(unknown), "Fixture frontier was already loaded");
        machine(world, pos, "quarry");
        try (var session = FactorySession.open(world, path(context, "unknown"))) {
            // In the 17-wide quarry row, index 11 is the first cell in the unknown eastern chunk.
            session.configure(pos, node -> { node.filter = "minecraft:diamond"; node.cursor = 11; });
            context.assertTrue(!world.isChunkLoaded(unknown), "Mining fixture placement loaded its frontier before production");
            var runtime = new PerformanceRuntime(new PerformanceConfig("custom", 64, 1, 4, 16, 32)); runtime.beginTick(1);
            var batch = session.new Batch(runtime); FactoryProduction.process(batch, pos); batch.commit();
            context.assertTrue(!world.isChunkLoaded(unknown), "Mining loaded an initially unknown frontier chunk");
            int observed = runtime.budget().used().get(dev.genesis.core.runtime.TickBudget.Kind.SCAN_CELL);
            context.assertTrue(observed > 0 && observed <= 64,
                    "Mining did not run or exceeded its shared observation budget: " + runtime.budget().used());
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void idleSearchProgressesWithoutCheckpointWritesAndFullOutputsSkipScanning(TestContext context) throws Exception {
        var world = context.getWorld(); BlockPos anchor = base(context);
        BlockPos quarry = new BlockPos(anchor.getX(), Math.max(anchor.getY(), world.getBottomY() + 20), anchor.getZ());
        BlockPos dryPump = anchor.east(5); machine(world, quarry, "quarry"); machine(world, dryPump, "offshore_pump");
        int targetIndex = 3_000, side = 17;
        BlockPos ore = quarry.add(targetIndex % side - 8, -1 - targetIndex / (side * side), (targetIndex / side) % side - 8);
        world.setBlockState(ore, Blocks.DIAMOND_ORE.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        Path path = path(context, "idle");
        try (var session = FactorySession.open(world, path)) {
            session.configure(quarry, node -> node.filter = "minecraft:diamond");
            String initialNode = snapshot(world, quarry).encode(world.getRegistryManager());
            String initialPump = snapshot(world, dryPump).encode(world.getRegistryManager());
            byte[] initialFile = Files.readAllBytes(path);
            for (int scan = 0; scan < 23; scan++) process(session, quarry, dryPump);
            context.assertTrue(initialNode.equals(snapshot(world, quarry).encode(world.getRegistryManager()))
                    && initialPump.equals(snapshot(world, dryPump).encode(world.getRegistryManager()))
                    && java.util.Arrays.equals(initialFile, Files.readAllBytes(path)),
                    "Idle scanning or a dry pump rewrote persistent node/journal metadata");
            process(session, quarry);
            context.assertTrue(snapshot(world, quarry).job.contains("minecraft:diamond_ore") && snapshot(world, quarry).cursor == targetIndex + 1,
                    "Transient search kept restarting or failed to persist the selected work target");
            session.configure(quarry, node -> {
                node.job = ""; node.readyAt = 0;
                for (int slot = 9; slot < 18; slot++) node.items.set(slot, new ItemStack(Items.STONE, 64));
            });
            String full = snapshot(world, quarry).encode(world.getRegistryManager());
            var runtime = new PerformanceRuntime(PerformanceConfig.low()); runtime.beginTick(1);
            var batch = session.new Batch(runtime); FactoryProduction.process(batch, quarry); batch.commit();
            context.assertTrue(runtime.budget().used().get(dev.genesis.core.runtime.TickBudget.Kind.SCAN_CELL) == 0
                    && full.equals(snapshot(world, quarry).encode(world.getRegistryManager())),
                    "A completely full quarry still scanned or changed its metadata");
        } finally {
            world.setBlockState(quarry, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            world.setBlockState(ore, Blocks.AIR.getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
        }
        context.complete();
    }

    private static BlockPos base(TestContext context) { return context.getAbsolutePos(new BlockPos(20, 4, 20)); }
    private static void machine(ServerWorld world, BlockPos pos, String kind) {
        world.setBlockState(pos, FactoryContent.block(kind).getDefaultState().with(FactoryNodeBlock.FACING, Direction.EAST),
                Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
    }
    private static FactoryNodeState snapshot(ServerWorld world, BlockPos pos) { return ((FactoryNodeEntity) world.getBlockEntity(pos)).snapshot(); }
    private static ItemStack item(String id, int count) { return new ItemStack(Registries.ITEM.get(Identifier.of(id)), count); }
    private static int count(ServerWorld world, BlockPos pos, String id) { return FactorySession.count(snapshot(world, pos).items, FactorySession.range(0, 27), id); }
    private static void finish(FactorySession session, BlockPos pos) throws IOException { session.configure(pos, node -> node.readyAt = 0); }
    private static void process(FactorySession session, BlockPos... positions) throws IOException {
        var runtime = new PerformanceRuntime(PerformanceConfig.balanced()); runtime.beginTick(1);
        var batch = session.new Batch(runtime);
        for (BlockPos pos : positions) if (!FactoryThermal.process(batch, pos)) FactoryProduction.process(batch, pos);
        batch.commit();
    }
    private static void unlock(FactorySession session) throws IOException {
        var batch = session.new Batch(null); ResearchCatalog.all().keySet().forEach(id -> batch.global.getAsJsonObject("technologies").addProperty(id, true)); batch.commit();
    }
    private static Path path(TestContext context, String name) {
        return context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest/factory-production-" + name + "-" + UUID.randomUUID() + ".json");
    }
}
