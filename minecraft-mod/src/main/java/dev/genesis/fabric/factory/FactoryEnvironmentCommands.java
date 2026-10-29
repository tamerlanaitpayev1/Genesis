package dev.genesis.fabric.factory;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import java.io.IOException;
import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Read-only survival diagnostics; observing nearby machinery never needs operator permission. */
public final class FactoryEnvironmentCommands {
    private FactoryEnvironmentCommands() { }
    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(literal("factory").then(literal("environment").then(literal("inspect")
                .then(argument("position", BlockPosArgumentType.blockPos()).executes(context -> {
                    try {
                        var player = context.getSource().getPlayerOrThrow();
                        BlockPos pos = BlockPosArgumentType.getBlockPos(context, "position");
                        String text = inspect(context.getSource().getWorld(), player, pos);
                        context.getSource().sendFeedback(() -> Text.literal(text), false); return 1;
                    } catch (Exception failure) { context.getSource().sendError(Text.literal("Factory environment: " + failure.getMessage())); return 0; }
                })))));
        var production = literal("production").then(argument("position", BlockPosArgumentType.blockPos())
                .then(argument("signal", StringArgumentType.string()).executes(context -> {
                    try {
                        var source = context.getSource(); var pos = BlockPosArgumentType.getBlockPos(context, "position");
                        access(source.getWorld(), source.getPlayerOrThrow(), pos);
                        String text = FactoryStatistics.describe(FactoryRuntime.session(source.getWorld()).snapshot(), StringArgumentType.getString(context, "signal"));
                        source.sendFeedback(() -> Text.literal(text), false); return 1;
                    } catch (Exception failure) { context.getSource().sendError(Text.literal("Factory production: " + failure.getMessage())); return 0; }
                })));
        dispatcher.register(literal("factory").then(production));
        dispatcher.register(literal("factory").then(literal("inspect")
                .then(argument("position", BlockPosArgumentType.blockPos()).executes(context -> {
                    try {
                        var source = context.getSource(); var pos = BlockPosArgumentType.getBlockPos(context, "position");
                        access(source.getWorld(), source.getPlayerOrThrow(), pos);
                        var runtime = PerformanceRuntime.forServer(source.getServer()); runtime.beginTick(source.getServer().getTicks());
                        String text = FactoryInspector.inspect(FactoryRuntime.session(source.getWorld()), pos, runtime).toString();
                        source.sendFeedback(() -> Text.literal(text), false); return 1;
                    } catch (Exception failure) { context.getSource().sendError(Text.literal("Factory inspection: " + failure.getMessage())); return 0; }
                }))));
    }
    private static FactoryNodeEntity access(ServerWorld world, PlayerEntity player, BlockPos pos) {
        if (player.isSpectator() || player.squaredDistanceTo(Vec3d.ofCenter(pos)) > 64 || !world.isChunkLoaded(pos)
                || WorldMutationProtection.isProtected(world, pos) || LiveInventoryProtection.isProtected(world, pos)
                || !(world.getBlockEntity(pos) instanceof FactoryNodeEntity entity)) throw new IllegalArgumentException("Stand within 8 blocks of an available factory machine");
        return entity;
    }
    public static String inspect(ServerWorld world, PlayerEntity player, BlockPos pos) throws IOException {
        var entity = access(world, player, pos);
        var node = entity.snapshot(); var global = FactoryRuntime.session(world).snapshot(); var environment = FactoryEnvironment.state(global);
        return "Pollution local=" + environment.at(FactoryEnvironment.tile(pos)) + "; airborne=" + environment.airborne()
                + "; emitted=" + environment.emitted() + "; absorbed=" + environment.absorbed() + "; escaped=" + environment.escaped()
                + "; damage=" + FactoryDefense.damage(node) + "/100; production=" + FactoryStatistics.summary(global)
                + "; statistics=" + (node.data.has("statistics") ? node.data.get("statistics") : "not observed yet");
    }
    /** Optional sneak-empty-hand inspector for the observation/defense blocks, before generic recipe cycling. */
    public static ActionResult use(PlayerEntity player, World world, Hand hand, BlockHitResult hit) {
        if (hand != Hand.MAIN_HAND || !player.isSneaking() || !player.getMainHandStack().isEmpty() || !player.getOffHandStack().isEmpty()) return ActionResult.PASS;
        String kind = FactoryContent.kind(world.getBlockState(hit.getBlockPos()));
        if (!java.util.Set.of("radar", "statistics_monitor", "air_filter", "gun_turret", "laser_turret", "flamethrower_turret").contains(kind)) return ActionResult.PASS;
        if (!(world instanceof ServerWorld server)) return ActionResult.SUCCESS;
        try { player.sendMessage(Text.literal(inspect(server, player, hit.getBlockPos())), false); return ActionResult.SUCCESS; }
        catch (Exception failure) { player.sendMessage(Text.literal("Factory environment: " + failure.getMessage()), false); return ActionResult.FAIL; }
    }
}
