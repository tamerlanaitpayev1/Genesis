package dev.genesis.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import dev.genesis.core.social.PersonalMemory;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.fabric.live.LiveSociety;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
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
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Explicit hunger/position fixtures; real selection, navigation, barrel, cargo, delivery and disk WAL. */
public final class AdultAidGameTests implements FabricGameTest {
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final String BREAD = "minecraft:bread";
    private static final String[] LEDGERS = {"initialItems", "produced", "crafted", "consumed", "imported", "exported"};

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 500)
    public void voluntaryDeliveryAfterDiskReopenConsumesOneRealMealAndKeepsPersonalEvidence(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, "adult-aid-delivery-reopen");
        fixture.seed(state -> { });
        int[] phase = {0};
        run(context, fixture, 470, () -> {
            JsonObject state = fixture.colony.snapshot();
            LiveSociety.State social = society(state);
            context.assertTrue(social.person("resident-3").memory().entries().isEmpty(),
                    "Uninvolved resident received the local request or another resident's aid memory");
            if (phase[0] == 0) {
                if (!person(state, 0).get("task").getAsString().equals("FEED_ADULT")) return false;
                context.assertTrue(count(person(state, 0), "cargo", BREAD) == 1 && stock(fixture).getOrDefault(BREAD, 0) == 5
                                && count(state, "consumed", BREAD) == 0,
                        "Physical pickup did not move exactly one meal from the real barrel into the helper's cargo");
                context.assertTrue(events(social, 0, PersonalMemory.Kind.REQUEST) == 1
                                && events(social, 1, PersonalMemory.Kind.REQUEST) == 1
                                && events(social, 0, PersonalMemory.Kind.GIFT) == 0
                                && social.person("resident-2").relationships().get(0).trust() == 0,
                        "Request or pickup was confused with delivery and earned premature relationship credit");
                fixture.colony.setPaused(true);
                reopen(context, fixture); reopen(context, fixture);
                context.assertTrue(person(fixture.colony.snapshot(), 0).get("task").getAsString().equals("FEED_ADULT")
                                && person(fixture.colony.snapshot(), 0).get("careTarget").getAsString().equals("resident-2"),
                        "Disk continuation lost the real meal's delivery task or recipient");
                fixture.colony.setPaused(false);
                phase[0] = 1;
                return false;
            }
            if (events(social, 0, PersonalMemory.Kind.GIFT) == 0) return false;
            context.assertTrue(events(social, 0, PersonalMemory.Kind.GIFT) == 1
                            && events(social, 1, PersonalMemory.Kind.GIFT) == 1
                            && count(state, "consumed", BREAD) == 1 && stock(fixture).getOrDefault(BREAD, 0) == 5
                            && count(person(state, 0), "cargo", BREAD) == 0 && person(state, 1).get("hunger").getAsDouble() < 55,
                    "Actual delivery did not consume exactly one carried meal and relieve the recipient's hunger");
            var helper = fixture.colony.residents().stream().filter(entity -> entity.residentId().equals("resident-1")).findFirst().orElseThrow();
            var recipient = fixture.colony.residents().stream().filter(entity -> entity.residentId().equals("resident-2")).findFirst().orElseThrow();
            context.assertTrue(helper.squaredDistanceTo(recipient) < 16,
                    "A remote recipient was fed without actual local delivery");
            context.assertTrue(social.person("resident-2").relationships().get(0).trust() > 0
                            && social.person("resident-2").relationships().get(0).gratitude() > 0,
                    "The recipient did not learn from the actual helper's completed service");
            fixture.colony.setPaused(true);
            reopen(context, fixture); reopen(context, fixture);
            context.assertTrue(society(fixture.colony.snapshot()).equals(social)
                            && count(fixture.colony.snapshot(), "consumed", BREAD) == 1,
                    "Repeated paused reopening duplicated the delivery or changed participant memories");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 500)
    public void LostSightAfterPickupReturnsTheSameMealWithoutInventingDelivery(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, "adult-aid-interrupted-return");
        fixture.seed(state -> { });
        int[] phase = {0};
        run(context, fixture, 470, () -> {
            JsonObject state = fixture.colony.snapshot();
            if (phase[0] == 0) {
                if (!person(state, 0).get("task").getAsString().equals("FEED_ADULT")) return false;
                context.assertTrue(count(person(state, 0), "cargo", BREAD) == 1 && stock(fixture).getOrDefault(BREAD, 0) == 5,
                        "Cancellation fixture did not first obtain a real carried meal");
                wall(context, fixture.stockpile);
                phase[0] = 1;
                return false;
            }
            context.assertTrue(count(state, "consumed", BREAD) == 0
                            && events(society(state), 0, PersonalMemory.Kind.GIFT) == 0
                            && events(society(state), 1, PersonalMemory.Kind.GIFT) == 0,
                    "Unseen recipient was fed, or an interrupted service earned a gift memory");
            if (phase[0] == 1) {
                if (person(state, 0).get("task").getAsString().equals("FEED_ADULT")) return false;
                context.assertTrue(count(person(state, 0), "cargo", BREAD) == 1 && stock(fixture).getOrDefault(BREAD, 0) == 5,
                        "Cancellation discarded or duplicated the helper's paid cargo");
                fixture.colony.setPaused(true); reopen(context, fixture); fixture.colony.setPaused(false);
                phase[0] = 2;
                return false;
            }
            if (stock(fixture).getOrDefault(BREAD, 0) != 6) return false;
            context.assertTrue(count(person(state, 0), "cargo", BREAD) == 0
                            && events(society(state), 0, PersonalMemory.Kind.REQUEST) == 1
                            && society(state).person("resident-2").relationships().get(0).trust() == 0,
                    "Returned meal remained in cargo or cancellation removed the real request history");
            fixture.colony.setPaused(true); reopen(context, fixture);
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 80)
    public void StoneWallPreventsRemoteRequestAndFoodPickup(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, "adult-aid-occluded-request");
        fixture.seed(state -> { });
        wall(context, fixture.stockpile);
        run(context, fixture, 60, () -> {
            JsonObject state = fixture.colony.snapshot();
            if (state.get("tick").getAsLong() < 20) return false;
            context.assertTrue(events(society(state), 0, PersonalMemory.Kind.REQUEST) == 0
                            && person(state, 0).get("careTarget").isJsonNull()
                            && count(person(state, 0), "cargo", BREAD) == 0
                            && stock(fixture).getOrDefault(BREAD, 0) == 6,
                    "The helper learned a request through a solid wall or took food for an unseen resident");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 160)
    public void deliveryCancelsAnAlreadyPreparedSelfMealBeforeItCanSpendAgain(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, "adult-aid-eat-race");
        fixture.seed(state -> { });
        boolean[] prepared = {false};
        run(context, fixture, 140, () -> {
            JsonObject state = fixture.colony.snapshot();
            if (!prepared[0]) {
                if (!person(state, 0).get("task").getAsString().equals("FEED_ADULT")) return false;
                context.assertTrue(count(person(state, 0), "cargo", BREAD) == 1 && stock(fixture).getOrDefault(BREAD, 0) == 5,
                        "Race fixture must first obtain a real meal through the actual pickup controller");
                fixture.colony.close();
                var disk = WorldTransactionStore.open(fixture.journal);
                JsonObject collision = disk.state();
                // Explicit scheduling fixture: put both already-paid delivery and self-eating
                // at their final work tick. No resource, biography or ledger is changed.
                long tick = collision.get("tick").getAsLong();
                while ((tick + 1) % 3 != 0) tick++;
                collision.addProperty("tick", tick);
                BlockPos helperPos = fixture.stockpile.north(), receiverPos = helperPos.east();
                task(person(collision, 0), "FEED_ADULT", receiverPos, helperPos);
                task(person(collision, 1), "EAT", fixture.stockpile, receiverPos);
                person(collision, 0).addProperty("work", 11);
                person(collision, 1).addProperty("work", 11);
                disk.updateState(collision);
                fixture.colony = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
                fixture.colony.setPaused(false);
                prepared[0] = true;
                return false;
            }
            context.assertTrue(events(society(state), 0, PersonalMemory.Kind.GIFT) == 1
                            && count(state, "consumed", BREAD) == 1 && stock(fixture).getOrDefault(BREAD, 0) == 5
                            && !person(state, 1).get("task").getAsString().equals("EAT")
                            && person(state, 1).get("hunger").getAsDouble() > 20,
                    "Delivery left a prepared EAT task able to consume a second real meal in the same tick");
            fixture.colony.setPaused(true); reopen(context, fixture);
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 80)
    public void InjuredHelperDeclinesWithoutRemovingCommunalFood(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, "adult-aid-own-health-first");
        fixture.seed(state -> person(state, 0).addProperty("health", 40));
        run(context, fixture, 60, () -> {
            JsonObject state = fixture.colony.snapshot();
            if (state.get("tick").getAsLong() < 20) return false;
            context.assertTrue(events(society(state), 0, PersonalMemory.Kind.REQUEST) == 0
                            && person(state, 0).get("careTarget").isJsonNull()
                            && count(person(state, 0), "cargo", BREAD) == 0
                            && stock(fixture).getOrDefault(BREAD, 0) == 6,
                    "An injured helper was forced into aid despite its own needs");
            return true;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, tickLimit = 350)
    public void nativeRecipientDeathAfterPickupReopensWithPaidCargoThenCancelsSafely(TestContext context) throws IOException {
        Fixture fixture = new Fixture(context, "adult-aid-native-death-reopen");
        fixture.seed(state -> { });
        int[] phase = {0};
        run(context, fixture, 320, () -> {
            JsonObject state = fixture.colony.snapshot();
            if (phase[0] == 0) {
                if (!person(state, 0).get("task").getAsString().equals("FEED_ADULT")) return false;
                context.assertTrue(count(person(state, 0), "cargo", BREAD) == 1 && stock(fixture).getOrDefault(BREAD, 0) == 5
                                && count(state, "consumed", BREAD) == 0,
                        "Death fixture must first obtain exactly one real meal through normal pickup");
                fixture.colony.setPaused(true);
                var victim = fixture.colony.residents().stream().filter(entity -> entity.residentId().equals("resident-2"))
                        .findFirst().orElseThrow();
                context.assertTrue(victim.damage(context.getWorld().getDamageSources().generic(), 1000),
                        "Recipient ignored actual native lethal damage");
                // Death is persisted by the native callback before another controller tick.
                // The paid task still references a registered deceased person at this boundary.
                JsonObject immediate = WorldTransactionStore.open(fixture.journal).state();
                context.assertTrue(person(immediate, 1).get("health").getAsDouble() == 0
                                && !society(immediate).person("resident-2").alive()
                                && person(immediate, 0).get("task").getAsString().equals("FEED_ADULT")
                                && count(person(immediate, 0), "cargo", BREAD) == 1,
                        "Native death failed to preserve the exact paid task before cancellation can run");
                reopen(context, fixture); reopen(context, fixture);
                context.assertTrue(fixture.colony.residents().stream().noneMatch(entity -> entity.residentId().equals("resident-2"))
                                && person(fixture.colony.snapshot(), 0).get("task").getAsString().equals("FEED_ADULT")
                                && count(person(fixture.colony.snapshot(), 0), "cargo", BREAD) == 1,
                        "Paused disk continuation resurrected the recipient or lost paid cargo");
                fixture.colony.setPaused(false); phase[0] = 1;
                return false;
            }
            context.assertTrue(count(state, "consumed", BREAD) == 0
                            && events(society(state), 0, PersonalMemory.Kind.GIFT) == 0
                            && events(society(state), 1, PersonalMemory.Kind.GIFT) == 0
                            && !society(state).person("resident-2").alive(),
                    "An unavailable deceased recipient consumed food, earned a gift or was resurrected");
            if (phase[0] == 1) {
                context.assertTrue(!person(state, 0).get("task").getAsString().equals("FEED_ADULT")
                                && person(state, 0).get("careTarget").isJsonNull()
                                && count(person(state, 0), "cargo", BREAD) == 1,
                        "First active tick did not cancel delivery while retaining the same paid meal");
                phase[0] = 2;
                return false;
            }
            if (stock(fixture).getOrDefault(BREAD, 0) != 6) return false;
            context.assertTrue(count(person(state, 0), "cargo", BREAD) == 0
                            && events(society(state), 0, PersonalMemory.Kind.REQUEST) == 1
                            && society(state).person("resident-2").relationships().get(0).trust() == 0,
                    "The returned meal was duplicated or an incomplete offer earned relationship credit");
            fixture.colony.setPaused(true); reopen(context, fixture);
            return true;
        });
    }

    private static final class Fixture {
        final TestContext context;
        final BlockPos stockpile;
        final Path journal;
        final String name;
        LiveSettlement colony;

        Fixture(TestContext context, String name) throws IOException {
            this.context = context; this.name = name;
            stockpile = SettlementFixture.prepare(context);
            context.getWorld().setBlockState(stockpile, Blocks.BARREL.getDefaultState());
            var barrel = (BarrelBlockEntity) context.getWorld().getBlockEntity(stockpile);
            barrel.setStack(0, new ItemStack(Items.BREAD, 6));
            Path directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory);
            journal = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), stockpile, 3, journal);
        }

        void seed(Consumer<JsonObject> mutation) throws IOException {
            colony.close();
            var disk = WorldTransactionStore.open(journal);
            JsonObject state = disk.state();
            // Needs and starting positions are an explicit test fixture. The controller
            // itself chooses aid and moves the real bread; no aid task is pre-assigned.
            state.addProperty("tick", 19);
            task(person(state, 0), "IDLE", null, stockpile.west());
            task(person(state, 1), "REST", stockpile.south(6), stockpile.south(6));
            task(person(state, 2), "REST", stockpile.east(12), stockpile.east(12));
            for (int index = 0; index < 3; index++) {
                JsonObject resident = person(state, index);
                resident.addProperty("health", index == 1 ? 50 : 100);
                resident.addProperty("hunger", index == 1 ? 85 : 10);
                resident.addProperty("thirst", 10);
                resident.addProperty("fatigue", index == 0 ? 10 : 100);
            }
            mutation.accept(state); disk.updateState(state);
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
            try { context.assertTrue(false, "Adult aid fixture stalled: " + fixture.colony.status()
                    + " | " + fixture.colony.snapshot().getAsJsonArray("residents")); }
            catch (RuntimeException | Error failure) { failed(fixture, failure); throw failure; }
        });
    }

    private static void reopen(TestContext context, Fixture fixture) throws IOException {
        Map<String, Integer> before = stock(fixture);
        fixture.colony.close();
        var disk = WorldTransactionStore.open(fixture.journal);
        context.assertTrue(disk.pending().isEmpty(), "Ordinary aid checkpoint left unfinished WAL changes");
        JsonObject expected = disk.state(); expected.addProperty("paused", true);
        fixture.colony = LiveSettlement.open(context.getWorld().getServer(), fixture.journal);
        context.assertTrue(expected.equals(fixture.colony.snapshot()) && before.equals(stock(fixture)),
                "Disk continuation changed the exact task, cargo, needs, social evidence or real barrel");
        assertBalance(context, fixture);
    }

    private static void wall(TestContext context, BlockPos stockpile) {
        for (int x = -12; x <= 12; x++) for (int y = 0; y <= 3; y++)
            context.getWorld().setBlockState(stockpile.add(x, y, 3), Blocks.STONE.getDefaultState());
    }
    private static void task(JsonObject resident, String task, BlockPos target, BlockPos standing) {
        resident.addProperty("task", task); resident.add("target", target == null ? null : position(target));
        resident.addProperty("x", standing.getX() + .5); resident.addProperty("y", standing.getY());
        resident.addProperty("z", standing.getZ() + .5); resident.addProperty("work", 0); resident.addProperty("stalled", 0);
    }
    private static void assertBalance(TestContext context, Fixture fixture) {
        JsonObject state = fixture.colony.snapshot(); Map<String, Integer> actual = stock(fixture);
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
                "Physical adult aid broke the resource balance for " + item);
        context.assertTrue(fixture.context.getWorld().getEntitiesByClass(ItemEntity.class,
                new Box(fixture.stockpile).expand(16), ignored -> true).isEmpty(), "Adult aid produced duplicate loose items");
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
        report.addProperty("scope", "Physical GameTest with controlled needs and starting positions; not natural survival, private gifting or learned AI");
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
    private static LiveSociety.State society(JsonObject state) { return JSON.fromJson(state.get("society"), LiveSociety.State.class); }
    private static long events(LiveSociety.State state, int resident, PersonalMemory.Kind kind) {
        return state.person("resident-" + (resident + 1)).memory().entries().stream().filter(entry -> entry.event().kind() == kind).count();
    }
    private static JsonObject person(JsonObject state, int index) { return state.getAsJsonArray("residents").get(index).getAsJsonObject(); }
    private static int count(JsonObject object, String field, String item) {
        var values = object.getAsJsonObject(field); return values.has(item) ? values.get(item).getAsInt() : 0;
    }
    private static JsonObject position(BlockPos pos) {
        var value = new JsonObject(); value.addProperty("x", pos.getX()); value.addProperty("y", pos.getY()); value.addProperty("z", pos.getZ()); return value;
    }
}
