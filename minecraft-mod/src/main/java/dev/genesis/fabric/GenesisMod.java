package dev.genesis.fabric;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.genesis.core.Simulation;
import dev.genesis.core.WorldState;
import dev.genesis.persistence.StateStore;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.world.GameMode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Server-thread adapter; the simulation is the only authority for Genesis state. */
public final class GenesisMod implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("genesis");
    private final Map<MinecraftServer, Session> sessions = new IdentityHashMap<>();

    @Override
    public void onInitialize() {
        dev.genesis.fabric.industry.IndustryContent.register();
        dev.genesis.fabric.industry.IndustryRuntime.register();
        dev.genesis.fabric.factory.FactoryContent.register();
        dev.genesis.fabric.ui.GenesisUiContent.register();
        dev.genesis.fabric.factory.FactoryRuntime.register();
        dev.genesis.fabric.factory.rail.RailRuntime.register();
        dev.genesis.fabric.factory.FactoryConstruction.register();
        dev.genesis.fabric.factory.FactorySurvey.register();
        dev.genesis.fabric.factory.equipment.EquipmentRuntime.register();
        dev.genesis.fabric.factory.vehicle.VehicleRuntime.register();
        dev.genesis.fabric.physics.PhysicsRuntime.register();
        dev.genesis.fabric.experiment.ExperimentWorld.register();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            Session session = new Session(server.getSavePath(WorldSavePath.ROOT).resolve("genesis/state.json"));
            sessions.put(server, session);
            if (Files.exists(session.path)) {
                try {
                    session.simulation = Simulation.restore(StateStore.load(session.path));
                    LOGGER.info("Genesis loaded at tick {} (paused; /genesis resume)", session.simulation.state().tick());
                } catch (IOException | RuntimeException exception) {
                    session.loadError = exception.getMessage();
                    LOGGER.error("Genesis save rejected; original file preserved: {}", session.path, exception);
                }
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            Session session = sessions.get(server);
            if (session == null || session.simulation == null) return;
            session.serverTicks++;
            if (!session.paused && session.serverTicks % 10 == 0) {
                try {
                    session.simulation.advance(session.speed);
                } catch (RuntimeException exception) {
                    session.paused = true;
                    LOGGER.error("Genesis paused after simulation failure", exception);
                }
            }
            if (session.view != null && session.serverTicks % 10 == 0) {
                try {
                    session.view.update(session.simulation.state());
                } catch (RuntimeException exception) {
                    session.view.close();
                    session.view = null;
                    LOGGER.error("Genesis view closed after a rendering bridge failure; simulation remains available", exception);
                }
            }
            if (session.serverTicks % 1200 == 0) saveSafely(session);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            Session session = sessions.remove(server);
            if (session != null) {
                saveSafely(session);
                if (session.view != null) session.view.close();
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            var root = literal("genesis").requires(source -> source.hasPermissionLevel(2))
                    .executes(context -> message(context.getSource(),
                            "Genesis: start [seed], status, pause, resume, step [ticks], speed <1..20>, "
                                    + "inspect <id>, history, save, view, hide, mode <observer|god|human>"))
                    .then(literal("start")
                            .executes(context -> start(context.getSource(), context.getSource().getWorld().getSeed()))
                            .then(argument("seed", LongArgumentType.longArg()).executes(context ->
                                    start(context.getSource(), LongArgumentType.getLong(context, "seed")))))
                    .then(literal("status").executes(context -> withSession(context, session ->
                            message(context.getSource(), summary(session)))))
                    .then(literal("pause").executes(context -> withSession(context, session -> {
                        session.paused = true;
                        return message(context.getSource(), "Genesis paused at tick " + session.simulation.state().tick());
                    })))
                    .then(literal("resume").executes(context -> withSession(context, session -> {
                        session.paused = false;
                        return message(context.getSource(), "Genesis running at " + session.speed + "x.");
                    })))
                    .then(literal("step")
                            .executes(context -> step(context.getSource(), 1))
                            .then(argument("ticks", IntegerArgumentType.integer(1, 1000)).executes(context ->
                                    step(context.getSource(), IntegerArgumentType.getInteger(context, "ticks")))))
                    .then(literal("speed").then(argument("multiplier", IntegerArgumentType.integer(1, 20))
                            .executes(context -> withSession(context, session -> {
                                session.speed = IntegerArgumentType.getInteger(context, "multiplier");
                                return message(context.getSource(), "Genesis speed: " + session.speed + "x (1x = 2 core ticks/second).");
                            }))))
                    .then(literal("inspect").then(argument("id", StringArgumentType.word())
                            .executes(context -> withSession(context, session -> {
                                String id = StringArgumentType.getString(context, "id");
                                var agent = session.simulation.state().agents().stream()
                                        .filter(candidate -> candidate.id().equals(id)).findFirst();
                                if (agent.isEmpty()) return error(context.getSource(), "Unknown resident ID: " + id);
                                var a = agent.get();
                                return message(context.getSource(), String.format(Locale.ROOT,
                                        "%s [%s] (%d, %d) | health %.1f | hunger %.1f | thirst %.1f | fatigue %.1f | %s -> %s | %s",
                                        a.name(), a.id(), a.position().x(), a.position().z(), a.health(), a.hunger(),
                                        a.thirst(), a.fatigue(), a.task(), a.targetId(), a.lastDecision()));
                            }))))
                    .then(literal("history").executes(context -> withSession(context, session -> {
                        var history = session.simulation.state().history();
                        for (var event : history.subList(Math.max(0, history.size() - 8), history.size())) {
                            message(context.getSource(), "#" + event.id() + " t=" + event.tick() + " "
                                    + event.type() + " " + event.agentId() + " " + event.details());
                        }
                        return 1;
                    })))
                    .then(literal("save").executes(context -> withSession(context, session -> {
                        try {
                            StateStore.save(session.path, session.simulation.state());
                            return message(context.getSource(), "Genesis saved at tick " + session.simulation.state().tick());
                        } catch (IOException exception) {
                            LOGGER.error("Genesis manual save failed", exception);
                            return error(context.getSource(), "Save failed: " + exception.getMessage());
                        }
                    })))
                    .then(literal("view").executes(context -> withSession(context, session -> {
                        if (session.view != null) session.view.close();
                        session.view = new ProjectionView(context.getSource().getWorld(),
                                context.getSource().getPosition(), session.simulation.state());
                        return message(context.getSource(), "Genesis view opened here. Villagers and markers show the core simulation; /genesis hide removes the view.");
                    })))
                    .then(literal("hide").executes(context -> withSession(context, session -> {
                        if (session.view != null) session.view.close();
                        session.view = null;
                        return message(context.getSource(), "Genesis view hidden; simulation state preserved.");
                    })));
            var modes = literal("mode");
            for (var mode : Map.of("observer", GameMode.SPECTATOR, "god", GameMode.CREATIVE, "human", GameMode.SURVIVAL).entrySet()) {
                modes.then(literal(mode.getKey()).executes(context -> {
                    context.getSource().getPlayerOrThrow().changeGameMode(mode.getValue());
                    return message(context.getSource(), "Genesis camera/player mode: " + mode.getKey());
                }));
            }
            dispatcher.register(root.then(modes));
        });
        LOGGER.info("Genesis initialized: standalone simulation core + Fabric bridge");
    }

    private int start(ServerCommandSource source, long seed) {
        Session session = sessions.get(source.getServer());
        if (session == null) return error(source, "Genesis server is not ready.");
        if (session.loadError != null) return error(source, "Existing save is invalid; preserved at " + session.path + ": " + session.loadError);
        if (session.simulation != null) return error(source, "A Genesis world already exists. Use /genesis resume or /genesis status.");
        Simulation created = Simulation.create(seed, 10);
        try {
            StateStore.save(session.path, created.state());
        } catch (IOException exception) {
            return error(source, "Cannot create Genesis save: " + exception.getMessage());
        }
        session.simulation = created;
        session.paused = false;
        return message(source, "Genesis started: seed=" + seed + ", 10 residents. /genesis view to observe; /genesis status for resources.");
    }

    private int step(ServerCommandSource source, int ticks) {
        return withSession(source, session -> {
            if (!session.paused) return error(source, "Pause the simulation first: /genesis pause");
            session.simulation.advance(ticks);
            if (session.view != null) session.view.update(session.simulation.state());
            return message(source, summary(session));
        });
    }

    private int withSession(com.mojang.brigadier.context.CommandContext<ServerCommandSource> context,
                            java.util.function.ToIntFunction<Session> action) {
        ServerCommandSource source = context.getSource();
        Session session = sessions.get(source.getServer());
        String command = context.getNodes().size() > 1 ? context.getNodes().get(1).getNode().getName() : "";
        if (session != null && session.simulation == null && session.loadError == null
                && dev.genesis.fabric.live.LiveBridge.hasSettlement(source.getServer())
                && java.util.Set.of("resume", "pause", "status", "save", "inspect", "history").contains(command)) {
            String physical = "genesis live " + context.getInput().substring(context.getNodes().get(1).getRange().getStart());
            try {
                return source.getServer().getCommandManager().getDispatcher().execute(physical, source);
            } catch (com.mojang.brigadier.exceptions.CommandSyntaxException exception) {
                return error(source, exception.getMessage());
            }
        }
        return withSession(source, action);
    }

    private int withSession(ServerCommandSource source, java.util.function.ToIntFunction<Session> action) {
        Session session = sessions.get(source.getServer());
        if (session == null) return error(source, "Genesis server is not ready.");
        if (session.loadError != null) return error(source, "Genesis could not load its save: " + session.loadError);
        if (session.simulation == null) return error(source,
                dev.genesis.fabric.live.LiveBridge.hasSettlement(source.getServer())
                        ? "A physical colony exists: use G or /genesis live. This command belongs to the separate abstract demo."
                        : "No colony yet. Press G while looking at a barrel, or /genesis live start <x y z>.");
        return action.applyAsInt(session);
    }

    private static String summary(Session session) {
        WorldState state = session.simulation.state();
        var stock = state.settlement().stock();
        long alive = state.agents().stream().filter(agent -> agent.health() > 0).count();
        return "Genesis t=" + state.tick() + " | " + (session.paused ? "paused" : "running") + " " + session.speed
                + "x | residents=" + alive + "/" + state.agents().size() + " | housing=" + state.settlement().housingCapacity()
                + " | wood=" + stock.wood() + " food=" + stock.food() + " water=" + stock.water()
                + " | buildings=" + state.settlement().buildings().size();
    }

    private static void saveSafely(Session session) {
        if (session.simulation == null || session.loadError != null) return;
        try {
            StateStore.save(session.path, session.simulation.state());
        } catch (IOException exception) {
            session.paused = true;
            LOGGER.error("Genesis save failed; simulation paused. Last completed save was preserved.", exception);
        }
    }

    private static int message(ServerCommandSource source, String text) {
        source.sendFeedback(() -> Text.literal(text), false);
        return 1;
    }

    private static int error(ServerCommandSource source, String text) {
        source.sendError(Text.literal(text));
        return 0;
    }

    private static final class Session {
        private final Path path;
        private Simulation simulation;
        private String loadError;
        private boolean paused = true;
        private int speed = 1;
        private long serverTicks;
        private ProjectionView view;
        private Session(Path path) { this.path = path; }
    }
}
