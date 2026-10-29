package dev.genesis.fabric.physics;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import dev.genesis.fabric.performance.PerformanceRuntime;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.IdentityHashMap;
import java.util.Map;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Opt-in physics lifecycle. Register once during mod initialization, after the original content registry. */
public final class PhysicsRuntime {
    private static final Map<ServerWorld, PhysicsSession> SESSIONS = new IdentityHashMap<>();
    private static final Map<ServerWorld, String> FAILURES = new IdentityHashMap<>();
    private static boolean registered;

    private PhysicsRuntime() { }

    public static void register() {
        if (registered) return;
        registered = true;
        WorldMutationProtection.register();
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            for (ServerWorld world : server.getWorlds()) {
                Path path = path(world);
                if (!Files.exists(path)) continue;
                try { SESSIONS.put(world, PhysicsSession.open(world, path)); }
                catch (IOException | RuntimeException exception) { fail(world, exception); }
            }
        });
        ServerTickEvents.END_WORLD_TICK.register(world -> {
            PhysicsSession session = SESSIONS.get(world);
            if (session == null || FAILURES.containsKey(world)) return;
            PerformanceRuntime runtime = PerformanceRuntime.forServer(world.getServer());
            runtime.beginTick(world.getServer().getTicks());
            var monitor = runtime.monitor("physics"); var started = monitor.start();
            try { session.tick(runtime, world.getServer().getTicks()); }
            catch (IOException | RuntimeException exception) { fail(world, exception); }
            finally { monitor.end(started); }
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            for (var entry : SESSIONS.entrySet()) {
                if (entry.getKey().getServer() != server) continue;
                try { entry.getValue().close(); }
                catch (IOException | RuntimeException exception) { fail(entry.getKey(), exception); }
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            SESSIONS.keySet().removeIf(world -> world.getServer() == server);
            FAILURES.keySet().removeIf(world -> world.getServer() == server);
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
                literal("genesis").requires(source -> source.hasPermissionLevel(2)).then(literal("physics")
                        .executes(context -> status(context.getSource()))
                        .then(literal("status").executes(context -> status(context.getSource())))
                        .then(literal("off").executes(context -> off(context.getSource())))
                        .then(literal("watch").then(argument("position", BlockPosArgumentType.blockPos())
                                .then(argument("radius", IntegerArgumentType.integer(1, PhysicsSession.MAX_RADIUS))
                                        .executes(context -> watch(context.getSource(), BlockPosArgumentType.getBlockPos(context, "position"),
                                                IntegerArgumentType.getInteger(context, "radius")))))))));
    }

    private static int watch(ServerCommandSource source, BlockPos position, int radius) {
        ServerWorld world = source.getWorld();
        if (FAILURES.containsKey(world) && !SESSIONS.containsKey(world)) return error(source, FAILURES.get(world));
        try {
            PhysicsSession session = SESSIONS.get(world);
            if (session == null) { session = PhysicsSession.open(world, path(world)); SESSIONS.put(world, session); }
            session.watch(position, radius); FAILURES.remove(world);
            return message(source, session.status());
        } catch (IOException | RuntimeException exception) { return error(source, exception.getMessage()); }
    }

    private static int off(ServerCommandSource source) {
        PhysicsSession session = SESSIONS.get(source.getWorld());
        if (session == null) return status(source);
        try { session.off(); FAILURES.remove(source.getWorld()); return message(source, session.status()); }
        catch (IOException | RuntimeException exception) { return error(source, exception.getMessage()); }
    }

    private static int status(ServerCommandSource source) {
        String failure = FAILURES.get(source.getWorld());
        PhysicsSession session = SESSIONS.get(source.getWorld());
        if (failure != null) return error(source, "Physics stopped; journal preserved: " + failure);
        return message(source, session == null ? "Physics off; select an explicit zone with /genesis physics watch <x y z> <1..8>" : session.status());
    }

    private static Path path(ServerWorld world) {
        String dimension = Base64.getUrlEncoder().withoutPadding().encodeToString(
                world.getRegistryKey().getValue().toString().getBytes(StandardCharsets.UTF_8));
        return world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/physics").resolve(dimension + ".json");
    }
    private static int message(ServerCommandSource source, String text) { source.sendFeedback(() -> Text.literal(text), false); return 1; }
    private static int error(ServerCommandSource source, String text) { source.sendError(Text.literal(text == null ? "Physics operation failed" : text)); return 0; }
    private static void fail(ServerWorld world, Exception exception) {
        String message = exception.getMessage() == null ? exception.getClass().getSimpleName() : exception.getMessage();
        FAILURES.put(world, message);
        LoggerFactory.getLogger("genesis-physics").error("Physics stopped in {}; original journal preserved", world.getRegistryKey().getValue(), exception);
    }
}
