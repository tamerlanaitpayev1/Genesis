package dev.genesis.fabric.live;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.fabric.ui.ColonyPanelPayloads;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.server.network.ServerPlayerEntity;
import com.google.gson.JsonObject;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.Blocks;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Lifecycle and operator commands for a physical colony, independent of the headless demo. */
public final class LiveBridge implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("genesis-live");
    private static final Map<MinecraftServer, LiveBridge> ACTIVE = new IdentityHashMap<>();
    private final Map<MinecraftServer, Session> sessions = new IdentityHashMap<>();
    private final Map<ServerPlayerEntity, PanelRequestState> panelRequests = new java.util.WeakHashMap<>();
    private final java.util.function.LongSupplier panelClock;

    public LiveBridge() { panelClock = null; }

    /** Allows the short commands to address the physical colony when no abstract demo exists. */
    public static boolean hasSettlement(MinecraftServer server) {
        LiveBridge bridge = ACTIVE.get(server);
        Session session = bridge == null ? null : bridge.sessions.get(server);
        return session != null && session.settlement != null;
    }

    /** Isolated controller attachment, without registering global networking or lifecycle listeners. */
    LiveBridge(MinecraftServer server, Path path, LiveSettlement settlement, java.util.function.LongSupplier clock) {
        panelClock = java.util.Objects.requireNonNull(clock);
        if (settlement.world().getServer() != server) throw new IllegalArgumentException("Settlement belongs to another server");
        Session session = new Session(java.util.Objects.requireNonNull(path)); session.settlement = settlement;
        sessions.put(server, session);
        restoreLocalController(session);
    }

    @Override
    public void onInitialize() {
        ServerPlayNetworking.registerGlobalReceiver(ColonyPanelPayloads.Request.ID, (request, context) -> {
            var view = handlePanel(context.player(), request);
            if (view != null && ServerPlayNetworking.canSend(context.player(), ColonyPanelPayloads.Snapshot.ID))
                ServerPlayNetworking.send(context.player(), new ColonyPanelPayloads.Snapshot(request.sequence(), false, view.toString()));
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> panelRequests.remove(handler.player));
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            Session session = sessions.get(server);
            if (session != null && session.settlement != null) handler.player.sendMessage(Text.literal(
                    "Genesis: physical colony loaded paused. Press G, or /genesis live resume to let residents work."
                            + (session.localAgentIssue == null ? "" : " Local model: " + session.localAgentIssue)), false);
        });
        UseEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (entity instanceof LiveResident && player instanceof ServerPlayerEntity serverPlayer) {
                if (hand == Hand.MAIN_HAND) openPanel(serverPlayer, hand);
                return ActionResult.SUCCESS;
            }
            return ActionResult.PASS;
        });
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            ACTIVE.put(server, this);
            Session session = new Session(server.getSavePath(WorldSavePath.ROOT).resolve("genesis/live.json"));
            sessions.put(server, session);
            if (!Files.exists(session.path)) return;
            try {
                session.settlement = LiveSettlement.open(server, session.path);
                session.settlement.setPerformanceRuntime(PerformanceRuntime.forServer(server));
                restoreLocalController(session);
                LOGGER.info("Genesis live colony loaded paused: {}", session.settlement.status());
            } catch (IOException | RuntimeException exception) {
                fail(session, "Could not load live colony; original save preserved", exception);
            }
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            Session session = sessions.get(server);
            if (session == null || session.settlement == null || session.failure != null) return;
            try {
                tickIfWorldRunning(session.settlement);
                if (session.localAgent != null) session.localAgent.tick();
                if (++session.serverTicks % 1200 == 0) session.settlement.save();
                if (session.experiment != null && session.experiment.running() && session.serverTicks % 20 == 0) {
                    session.experiment.record(session.settlement.snapshot());
                    if (!session.experiment.running()) {
                        session.settlement.setPaused(true);
                        session.settlement.save();
                        LOGGER.info("Genesis physical experiment finished: {}", session.experiment.status());
                    }
                }
            } catch (IOException | RuntimeException exception) {
                fail(session, "Live colony stopped after a controller or save failure", exception);
            }
        });

        // Entering the single-player pause menu saves before IntegratedServer stops calling
        // MinecraftServer.tick, so END_SERVER_TICK alone cannot revoke its in-flight observation.
        ServerLifecycleEvents.BEFORE_SAVE.register(this::beforeServerSave);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            Session session = sessions.remove(server);
            if (session == null) return;
            if (session.localAgent != null) session.localAgent.close();
            if (session.settlement == null) return;
            if (session.failure != null) {
                session.settlement.residents().forEach(LiveResident::discard);
                return;
            }
            if (session.experiment != null && session.experiment.running()) {
                try {
                    session.settlement.setPaused(true);
                    session.experiment.record(session.settlement.snapshot());
                    session.experiment.finish("INTERRUPTED_BY_WORLD_CLOSE", session.settlement.snapshot());
                } catch (IOException | RuntimeException recordingFailure) {
                    LOGGER.error("Could not finish physical recording; partial files retained, closing colony independently", recordingFailure);
                }
            }
            try {
                session.settlement.close();
            } catch (IOException | RuntimeException exception) {
                fail(session, "Could not close live colony; last journal preserved", exception);
                session.settlement.residents().forEach(LiveResident::discard);
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(LiveInventoryProtection::clear);
        ServerLifecycleEvents.SERVER_STOPPED.register(ACTIVE::remove);
        ServerLifecycleEvents.SERVER_STOPPED.register(PerformanceRuntime::clear);

        // The private stockpile and a port awaiting recovery cannot be edited through a vanilla screen.
        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) -> {
            if (!(world instanceof ServerWorld serverWorld) || !managedBarrel(serverWorld, pos)) {
                return ActionResult.PASS;
            }
            player.sendMessage(Text.literal("Genesis protects this inventory. Use /genesis live exchange."), true);
            return ActionResult.FAIL;
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!(world instanceof ServerWorld serverWorld) || !managedBarrel(serverWorld, hit.getBlockPos())) {
                return ActionResult.PASS;
            }
            Session session = sessions.get(serverWorld.getServer());
            if (player instanceof ServerPlayerEntity serverPlayer && session != null && session.settlement != null
                    && session.settlement.world() == serverWorld && session.settlement.stockpile().equals(hit.getBlockPos())) {
                if (hand == Hand.MAIN_HAND) openPanel(serverPlayer, hand);
            } else player.sendMessage(Text.translatable("genesis.guide.protected_inventory"), true);
            return ActionResult.FAIL;
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            var live = literal("live").executes(context -> message(context.getSource(),
                    "Genesis live: establish <barrel x y z> [population 1..10] (farming, NATIVE_LONG, 24000 ticks/month), start <barrel x y z> [population] (legacy camp), develop, relocate [x y z], survey, quarry, sawmill, structures, exchange, status, inspect <id>, history, experiment, learning [status|on|off], needs, calendar, pause, resume, save"))
                    .then(literal("establish").then(argument("stockpile", BlockPosArgumentType.blockPos())
                            .executes(context -> start(context.getSource(),
                                    BlockPosArgumentType.getLoadedBlockPos(context, "stockpile"), 10, true))
                            .then(argument("population", IntegerArgumentType.integer(1, 10))
                                    .executes(context -> start(context.getSource(),
                                            BlockPosArgumentType.getLoadedBlockPos(context, "stockpile"),
                                            IntegerArgumentType.getInteger(context, "population"), true)))))
                    .then(literal("start").then(argument("stockpile", BlockPosArgumentType.blockPos())
                            .executes(context -> start(context.getSource(),
                                    BlockPosArgumentType.getLoadedBlockPos(context, "stockpile"), 10))
                            .then(argument("population", IntegerArgumentType.integer(1, 10))
                                    .executes(context -> start(context.getSource(),
                                            BlockPosArgumentType.getLoadedBlockPos(context, "stockpile"),
                                            IntegerArgumentType.getInteger(context, "population"))))))
                    .then(literal("status").executes(context -> status(context.getSource())))
                    .then(literal("controller").executes(context -> controllerStatus(context.getSource()))
                            .then(literal("baseline").executes(context -> configureController(context.getSource(), "BASELINE", "baseline")))
                            .then(literal("local").executes(context -> configureLocalController(context.getSource()))
                                    .then(literal("v1").executes(context -> configureLocalController(context.getSource(), 1)))
                                    .then(literal("v2").executes(context -> configureLocalController(context.getSource(), 2)))
                                    .then(literal("v3").executes(context -> configureLocalController(context.getSource(), 3)))
                                    .then(literal("v4").executes(context -> configureLocalController(context.getSource(), 4)))
                                    .then(literal("status").executes(context -> controllerStatus(context.getSource())))
                                    .then(literal("stop").executes(context -> stopLocalController(context.getSource()))))
                            .then(literal("agent").then(argument("controllerId", StringArgumentType.word())
                                    .executes(context -> configureController(context.getSource(), "AGENT",
                                            StringArgumentType.getString(context, "controllerId"))))))
                    .then(literal("learning").executes(context -> learningStatus(context.getSource()))
                            .then(literal("status").executes(context -> learningStatus(context.getSource())))
                            .then(literal("on").executes(context -> configurePersonalLearning(context.getSource(), true)))
                            .then(literal("off").executes(context -> configurePersonalLearning(context.getSource(), false))))
                    .then(literal("decisions").executes(context -> decisionRecordingStatus(context.getSource()))
                            .then(literal("status").executes(context -> decisionRecordingStatus(context.getSource())))
                            .then(literal("start").then(argument("recording", StringArgumentType.word())
                                    .then(argument("resident", StringArgumentType.word()).executes(context -> startDecisionRecording(context.getSource(),
                                            StringArgumentType.getString(context, "recording"), StringArgumentType.getString(context, "resident"))))))
                            .then(literal("stop").executes(context -> stopDecisionRecording(context.getSource()))))
                    .then(literal("needs").executes(context -> withSettlement(context.getSource(), settlement ->
                            message(context.getSource(), "Physical needs: " + settlement.needsConfig().description())))
                            .then(literal("legacy").executes(context -> configureNeeds(context.getSource(), LiveNeeds.Profile.LEGACY)))
                            .then(literal("native_long").executes(context -> configureNeeds(context.getSource(), LiveNeeds.Profile.NATIVE_LONG))))
                    .then(literal("calendar").then(argument("ticksPerMonth", IntegerArgumentType.integer(20, 1_000_000))
                            .executes(context -> configureCalendar(context.getSource(), IntegerArgumentType.getInteger(context, "ticksPerMonth")))))
                    .then(literal("experiment")
                            .executes(context -> experimentStatus(context.getSource()))
                            .then(literal("status").executes(context -> experimentStatus(context.getSource())))
                            .then(literal("start").then(argument("name", StringArgumentType.word())
                                    .then(argument("minutes", IntegerArgumentType.integer(1, 60)).executes(context ->
                                            experimentStart(context.getSource(), StringArgumentType.getString(context, "name"),
                                                    IntegerArgumentType.getInteger(context, "minutes"))))))
                            .then(literal("stop").executes(context -> experimentStop(context.getSource()))))
                    .then(literal("develop").executes(context -> develop(context.getSource())))
                    .then(literal("autonomy").executes(context -> withSettlement(context.getSource(), settlement ->
                            message(context.getSource(), "Autonomous quarry and furnace planning: " + settlement.autonomousDevelopment())))
                            .then(literal("on").executes(context -> configureAutonomy(context.getSource(), true)))
                            .then(literal("off").executes(context -> configureAutonomy(context.getSource(), false))))
                    .then(literal("survey").executes(context -> withSettlement(context.getSource(), settlement ->
                            message(context.getSource(), settlement.survey()))))
                    .then(literal("structures").executes(context -> withSettlement(context.getSource(), settlement ->
                            message(context.getSource(), settlement.structureStatus()))))
                    .then(literal("power").executes(context -> withSettlement(context.getSource(), settlement ->
                            message(context.getSource(), settlement.powerStatus()))))
                    .then(literal("quarry").executes(context -> withSettlement(context.getSource(), settlement ->
                                    message(context.getSource(), settlement.engineeringStatus())))
                            .then(literal("off").executes(context -> engineering(context.getSource(), false, null)))
                            .then(argument("site", BlockPosArgumentType.blockPos()).executes(context -> engineering(context.getSource(), false,
                                    BlockPosArgumentType.getLoadedBlockPos(context, "site")))))
                    .then(literal("sawmill").executes(context -> withSettlement(context.getSource(), settlement ->
                                    message(context.getSource(), settlement.engineeringStatus())))
                            .then(literal("off").executes(context -> engineering(context.getSource(), true, null)))
                            .then(argument("site", BlockPosArgumentType.blockPos()).executes(context -> engineering(context.getSource(), true,
                                    BlockPosArgumentType.getLoadedBlockPos(context, "site")))))
                    .then(literal("smelter").executes(context -> withSettlement(context.getSource(), settlement ->
                                    message(context.getSource(), settlement.engineeringStatus())))
                            .then(literal("off").executes(context -> smelter(context.getSource(), null)))
                            .then(argument("site", BlockPosArgumentType.blockPos()).executes(context -> smelter(context.getSource(),
                                    BlockPosArgumentType.getLoadedBlockPos(context, "site")))))
                    .then(literal("relocate").executes(context -> relocate(context.getSource(), null))
                            .then(argument("site", BlockPosArgumentType.blockPos()).executes(context -> relocate(context.getSource(),
                                    BlockPosArgumentType.getLoadedBlockPos(context, "site")))))
                    .then(literal("exchange").executes(context -> withSettlement(context.getSource(), settlement ->
                                    message(context.getSource(), settlement.exchangeStatus())))
                            .then(literal("input")
                                    .then(literal("off").executes(context -> configureExchange(context.getSource(), settlement -> {
                                        settlement.configureInput(null); return message(context.getSource(), settlement.exchangeStatus());
                                    })))
                                    .then(argument("port", BlockPosArgumentType.blockPos()).executes(context ->
                                            configureExchange(context.getSource(), settlement -> {
                                                settlement.configureInput(BlockPosArgumentType.getLoadedBlockPos(context, "port"));
                                                return message(context.getSource(), settlement.exchangeStatus());
                                            }))))
                            .then(literal("output")
                                    .then(literal("off").executes(context -> configureExchange(context.getSource(), settlement -> {
                                        settlement.configureOutput(null); return message(context.getSource(), settlement.exchangeStatus());
                                    })))
                                    .then(argument("port", BlockPosArgumentType.blockPos()).executes(context ->
                                            configureExchange(context.getSource(), settlement -> {
                                                settlement.configureOutput(BlockPosArgumentType.getLoadedBlockPos(context, "port"));
                                                return message(context.getSource(), settlement.exchangeStatus());
                                            }))))
                            .then(literal("export").then(argument("item", StringArgumentType.word())
                                    .then(argument("keep", IntegerArgumentType.integer(0)).executes(context ->
                                            configureExchange(context.getSource(), settlement -> {
                                                settlement.setExportReserve(exchangeItem(StringArgumentType.getString(context, "item")),
                                                        IntegerArgumentType.getInteger(context, "keep"));
                                                return message(context.getSource(), settlement.exchangeStatus());
                                            })))))
                            .then(literal("unexport").then(argument("item", StringArgumentType.word()).executes(context ->
                                    configureExchange(context.getSource(), settlement -> {
                                        settlement.removeExportRule(exchangeItem(StringArgumentType.getString(context, "item")));
                                        return message(context.getSource(), settlement.exchangeStatus());
                                    })))))
                    .then(literal("inspect").then(argument("id", StringArgumentType.word())
                            .executes(context -> withSettlement(context.getSource(), settlement -> {
                                String id = StringArgumentType.getString(context, "id");
                                for (var entry : settlement.snapshot().getAsJsonArray("residents")) {
                                    var resident = entry.getAsJsonObject();
                                    if (resident.get("id").getAsString().equals(id)) {
                                        return message(context.getSource(), resident.toString());
                                    }
                                }
                                return error(context.getSource(), "Unknown live resident ID: " + id);
                            }))))
                    .then(literal("history").executes(context -> withSettlement(context.getSource(), settlement -> {
                        var history = settlement.snapshot().getAsJsonArray("history");
                        for (int i = Math.max(0, history.size() - 8); i < history.size(); i++) {
                            message(context.getSource(), history.get(i).getAsString());
                        }
                        return 1;
                    })))
                    .then(literal("pause").executes(context -> withSettlement(context.getSource(), settlement -> {
                        settlement.setPaused(true);
                        return message(context.getSource(), "Genesis live paused. " + settlement.status());
                    })))
                    .then(literal("resume").executes(context -> resume(context.getSource())))
                    .then(literal("save").executes(context -> withSettlement(context.getSource(), settlement -> {
                        settlement.save();
                        return message(context.getSource(), "Genesis live saved. " + settlement.status());
                    })));
            dispatcher.register(literal("genesis").requires(source -> source.hasPermissionLevel(2)).then(live)
                    .then(literal("performance").executes(context -> message(context.getSource(),
                            PerformanceRuntime.forServer(context.getSource().getServer()).status()))));
        });
    }

    /** Match vanilla freeze/step eligibility without suppressing recording wall-time checks. */
    static void tickIfWorldRunning(LiveSettlement settlement) throws IOException {
        if (settlement.world().getTickManager().shouldTick()) settlement.tick();
    }

    /** Shared native lifecycle endpoint; no save, pause flag or accepted world action is changed here. */
    void beforeServerSave(MinecraftServer server, boolean flush, boolean force) {
        Session session = sessions.get(server);
        if (session != null && session.localAgent != null) session.localAgent.suspend();
    }

    private void openPanel(ServerPlayerEntity player, Hand hand) {
        if (!ServerPlayNetworking.canSend(player, ColonyPanelPayloads.Snapshot.ID)) return;
        JsonObject view = openPanelView(player, hand);
        if (view != null) ServerPlayNetworking.send(player, new ColonyPanelPayloads.Snapshot(0, true, view.toString()));
    }

    int experimentStart(ServerCommandSource source, String name, int minutes) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment != null && session.experiment.running())
                return error(source, "A physical experiment is already running; use /genesis live experiment stop first.");
            if (!localControllerReady(session))
                return error(source, "Experiment not started: local model is unavailable or saved personal state is incompatible. Colony remains paused."
                        + localControllerStatus(session) + ". " + personalLearningStatus(session));
            try {
                var recorder = LiveExperimentRecorder.start(session.path.getParent().resolve("experiments"), name,
                        minutes, settlement.world().getSeed(), settlement.snapshot(),
                        () -> observerContext(settlement.world(), settlement.stockpile()));
                session.experiment = recorder;
                if (recorder.running()) settlement.setPaused(false);
                else settlement.setPaused(true);
                return message(source, "Physical recording: " + recorder.status()
                        + ". The colony pauses when the time or recording limit is reached."
                        + (observerContext(settlement.world(), settlement.stockpile()).get("nearbyNonSpectatorPlayers").getAsInt() == 0
                        ? " Warning: no nearby non-spectator player; native plant growth is not enabled by a spectator-only observer." : ""));
            } catch (IllegalArgumentException | java.nio.file.FileAlreadyExistsException exception) {
                return error(source, "Experiment not started: " + exception.getMessage());
            }
        });
    }

    private int experimentStatus(ServerCommandSource source) {
        Session session = sessions.get(source.getServer());
        return message(source, session == null || session.experiment == null
                ? "No active physical recording. /genesis live experiment start <new-name> <minutes 1..60>. Previous files remain in the world's genesis/experiments directory."
                : session.experiment.status());
    }

    int experimentStop(ServerCommandSource source) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment == null || !session.experiment.running()) return experimentStatus(source);
            settlement.setPaused(true);
            session.experiment.record(settlement.snapshot());
            session.experiment.finish("STOPPED_BY_OPERATOR", settlement.snapshot());
            settlement.save();
            return message(source, session.experiment.status());
        });
    }

    /** Opening is read-only, including for spectators; it never consumes the mutation cooldown. */
    JsonObject openPanelView(ServerPlayerEntity player, Hand hand) {
        if (hand != Hand.MAIN_HAND) return null;
        long tick = panelTick(player);
        PanelRequestState state = panelRequests.computeIfAbsent(player, ignored -> new PanelRequestState());
        if (coolingDown(tick, state.openTick, 10)) return null;
        state.openTick = tick;
        return panelView(player, "");
    }

    private long panelTick(ServerPlayerEntity player) {
        return panelClock == null ? Integer.toUnsignedLong(player.getServer().getTicks()) : panelClock.getAsLong();
    }

    private static boolean coolingDown(long now, long previous, int interval) {
        return previous != Long.MIN_VALUE && now >= previous && now - previous < interval;
    }

    /** Main-thread endpoint shared with integration tests. Every mutation reuses the existing journalled operation. */
    public JsonObject handlePanel(ServerPlayerEntity player, ColonyPanelPayloads.Request request) {
        if (request.sequence() < 1 || request.action() < 0 || request.action() > ColonyPanelPayloads.AUTONOMY)
            return null;
        long tick = panelTick(player);
        PanelRequestState previous = panelRequests.computeIfAbsent(player, ignored -> new PanelRequestState());
        if (request.sequence() <= previous.sequence) return null;
        // Even a rate-limited sequence is consumed: delaying and replaying it cannot become an action.
        previous.sequence = request.sequence();
        if (request.action() == ColonyPanelPayloads.READ) {
            if (coolingDown(tick, previous.readTick, 20)) return null;
            previous.readTick = tick;
            return panelView(player, "");
        }
        if (coolingDown(tick, previous.mutationTick, 10)) return null;
        previous.mutationTick = tick;
        if (player.isSpectator()) return panelView(player, "genesis.guide.error.spectator");
        if (!player.getCommandSource().hasPermissionLevel(2))
            return panelView(player, "genesis.guide.error.permission");
        Session session = sessions.get(player.getServer());
        if (session == null || session.failure != null) return panelView(player, "genesis.guide.error.stopped");
        if (session.settlement != null && session.settlement.world() != player.getServerWorld())
            return panelView(player, "genesis.guide.error.dimension");
        if ((request.action() == ColonyPanelPayloads.START || request.action() == ColonyPanelPayloads.ESTABLISH
                || request.action() >= ColonyPanelPayloads.INPUT && request.action() <= ColonyPanelPayloads.SMELTER)
                && !ColonyPanelAccess.canTarget(player, request.target()))
            return panelView(player, "genesis.guide.error.target");
        if (request.action() == ColonyPanelPayloads.AUTONOMY && session.settlement != null
                && (LiveInventoryProtection.isFrozen(session.settlement.world(), session.settlement.stockpile())
                || WorldMutationProtection.isProtected(session.settlement.world(), session.settlement.stockpile())))
            return panelView(player, "genesis.guide.error.autonomy_frozen");
        var source = player.getCommandSource();
        int result = switch (request.action()) {
            case ColonyPanelPayloads.START -> start(source, request.target(), 10);
            case ColonyPanelPayloads.ESTABLISH -> start(source, request.target(), 10, true);
            case ColonyPanelPayloads.PAUSE -> withSettlement(source, settlement -> { settlement.setPaused(true); return 1; });
            case ColonyPanelPayloads.RESUME -> resume(source);
            case ColonyPanelPayloads.DEVELOP -> develop(source);
            case ColonyPanelPayloads.AUTONOMY -> session.settlement == null ? 0
                    : configureAutonomy(source, !session.settlement.autonomousDevelopment());
            case ColonyPanelPayloads.SAVE -> withSettlement(source, settlement -> { settlement.save(); return 1; });
            case ColonyPanelPayloads.INPUT -> configureExchange(source, settlement -> { settlement.configureInput(request.target()); return 1; });
            case ColonyPanelPayloads.OUTPUT -> configureExchange(source, settlement -> { settlement.configureOutput(request.target()); return 1; });
            case ColonyPanelPayloads.QUARRY -> engineering(source, false, request.target());
            case ColonyPanelPayloads.SAWMILL -> engineering(source, true, request.target());
            case ColonyPanelPayloads.SMELTER -> smelter(source, request.target());
            default -> 0;
        };
        return panelView(player, result == 1 ? "genesis.guide.action.done" : "genesis.guide.error.action");
    }

    private JsonObject panelView(ServerPlayerEntity player, String message) {
        Session session = sessions.get(player.getServer());
        JsonObject view = session == null || session.settlement == null ? new JsonObject() : session.settlement.panelSnapshot();
        view.addProperty("canControl", player.getCommandSource().hasPermissionLevel(2) && !player.isSpectator());
        view.addProperty("spectator", player.isSpectator());
        view.addProperty("experimentRunning", session != null && session.experiment != null && session.experiment.running());
        view.addProperty("readOnlyReason", player.isSpectator() ? "genesis.guide.error.spectator"
                : !player.getCommandSource().hasPermissionLevel(2) ? "genesis.guide.error.permission" : "");
        if (session != null && session.settlement != null)
            view.add("observerContext", observerContext(session.settlement.world(), session.settlement.stockpile(), false));
        if (session != null && session.localAgent != null) view.add("localAgent", session.localAgent.diagnostics());
        if (session != null && session.localAgentIssue != null) view.addProperty("localAgentIssue", session.localAgentIssue);
        view.addProperty("sameDimension", session == null || session.settlement == null || session.settlement.world() == player.getServerWorld());
        view.addProperty("message", message);
        if (session != null && session.failure != null) view.addProperty("failure", session.failure.substring(0, Math.min(240, session.failure.length())));
        return boundedPanelView(view);
    }

    /** Read-only proximity evidence. Does not load chunks or claim a complete vanilla random-tick test. */
    static JsonObject observerContext(ServerWorld world, BlockPos stockpile) {
        return observerContext(world, stockpile, true);
    }

    private static JsonObject observerContext(ServerWorld world, BlockPos stockpile, boolean includePerformance) {
        var context = new JsonObject();
        context.addProperty("observed", true);
        context.addProperty("scope", "Players in the colony dimension; nearby means horizontal distance <128 from the stockpile chunk centre. Resource chunk ticking is not measured.");
        addObserverDimension(context, world.getRegistryKey().getValue().toString());
        context.addProperty("serverTick", Integer.toUnsignedLong(world.getServer().getTicks()));
        context.addProperty("worldTime", world.getTime());
        context.addProperty("worldTimeOfDay", world.getTimeOfDay());
        context.addProperty("difficulty", world.getDifficulty().name().toLowerCase(java.util.Locale.ROOT));
        context.addProperty("randomTickSpeed", world.getGameRules().getInt(net.minecraft.world.GameRules.RANDOM_TICK_SPEED));
        context.addProperty("worldTicking", world.getTickManager().shouldTick());
        var anchor = new JsonObject(); anchor.addProperty("x", stockpile.getX());
        anchor.addProperty("y", stockpile.getY()); anchor.addProperty("z", stockpile.getZ());
        context.add("stockpile", anchor);
        double centreX = (stockpile.getX() >> 4) * 16.0 + 8;
        double centreZ = (stockpile.getZ() >> 4) * 16.0 + 8;
        int spectators = 0, nonSpectators = 0, nearbySpectators = 0, nearbyNonSpectators = 0;
        for (ServerPlayerEntity player : world.getPlayers()) {
            double dx = player.getX() - centreX, dz = player.getZ() - centreZ;
            boolean nearby = dx * dx + dz * dz < 128 * 128;
            if (player.isSpectator()) { spectators++; if (nearby) nearbySpectators++; }
            else { nonSpectators++; if (nearby) nearbyNonSpectators++; }
        }
        context.addProperty("spectatorPlayersInDimension", spectators);
        context.addProperty("nonSpectatorPlayersInDimension", nonSpectators);
        context.addProperty("nearbySpectatorPlayers", nearbySpectators);
        context.addProperty("nearbyNonSpectatorPlayers", nearbyNonSpectators);
        context.addProperty("stockpileChunkLoaded", world.isChunkLoaded(stockpile));
        context.addProperty("stockpileBlockTickTicketEligible", world.shouldTickBlocksInChunk(net.minecraft.util.math.ChunkPos.toLong(stockpile.getX() >> 4, stockpile.getZ() >> 4)));
        // A retained FULL or BLOCK_TICKING chunk need not tick resident entities.
        // This is only the stockpile position; world freeze and other resource chunks are separate observations.
        context.addProperty("stockpileEntityTicking", world.shouldTickEntity(stockpile));
        context.addProperty("resourceChunkRandomTicksMeasured", false);
        context.addProperty("warning", nearbyNonSpectators == 0 ? "NO_NEARBY_NON_SPECTATOR_PLAYER" : "");
        if (includePerformance) {
            var performance = PerformanceRuntime.existingForServer(world.getServer())
                    .map(PerformanceRuntime::liveTelemetry).orElseGet(() -> {
                        var absent = new JsonObject(); absent.addProperty("observed", false); return absent;
                    });
            context.add("performance", performance);
            float averageTickMs = world.getServer().getAverageTickTime();
            context.addProperty("serverAverageTickMsAvailable", Float.isFinite(averageTickMs) && averageTickMs >= 0);
            if (Float.isFinite(averageTickMs) && averageTickMs >= 0) context.addProperty("serverAverageTickMs", averageTickMs);
            context.addProperty("serverTickMetricScope", "Cached vanilla whole-server tick EWMA; not client FPS or a whole-run maximum.");
        }
        return context;
    }

    /** Keep a custom dimension identifier from exhausting the recorder's 4 KiB context budget. */
    static void addObserverDimension(JsonObject context, String dimension) {
        context.addProperty("dimension", dimension.substring(0, Math.min(256, dimension.length())));
        context.addProperty("dimensionTruncated", dimension.length() > 256);
    }

    /** Final wire boundary, independent of registry/save string lengths and JSON escaping. */
    static JsonObject boundedPanelView(JsonObject view) {
        if (view.toString().length() <= ColonyPanelPayloads.MAX_SNAPSHOT_CHARS) return view;
        var unavailable = new JsonObject();
        unavailable.addProperty("viewUnavailable", true);
        unavailable.addProperty("exists", view.has("exists") && view.get("exists").getAsBoolean());
        unavailable.addProperty("canControl", false);
        unavailable.addProperty("sameDimension", view.has("sameDimension") && view.get("sameDimension").getAsBoolean());
        unavailable.addProperty("stockAvailable", false);
        unavailable.addProperty("message", "genesis.guide.error.view");
        return unavailable;
    }

    private static final class PanelRequestState {
        int sequence;
        long readTick = Long.MIN_VALUE, mutationTick = Long.MIN_VALUE, openTick = Long.MIN_VALUE;
    }

    private int start(ServerCommandSource source, BlockPos stockpile, int population) {
        return start(source, stockpile, population, false);
    }

    private int start(ServerCommandSource source, BlockPos stockpile, int population, boolean farmingFromStart) {
        Session session = sessions.get(source.getServer());
        if (session == null) return error(source, "Genesis live server is not ready.");
        if (session.failure != null) return error(source, "Genesis live is stopped: " + session.failure);
        if (session.settlement != null || Files.exists(session.path)) {
            return error(source, "A live colony already exists. Use /genesis live status or resume.");
        }
        if (!source.getWorld().getBlockState(stockpile).isOf(Blocks.BARREL)) {
            return error(source, "Place a barrel first and pass its block coordinates.");
        }
        try {
            session.settlement = farmingFromStart
                    ? LiveSettlement.establish(source.getWorld(), stockpile, population, session.path)
                    : LiveSettlement.create(source.getWorld(), stockpile, population, session.path);
            session.settlement.setPerformanceRuntime(PerformanceRuntime.forServer(source.getServer()));
            return message(source, "Genesis live colony created. " + session.settlement.status());
        } catch (IOException | RuntimeException exception) {
            // Validation precedes journal creation and resident spawning. A user can fix an
            // obstructed site and retry. Once a journal exists it is recovery material, so
            // never let another start command replace it after a partial creation failure.
            if (Files.exists(session.path)) {
                fail(session, "Could not create live colony", exception);
                return error(source, session.failure);
            }
            return error(source, "Could not create live colony: " + (exception.getMessage() == null
                    ? exception.getClass().getSimpleName() : exception.getMessage()));
        }
    }

    private int status(ServerCommandSource source) {
        Session session = sessions.get(source.getServer());
        if (session == null) return error(source, "Genesis live server is not ready.");
        if (session.failure != null) return error(source, "Genesis live stopped: " + session.failure);
        if (session.settlement == null) return error(source, "Create a live colony: /genesis live start <barrel x y z> [population]");
        return message(source, session.settlement.status() + localControllerStatus(session) + ". " + personalLearningStatus(session));
    }

    private int develop(ServerCommandSource source) {
        Session session = sessions.get(source.getServer());
        if (session == null) return error(source, "Genesis live server is not ready.");
        if (session.failure != null) return error(source, "Genesis live stopped: " + session.failure);
        if (session.settlement == null) return error(source, "Create a live colony before enabling development.");
        try {
            session.settlement.develop();
            return message(source, "Genesis development enabled. " + session.settlement.status());
        } catch (IllegalArgumentException exception) {
            // develop() validates the complete terrain plan before journal or world
            // mutation. The player can clear an obstructed site and retry immediately.
            return error(source, "Cannot enable development: " + (exception.getMessage() == null
                    ? "the terrain is unsuitable" : exception.getMessage()));
        } catch (IOException | RuntimeException exception) {
            fail(session, "Could not enable development; colony stopped", exception);
            return error(source, session.failure);
        }
    }

    private int withSettlement(ServerCommandSource source, Action action) {
        Session session = sessions.get(source.getServer());
        if (session == null) return error(source, "Genesis live server is not ready.");
        if (session.failure != null) return error(source, "Genesis live stopped: " + session.failure);
        if (session.settlement == null) return error(source, "Create a live colony: /genesis live start <barrel x y z> [population]");
        try {
            return action.run(session.settlement);
        } catch (CommandSyntaxException exception) {
            return error(source, exception.getMessage());
        } catch (IOException | RuntimeException exception) {
            fail(session, "Live colony command failed; colony stopped", exception);
            return error(source, session.failure);
        }
    }

    private static String localControllerStatus(Session session) {
        String issue = session.localAgentIssue == null ? "" : ". Local model unavailable: " + session.localAgentIssue;
        return issue + (session.localAgent == null ? "" : ". Local model: " + session.localAgent.status());
    }

    String localControllerStatus(MinecraftServer server) {
        Session session = sessions.get(server);
        return session == null ? "No live session" : localControllerStatus(session);
    }

    private static boolean localControllerReady(Session session) {
        boolean attached = !LiveLocalAgentRuntime.isLocalControllerId(session.settlement.controllerId())
                || session.localAgent != null && !session.localAgent.closed()
                && session.localAgent.identity().equals(session.settlement.controllerId());
        if (!attached || !session.settlement.personalLearningEnabled()) return attached;
        var contract = attachedPersonalContract(session);
        if (contract == null || !"AGENT".equals(session.settlement.controller())) return false;
        for (String id : session.settlement.agentResidentIds()) {
            var state = session.settlement.personalLearningState(id).orElse(null);
            if (state == null || state.status() == PersonalLearning.Status.DEAD
                    || !PersonalLearning.compatible(state.contract()) || !contract.equals(state.contract())) return false;
        }
        return true;
    }

    /** Reads only this already attached immutable model; never loads/replaces a policy for a status request. */
    private static PersonalLearning.Contract attachedPersonalContract(Session session) {
        if (session.localAgent == null || session.localAgent.closed()
                || !"AGENT".equals(session.settlement.controller())
                || !session.localAgent.identity().equals(session.settlement.controllerId())) return null;
        try { return PersonalLearning.contractFor(session.localAgent.verifiedBasePolicy()); }
        catch (IllegalArgumentException | IllegalStateException unavailable) { return null; }
    }

    private static String personalLearningStatus(Session session) {
        var ids = session.settlement.agentResidentIds(); var contract = attachedPersonalContract(session);
        int enrolled = 0, compatible = 0, pending = 0, capped = 0; long updates = 0;
        for (String id : ids) {
            var state = session.settlement.personalLearningState(id).orElse(null);
            if (state == null) continue;
            enrolled++; updates += state.updates();
            if (state.pending() != null) pending++;
            if (state.status() == PersonalLearning.Status.CAPPED) capped++;
            if (contract != null && PersonalLearning.compatible(state.contract()) && contract.equals(state.contract())) compatible++;
        }
        return "Personal learning: " + (session.settlement.personalLearningEnabled() ? "ON" : "OFF")
                + "; living enrolled=" + enrolled + "/" + ids.size()
                + "; compatible=" + (contract == null ? "unverified (no attached verified model)" : compatible + "/" + enrolled)
                + "; saved updates (living)=" + updates + "; pending=" + pending + "; update limit reached=" + capped
                + "; improvement has not been evaluated";
    }

    String personalLearningStatus(MinecraftServer server) {
        Session session = sessions.get(server);
        return session == null || session.settlement == null ? "No live settlement" : personalLearningStatus(session);
    }

    private int learningStatus(ServerCommandSource source) {
        Session session = sessions.get(source.getServer());
        if (session == null || session.settlement == null) return error(source, "Create a physical colony first.");
        return message(source, personalLearningStatus(session));
    }

    /** Explicit experiment setting; no reset, base-model replacement or implicit resume. */
    int configurePersonalLearning(ServerCommandSource source, boolean enabled) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment != null && session.experiment.running())
                return error(source, "Personal learning unchanged: stop the active recording first.");
            if (!settlement.agentPaused()) return error(source, "Pause the colony before changing personal learning.");
            if (attachedPersonalContract(session) == null)
                return error(source, "Personal learning unchanged: attach the matching verified local model with /genesis live controller local first.");
            try {
                // The runtime revokes any old ticket even for an unchanged setting or a life without a receipt.
                // It also requires real task exit before changing the durable setting; no worker is replaced here.
                session.localAgent.configurePersonalLearning(enabled);
                return message(source, personalLearningStatus(session)
                        + ". Existing private weights retained. Colony remains paused; use /genesis live resume explicitly.");
            } catch (IllegalArgumentException | IllegalStateException rejected) {
                return error(source, "Personal learning unchanged: " + rejected.getMessage());
            }
        });
    }

    private int controllerStatus(ServerCommandSource source) {
        Session session = sessions.get(source.getServer());
        if (session == null || session.settlement == null) return error(source, "Create a physical colony first.");
        return message(source, "Controller: " + session.settlement.controller() + ":" + session.settlement.controllerId()
                + localControllerStatus(session) + ". " + personalLearningStatus(session)
                + (session.failure == null ? "" : ". Colony stopped: " + session.failure));
    }

    /** Matching saved identity may reattach, but LiveSettlement.open always keeps the world paused. */
    private static void restoreLocalController(Session session) {
        if (!"AGENT".equals(session.settlement.controller())
                || !LiveLocalAgentRuntime.isLocalControllerId(session.settlement.controllerId())) return;
        try {
            AgentPolicy model = LiveLocalAgentRuntime.bundledModelForIdentity(session.settlement.controllerId());
            session.localAgent = new LiveLocalAgentRuntime(session.settlement, model);
            session.localAgentIssue = null;
        } catch (IOException | IllegalArgumentException invalid) {
            session.localAgentIssue = invalid.getMessage();
            LOGGER.warn("Local controller not attached: {}", session.localAgentIssue);
        }
    }

    /** Opt-in is permitted only after validation, while paused, outside an active recording. */
    int configureLocalController(ServerCommandSource source) {
        return configureLocalController(source, null);
    }

    int configureLocalController(ServerCommandSource source, Integer explicitVersion) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (!settlement.agentPaused()) return error(source, "Pause the colony before attaching a local model.");
            if (session.experiment != null && session.experiment.running())
                return error(source, "Controller unchanged: stop the active recording first.");
            AgentPolicy model;
            try {
                model = explicitVersion != null ? LiveLocalAgentRuntime.bundledModelVersion(explicitVersion)
                        : LiveLocalAgentRuntime.isLocalControllerId(settlement.controllerId())
                        ? LiveLocalAgentRuntime.bundledModelForIdentity(settlement.controllerId())
                        : LiveLocalAgentRuntime.preferredBundledModel();
            }
            catch (IOException | IllegalArgumentException invalid) {
                return error(source, "Controller unchanged: " + invalid.getMessage());
            }
            String identity = LiveLocalAgentRuntime.identity(model);
            if (LiveLocalAgentRuntime.isLocalControllerId(settlement.controllerId())
                    && !identity.equals(settlement.controllerId())
                    && (explicitVersion == null || settlement.controllerId().startsWith("local-v" + explicitVersion + ":")))
                return error(source, "Saved model hash differs. This build cannot resume that policy; select another controller explicitly first.");
            if (session.localAgent != null && !session.localAgent.computationExited())
                return error(source, "Previous inference is stopping; confirmed task exit is required before attachment.");
            if (session.localAgent != null && !session.localAgent.closed() && session.localAgent.identity().equals(identity))
                return message(source, "Local model is attached; colony remains paused. " + session.localAgent.status());
            LiveLocalAgentRuntime prepared = new LiveLocalAgentRuntime(settlement, model);
            try {
                // Reattachment preserves an accepted, unfinished physical action from the saved world.
                if (!"AGENT".equals(settlement.controller()) || !identity.equals(settlement.controllerId()))
                    settlement.configureController("AGENT", identity);
            } catch (IOException | RuntimeException failure) {
                prepared.close();
                if (failure instanceof IllegalArgumentException || failure instanceof IllegalStateException)
                    return error(source, "Controller unchanged: " + failure.getMessage());
                throw failure;
            }
            if (session.localAgent != null) session.localAgent.close();
            session.localAgent = prepared; session.localAgentIssue = null;
            return message(source, "Validated local model attached: " + identity
                    + ". Colony remains paused; /genesis live resume starts it. No external service or GPU is used.");
        });
    }

    int decisionRecordingStatus(ServerCommandSource source) {
        return withSettlement(source, settlement -> {
            var runtime = sessions.get(source.getServer()).localAgent;
            return message(source, runtime == null ? "No attached local model or active decision recording."
                    : runtime.decisionRecordingStatus().toString());
        });
    }

    int startDecisionRecording(ServerCommandSource source, String name, String resident) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (!settlement.agentPaused() || session.experiment != null && session.experiment.running())
                return error(source, "Pause the colony and stop the current experiment before starting decision recording.");
            if (!localControllerReady(session) || session.localAgent == null)
                return error(source, "Attach a verified local model before recording its actual decisions.");
            Path parent = session.path.getParent().resolve("decisions");
            java.nio.file.Files.createDirectories(parent);
            session.localAgent.startDecisionRecording(parent, name, resident);
            return message(source, "Decision recording prepared for one resident; resume the colony to begin. "
                    + session.localAgent.decisionRecordingStatus());
        });
    }

    int stopDecisionRecording(ServerCommandSource source) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment != null && session.experiment.running())
                return error(source, "Stop the current experiment before closing its decision recording.");
            if (session.localAgent == null) return error(source, "No attached local runtime.");
            session.localAgent.stopDecisionRecording();
            return message(source, "Decision recording closed. " + session.localAgent.decisionRecordingStatus());
        });
    }

    int stopLocalController(ServerCommandSource source) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment != null && session.experiment.running())
                return error(source, "Stop the active recording before detaching its controller.");
            settlement.setPaused(true);
            if (session.localAgent != null) session.localAgent.close();
            session.localAgentIssue = "Runtime stop requested; select controller local while paused to restart";
            return message(source, "Local inference stop requested; colony paused and saved identity retained." + localControllerStatus(session));
        });
    }

    int resume(ServerCommandSource source) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (!localControllerReady(session))
                return error(source, "Local model is unavailable or saved personal state is incompatible. Colony remains paused."
                        + localControllerStatus(session) + ". " + personalLearningStatus(session));
            settlement.setPaused(false);
            return message(source, "Genesis live resumed. " + settlement.status());
        });
    }

    /** Same handler for commands and isolated GameTests; recording settings cannot change mid-trial. */
    int configureController(ServerCommandSource source, String mode, String identity) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment != null && session.experiment.running())
                return error(source, "Controller unchanged: stop the active recording first.");
            if (LiveLocalAgentRuntime.isLocalControllerId(identity))
                return error(source, "Local model identities are verified through /genesis live controller local.");
            if (session.localAgent != null && !session.localAgent.computationExited())
                return error(source, "Pause and wait for the previous inference task to exit before changing controller.");
            try {
                settlement.configureController(mode, identity);
                if (session.localAgent != null) session.localAgent.close();
                session.localAgentIssue = null;
                return message(source, "Controller: " + settlement.controller() + ":" + settlement.controllerId()
                        + (mode.equals("AGENT") ? ". No model is connected by this command; residents wait for submitted intentions."
                        : ". Existing rule-based policy selected."));
            } catch (IllegalArgumentException | IllegalStateException exception) {
                return error(source, "Controller unchanged: " + exception.getMessage());
            }
        });
    }

    /** Same handler for commands and isolated GameTests; recording settings cannot change mid-trial. */
    int configureNeeds(ServerCommandSource source, LiveNeeds.Profile profile) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment != null && session.experiment.running())
                return error(source, "Physical needs unchanged: stop the active recording first.");
            try {
                settlement.configureNeeds(profile);
                return message(source, "Physical needs: " + settlement.needsConfig().description()
                        + ". Native growth, work, food amounts and biological calendar are unchanged.");
            } catch (IllegalArgumentException | IllegalStateException exception) {
                return error(source, "Physical needs unchanged: " + exception.getMessage());
            }
        });
    }

    /** Calendar interventions share the same recording boundary as needs and learning changes. */
    int configureCalendar(ServerCommandSource source, int ticksPerMonth) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment != null && session.experiment.running())
                return error(source, "Calendar unchanged: stop the active recording first.");
            try {
                settlement.configureCalendar(ticksPerMonth);
                return message(source, "Biological calendar changed and recorded; movement, needs and the world clock are unchanged.");
            } catch (IllegalArgumentException | IllegalStateException rejected) {
                return error(source, "Calendar unchanged: " + rejected.getMessage());
            }
        });
    }

    private int configureAutonomy(ServerCommandSource source, boolean enabled) {
        return withSettlement(source, settlement -> {
            Session session = sessions.get(source.getServer());
            if (session.experiment != null && session.experiment.running())
                return error(source, "Autonomy unchanged: stop the active recording first.");
            try {
                settlement.configureAutonomousDevelopment(enabled);
                return message(source, "Autonomous quarry and furnace planning " + (enabled ? "enabled" : "disabled")
                        + "; real resources and existing work retained.");
            } catch (IllegalArgumentException | IllegalStateException exception) {
                return error(source, "Autonomy unchanged: " + exception.getMessage());
            }
        });
    }

    private int relocate(ServerCommandSource source, BlockPos target) {
        return withSettlement(source, settlement -> {
            try {
                settlement.relocate(target);
                return message(source, "Genesis relocation planned. " + settlement.status());
            } catch (IllegalArgumentException exception) {
                return error(source, "Cannot relocate: " + exception.getMessage());
            }
        });
    }

    private int engineering(ServerCommandSource source, boolean sawmill, BlockPos site) {
        return withSettlement(source, settlement -> {
            try {
                if (sawmill) settlement.configureSawmill(site); else settlement.configureQuarry(site);
                return message(source, settlement.engineeringStatus());
            } catch (IllegalArgumentException exception) {
                return error(source, "Engineering configuration rejected: " + exception.getMessage());
            }
        });
    }

    private int configureExchange(ServerCommandSource source, Action action) {
        return withSettlement(source, settlement -> {
            try { return action.run(settlement); }
            catch (IllegalArgumentException exception) { return error(source, "Exchange configuration rejected: " + exception.getMessage()); }
        });
    }

    private int smelter(ServerCommandSource source, BlockPos site) {
        return withSettlement(source, settlement -> {
            try {
                settlement.configureSmelter(site);
                return message(source, settlement.engineeringStatus());
            } catch (IllegalArgumentException exception) {
                return error(source, "Smelter configuration rejected: " + exception.getMessage());
            }
        });
    }

    private static String exchangeItem(String value) {
        Identifier item = Identifier.tryParse(value);
        if (item == null) throw new IllegalArgumentException("Invalid item identifier");
        return item.toString();
    }

    private boolean managedBarrel(ServerWorld world, BlockPos pos) {
        return LiveInventoryProtection.isProtected(world, pos);
    }

    private static void fail(Session session, String description, Exception exception) {
        if (session.localAgent != null) session.localAgent.close();
        session.failure = description + ": " + (exception.getMessage() == null
                ? exception.getClass().getSimpleName() : exception.getMessage());
        if (session.settlement != null) {
            if (session.experiment != null && session.experiment.running()) {
                try { session.experiment.finish("CONTROLLER_OR_RECORDING_FAILURE", session.settlement.snapshot()); }
                catch (IOException | RuntimeException recordingFailure) {
                    LOGGER.error("Physical recording could not finalize; partial files retained", recordingFailure);
                }
            }
            session.settlement.residents().forEach(LiveResident::freeze);
            session.settlement.freezeInventories();
        }
        LOGGER.error("{}; save: {}", description, session.path, exception);
    }

    private static int message(ServerCommandSource source, String text) {
        source.sendFeedback(() -> Text.literal(text), false);
        return 1;
    }

    private static int error(ServerCommandSource source, String text) {
        source.sendError(Text.literal(text));
        return 0;
    }

    @FunctionalInterface
    private interface Action { int run(LiveSettlement settlement) throws IOException, CommandSyntaxException; }

    private static final class Session {
        private final Path path;
        private LiveSettlement settlement;
        private String failure;
        private long serverTicks;
        private LiveExperimentRecorder experiment;
        private LiveLocalAgentRuntime localAgent;
        private String localAgentIssue;

        private Session(Path path) { this.path = path; }
    }
}
