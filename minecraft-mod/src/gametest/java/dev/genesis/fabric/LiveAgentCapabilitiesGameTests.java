package dev.genesis.fabric;

import com.google.gson.JsonObject;
import dev.genesis.core.agent.AgentPerception;
import dev.genesis.core.agent.WorldAgentProtocol.Intent;
import dev.genesis.core.agent.WorldAgentProtocol.Kind;
import dev.genesis.core.agent.WorldAgentProtocol.Observation;
import dev.genesis.core.agent.WorldAgentProtocol.Position;
import dev.genesis.core.production.ToolCatalog;
import dev.genesis.fabric.live.LiveResident;
import dev.genesis.fabric.live.LiveSettlement;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.entity.EntityType;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Scripted executor fixtures, not trained-policy evidence. Every request is explicit;
 * native blocks, inventories, damage callbacks and disk journals supply the assertions.
 * Seeded worn equipment is declared in initialItems and never claimed as agent production.
 */
public final class LiveAgentCapabilitiesGameTests implements FabricGameTest {
    private static final String ID = "resident-1", VICTIM = "resident-2", HIDDEN = "resident-3";
    private static final String LOG = "minecraft:oak_log", PLANKS = "minecraft:oak_planks";
    private static final String STICK = "minecraft:stick", TABLE = "minecraft:crafting_table";
    private static final String PICK = "minecraft:wooden_pickaxe", STONE_PICK = "minecraft:stone_pickaxe";
    private static final String COAL = "minecraft:coal", COBBLE = "minecraft:cobblestone";

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_capabilities", tickLimit = 1000)
    public void paidCraftEquipObservedCoalAndDepositUseTheSamePhysicalLedger(TestContext context) throws Exception {
        var f = new Fixture(context, "capabilities-paid-coal", 1, new ItemStack(Items.OAK_LOG, 3));
        var bench = f.start.west(2); var ore = f.start.east(2);
        context.getWorld().setBlockState(ore, Blocks.COAL_ORE.getDefaultState());
        var requests = new ArrayList<Action>();
        requests.add(action(Kind.WITHDRAW, f.barrel, LOG, 3, () -> { }));
        for (int recipe = 0; recipe < 3; recipe++) requests.add(action(Kind.CRAFT, null, PLANKS, 1, () -> { }));
        requests.add(action(Kind.CRAFT, null, STICK, 1, () -> { }));
        requests.add(action(Kind.CRAFT, null, TABLE, 1, () -> { }));
        requests.add(action(Kind.PLACE, bench, TABLE, 1, () -> context.assertTrue(
                context.getWorld().getBlockState(bench).isOf(Blocks.CRAFTING_TABLE), "Paid workbench was not placed")));
        requests.add(action(Kind.CRAFT, bench, PICK, 1, () -> context.assertTrue(
                cargo(f, PICK) == 1 && uses(f, PICK) == 0 && count(f.state(), "crafted", PICK) == 1,
                "Crafting did not produce exactly one unequipped, paid pickaxe")));
        requests.add(action(Kind.EQUIP, null, PICK, 1, () -> {
            var equipment = f.observe(ID, null).equipment();
            context.assertTrue(cargo(f, PICK) == 0 && uses(f, PICK) == ToolCatalog.maxUses(PICK)
                            && equipment.known() && equipment.remainingUses().get(PICK) == ToolCatalog.maxUses(PICK)
                            && count(f.state(), "consumed", PICK) == 0,
                    "EQUIP duplicated, consumed or misreported the freshly crafted tool");
        }));
        requests.add(action(Kind.HARVEST, ore, null, 0, () -> context.assertTrue(
                context.getWorld().getBlockState(ore).isAir() && cargo(f, COAL) == 1
                        && count(f.state(), "produced", COAL) == 1
                        && uses(f, PICK) == ToolCatalog.maxUses(PICK) - 1,
                "Observed exact-target mining did not remove real coal ore, deliver one coal and wear the tool once")));
        requests.add(action(Kind.DEPOSIT, f.barrel, null, 0, () -> context.assertTrue(
                stock(f, COAL) == 1 && cargo(f, COAL) == 0 && uses(f, PICK) == ToolCatalog.maxUses(PICK) - 1,
                "Deposit did not transfer mined coal to the native barrel while retaining equipped durability")));
        actions(context, f, 990, requests, () -> {
            context.assertTrue(count(f.state(), "consumed", LOG) == 3
                            && count(f.state(), "crafted", PLANKS) == 12
                            && count(f.state(), "consumed", PLANKS) == 9
                            && count(f.state(), "crafted", STICK) == 4
                            && count(f.state(), "consumed", STICK) == 2
                            && count(f.state(), "consumed", TABLE) == 1
                            && stock(f, PLANKS) == 3 && stock(f, STICK) == 2,
                    "Crafting chain did not preserve exact recipe inputs and leftovers");
            replayRejected(context, f); f.reopenExact(); assertBalance(context, f);
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_capabilities", tickLimit = 220)
    public void missingCargoAndOccupiedToolKindCannotEquipReplaceOrRepair(TestContext context) throws Exception {
        var f = new Fixture(context, "capabilities-equip-rejections", 1,
                new ItemStack(Items.WOODEN_PICKAXE), new ItemStack(Items.STONE_PICKAXE));
        f.prepare(state -> seededTool(state, ID, PICK, 17));
        actions(context, f, 210, List.of(
                rejected(Kind.EQUIP, null, PICK, 1, () -> assertWornTool(context, f, 17)),
                action(Kind.WITHDRAW, f.barrel, PICK, 1, () -> context.assertTrue(cargo(f, PICK) == 1,
                        "Fresh plain spare pickaxe was not withdrawn")),
                rejected(Kind.EQUIP, null, PICK, 1, () -> context.assertTrue(cargo(f, PICK) == 1 && uses(f, PICK) == 17,
                        "Occupied same-item slot repaired the equipped pickaxe or swallowed its fresh spare")),
                action(Kind.WITHDRAW, f.barrel, STONE_PICK, 1, () -> { }),
                rejected(Kind.EQUIP, null, STONE_PICK, 1, () -> context.assertTrue(
                        uses(f, PICK) == 17 && uses(f, STONE_PICK) == 0 && cargo(f, STONE_PICK) == 1,
                        "Occupied PICKAXE kind silently upgraded or replaced a worn tool")),
                action(Kind.DEPOSIT, f.barrel, null, 0, () -> { })
        ), () -> {
            assertWornTool(context, f, 17);
            context.assertTrue(stock(f, PICK) == 1 && stock(f, STONE_PICK) == 1
                            && count(f.state(), "consumed", PICK) == 0 && count(f.state(), "crafted", PICK) == 0,
                    "Rejected equipment changes fabricated a consumed/crafted tool or lost a spare");
            f.reopenExact(); assertWornTool(context, f, 17);
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_capabilities", tickLimit = 150)
    public void nativeWornStackCannotBeLaunderedIntoFreshEquippedDurability(TestContext context) throws Exception {
        var worn = new ItemStack(Items.WOODEN_PICKAXE); worn.setDamage(17);
        var f = new Fixture(context, "capabilities-worn-stack", 1, worn);
        actions(context, f, 140, List.of(
                new Action(Kind.WITHDRAW, f.barrel, PICK, 1, true, "CANCELLED", () -> context.assertTrue(
                        stock(f, PICK) == 1 && cargo(f, PICK) == 0 && f.inventory().getStack(0).getDamage() == 17,
                        "Plain-item withdrawal stripped native tool damage")),
                rejected(Kind.EQUIP, null, PICK, 1, () -> context.assertTrue(uses(f, PICK) == 0,
                        "EQUIP created a tool from a rejected damaged-stack withdrawal"))
        ), () -> {
            f.reopenExact();
            context.assertTrue(f.inventory().getStack(0).isOf(Items.WOODEN_PICKAXE)
                            && f.inventory().getStack(0).getDamage() == 17 && uses(f, PICK) == 0,
                    "Disk reopen reset the preserved native damage or invented equipment");
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_capabilities", tickLimit = 360)
    public void exactMineCancelAndDiskResumeDoNotSpendTwiceOrRestartWork(TestContext context) throws Exception {
        var f = new Fixture(context, "capabilities-mine-interruption", 1);
        var ore = f.start.east(2);
        context.getWorld().setBlockState(ore, Blocks.STONE.getDefaultState());
        // A stable ceiling is an underground face; this does not create a quarry or search for another ore.
        context.getWorld().setBlockState(ore.up(), Blocks.STONE.getDefaultState());
        f.prepare(state -> seededTool(state, ID, PICK, ToolCatalog.maxUses(PICK)));
        int[] phase = {0}; long[] next = {0}; Intent[] cancelled = {null};
        run(context, f, 350, () -> {
            f.colony.tick(); assertBalance(context, f);
            if (phase[0] == 0) {
                accept(context, f, Kind.HARVEST, ore, null, 0); cancelled[0] = f.lastAccepted;
                context.assertTrue(task(f).equals("AGENT_MINE"), "Explicit observed ore did not select the neutral AGENT_MINE executor");
                phase[0] = 1;
            } else if (phase[0] == 1 && person(f.state(), ID).get("work").getAsInt() >= 10) {
                accept(context, f, Kind.CANCEL, null, null, 0);
                context.assertTrue(task(f).equals("IDLE") && context.getWorld().getBlockState(ore).isOf(Blocks.STONE)
                                && cargo(f, COBBLE) == 0 && count(f.state(), "produced", COBBLE) == 0
                                && uses(f, PICK) == ToolCatalog.maxUses(PICK),
                        "Cancelling unfinished mining spent durability, removed the block or created loot");
                f.reopenExact(); f.resume(); next[0] = context.getWorld().getTime() + 21; phase[0] = 2;
            } else if (phase[0] == 2 && context.getWorld().getTime() >= next[0]) {
                context.assertTrue(!f.colony.submitAgent(ID, cancelled[0]).accepted(), "Cancelled mining request replayed");
                accept(context, f, Kind.HARVEST, ore, null, 0); phase[0] = 3;
            } else if (phase[0] == 3 && person(f.state(), ID).get("work").getAsInt() >= 10) {
                int work = person(f.state(), ID).get("work").getAsInt();
                f.reopenExact();
                context.assertTrue(task(f).equals("AGENT_MINE") && person(f.state(), ID).get("work").getAsInt() == work
                                && uses(f, PICK) == ToolCatalog.maxUses(PICK),
                        "Disk continuation replaced accepted mining, reset paid progress or spent the tool early");
                f.resume(); phase[0] = 4;
            } else if (phase[0] == 4 && idle(f)) {
                feedback(context, f, f.lastAccepted.sequence(), "COMPLETED");
                context.assertTrue(context.getWorld().getBlockState(ore).isAir()
                                && context.getWorld().getBlockState(ore.up()).isOf(Blocks.STONE)
                                && cargo(f, COBBLE) == 1 && count(f.state(), "produced", COBBLE) == 1
                                && uses(f, PICK) == ToolCatalog.maxUses(PICK) - 1,
                        "Resumed exact-target mining changed its ceiling or duplicated block loot/tool wear");
                replayRejected(context, f); f.reopenExact(); assertBalance(context, f); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_capabilities", tickLimit = 230)
    public void finalPickaxeUseBreaksOnceAndCannotMineAnotherBlockAfterReopen(TestContext context) throws Exception {
        var f = new Fixture(context, "capabilities-tool-break", 1);
        var ore = f.start.east(2); var nextOre = ore.south();
        context.getWorld().setBlockState(ore, Blocks.STONE.getDefaultState());
        context.getWorld().setBlockState(nextOre, Blocks.STONE.getDefaultState());
        f.prepare(state -> seededTool(state, ID, PICK, 1));
        actions(context, f, 220, List.of(action(Kind.HARVEST, ore, null, 0, () -> {
            context.assertTrue(uses(f, PICK) == 0 && count(f.state(), "consumed", PICK) == 1
                            && cargo(f, COBBLE) == 1 && count(f.state(), "produced", COBBLE) == 1,
                    "Last durable use did not consume exactly one equipped tool and produce exactly one block drop");
            replayRejected(context, f); f.reopenExact(); f.resume();
        }), rejected(Kind.HARVEST, nextOre, null, 0, () -> context.assertTrue(
                context.getWorld().getBlockState(nextOre).isOf(Blocks.STONE)
                        && uses(f, PICK) == 0 && count(f.state(), "consumed", PICK) == 1,
                "Reopened broken tool mined a second block or was consumed a second time"))), () -> {
            f.reopenExact(); assertBalance(context, f);
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_capabilities", tickLimit = 120)
    public void realDamageAndEnvironmentalDeathPersistOnlyForLocalWitnesses(TestContext context) throws Exception {
        var f = new Fixture(context, "capabilities-local-witnesses", 3);
        var observer = f.start; var victim = observer.east(3); var hidden = observer.south(4);
        f.prepare(state -> {
            coordinates(state, ID, observer); coordinates(state, VICTIM, victim); coordinates(state, HIDDEN, hidden);
        });
        f.colony.setPaused(true);
        // The third resident cannot see the victim; the attacker cannot be seen by either visible resident.
        wall(context, observer.south(2).west(2), 7, true);
        wall(context, observer.west(2).north(2), 5, false);
        var attacker = EntityType.PIG.create(context.getWorld());
        if (attacker == null) throw new IllegalStateException("Native pig fixture failed to construct");
        attacker.setAiDisabled(true);
        attacker.refreshPositionAndAngles(observer.getX() - 2.5, observer.getY(), observer.getZ() + 0.5, 0, 0);
        context.getWorld().spawnEntity(attacker);
        f.cleanup = attacker::discard;
        JsonObject[] terminalVictim = {null}; int[] phase = {0};
        run(context, f, 110, () -> {
            f.colony.tick();
            if (phase[0] == 0) {
                var physicalVictim = f.entity(VICTIM);
                context.assertTrue(physicalVictim.damage(context.getWorld().getDamageSources().mobAttack(attacker), 1),
                        "Native fixture injury did not reach the actual body");
                var view = f.observe(ID, null);
                context.assertTrue(view.localEvents().size() == 1
                                && view.localEvents().getFirst().kind() == AgentPerception.EventKind.INJURY
                                && view.localEvents().getFirst().witnessId().equals(ID)
                                && view.localEvents().getFirst().sequence() == 1
                                && view.localEvents().getFirst().subjectId().equals("resident:" + VICTIM)
                                && view.localEvents().getFirst().actorId().isEmpty()
                                && view.localPeople().stream().anyMatch(p -> p.id().equals("resident:" + VICTIM) && p.hurt()),
                        "Local injury omitted the visible hurt animation, leaked an occluded attacker or used global event numbering");
                context.assertTrue(ring(f, HIDDEN).getAsJsonArray("events").isEmpty(), "Occluded resident learned an unseen injury");
                context.assertTrue(physicalVictim.damage(context.getWorld().getDamageSources().generic(), 1000),
                        "Native environmental lethal damage did not reach the actual body");
                assertWitnessDeath(context, f, ID, VICTIM, 2);
                context.assertTrue(ring(f, HIDDEN).getAsJsonArray("events").isEmpty(), "Occluded resident learned environmental death");
                context.assertTrue(task(f).equals("IDLE"), "Factual witnessing invented a scripted reaction for the AGENT controller");
                terminalVictim[0] = person(f.state(), VICTIM).deepCopy();
                var observedRing = ring(f, ID).deepCopy(); f.reopenExact();
                context.assertTrue(observedRing.equals(ring(f, ID)) && terminalVictim[0].equals(person(f.state(), VICTIM)),
                        "Disk reopen lost witness memory or changed the permanently dead resident");
                phase[0] = 1;
            } else {
                context.assertTrue(f.entity(ID).damage(context.getWorld().getDamageSources().generic(), 1),
                        "Survivor native injury fixture did not reach its body");
                context.assertTrue(terminalVictim[0].equals(person(f.state(), VICTIM)),
                        "A later nearby injury appended memories or changed a permanently dead identity");
                context.assertTrue(!f.colony.agentResidentIds().contains(VICTIM), "Dead identity remained eligible for agent inference");
                f.reopenExact(); return true;
            }
            return false;
        });
    }

    @GameTest(templateName = SettlementFixture.TEMPLATE, batchId = "genesis_agent_capabilities", tickLimit = 230)
    public void deathInsideRealMiningWorldWriteRetainsWitnessOverlayAndExactToolDebit(TestContext context) throws Exception {
        var f = new Fixture(context, "capabilities-witness-wal-overlay", 2);
        var ore = f.start.east(2);
        context.getWorld().setBlockState(ore, Blocks.STONE.getDefaultState());
        f.prepare(state -> { seededTool(state, ID, PICK, 1); coordinates(state, VICTIM, f.start.south(2)); });
        var boundary = new DeathDuringBlockWrite(f, () -> context.assertTrue(
                f.entity(VICTIM).damage(context.getWorld().getDamageSources().generic(), 1000),
                "Real damage callback failed at the mining world-write boundary"));
        f.cleanup = boundary;
        actions(context, f, 220, List.of(action(Kind.HARVEST, ore, null, 0, () -> {
            context.assertTrue(boundary.triggered && person(f.state(), VICTIM).get("health").getAsDouble() == 0,
                    "Mining did not exercise the native death callback after its real block write");
            assertWitnessDeath(context, f, ID, VICTIM, 1);
            context.assertTrue(uses(f, PICK) == 0 && count(f.state(), "consumed", PICK) == 1
                            && count(f.state(), "produced", COBBLE) == 1 && cargo(f, COBBLE) == 1
                            && context.getWorld().getBlockState(ore).isAir(),
                    "Death overlay discarded or duplicated the already-paid mining loot and tool break");
        })), () -> {
            boundary.close(); f.cleanup = null;
            var observerMemory = ring(f, ID).deepCopy(); var dead = person(f.state(), VICTIM).deepCopy();
            replayRejected(context, f); f.reopenExact();
            context.assertTrue(observerMemory.equals(ring(f, ID)) && dead.equals(person(f.state(), VICTIM)),
                    "Disk recovery lost a witnessed native death overlaid during the mining commit");
            assertBalance(context, f);
        });
    }

    private static void assertWitnessDeath(TestContext context, Fixture f, String witness, String victim, int size) {
        var events = f.observe(witness, null).localEvents();
        context.assertTrue(events.size() == size
                        && events.getLast().kind() == AgentPerception.EventKind.DEATH
                        && events.getLast().witnessId().equals(witness) && events.getLast().sequence() == size
                        && events.getLast().subjectId().equals("resident:" + victim)
                        && events.getLast().actorId().isEmpty(),
                "Actual environmental death was not retained as the observer's own bounded factual event: " + events);
    }

    private static void wall(TestContext context, BlockPos first, int width, boolean alongX) {
        for (int across = 0; across < width; across++) for (int height = 0; height < 4; height++)
            context.getWorld().setBlockState((alongX ? first.east(across) : first.south(across)).up(height), Blocks.STONE.getDefaultState());
    }

    private record Action(Kind kind, BlockPos target, String resource, int count, boolean accepted, String status, Checked after) { }
    private static Action action(Kind kind, BlockPos target, String resource, int count, Checked after) {
        return new Action(kind, target, resource, count, true, "COMPLETED", after);
    }
    private static Action rejected(Kind kind, BlockPos target, String resource, int count, Checked after) {
        return new Action(kind, target, resource, count, false, "", after);
    }
    private static void actions(TestContext context, Fixture f, int timeout, List<Action> requests, Checked finished) {
        int[] index = {0}; long[] accepted = {0}, after = {0};
        run(context, f, timeout, () -> {
            f.colony.tick(); assertBalance(context, f);
            if (accepted[0] > 0) {
                if (!idle(f)) return false;
                feedback(context, f, accepted[0], requests.get(index[0]).status);
                requests.get(index[0]).after.run(); accepted[0] = 0; index[0]++;
                after[0] = context.getWorld().getTime() + (index[0] == requests.size() ? 25 : 6); return false;
            }
            context.assertTrue(idle(f), "An agent with no explicit request started an automatic task");
            if (context.getWorld().getTime() < after[0]) return false;
            if (index[0] == requests.size()) { finished.run(); assertBalance(context, f); return true; }
            var request = requests.get(index[0]);
            if (request.accepted) accepted[0] = accept(context, f, request.kind, request.target, request.resource, request.count);
            else {
                reject(context, f, request.kind, request.target, request.resource, request.count);
                request.after.run(); index[0]++; after[0] = context.getWorld().getTime() + 6;
            }
            return false;
        });
    }
    private static long accept(TestContext context, Fixture f, Kind kind, BlockPos target, String resource, int count) throws IOException {
        var view = f.observe(ID, target); var intent = intent(view, kind, target, resource, count);
        var result = f.colony.submitAgent(ID, intent);
        context.assertTrue(result.accepted() && result.sequence() == view.nextSequence(), "Explicit " + kind + " rejected: " + result);
        f.lastAccepted = intent; return result.sequence();
    }
    private static void reject(TestContext context, Fixture f, Kind kind, BlockPos target, String resource, int count) throws IOException {
        var view = f.observe(ID, target); var before = f.state(); var stock = inventoryCounts(f);
        var result = f.colony.submitAgent(ID, intent(view, kind, target, resource, count));
        context.assertTrue(!result.accepted() && before.equals(f.state()) && stock.equals(inventoryCounts(f)),
                "Invalid " + kind + " mutated the journal/inventory or was accepted: " + result);
    }
    private static Intent intent(Observation view, Kind kind, BlockPos target, String resource, int count) {
        return resource == null ? new Intent(view.token(), view.nextSequence(), kind, target == null ? null : position(target))
                : new Intent(view.token(), view.nextSequence(), kind, target == null ? null : position(target), resource, count);
    }
    private static void feedback(TestContext context, Fixture f, long sequence, String status) {
        var view = f.observe(ID, null);
        context.assertTrue(view.feedback().sequence() == sequence && view.feedback().source().equals("AGENT")
                        && view.feedback().status().equals(status) && view.activeTask().equals("IDLE"),
                "Explicit action ended with unexpected feedback: " + view.feedback() + ", task=" + view.activeTask());
    }
    private static void replayRejected(TestContext context, Fixture f) throws IOException {
        var before = f.state(); var stock = inventoryCounts(f);
        context.assertTrue(f.lastAccepted != null && !f.colony.submitAgent(ID, f.lastAccepted).accepted()
                        && before.equals(f.state()) && stock.equals(inventoryCounts(f)),
                "Replayed accepted intent mutated durable state or native inventory");
    }
    private static void assertWornTool(TestContext context, Fixture f, int remaining) {
        context.assertTrue(uses(f, PICK) == remaining && uses(f, STONE_PICK) == 0,
                "Fixture's explicitly declared worn tool was repaired/replaced");
    }
    private static JsonObject person(JsonObject state, String id) {
        for (var entry : state.getAsJsonArray("residents")) if (entry.getAsJsonObject().get("id").getAsString().equals(id))
            return entry.getAsJsonObject();
        throw new IllegalStateException("Resident missing from durable fixture: " + id);
    }
    private static JsonObject ring(Fixture f, String id) { return person(f.state(), id).getAsJsonObject("witnessMemory"); }
    private static String task(Fixture f) { return person(f.state(), ID).get("task").getAsString(); }
    private static boolean idle(Fixture f) { return task(f).equals("IDLE"); }
    private static int uses(Fixture f, String tool) { return count(person(f.state(), ID), "tools", tool); }
    private static int cargo(Fixture f, String item) { return count(person(f.state(), ID), "cargo", item); }
    private static int count(JsonObject state, String field, String item) {
        var values = state.getAsJsonObject(field); return values != null && values.has(item) ? values.get(item).getAsInt() : 0;
    }
    private static int stock(Fixture f, String item) { return inventoryCounts(f).getOrDefault(item, 0); }
    private static Position position(BlockPos pos) { return new Position(pos.getX(), pos.getY(), pos.getZ()); }
    private static void seededTool(JsonObject state, String id, String tool, int remaining) {
        var initial = state.getAsJsonObject("initialItems"); initial.addProperty(tool, count(state, "initialItems", tool) + 1);
        person(state, id).getAsJsonObject("tools").addProperty(tool, remaining);
    }
    private static void coordinates(JsonObject state, String id, BlockPos pos) {
        var resident = person(state, id); resident.addProperty("x", pos.getX() + 0.5);
        resident.addProperty("y", (double) pos.getY()); resident.addProperty("z", pos.getZ() + 0.5);
    }
    private static Map<String, Integer> inventoryCounts(Fixture f) {
        var result = new HashMap<String, Integer>(); var inventory = f.inventory();
        for (int slot = 0; slot < inventory.size(); slot++) {
            var stack = inventory.getStack(slot);
            if (!stack.isEmpty()) result.merge(Registries.ITEM.getId(stack.getItem()).toString(), stack.getCount(), Integer::sum);
        }
        return result;
    }
    private static void assertBalance(TestContext context, Fixture f) {
        var state = f.state(); var expected = new HashMap<String, Integer>(); var actual = inventoryCounts(f);
        for (String source : List.of("initialItems", "produced", "crafted", "imported"))
            state.getAsJsonObject(source).entrySet().forEach(e -> expected.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
        for (String sink : List.of("consumed", "exported"))
            state.getAsJsonObject(sink).entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
        for (var entry : state.getAsJsonArray("residents")) {
            var resident = entry.getAsJsonObject();
            resident.getAsJsonObject("cargo").entrySet().forEach(e -> actual.merge(e.getKey(), e.getValue().getAsInt(), Integer::sum));
            // Durability is not an item count: each equipped catalog entry owns one physical tool.
            resident.getAsJsonObject("tools").entrySet().forEach(e -> actual.merge(e.getKey(), 1, Integer::sum));
        }
        expected.entrySet().removeIf(e -> e.getValue() == 0); actual.entrySet().removeIf(e -> e.getValue() == 0);
        context.assertTrue(expected.equals(actual), "Native item ledger differs: expected=" + expected + ", actual=" + actual);
    }

    @FunctionalInterface private interface Checked { void run() throws Exception; }
    @FunctionalInterface private interface Tick { boolean run() throws Exception; }
    private static void run(TestContext context, Fixture f, int timeout, Tick action) {
        boolean[] done = {false};
        context.runAtEveryTick(() -> {
            if (done[0]) return;
            try { if (action.run()) { done[0] = true; f.close(); context.complete(); } }
            catch (Exception failure) { done[0] = true; f.failed(failure); throw new RuntimeException(failure); }
            catch (Error failure) { done[0] = true; f.failed(failure); throw failure; }
        });
        context.runAtTick(timeout, () -> {
            if (done[0]) return; done[0] = true;
            var failure = new IllegalStateException("Capabilities executor timed out: " + f.colony.status() + " | " + person(f.state(), ID));
            f.failed(failure); throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable {
        final TestContext context; final BlockPos barrel, start; final Path file;
        LiveSettlement colony; Intent lastAccepted; AutoCloseable cleanup; boolean closed;
        Fixture(TestContext context, String name, int people, ItemStack... initial) throws IOException {
            this.context = context; barrel = SettlementFixture.prepare(context); start = barrel.south(2);
            context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState());
            for (int slot = 0; slot < initial.length; slot++) inventory().setStack(slot, initial[slot].copy());
            var directory = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest");
            Files.createDirectories(directory); file = directory.resolve(name + "-" + UUID.randomUUID() + ".json");
            colony = LiveSettlement.create(context.getWorld(), barrel, people, file);
            try {
                colony.setPaused(true); colony.configureController("AGENT", "gametest-capabilities-executor");
                entity(ID).refreshPositionAndAngles(start.getX() + 0.5, start.getY(), start.getZ() + 0.5, 0, 0);
                colony.setPaused(false);
            } catch (IOException | RuntimeException | Error failure) { failed(failure); throw failure; }
        }
        JsonObject state() { return colony.snapshot(); }
        BarrelBlockEntity inventory() { return (BarrelBlockEntity) context.getWorld().getBlockEntity(barrel); }
        LiveResident entity(String id) {
            return colony.residents().stream().filter(e -> e.residentId().equals(id) && e.isAlive()).findFirst().orElseThrow();
        }
        Observation observe(String id, BlockPos target) {
            return colony.observeAgent(id, target == null ? List.of() : List.of(position(target)));
        }
        void prepare(Consumer<JsonObject> edit) throws IOException {
            colony.close(); var journal = WorldTransactionStore.open(file); var state = journal.state();
            edit.accept(state); journal.updateState(state); colony = LiveSettlement.open(context.getWorld().getServer(), file);
            colony.tick(); colony.setPaused(false);
        }
        void reopenExact() throws IOException {
            colony.close(); var saved = WorldTransactionStore.open(file).state(); saved.addProperty("paused", true);
            colony = LiveSettlement.open(context.getWorld().getServer(), file);
            context.assertTrue(saved.equals(state()), "Disk reopen changed accepted progress, equipment, personal witness memory or ledger");
            colony.tick();
        }
        void resume() throws IOException { colony.setPaused(false); }
        void failed(Throwable failure) { try { close(); } catch (Exception cleanupFailure) { failure.addSuppressed(cleanupFailure); } }
        @Override public void close() throws Exception {
            if (closed) return; closed = true;
            try { if (cleanup != null) cleanup.close(); } finally { colony.close(); }
        }
    }

    /** Real write first; inject actual native mortality while the transaction's after-state is still pending. */
    private static final class DeathDuringBlockWrite implements AutoCloseable {
        final LiveSettlement owner; final Field field; final WorldTransactionStore.WorldAccess original;
        boolean triggered, restored;
        DeathDuringBlockWrite(Fixture f, Checked death) throws Exception {
            owner = f.colony; field = LiveSettlement.class.getDeclaredField("access"); field.setAccessible(true);
            original = (WorldTransactionStore.WorldAccess) field.get(owner);
            field.set(owner, new WorldTransactionStore.WorldAccess() {
                @Override public String read(String key) throws IOException { return original.read(key); }
                @Override public void write(String key, String value) throws IOException {
                    original.write(key, value);
                    if (triggered || !key.startsWith("block/")) return;
                    triggered = true;
                    try { death.run(); }
                    catch (IOException | RuntimeException failure) { throw failure; }
                    catch (Exception failure) { throw new IOException("Native death callback at mining WAL boundary failed", failure); }
                }
                @Override public void flush() throws IOException { original.flush(); }
            });
        }
        @Override public void close() throws IllegalAccessException { if (!restored) { restored = true; field.set(owner, original); } }
    }
}
