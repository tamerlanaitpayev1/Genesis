package dev.genesis.fabric.live;

import com.mojang.authlib.GameProfile;
import dev.genesis.fabric.ui.ColonyPanelPayloads;
import dev.genesis.persistence.WorldTransactionStore;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.common.SyncedClientOptions;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Direct calls to the real panel handler; no global bridge registration, operator list edits or packet sends. */
public final class ColonyPanelGameTests implements FabricGameTest {
    private static final String TEMPLATE = "genesis-gametest:settlement";

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void establishHandlerRequiresControlAndDurablyCreatesTenPersonFarmingVillage(TestContext context) throws Exception {
        BlockPos barrel = prepare(context); Path path = path(context); var world = context.getWorld();
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        inventory.setStack(0, new ItemStack(Items.OAK_LOG, 10));
        inventory.setStack(1, new ItemStack(Items.WHEAT_SEEDS, 2));
        world.setBlockState(barrel.add(0, -1, 8), Blocks.WATER.getDefaultState());
        var residentsBox = new net.minecraft.util.math.Box(barrel).expand(25);
        int residentCount = world.getEntitiesByClass(LiveResident.class, residentsBox, resident -> true).size();
        var observer = new PanelPlayer(world, 0, false);
        var spectator = new PanelPlayer(world, 2, true);
        var controller = new PanelPlayer(world, 2, false);
        for (var player : List.of(observer, spectator, controller))
            player.refreshPositionAndAngles(barrel.getX() + 0.5, barrel.getY() + 0.5 - player.getStandingEyeHeight(),
                    barrel.getZ() - 2.5, 0, 0);
        context.assertTrue(ColonyPanelAccess.canTarget(controller, barrel), "Fresh village barrel is not a valid panel target");

        // Seed only the same empty session used by server startup; all requests use the real handler.
        // This isolated bridge registers no global callbacks and creates no preliminary colony/journal.
        var bridge = new LiveBridge();
        var sessionType = Class.forName(LiveBridge.class.getName() + "$Session");
        var constructor = sessionType.getDeclaredConstructor(Path.class); constructor.setAccessible(true);
        Object session = constructor.newInstance(path);
        var sessionsField = LiveBridge.class.getDeclaredField("sessions"); sessionsField.setAccessible(true);
        @SuppressWarnings("unchecked")
        var sessions = (java.util.Map<net.minecraft.server.MinecraftServer, Object>) sessionsField.get(bridge);
        sessions.put(world.getServer(), session);
        var settlementField = sessionType.getDeclaredField("settlement"); settlementField.setAccessible(true);
        try {
            var deniedPlayers = List.of(observer, spectator);
            var reasons = List.of("genesis.guide.error.permission", "genesis.guide.error.spectator");
            for (int index = 0; index < deniedPlayers.size(); index++) {
                var denied = bridge.handlePanel(deniedPlayers.get(index), request(1, ColonyPanelPayloads.ESTABLISH, barrel));
                context.assertTrue(denied != null && denied.get("message").getAsString().equals(reasons.get(index))
                                && !denied.get("canControl").getAsBoolean(), "Fresh village start was not denied for the expected access reason");
                context.assertTrue(!Files.exists(path) && settlementField.get(session) == null
                                && world.getEntitiesByClass(LiveResident.class, residentsBox, resident -> true).size() == residentCount,
                        "Denied village start created a journal, settlement or physical resident");
                context.assertTrue(inventory.getStack(0).isOf(Items.OAK_LOG) && inventory.getStack(0).getCount() == 10
                                && inventory.getStack(1).isOf(Items.WHEAT_SEEDS) && inventory.getStack(1).getCount() == 2,
                        "Denied village start spent the real starting inventory");
            }
            var view = bridge.handlePanel(controller, request(1, ColonyPanelPayloads.ESTABLISH, barrel));
            context.assertTrue(view != null && view.get("message").getAsString().equals("genesis.guide.action.done")
                            && view.get("exists").getAsBoolean() && view.get("developing").getAsBoolean()
                            && view.getAsJsonArray("residents").size() == 10, "Controller request did not establish the complete village");
            var colony = (LiveSettlement) settlementField.get(session);
            var state = colony.snapshot();
            var journal = WorldTransactionStore.open(path);
            context.assertTrue(journal.pending().isEmpty() && state.equals(journal.state())
                            && state.get("tick").getAsLong() == 0 && state.get("developing").getAsBoolean()
                            && state.getAsJsonArray("residents").size() == 10
                            && state.getAsJsonObject("needs").get("profile").getAsString().equals("NATIVE_LONG")
                            && state.getAsJsonObject("society").getAsJsonObject("config").get("ticksPerMonth").getAsInt() == 24_000,
                    "Panel village start omitted its initial durable farming, needs or calendar settings");
            context.assertTrue(world.getEntitiesByClass(LiveResident.class, residentsBox, resident -> true).size() == residentCount + 10,
                    "Successful panel start did not create ten real residents");
        } finally {
            var colony = (LiveSettlement) settlementField.get(session);
            if (colony != null) colony.close();
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void recorderObserverContextReadsExistingMetricsAndFitsByteLimitAtMaximumEscaping(TestContext context) {
        var world = context.getWorld();
        var beforeRuntime = dev.genesis.fabric.performance.PerformanceRuntime.existingForServer(world.getServer());
        long beforeTime = world.getTime(), beforeDay = world.getTimeOfDay();
        var anchor = context.getAbsolutePos(new BlockPos(0, 1, 0));
        var observation = LiveBridge.observerContext(world, anchor);
        context.assertTrue(beforeRuntime.equals(dev.genesis.fabric.performance.PerformanceRuntime.existingForServer(world.getServer())),
                "Observing performance created or replaced a server runtime");
        context.assertTrue(observation.get("worldTime").getAsLong() == beforeTime
                        && observation.get("worldTimeOfDay").getAsLong() == beforeDay
                        && observation.get("difficulty").getAsString().equals(world.getDifficulty().name().toLowerCase(java.util.Locale.ROOT)),
                "Observer context confused monotonic world age, day clock or difficulty");
        context.assertTrue(observation.getAsJsonObject("performance").get("observed").getAsBoolean() == beforeRuntime.isPresent(),
                "Missing performance runtime was presented as measured");
        context.assertTrue(observation.get("stockpileChunkLoaded").getAsBoolean() == world.isChunkLoaded(anchor)
                        && observation.get("stockpileBlockTickTicketEligible").getAsBoolean()
                            == world.shouldTickBlocksInChunk(net.minecraft.util.math.ChunkPos.toLong(anchor.getX() >> 4, anchor.getZ() >> 4))
                        && observation.get("stockpileEntityTicking").getAsBoolean() == world.shouldTickEntity(anchor),
                "Observer context conflated loaded, block-ticket and entity-ticking predicates");
        var maximum = new dev.genesis.fabric.performance.PerformanceRuntime(
                new dev.genesis.fabric.performance.PerformanceConfig("custom", 65536, 64, 256, 4096, 4096));
        maximum.monitor("live").record(Long.MAX_VALUE, Long.MAX_VALUE);
        var metrics = maximum.liveTelemetry(); metrics.addProperty("totalSamples", Long.MAX_VALUE);
        observation.add("performance", metrics);
        observation.addProperty("worldTime", Long.MAX_VALUE); observation.addProperty("worldTimeOfDay", Long.MAX_VALUE);
        observation.addProperty("serverTick", Long.MAX_VALUE); observation.addProperty("serverAverageTickMs", Float.MAX_VALUE);
        for (String key : List.of("spectatorPlayersInDimension", "nonSpectatorPlayersInDimension",
                "nearbySpectatorPlayers", "nearbyNonSpectatorPlayers")) observation.addProperty(key, Integer.MAX_VALUE);
        for (String axis : List.of("x", "y", "z")) observation.getAsJsonObject("stockpile").addProperty(axis, Integer.MIN_VALUE);
        // A real Identifier is ASCII; escaping every character is a stricter serialization stress case.
        LiveBridge.addObserverDimension(observation, "\u0000".repeat(10_000));
        context.assertTrue(observation.get("dimensionTruncated").getAsBoolean()
                        && observation.get("dimension").getAsString().length() == 256,
                "Long dimension was not explicitly truncated at its display boundary");
        int bytes = observation.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        context.assertTrue(bytes <= 4096, "Worst-case observer context exceeded recorder budget: " + bytes);
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void vanillaFreezeAndSingleStepControlColonyClockWithoutClearingColonyPause(TestContext context) throws Exception {
        BlockPos barrel = prepare(context); Path path = path(context); var world = context.getWorld();
        var manager = world.getTickManager();
        boolean previousFrozen = manager.isFrozen(), previousShouldTick = manager.shouldTick();
        int previousSteps = manager.getStepTicks();
        try (var colony = LiveSettlement.create(world, barrel, 1, path)) {
            // Entire freeze/unfreeze exercise is synchronous: no other GameTest tick is held.
            try {
                manager.setFrozen(true); manager.setStepTicks(0); manager.step();
                var before = colony.snapshot(); byte[] diskBefore = Files.readAllBytes(path);
                for (int attempt = 0; attempt < 3; attempt++) LiveBridge.tickIfWorldRunning(colony);
                context.assertTrue(!manager.shouldTick() && before.equals(colony.snapshot())
                                && Arrays.equals(diskBefore, Files.readAllBytes(path)),
                        "Frozen vanilla world advanced colony needs, tasks, time or durable state");
                manager.setStepTicks(1); manager.step();
                LiveBridge.tickIfWorldRunning(colony);
                context.assertTrue(colony.snapshot().get("tick").getAsLong() == before.get("tick").getAsLong() + 1,
                        "One vanilla /tick step did not permit exactly one colony tick");
                manager.step(); var afterStep = colony.snapshot();
                LiveBridge.tickIfWorldRunning(colony);
                context.assertTrue(afterStep.equals(colony.snapshot()), "Colony kept running after the single step ended");
                manager.setFrozen(false); manager.step();
                LiveBridge.tickIfWorldRunning(colony);
                context.assertTrue(colony.snapshot().get("tick").getAsLong() == afterStep.get("tick").getAsLong() + 1,
                        "Unfreezing did not restore a single controller tick");
                colony.setPaused(true); var paused = colony.snapshot();
                LiveBridge.tickIfWorldRunning(colony);
                context.assertTrue(paused.equals(colony.snapshot()) && colony.snapshot().get("paused").getAsBoolean(),
                        "Vanilla unfreeze cleared the independent colony pause or advanced its needs");
            } finally {
                manager.setFrozen(previousFrozen);
                manager.setStepTicks(previousShouldTick ? Math.max(1, previousSteps) : 0);
                manager.step(); manager.setStepTicks(previousSteps);
            }
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void thirtyTwoBiographiesWithFamilyLinksAndFullStockKeepCompletePanelWithinWireLimit(TestContext context) throws Exception {
        BlockPos barrel = prepare(context);
        Path path = path(context);
        var world = context.getWorld();
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        var items = Registries.ITEM.getIds().stream().filter(id -> id.getNamespace().equals("minecraft")
                        && !id.getPath().equals("air"))
                .sorted(java.util.Comparator.comparingInt((net.minecraft.util.Identifier id) -> id.toString().length())
                        .reversed().thenComparing(net.minecraft.util.Identifier::toString)).limit(27).toList();
        for (int slot = 0; slot < items.size(); slot++) {
            var item = Registries.ITEM.get(items.get(slot));
            inventory.setStack(slot, new ItemStack(item, item.getMaxCount()));
        }
        // A journal fixture models accumulated generations; the public founder command stays capped at ten.
        try (var initial = LiveSettlement.create(world, barrel, 1, path)) { initial.setPaused(true); }
        var store = WorldTransactionStore.open(path);
        var state = store.state();
        var template = state.getAsJsonArray("residents").get(0).getAsJsonObject().deepCopy();
        var people = new com.google.gson.JsonArray();
        var ids = java.util.stream.IntStream.rangeClosed(1, LiveSociety.MAX_PEOPLE).mapToObj(index -> "resident-" + index).toList();
        String escapedDecision = "\"\\".repeat(60);
        for (String id : ids) {
            var resident = template.deepCopy();
            resident.addProperty("id", id);
            resident.add("resourceMemory", LiveResourceMemory.json(LiveResourceMemory.empty(id)));
            resident.add("agentExperience", LiveAgentExperienceJson.json(dev.genesis.core.agent.AgentExperience.empty(id)));
            resident.add("spatialMemory", LiveAgentSpatialMemoryJson.json(dev.genesis.core.agent.AgentSpatialMemory.empty(id)));
            resident.add("witnessMemory", LiveAgentFactsJson.json(dev.genesis.core.agent.AgentPerception.empty(id)));
            resident.addProperty("lastDecision", escapedDecision);
            people.add(resident);
        }
        state.add("residents", people);
        var founders = LiveSociety.founders(42, 0, ids);
        var biographies = new java.util.ArrayList<LiveSociety.Person>();
        for (int index = 0; index < founders.people().size(); index++) {
            var person = founders.people().get(index);
            if (index < 2) {
                biographies.add(person);
                continue;
            }
            var adult = person.biology();
            var child = new dev.genesis.core.biology.BiologicalProfile(120, adult.sexDevelopment(),
                    adult.reproductiveCapabilities(), adult.sexualOrientation(), adult.reproductiveHealth(), adult.genotype());
            biographies.add(new LiveSociety.Person(person.id(), child, List.of("resident-1", "resident-2"),
                    List.of("resident-1", "resident-2"), 0, -1, true, -1,
                    0.1234567890123456, LiveSociety.Readiness.CHILD, person.memory(), person.relationships(), person.experiences()));
        }
        var society = new LiveSociety.State(founders.seed(), founders.config(), founders.startedAtTick(), founders.lastTick(),
                founders.nextPlanId(), founders.nextEventId(), biographies, founders.bonds(), founders.plans());
        state.add("society", new com.google.gson.GsonBuilder().serializeNulls().create().toJsonTree(society));
        LiveSnapshotValidator.validate(state);
        store.updateState(state);
        try (var colony = LiveSettlement.open(world.getServer(), path)) {
            byte[] before = Files.readAllBytes(path);
            var bridge = new LiveBridge(world.getServer(), path, colony, () -> 100);
            var view = bridge.handlePanel(new PanelPlayer(world, 0, false), request(1, ColonyPanelPayloads.READ, barrel));
            context.assertTrue(view != null && !view.has("viewUnavailable") && view.has("residents")
                            && view.getAsJsonArray("residents").size() == LiveSociety.MAX_PEOPLE,
                    "A supported 32-person colony fell back to an unavailable/incomplete panel");
            context.assertTrue(view.toString().length() <= ColonyPanelPayloads.MAX_SNAPSHOT_CHARS,
                    "Complete family panel exceeded the wire bound: " + view.toString().length());
            new ColonyPanelPayloads.Snapshot(1, false, view.toString());
            context.assertTrue(view.getAsJsonObject("stock").size() == 27, "Panel omitted occupied stock slots to fit biographies");
            for (int index = 0; index < LiveSociety.MAX_PEOPLE; index++) {
                var resident = view.getAsJsonArray("residents").get(index).getAsJsonObject();
                context.assertTrue(resident.get("id").getAsString().equals(ids.get(index))
                                && resident.has("ageMonths") && resident.has("familyReadiness")
                                && resident.get("lastDecision").getAsString().equals(escapedDecision),
                        "Panel silently omitted a biography or bounded decision at index " + index);
                if (index >= 2) context.assertTrue(resident.get("child").getAsBoolean()
                                && resident.getAsJsonArray("parents").size() == 2 && resident.getAsJsonArray("caregivers").size() == 2,
                        "Panel omitted child family links at index " + index);
            }
            context.assertTrue(Arrays.equals(before, Files.readAllBytes(path)), "Reading the full panel wrote the durable colony");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void tenResidentsFullStockAndEscapedDisplayFieldsRemainWithinWireLimit(TestContext context) throws Exception {
        BlockPos barrel = prepare(context); Path path = path(context); var world = context.getWorld();
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        var ids = Registries.ITEM.getIds().stream().filter(id -> id.getNamespace().equals("minecraft")
                && !id.getPath().equals("air")).sorted().limit(27).toList();
        for (int slot = 0; slot < ids.size(); slot++) inventory.setStack(slot, new ItemStack(Registries.ITEM.get(ids.get(slot)), 1));
        try (var colony = LiveSettlement.create(world, barrel, 10, path)) {
            var view = colony.panelSnapshot();
            context.assertTrue(view.getAsJsonArray("residents").size() == 10 && view.getAsJsonObject("stock").size() == 27,
                    "Wire fixture did not include the complete population and all stock slots");
            new ColonyPanelPayloads.Snapshot(1, false, view.toString());
            byte[] before = Files.readAllBytes(path);
            var dataField = LiveSettlement.class.getDeclaredField("data"); dataField.setAccessible(true); Object data = dataField.get(colony);
            var peopleField = data.getClass().getDeclaredField("residents"); peopleField.setAccessible(true);
            Object resident = ((List<?>) peopleField.get(data)).getFirst();
            var idField = resident.getClass().getDeclaredField("id"); idField.setAccessible(true); Object previousId = idField.get(resident);
            var dimensionField = data.getClass().getDeclaredField("dimension"); dimensionField.setAccessible(true); Object previousDimension = dimensionField.get(data);
            String largeDisplay = "\u0001\"\\".repeat(6000);
            try {
                idField.set(resident, largeDisplay); dimensionField.set(data, largeDisplay);
                var bounded = colony.panelSnapshot();
                new ColonyPanelPayloads.Snapshot(2, false, bounded.toString());
                context.assertTrue(bounded.getAsJsonArray("residents").get(0).getAsJsonObject().get("id").getAsString().length() <= 64
                        && bounded.get("dimension").getAsString().length() <= 256 && largeDisplay.equals(idField.get(resident))
                        && largeDisplay.equals(dimensionField.get(data)) && Arrays.equals(before, Files.readAllBytes(path)),
                        "Display bounding changed durable identity or failed on JSON-escaped strings");
            } finally { idField.set(resident, previousId); dimensionField.set(data, previousDimension); }
            var oversize = new com.google.gson.JsonObject(); oversize.addProperty("exists", true); oversize.addProperty("sameDimension", true);
            oversize.addProperty("untrustedDisplay", largeDisplay);
            var fallback = LiveBridge.boundedPanelView(oversize);
            new ColonyPanelPayloads.Snapshot(3, false, fallback.toString());
            context.assertTrue(fallback.get("viewUnavailable").getAsBoolean() && fallback.get("exists").getAsBoolean()
                    && !fallback.get("canControl").getAsBoolean() && !fallback.has("untrustedDisplay"), "Oversized display did not fail closed within packet bounds");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void readingAndOpeningDoNotWriteAndMutationCooldownDoesNotBlockFirstAction(TestContext context) throws Exception {
        BlockPos barrel = prepare(context); Path path = path(context);
        var world = context.getWorld(); var player = new PanelPlayer(world, 2, false);
        long[] clock = {100};
        try (var colony = LiveSettlement.create(world, barrel, 1, path)) {
            var bridge = new LiveBridge(world.getServer(), path, colony, () -> clock[0]);
            byte[] before = Files.readAllBytes(path); var initial = colony.snapshot();
            context.assertTrue(bridge.handlePanel(player, request(1, ColonyPanelPayloads.READ, barrel)) != null, "Initial read was denied");
            context.assertTrue(bridge.openPanelView(player, Hand.MAIN_HAND) != null
                    && bridge.openPanelView(player, Hand.OFF_HAND) == null
                    && bridge.openPanelView(player, Hand.MAIN_HAND) == null, "Right-click hand/open throttle is ineffective");
            context.assertTrue(initial.equals(colony.snapshot()) && Arrays.equals(before, Files.readAllBytes(path)), "Opening or reading wrote colony state");
            var paused = bridge.handlePanel(player, request(2, ColonyPanelPayloads.PAUSE, barrel));
            context.assertTrue(paused != null && paused.get("paused").getAsBoolean()
                    && WorldTransactionStore.open(path).state().get("paused").getAsBoolean(), "Read cooldown blocked the first journalled action");
            byte[] pausedBytes = Files.readAllBytes(path);
            context.assertTrue(bridge.handlePanel(player, request(2, ColonyPanelPayloads.RESUME, barrel)) == null, "Replayed sequence changed action");
            context.assertTrue(bridge.handlePanel(player, request(3, ColonyPanelPayloads.RESUME, barrel)) == null, "Mutation bypassed ten-tick cooldown");
            clock[0] = 110;
            context.assertTrue(bridge.handlePanel(player, request(3, ColonyPanelPayloads.RESUME, barrel)) == null
                    && Arrays.equals(pausedBytes, Files.readAllBytes(path)), "Delayed replay became a valid action");
            context.assertTrue(!bridge.handlePanel(player, request(4, ColonyPanelPayloads.RESUME, barrel)).get("paused").getAsBoolean(), "New action did not resume after cooldown");
            context.assertTrue(bridge.handlePanel(player, request(5, ColonyPanelPayloads.READ, barrel)) == null, "Read bypassed twenty-tick cooldown");
            clock[0] = 120;
            context.assertTrue(bridge.handlePanel(player, request(6, ColonyPanelPayloads.READ, barrel)) != null
                    && bridge.openPanelView(player, Hand.MAIN_HAND) != null, "Read/open did not recover after their separate cooldowns");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void malformedObserverAndSpectatorRequestsCannotWriteOrResetSequence(TestContext context) throws Exception {
        BlockPos barrel = prepare(context); Path path = path(context); var world = context.getWorld();
        try (var colony = LiveSettlement.create(world, barrel, 1, path)) {
            var bridge = new LiveBridge(world.getServer(), path, colony, () -> 100);
            var observer = new PanelPlayer(world, 0, false); var spectator = new PanelPlayer(world, 2, true);
            byte[] before = Files.readAllBytes(path);
            for (int i = 0; i < 100; i++) context.assertTrue(
                    bridge.handlePanel(observer, request(-1, ColonyPanelPayloads.READ, barrel)) == null
                            && bridge.handlePanel(observer, request(Integer.MAX_VALUE, 99, barrel)) == null,
                    "Malformed packets generated snapshots or poisoned the sequence");
            var read = bridge.handlePanel(observer, request(1, ColonyPanelPayloads.READ, barrel));
            context.assertTrue(read != null && !read.get("canControl").getAsBoolean(), "Observer could not read or gained operator controls");
            context.assertTrue(bridge.handlePanel(observer, request(2, ColonyPanelPayloads.PAUSE, barrel))
                    .get("message").getAsString().equals("genesis.guide.error.permission"), "Observer mutation was not denied");
            var view = bridge.openPanelView(spectator, Hand.MAIN_HAND);
            context.assertTrue(view != null && !view.get("canControl").getAsBoolean(), "Spectator read-only opening was not supported");
            context.assertTrue(view.get("spectator").getAsBoolean()
                            && view.get("readOnlyReason").getAsString().equals("genesis.guide.error.spectator"),
                    "Spectator controls were misleadingly described as missing operator permission");
            context.assertTrue(view.getAsJsonObject("observerContext").get("observed").getAsBoolean()
                            && !view.getAsJsonObject("observerContext").get("resourceChunkRandomTicksMeasured").getAsBoolean(),
                    "Panel omitted its actual observer context or claimed to measure native resource ticking");
            context.assertTrue(bridge.handlePanel(spectator, request(1, ColonyPanelPayloads.PAUSE, barrel))
                    .get("message").getAsString().equals("genesis.guide.error.spectator"), "Operator spectator changed colony state or received the wrong reason");
            context.assertTrue(Arrays.equals(before, Files.readAllBytes(path)) && !colony.snapshot().get("paused").getAsBoolean(),
                    "Denied panel interaction changed persisted or current state");
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void pendingJournalAndFrozenStockStayHiddenAndReadingDoesNotCheckpoint(TestContext context) throws Exception {
        BlockPos barrel = prepare(context); Path path = path(context); var world = context.getWorld();
        var inventory = (BarrelBlockEntity) world.getBlockEntity(barrel);
        var named = new ItemStack(Items.OAK_LOG, 7); named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("private-component-".repeat(1200)));
        inventory.setStack(0, named);
        try (var colony = LiveSettlement.create(world, barrel, 1, path)) {
            var visible = colony.panelSnapshot();
            context.assertTrue(visible.getAsJsonObject("stock").get("minecraft:oak_log").getAsInt() == 7
                    && visible.toString().length() < ColonyPanelPayloads.MAX_SNAPSHOT_CHARS
                    && !visible.toString().contains("private-component"), "Display copied item components or lost counts");
            var field = LiveSettlement.class.getDeclaredField("store"); field.setAccessible(true);
            var store = (WorldTransactionStore) field.get(colony);
            BlockPos cell = barrel.add(10, 0, 10); world.setBlockState(cell, Blocks.STONE.getDefaultState());
            boolean[] failWrite = {true};
            var access = new WorldTransactionStore.WorldAccess() {
                @Override public String read(String key) { return world.getBlockState(cell).isAir() ? "after" : "before"; }
                @Override public void write(String key, String value) throws IOException {
                    if (failWrite[0]) throw new IOException("Fixture interruption after durable journal, before world write");
                    world.setBlockState(cell, Blocks.AIR.getDefaultState());
                }
                @Override public void flush() { }
            };
            try {
                store.transact(store.state(), List.of(new WorldTransactionStore.Change("panel-test", "before", "after")), access);
                throw new AssertionError("Fixture failed to create a pending transaction");
            } catch (IOException expected) {
                context.assertTrue(store.pending().size() == 1, "Fixture failure did not preserve its journal");
            }
            try {
                byte[] before = Files.readAllBytes(path);
                var bridge = new LiveBridge(world.getServer(), path, colony, () -> 100);
                var snapshot = bridge.handlePanel(new PanelPlayer(world, 2, false), request(1, ColonyPanelPayloads.READ, barrel));
                context.assertTrue(snapshot.get("stockFrozen").getAsBoolean() && !snapshot.get("stockAvailable").getAsBoolean()
                        && snapshot.getAsJsonObject("stock").size() == 0, "Pending stock was displayed as confirmed");
                context.assertTrue(Arrays.equals(before, Files.readAllBytes(path)) && store.pending().size() == 1
                        && world.getBlockState(cell).isOf(Blocks.STONE) && inventory.getStack(0).getCount() == 7,
                        "Reading replayed, cleared, paid or modified a pending transaction");
            } finally { failWrite[0] = false; store.recover(access); store.checkpoint(access); }
            LiveInventoryProtection.setFrozen(world, barrel, true);
            try {
                var frozen = colony.panelSnapshot();
                context.assertTrue(frozen.get("stockFrozen").getAsBoolean() && !frozen.get("stockAvailable").getAsBoolean()
                        && LiveInventoryProtection.isFrozen(world, barrel), "Reading unfroze or exposed protected inventory");
            } finally { LiveInventoryProtection.setFrozen(world, barrel, false); }
        }
        context.complete();
    }

    @GameTest(templateName = TEMPLATE, tickLimit = 100)
    public void targetValidationRejectsWallsFrozenInventoriesAndUnloadedRayChunks(TestContext context) throws Exception {
        BlockPos anchor = prepare(context), target = anchor.south(6); var world = context.getWorld();
        world.setBlockState(target, Blocks.BARREL.getDefaultState());
        var player = new PanelPlayer(world, 2, false);
        player.refreshPositionAndAngles(target.getX() + 0.5, target.getY() + 0.5 - player.getStandingEyeHeight(), target.getZ() - 2.5, 0, 0);
        context.assertTrue(ColonyPanelAccess.canTarget(player, target), "Visible nearby loaded barrel was denied");
        world.setBlockState(target.north(), Blocks.STONE.getDefaultState());
        context.assertTrue(!ColonyPanelAccess.canTarget(player, target), "Target action passed through a wall");
        world.setBlockState(target.north(), Blocks.AIR.getDefaultState());
        LiveInventoryProtection.bind(world, target, false); LiveInventoryProtection.setFrozen(world, target, true);
        try { context.assertTrue(!ColonyPanelAccess.canTarget(player, target), "Target action accepted a frozen inventory"); }
        finally { LiveInventoryProtection.unbind(world, target); }
        BlockPos far = new BlockPos(20_000_000, 64, -20_000_000);
        context.assertTrue(!world.isChunkLoaded(far), "Fixture expected a remote unloaded chunk");
        context.assertTrue(!ColonyPanelAccess.canTarget(player, far)
                && !ColonyPanelAccess.rayChunksLoaded(world, Vec3d.ofCenter(far), Vec3d.ofCenter(far).add(6, 0, 6))
                && !world.isChunkLoaded(far), "Target validation loaded an unavailable ray chunk");
        context.assertTrue(!ColonyPanelAccess.rayChunksLoaded(world, Vec3d.ZERO, new Vec3d(1000, 0, 1000)), "Ray guard accepted an unbounded rectangle");
        context.complete();
    }

    private static ColonyPanelPayloads.Request request(int sequence, int action, BlockPos target) {
        return new ColonyPanelPayloads.Request(sequence, action, target);
    }
    private static BlockPos prepare(TestContext context) {
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) context.setBlockState(new BlockPos(x, 0, z), Blocks.DIRT);
        BlockPos barrel = context.getAbsolutePos(new BlockPos(24, 1, 24));
        context.getWorld().setBlockState(barrel, Blocks.BARREL.getDefaultState()); return barrel;
    }
    private static Path path(TestContext context) throws IOException {
        Path root = context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/colony-panel-tests");
        Files.createDirectories(root); return root.resolve(UUID.randomUUID() + ".json");
    }
    private static final class PanelPlayer extends ServerPlayerEntity {
        private final int level; private final boolean observer;
        PanelPlayer(ServerWorld world, int level, boolean spectator) {
            super(world.getServer(), world, new GameProfile(UUID.randomUUID(), "PanelTest"), SyncedClientOptions.createDefault());
            this.level = level; observer = spectator;
        }
        @Override public ServerCommandSource getCommandSource() { return super.getCommandSource().withLevel(level); }
        @Override public boolean isSpectator() { return observer; }
        @Override public void sendMessage(Text text, boolean overlay) { }
        @Override public void sendMessage(Text text) { }
    }
}
