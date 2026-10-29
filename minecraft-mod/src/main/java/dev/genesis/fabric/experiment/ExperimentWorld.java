package dev.genesis.fabric.experiment;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;
import net.minecraft.world.World;

/** Opt-in separate dimension. Merely registering it never scans, loads, edits or force-loads terrain. */
public final class ExperimentWorld {
    public static final RegistryKey<World> KEY = RegistryKey.of(RegistryKeys.WORLD, Identifier.of("genesis", "continent"));
    public static final double BOUNDARY_DIAMETER = 2560;
    private static boolean registered;

    private ExperimentWorld() { }

    public static void register() {
        if (registered) return;
        Registry.register(Registries.DENSITY_FUNCTION_TYPE, Identifier.of("genesis", "continent_height"), ContinentHeight.CODEC);
        Registry.register(Registries.BIOME_SOURCE, Identifier.of("genesis", "continent_biomes"), ContinentBiomes.CODEC);
        ServerWorldEvents.LOAD.register((server, world) -> configureBoundary(world));
        // Vanilla applies the saved overworld border later in createWorlds and mirrors it to dimensions.
        // Reapply our isolated boundary once all startup border restoration has finished.
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            ServerWorld continent = server.getWorld(KEY);
            if (continent != null) configureBoundary(continent);
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> dispatcher.register(
                CommandManager.literal("genesiscontinent").requires(source -> source.hasPermissionLevel(2))
                        .executes(context -> info(context.getSource()))
                        .then(CommandManager.literal("info").executes(context -> info(context.getSource())))
                        .then(CommandManager.literal("enter").executes(context -> enter(context.getSource())))
                        .then(CommandManager.literal("leave").executes(context -> leave(context.getSource())))));
        registered = true;
    }

    /** The surrounding ocean is terrain, not an illusion made by this separate finite play-area boundary. */
    public static boolean configureBoundary(ServerWorld world) {
        if (!world.getRegistryKey().equals(KEY)) return false;
        world.getWorldBorder().setCenter(0, 0);
        world.getWorldBorder().setSize(BOUNDARY_DIAMETER);
        return true;
    }

    private static int info(ServerCommandSource source) {
        ServerWorld world = source.getServer().getWorld(KEY);
        if (world == null) { source.sendError(Text.literal("Genesis continent dimension is unavailable; its data pack must be enabled.")); return 0; }
        source.sendFeedback(() -> Text.literal(description(world)), false);
        return 1;
    }

    public static String description(ServerWorld world) {
        return "Genesis " + ContinentTerrain.PROFILE + " | dimension=" + KEY.getValue()
                + " | worldSeed=" + world.getSeed() + " | shapeSeed=" + ContinentTerrain.PROFILE_SEED
                + " | nominal radius=" + ContinentTerrain.DEFAULT_RADIUS
                + " | coast <= 998 blocks, sea level=63, terrain floor=32. Lazy generation; no pregeneration."
                + " Play area: 2560x2560 blocks including surrounding ocean; operator commands can bypass the boundary."
                + " Ores are finite per generated block; plants and creatures retain vanilla renewal.";
    }

    private static int enter(ServerCommandSource source) throws CommandSyntaxException {
        var player = source.getPlayerOrThrow();
        ServerWorld destination = source.getServer().getWorld(KEY);
        if (destination == null) return info(source);
        if (player.getWorld() == destination) return info(source);
        // One requested landing column; vanilla only generates the normal dependency chunks for this location.
        // The player subsequently loads its normal view distance. There are no permanent chunk tickets.
        // getTopPosition alone returns bottom Y for an absent chunk; request this one chunk explicitly first.
        destination.getChunk(0, 0);
        BlockPos landing = destination.getTopPosition(Heightmap.Type.MOTION_BLOCKING, BlockPos.ORIGIN);
        if (landing.getY() <= ContinentTerrain.SEA_LEVEL || !safeLanding(destination, landing)) {
            source.sendError(Text.literal("No dry clear landing at the continent origin. Entry cancelled; no blocks changed."));
            return 0;
        }
        player.teleport(destination, landing.getX() + 0.5, landing.getY(), landing.getZ() + 0.5, player.getYaw(), player.getPitch());
        source.sendFeedback(() -> Text.literal(description(destination)), false);
        return 1;
    }

    private static int leave(ServerCommandSource source) throws CommandSyntaxException {
        var player = source.getPlayerOrThrow();
        if (!player.getWorld().getRegistryKey().equals(KEY)) {
            source.sendError(Text.literal("This command leaves only the Genesis continent.")); return 0;
        }
        ServerWorld destination = source.getServer().getOverworld();
        BlockPos spawn = destination.getSpawnPos();
        destination.getChunk(Math.floorDiv(spawn.getX(), 16), Math.floorDiv(spawn.getZ(), 16));
        BlockPos landing = destination.getTopPosition(Heightmap.Type.MOTION_BLOCKING, spawn);
        if (!safeLanding(destination, landing)) {
            source.sendError(Text.literal("The overworld spawn has no dry clear landing. Return cancelled; no blocks changed.")); return 0;
        }
        player.teleport(destination, landing.getX() + 0.5, landing.getY(), landing.getZ() + 0.5, player.getYaw(), player.getPitch());
        return 1;
    }

    private static boolean safeLanding(ServerWorld world, BlockPos landing) {
        return world.isInBuildLimit(landing.up()) && world.getWorldBorder().contains(landing)
                && world.getFluidState(landing.down()).isEmpty() && world.getFluidState(landing).isEmpty()
                && world.getFluidState(landing.up()).isEmpty()
                && !world.getBlockState(landing.down()).getCollisionShape(world, landing.down()).isEmpty()
                && world.getBlockState(landing).getCollisionShape(world, landing).isEmpty()
                && world.getBlockState(landing.up()).getCollisionShape(world, landing.up()).isEmpty();
    }
}
