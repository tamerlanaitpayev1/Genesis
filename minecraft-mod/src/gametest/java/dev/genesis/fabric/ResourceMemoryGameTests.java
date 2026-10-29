package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.fabric.live.LiveResourceMemory;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Controlled physical fixtures exercise the real controller, journal and native navigation; not learned intelligence. */
public final class ResourceMemoryGameTests implements FabricGameTest {
    private static final String BERRY = "minecraft:sweet_berries";
    private static final String[] LEDGERS = {"initialItems", "produced", "crafted", "consumed", "imported", "exported"};

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 200)
    public void actualHarvestChangesOnlyActorsExperienceAndReopensWithoutDuplicateYield(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, 2, "memory-physical-harvest");
        BlockPos bush = fixture.stockpile.east(4);
        ripe(context, bush);
        fixture.seed(state -> {
            task(person(state, 0), "BERRIES", bush, bush.west());
            task(person(state, 1), "REST", fixture.stockpile, fixture.stockpile.south());
            person(state, 1).addProperty("fatigue", 100);
        });
        run(context, fixture, 180, () -> {
            JsonObject state = fixture.colony.snapshot();
            if (count(state, "produced", BERRY) == 0) return false;
            var actor = memory(state, 0);
            var other = memory(state, 1);
            var learned = sighting(actor, bush);
            context.assertTrue(learned.successes() == 1 && learned.present() && learned.observedAt() == learned.lastSuccessAt(),
                    "Real harvest failed to record the actor's firsthand successful source");
            context.assertTrue(other.sightings().isEmpty(), "A resting nonactor inherited another resident's source experience");
            context.assertTrue(count(state, "produced", BERRY) == 2 && count(person(state, 0), "cargo", BERRY) == 2
                            && context.getWorld().getBlockState(bush).get(SweetBerryBushBlock.AGE) == 1,
                    "Physical harvest or its exactly-once cargo/ledger result changed");
            fixture.colony.setPaused(true);
            reopen(context, fixture);
            reopen(context, fixture);
            context.assertTrue(memory(fixture.colony.snapshot(), 0).equals(actor)
                            && memory(fixture.colony.snapshot(), 1).equals(other)
                            && count(fixture.colony.snapshot(), "produced", BERRY) == 2,
                    "Disk continuation lost individual experience or repeated a committed harvest");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 450)
    public void rememberedSuccessfulBushIsChosenBeforeCloserUnknownRipeBush(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, 1, "memory-choice-preference");
        BlockPos unknown = fixture.stockpile.west(4), known = fixture.stockpile.east(6);
        ripe(context, unknown); ripe(context, known);
        fixture.seed(state -> {
            state.addProperty("tick", 10);
            JsonObject resident = person(state, 0);
            // This prior successful-source record is a controlled fixture. The actual
            // subsequent choice is made by the colony, with both real bushes available.
            var memory = LiveResourceMemory.harvested(LiveResourceMemory.empty("resident-1"),
                    LiveResourceMemory.Kind.BERRIES, cell(known), cell(known.west()), 10, true);
            resident.add("resourceMemory", LiveResourceMemory.json(memory));
            task(resident, "REST", fixture.stockpile, fixture.stockpile.south());
            resident.addProperty("fatigue", 100);
        });
        run(context, fixture, 420, () -> {
            JsonObject state = fixture.colony.snapshot();
            JsonObject resident = person(state, 0);
            if (!resident.get("task").getAsString().equals("BERRIES")) return false;
            context.assertTrue(state.get("tick").getAsLong() >= 150,
                    "Rest fixture ended before both source locations could enter the bounded terrain index");
            context.assertTrue(position(resident.getAsJsonObject("target")).equals(known),
                    "Personal successful-source preference did not affect actual controller selection");
            context.assertTrue(context.getWorld().getBlockState(unknown).get(SweetBerryBushBlock.AGE) == 3
                            && context.getWorld().getBlockState(known).get(SweetBerryBushBlock.AGE) == 3
                            && count(state, "produced", BERRY) == 0,
                    "Selection fixture lost the alternative or invented a new harvest");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 900)
    public void realFailedRouteCooldownSurvivesReopenAndExpiresForChangedTerrain(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, 1, "memory-route-replay");
        BlockPos bush = fixture.stockpile.east(8);
        ripe(context, bush);
        wall(context, bush, true);
        int[] phase = {0};
        long[] blockedUntil = {0};
        boolean[] wallOpened = {false};
        run(context, fixture, 850, () -> {
            JsonObject state = fixture.colony.snapshot();
            LiveResourceMemory.State memory = memory(state, 0);
            long tick = state.get("tick").getAsLong();
            if (phase[0] == 0) {
                var failed = memory.sightings().stream().filter(value -> value.kind() == LiveResourceMemory.Kind.BERRIES
                        && value.cell().equals(cell(bush)) && value.failures() > 0).findFirst();
                if (failed.isEmpty()) return false;
                context.assertTrue(failed.get().successes() == 0 && count(state, "produced", BERRY) == 0,
                        "Blocked source yielded food or successful experience");
                blockedUntil[0] = failed.get().blockedUntil();
                fixture.colony.setPaused(true);
                reopen(context, fixture);
                context.assertTrue(memory(fixture.colony.snapshot(), 0).equals(memory),
                        "Closing/reopening forgot an actual route failure");
                fixture.colony.setPaused(false);
                phase[0] = 1;
                return false;
            }
            if (phase[0] == 1 && tick < blockedUntil[0]) {
                context.assertTrue(sighting(memory, bush).failures() == 1
                                && count(state, "produced", BERRY) == 0
                                && !person(state, 0).get("task").getAsString().equals("BERRIES"),
                        "Persisted personal cooldown allowed a repeated probe or task before expiry");
                if (!wallOpened[0] && tick >= blockedUntil[0] - 100) {
                    wall(context, bush, false); wallOpened[0] = true;
                }
                return false;
            }
            phase[0] = 2;
            if (count(state, "produced", BERRY) == 0) return false;
            var success = sighting(memory, bush);
            context.assertTrue(success.failures() == 1 && success.successes() == 1 && success.consecutiveFailures() == 0
                            && success.blockedUntil() == 0 && count(state, "produced", BERRY) == 2,
                    "Expired route memory permanently blocked changed terrain or did not learn the eventual success");
            fixture.colony.setPaused(true);
            reopen(context, fixture);
            return true;
        });
    }

    private static final class Fixture {
        final TestContext context;
        final BlockPos stockpile;
        final Path journal;
        final String name;
        LiveSettlement colony;

        Fixture(TestContext context, int population, String name) throws IOException {
            this.context = context; this.name = name;
            stockpile = SettlementFixture.prepare(context);
            context.getWorld().setBlockState(stockpile, Blocks.BARREL.getDefaultState());
            Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory);
            journal = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), stockpile, population, journal);
            colony.setPaused(false);
        }

        void seed(Consumer<JsonObject> mutation) throws IOException {
            colony.close();
            var disk = WorldTransactionStore.open(journal);
            JsonObject state = disk.state(); mutation.accept(state); disk.updateState(state);
            colony = LiveSettlement.open(context.getWorld().getServer(), journal);
            colony.setPaused(false);
        }
    }

    @FunctionalInterface private interface Step { boolean run() throws IOException; }

    private static void run(TestContext context, Fixture fixture, int deadline, Step step) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try {
                fixture.colony.tick(); assertBalance(context, fixture);
                if (!step.run()) return;
                evidence(fixture, null); fixture.colony.close(); done[0] = true; context.complete();
            } catch (IOException failure) {
                done[0] = true; failed(fixture, failure); throw new RuntimeException(failure);
            } catch (RuntimeException | Error failure) {
                done[0] = true; failed(fixture, failure); throw failure;
            }
        });
        context.runAtTick(deadline, () -> {
            if (done[0]) return;
            done[0] = true;
            try { context.assertTrue(false, "Personal resource fixture stalled: " + fixture.colony.status()); }
            catch (RuntimeException | Error failure) { failed(fixture, failure); throw failure; }
        });
    }

    private static void reopen(TestContext context, Fixture fixture) throws IOException {
        Map<String, Integer> before = stock(fixture);
        fixture.colony.close();
        var disk = WorldTransactionStore.open(fixture.journal);
        context.assertTrue(disk.pending().isEmpty(), "Ordinary memory checkpoint left unfinished WAL changes");
        JsonObject expected = disk.state(); expected.addProperty("paused", true);
        fixture.colony = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
        context.assertTrue(expected.equals(fixture.colony.snapshot()) && before.equals(stock(fixture)),
                "Disk reopen changed individual memory, cargo, needs or physical inventory");
        assertBalance(context, fixture);
    }

    private static void ripe(TestContext context, BlockPos pos) {
        context.getWorld().setBlockState(pos, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3));
    }

    private static void wall(TestContext context, BlockPos center, boolean closed) {
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
            if (Math.abs(x) != 2 && Math.abs(z) != 2) continue;
            for (int y = 0; y < 3; y++)
                context.getWorld().setBlockState(center.add(x, y, z), (closed ? Blocks.STONE : Blocks.AIR).getDefaultState());
        }
    }

    private static void task(JsonObject person, String task, BlockPos target, BlockPos standing) {
        person.addProperty("task", task); person.add("target", position(target));
        person.addProperty("x", standing.getX() + 0.5); person.addProperty("y", standing.getY());
        person.addProperty("z", standing.getZ() + 0.5); person.addProperty("work", 0); person.addProperty("stalled", 0);
    }

    private static void assertBalance(TestContext context, Fixture fixture) {
        JsonObject state = fixture.colony.snapshot();
        Map<String, Integer> actual = stock(fixture);
        for (var value : state.getAsJsonArray("residents")) {
            JsonObject resident = value.getAsJsonObject();
            resident.getAsJsonObject("cargo").entrySet().forEach(item -> actual.merge(item.getKey(), item.getValue().getAsInt(), Integer::sum));
            resident.getAsJsonObject("tools").keySet().forEach(item -> actual.merge(item, 1, Integer::sum));
        }
        Set<String> items = new HashSet<>(actual.keySet());
        for (String field : LEDGERS) items.addAll(state.getAsJsonObject(field).keySet());
        for (String item : items) context.assertTrue(actual.getOrDefault(item, 0) == count(state, "initialItems", item)
                        + count(state, "produced", item) + count(state, "crafted", item) + count(state, "imported", item)
                        - count(state, "consumed", item) - count(state, "exported", item),
                "Resource memory changed the physical resource balance for " + item);
        context.assertTrue(context.getWorld().getEntitiesByClass(ItemEntity.class, new Box(fixture.stockpile).expand(16),
                ignored -> true).isEmpty(), "Journaled harvest also produced loose duplicate items");
    }

    private static Map<String, Integer> stock(Fixture fixture) {
        var counts = new HashMap<String, Integer>();
        var barrel = (BarrelBlockEntity) fixture.context.getWorld().getBlockEntity(fixture.stockpile);
        for (int slot = 0; slot < barrel.size(); slot++) {
            ItemStack item = barrel.getStack(slot);
            if (!item.isEmpty()) counts.merge(Registries.ITEM.getId(item.getItem()).toString(), item.getCount(), Integer::sum);
        }
        return counts;
    }

    private static void evidence(Fixture fixture, Throwable failure) throws IOException {
        var report = new JsonObject();
        report.addProperty("scope", "Physical GameTest with explicitly controlled task/history/terrain fixtures; not natural survival or learned AI");
        report.addProperty("scenario", fixture.name);
        report.addProperty("result", failure == null ? "ASSERTIONS_PASSED_BEFORE_CLEANUP" : "FAILED");
        if (failure != null) report.addProperty("failure", failure.toString());
        report.add("state", fixture.colony.snapshot());
        Files.writeString(fixture.journal.resolveSibling(fixture.journal.getFileName() + ".observation-" + UUID.randomUUID() + ".json"),
                report.toString(), StandardOpenOption.CREATE_NEW);
    }

    private static void failed(Fixture fixture, Throwable failure) {
        try { evidence(fixture, failure); }
        catch (IOException | RuntimeException captureFailure) { failure.addSuppressed(captureFailure); }
        finally {
            try { fixture.colony.close(); }
            catch (IOException | RuntimeException closeFailure) { failure.addSuppressed(closeFailure); }
        }
    }

    private static LiveResourceMemory.State memory(JsonObject state, int index) {
        JsonObject person = person(state, index);
        return LiveResourceMemory.read(person.getAsJsonObject("resourceMemory"), person.get("id").getAsString(), state.get("tick").getAsLong());
    }
    private static LiveResourceMemory.Sighting sighting(LiveResourceMemory.State memory, BlockPos cell) {
        return memory.sightings().stream().filter(value -> value.kind() == LiveResourceMemory.Kind.BERRIES
                && value.cell().equals(cell(cell))).findFirst().orElseThrow();
    }
    private static JsonObject person(JsonObject state, int index) { return state.getAsJsonArray("residents").get(index).getAsJsonObject(); }
    private static int count(JsonObject object, String field, String item) {
        var values = object.getAsJsonObject(field); return values.has(item) ? values.get(item).getAsInt() : 0;
    }
    private static LiveResourceMemory.Cell cell(BlockPos pos) { return new LiveResourceMemory.Cell(pos.getX(), pos.getY(), pos.getZ()); }
    private static JsonObject position(BlockPos pos) {
        var value = new JsonObject(); value.addProperty("x", pos.getX()); value.addProperty("y", pos.getY()); value.addProperty("z", pos.getZ()); return value;
    }
    private static BlockPos position(JsonObject pos) { return new BlockPos(pos.get("x").getAsInt(), pos.get("y").getAsInt(), pos.get("z").getAsInt()); }
}
