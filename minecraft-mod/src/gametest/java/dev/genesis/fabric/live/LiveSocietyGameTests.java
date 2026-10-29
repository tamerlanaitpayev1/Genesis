package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

/** Controlled calendar, built shelter and hunger fixtures; actual controller, entities, food and journal. */
public final class LiveSocietyGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();

    @GameTest(templateName = TEMPLATE, tickLimit = 120)
    public void automaticHousingPreservesEmptyEngineeringSitesAndReloads(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos barrel = prepare(context);
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.BREAD, 64));
        Path journal = journal(context, "housing-engineering-reservations");
        JsonObject fixture;
        try (var created = LiveSettlement.create(world, barrel, 4, journal)) { fixture = created.snapshot(); }
        Set<BlockPos> existing = new HashSet<>();
        for (var entry : fixture.getAsJsonArray("shelterBlocks")) {
            BlockPos position = position(entry.getAsJsonObject());
            world.setBlockState(position, Blocks.OAK_LOG.getDefaultState());
            existing.add(position);
        }
        fixture.add("built", fixture.getAsJsonArray("shelterBlocks").deepCopy());
        fixture.addProperty("developing", true);
        fixture.addProperty("tick", 1180);
        world.setBlockState(barrel.add(0, -1, 5), Blocks.WATER.getDefaultState());
        // Choose the exact first clear housing candidate. Without reserving engineering sites,
        // this air cell is selected by the automatic extension and makes the save unloadable.
        var unreserved = LiveSitePlanner.shelters(world, barrel, 1, existing);
        BlockPos smelter = unreserved.stream().filter(pos -> pos.getY() == barrel.getY()).findFirst().orElseThrow();
        Set<BlockPos> withSmelter = new HashSet<>(existing);
        withSmelter.add(smelter); withSmelter.add(smelter.down());
        BlockPos quarry = LiveSitePlanner.shelters(world, barrel, 1, withSmelter).stream()
                .filter(pos -> pos.getY() == barrel.getY()).findFirst().orElseThrow();
        WorldTransactionStore.open(journal).updateState(fixture);
        JsonObject expanded;
        try (var colony = LiveSettlement.open(world.getServer(), journal)) {
            colony.configureSmelter(smelter);
            colony.configureQuarry(quarry);
            colony.setPaused(false);
            for (int tick = 0; tick < 20; tick++) colony.tick();
            expanded = colony.snapshot();
            context.assertTrue(expanded.getAsJsonArray("shelterBlocks").size() == 24,
                    "Supplied four-person colony failed to plan one additional shelter: " + expanded.getAsJsonArray("history"));
            for (var entry : expanded.getAsJsonArray("shelterBlocks")) {
                BlockPos pos = position(entry.getAsJsonObject());
                if (existing.contains(pos)) continue;
                long dx = (long) pos.getX() - quarry.getX(), dz = (long) pos.getZ() - quarry.getZ();
                context.assertTrue(!pos.equals(smelter) && dx * dx + dz * dz > 16,
                        "Housing occupied the reserved unbuilt smelter or excavated quarry footprint");
            }
            context.assertTrue(world.getBlockState(smelter).isAir() && world.getBlockState(quarry).isAir(),
                    "Planning altered an engineering site instead of reserving it");
            context.assertTrue(bread(inventory) == 64 && consumed(expanded) == 0,
                    "Housing planning created or consumed resources before construction");
            colony.save();
        }
        try (var restored = LiveSettlement.open(world.getServer(), journal)) {
            var saved = restored.snapshot();
            context.assertTrue(saved.getAsJsonArray("shelterBlocks").equals(expanded.getAsJsonArray("shelterBlocks"))
                            && position(saved.getAsJsonObject("smelter")).equals(smelter)
                            && position(saved.getAsJsonObject("quarryCenter")).equals(quarry),
                    "Save/reopen rejected or changed the growth plan and engineering reservations");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 120)
    public void developmentAfterPopulationGrowthKeepsThePersistedFortyPlotBound(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos barrel = prepare(context);
        for (int dz : new int[]{-8, 0, 8})
            world.setBlockState(barrel.add(-10, -1, dz), Blocks.WATER.getDefaultState());
        context.assertTrue(LiveFarming.findPlots(world, barrel, 16, Set.of()).size() > 40,
                "Fixture needs enough actual irrigated soil to distinguish a forty-plot cap");
        Path journal = journal(context, "grown-development-cap");
        JsonObject fixture;
        try (var created = LiveSettlement.create(world, barrel, 10, journal)) { fixture = created.snapshot(); }
        // Twelve adults are a controlled growth fixture, not a claim of twelve natural births.
        for (int number = 11; number <= 12; number++) {
            var resident = fixture.getAsJsonArray("residents").get(0).getAsJsonObject().deepCopy();
            resident.addProperty("id", "resident-" + number);
            resident.add("resourceMemory", LiveResourceMemory.json(LiveResourceMemory.empty("resident-" + number)));
            resident.add("agentExperience", LiveAgentExperienceJson.json(dev.genesis.core.agent.AgentExperience.empty("resident-" + number)));
            resident.add("spatialMemory", LiveAgentSpatialMemoryJson.json(dev.genesis.core.agent.AgentSpatialMemory.empty("resident-" + number)));
            resident.add("witnessMemory", LiveAgentFactsJson.json(dev.genesis.core.agent.AgentPerception.empty("resident-" + number)));
            fixture.getAsJsonArray("residents").add(resident);
        }
        fixture.add("society", JSON.toJsonTree(LiveSociety.founders(1, 0,
                IntStream.rangeClosed(1, 12).mapToObj(number -> "resident-" + number).toList())));
        WorldTransactionStore.open(journal).updateState(fixture);
        JsonObject planned;
        try (var colony = LiveSettlement.open(world.getServer(), journal)) {
            colony.develop();
            planned = colony.snapshot();
            context.assertTrue(planned.getAsJsonArray("farmPlots").size() == 40,
                    "Growth produced a development plan beyond the saved forty-plot bound, or the fixture lacked accessible soil");
            colony.save();
        }
        try (var restored = LiveSettlement.open(world.getServer(), journal)) {
            context.assertTrue(restored.snapshot().getAsJsonArray("farmPlots").equals(planned.getAsJsonArray("farmPlots"))
                            && restored.snapshot().getAsJsonArray("residents").size() == 12,
                    "Saving grown development lost residents or rejected the farm plan");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 1800)
    public void physicalBirthAndInterruptedCareSpendRealFoodAndRestoreExactBiography(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos barrel = prepare(context);
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.BREAD, 64));
        Path journal = journal(context, "physical-family");
        JsonObject fixture;
        try (var created = LiveSettlement.create(world, barrel, 2, journal)) {
            fixture = created.snapshot();
        }
        // The fixture supplies already-built physical housing; this test does not claim autonomous construction.
        for (var entry : fixture.getAsJsonArray("shelterBlocks"))
            world.setBlockState(position(entry.getAsJsonObject()), Blocks.OAK_LOG.getDefaultState());
        fixture.add("built", fixture.getAsJsonArray("shelterBlocks").deepCopy());
        world.setBlockState(barrel.add(0, -1, 5), Blocks.WATER.getDefaultState());
        LiveSociety.State ready = preparedFamily(fixture);
        fixture.addProperty("tick", ready.lastTick());
        fixture.add("society", JSON.toJsonTree(ready));
        WorldTransactionStore.open(journal).updateState(fixture);
        LiveSettlement[] colony = {LiveSettlement.open(world.getServer(), journal)};
        colony[0].setPaused(false);
        int[] phase = {0};
        boolean[] carried = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                if (state.getAsJsonArray("residents").size() < 3) return;
                JsonObject child = resident(state, "resident-3");
                context.assertTrue(Set.of("IDLE", "DRINK", "REST", "CHILD_FOLLOW").contains(child.get("task").getAsString()),
                        "A biological child was assigned adult work: " + child);
                context.assertTrue(child.getAsJsonObject("cargo").isEmpty() && child.getAsJsonObject("tools").isEmpty(),
                        "A child received work inventory instead of care");
                if (phase[0] == 0) {
                    context.assertTrue(consumed(state) == 2 && bread(inventory) == 62,
                            "Birth did not debit exactly two real bread items");
                    context.assertTrue(entity(colony[0], "resident-3").isBaby(), "Newborn was not a real baby entity");
                    var biography = society(state).person("resident-3");
                    context.assertTrue(biography.biology().ageMonths() == 0 && biography.parents().size() == 2
                            && biography.caregivers().equals(biography.parents()) && biography.memory().entries().isEmpty(),
                            "Birth copied adult age, inventory or memories");
                    JsonObject exactLife = state.getAsJsonObject("society").deepCopy();
                    colony[0].close();
                    colony[0] = LiveSettlement.open(world.getServer(), journal);
                    colony[0].tick();
                    context.assertTrue(exactLife.equals(colony[0].snapshot().getAsJsonObject("society"))
                            && colony[0].residents().size() == 3 && entity(colony[0], "resident-3").isBaby(),
                            "Reopening changed the biography or duplicated the newborn");
                    colony[0].close();
                    var store = WorldTransactionStore.open(journal);
                    var hungry = store.state();
                    // Exercise care promptly without claiming that 45 hunger appeared naturally.
                    var hungryChild = resident(hungry, "resident-3");
                    hungryChild.addProperty("hunger", 45);
                    hungryChild.addProperty("x", barrel.getX() + 6.5);
                    hungryChild.addProperty("y", barrel.getY());
                    hungryChild.addProperty("z", barrel.getZ() + 0.5);
                    store.updateState(hungry);
                    colony[0] = LiveSettlement.open(world.getServer(), journal);
                    colony[0].setPaused(false);
                    phase[0] = 1;
                    return;
                }
                if (phase[0] == 1) {
                    for (var entry : state.getAsJsonArray("residents")) {
                        var person = entry.getAsJsonObject();
                        if (!person.get("task").getAsString().equals("FEED_CHILD")) continue;
                        context.assertTrue(person.getAsJsonObject("cargo").get("minecraft:bread").getAsInt() == 1
                                && bread(inventory) == 61 && consumed(state) == 2,
                                "Pickup consumed, duplicated or failed to hold the child's real meal");
                        carried[0] = true;
                        colony[0].close();
                        colony[0] = LiveSettlement.open(world.getServer(), journal);
                        context.assertTrue(resident(colony[0].snapshot(), person.get("id").getAsString())
                                .get("task").getAsString().equals("FEED_CHILD"), "Reload lost an interrupted feeding task");
                        colony[0].setPaused(false);
                        phase[0] = 2;
                        return;
                    }
                    return;
                }
                if (consumed(state) < 3) return;
                context.assertTrue(carried[0] && consumed(state) == 3 && bread(inventory) == 61
                        && child.get("hunger").getAsDouble() < 20, "Actual delivery failed to feed the child exactly once");
                var biography = society(state).person("resident-3");
                context.assertTrue(!biography.memory().entries().isEmpty() && !biography.relationships().relationships().isEmpty(),
                        "Received care did not become the child's own experience");
                for (var entry : state.getAsJsonArray("residents"))
                    context.assertTrue(entry.getAsJsonObject().getAsJsonObject("cargo").isEmpty(), "Delivered meal remained in cargo");
                JsonObject exactLife = state.getAsJsonObject("society").deepCopy();
                colony[0].close();
                try (var restored = LiveSettlement.open(world.getServer(), journal)) {
                    for (int tick = 0; tick < 20; tick++) restored.tick();
                    context.assertTrue(exactLife.equals(restored.snapshot().getAsJsonObject("society"))
                            && restored.residents().size() == 3 && consumed(restored.snapshot()) == 3 && bread(inventory) == 61,
                            "Repeated paused reopening duplicated birth or delivery");
                }
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(1790, () -> context.assertTrue(done[0], "Family/care fixture stalled, phase=" + phase[0]
                + " | " + colony[0].status() + " | " + colony[0].snapshot().getAsJsonArray("residents")));
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 450)
    public void violenceIsWitnessedLocallyAndPersistsARealRetreat(TestContext context) throws Exception {
        var world = context.getWorld();
        BlockPos barrel = prepare(context);
        Path journal = journal(context, "local-violence");
        JsonObject fixture;
        try (var created = LiveSettlement.create(world, barrel, 3, journal)) { fixture = created.snapshot(); }
        int[] offsets = {-4, -1, 17};
        for (int index = 0; index < 3; index++) {
            var person = resident(fixture, "resident-" + (index + 1));
            person.addProperty("x", barrel.getX() + offsets[index] + 0.5);
            person.addProperty("z", barrel.getZ() + 4.5);
        }
        WorldTransactionStore.open(journal).updateState(fixture);
        LiveSettlement[] colony = {LiveSettlement.open(world.getServer(), journal)};
        colony[0].tick();
        var victim = entity(colony[0], "resident-1");
        var witness = entity(colony[0], "resident-2");
        Vec3d witnessStart = witness.getPos();
        var attacker = new ZombieEntity(EntityType.ZOMBIE, world);
        attacker.refreshPositionAndAngles(victim.getX() - 1, victim.getY(), victim.getZ(), 0, 0);
        context.assertTrue(victim.damage(world.getDamageSources().mobAttack(attacker), 4), "Real attacker damage was rejected");
        JsonObject hit = colony[0].snapshot();
        var witnesses = hit.getAsJsonArray("incidents").get(0).getAsJsonObject().getAsJsonArray("witnesses");
        context.assertTrue(witnesses.toString().contains("resident-2") && !witnesses.toString().contains("resident-3"),
                "Violence did not distinguish a local witness from a distant resident");
        context.assertTrue(society(hit).person("resident-2").stress() > 0
                && society(hit).person("resident-3").stress() == 0, "Unseen violence changed a distant resident's stress");
        JsonObject exactLife = hit.getAsJsonObject("society").deepCopy();
        var exactIncidents = hit.getAsJsonArray("incidents").deepCopy();
        colony[0].close();
        colony[0] = LiveSettlement.open(world.getServer(), journal);
        context.assertTrue(exactLife.equals(colony[0].snapshot().getAsJsonObject("society"))
                && exactIncidents.equals(colony[0].snapshot().getAsJsonArray("incidents")), "Reload lost local violence experience");
        colony[0].setPaused(false);
        boolean[] fled = {false}, done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                colony[0].tick();
                JsonObject state = colony[0].snapshot();
                if (resident(state, "resident-2").get("task").getAsString().equals("FLEE")) fled[0] = true;
                context.assertTrue(!resident(state, "resident-3").get("task").getAsString().equals("FLEE"),
                        "Distant non-witness received a retreat task");
                var current = entity(colony[0], "resident-2");
                if (!fled[0] || current.getPos().squaredDistanceTo(witnessStart) < 4) return;
                context.assertTrue(current.squaredDistanceTo(victim.getPos()) > witnessStart.squaredDistanceTo(victim.getPos()),
                        "Witness moved closer to the remembered danger");
                colony[0].close();
                attacker.discard();
                done[0] = true;
                context.complete();
            } catch (IOException exception) { throw new RuntimeException(exception); }
        });
        context.runAtTick(440, () -> context.assertTrue(done[0], "Local witness did not physically retreat: "
                + colony[0].snapshot().getAsJsonArray("residents")));
    }

    private static LiveSociety.State preparedFamily(JsonObject fixture) {
        List<String> ids = List.of("resident-1", "resident-2");
        var observations = ids.stream().map(id -> {
            var person = resident(fixture, id);
            return new LiveSociety.Observation(id, person.get("x").getAsDouble(), person.get("y").getAsDouble(),
                    person.get("z").getAsDouble(), 100, 20, 20, 0, 0);
        }).toList();
        for (long seed = 1; seed <= 1000; seed++) {
            var state = LiveSociety.founders(seed, 0, ids, new LiveSociety.Config(20, 1, 36, 1200));
            // Familiarity requires separate meetings at least 200 ticks apart, even with an accelerated calendar.
            for (int tick = 200; tick <= 600; tick += 200)
                state = LiveSociety.advance(state, tick, observations, new LiveSociety.Habitat(64, 4, true));
            if (!state.plans().isEmpty()) return state;
        }
        throw new AssertionError("No compatible deterministic founder pair found");
    }

    private static BlockPos prepare(TestContext context) {
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++)
            context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
        return barrel;
    }
    private static Path journal(TestContext context, String name) throws IOException {
        Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
        Files.createDirectories(directory);
        return directory.resolve(name + "-" + UUID.randomUUID() + ".json");
    }
    private static JsonObject resident(JsonObject state, String id) {
        for (var entry : state.getAsJsonArray("residents"))
            if (entry.getAsJsonObject().get("id").getAsString().equals(id)) return entry.getAsJsonObject();
        throw new AssertionError("Missing resident " + id);
    }
    private static LiveResident entity(LiveSettlement colony, String id) {
        return colony.residents().stream().filter(value -> value.residentId().equals(id)).findFirst().orElseThrow();
    }
    private static LiveSociety.State society(JsonObject state) { return JSON.fromJson(state.get("society"), LiveSociety.State.class); }
    private static int consumed(JsonObject state) {
        return state.getAsJsonObject("consumed").has("minecraft:bread") ? state.getAsJsonObject("consumed").get("minecraft:bread").getAsInt() : 0;
    }
    private static int bread(BarrelBlockEntity inventory) {
        int result = 0;
        for (int slot = 0; slot < inventory.size(); slot++) if (inventory.getStack(slot).isOf(Items.BREAD)) result += inventory.getStack(slot).getCount();
        return result;
    }
    private static BlockPos position(JsonObject pos) { return new BlockPos(pos.get("x").getAsInt(), pos.get("y").getAsInt(), pos.get("z").getAsInt()); }
}
