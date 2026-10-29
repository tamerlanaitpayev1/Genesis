package dev.genesis.fabric.factory.rail;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import dev.genesis.core.factory.rail.RailWait;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.entity.vehicle.AbstractMinecartEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.TypeFilter;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

import java.util.*;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Survival configuration checks distance to the controlled station; admin commands use the same paid mechanics. */
public final class RailCommands {
    private RailCommands() { }
    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> {
            dispatcher.register(literal("factory").requires(source -> source.getEntity() instanceof net.minecraft.server.network.ServerPlayerEntity).then(tree(false)));
            dispatcher.register(literal("genesis").requires(source -> source.hasPermissionLevel(2)).then(tree(true)));
        });
    }
    private static LiteralArgumentBuilder<ServerCommandSource> tree(boolean admin) {
        var rail = literal("rail");
        rail.then(literal("release").then(argument("cart", StringArgumentType.word()).executes(context -> {
            var source = context.getSource();
            try {
                UUID id = UUID.fromString(StringArgumentType.getString(context, "cart")); var cart = source.getWorld().getEntity(id);
                if (!(cart instanceof AbstractMinecartEntity) || !admin && (source.getPlayer() == null || source.getPlayer().isSpectator()
                        || source.getPlayer().squaredDistanceTo(cart) > 64)) throw new IllegalArgumentException("Stand within eight blocks of the orphan minecart");
                RailRuntime.releaseOrphan(source.getWorld(), id); source.sendFeedback(() -> Text.literal("Orphan cart released; native cargo was not changed"), false); return 1;
            } catch (Exception error) { source.sendError(Text.literal("Rail: " + error.getMessage())); return 0; }
        })));
        rail.then(literal("inspect").then(argument("station", BlockPosArgumentType.blockPos()).executes(c -> run(c, admin, (source, pos) -> RailRuntime.inspect(source.getWorld(), pos)))));
        rail.then(literal("nearby").then(argument("station", BlockPosArgumentType.blockPos()).executes(c -> run(c, admin, (source, pos) -> {
            var carts = new ArrayList<AbstractMinecartEntity>();
            source.getWorld().collectEntitiesByType(TypeFilter.instanceOf(AbstractMinecartEntity.class), new Box(pos).expand(8),
                    cart -> cart.squaredDistanceTo(Vec3d.ofCenter(pos)) <= 64, carts, 16);
            return carts.stream().map(cart -> cart.getType().getName().getString() + " " + cart.getUuidAsString()).reduce((a, b) -> a + "\n" + b).orElse("No minecarts within eight blocks");
        }))));
        rail.then(literal("bind").then(argument("station", BlockPosArgumentType.blockPos()).then(argument("engine", StringArgumentType.word())
                .executes(c -> bind(c, admin, ""))
                .then(argument("cars", StringArgumentType.string()).executes(c -> bind(c, admin, StringArgumentType.getString(c, "cars")))))));
        rail.then(literal("unbind").then(argument("station", BlockPosArgumentType.blockPos()).executes(c -> run(c, admin, (source, pos) -> {
            RailRuntime.unbind(source.getWorld(), pos); return "Train unbound; spent fuel is not refunded";
        }))));
        rail.then(literal("pause").then(argument("station", BlockPosArgumentType.blockPos()).executes(c -> run(c, admin, (source, pos) -> {
            RailRuntime.paused(source.getWorld(), pos, true); return "Train paused";
        }))));
        rail.then(literal("start").then(argument("station", BlockPosArgumentType.blockPos()).executes(c -> run(c, admin, (source, pos) -> {
            RailRuntime.paused(source.getWorld(), pos, false); return "Train started";
        }))));
        rail.then(literal("cancel").then(argument("station", BlockPosArgumentType.blockPos()).executes(c -> run(c, admin, (source, pos) -> {
            RailRuntime.cancel(source.getWorld(), pos); return "Train paused; paid route cancelled without fuel refund";
        }))));
        rail.then(literal("clear").then(argument("station", BlockPosArgumentType.blockPos()).executes(c -> run(c, admin, (source, pos) -> {
            RailRuntime.clearSchedule(source.getWorld(), pos); return "Schedule cleared";
        }))));
        rail.then(literal("limit").then(argument("station", BlockPosArgumentType.blockPos()).then(argument("trains", IntegerArgumentType.integer(1, 4))
                .executes(c -> run(c, admin, (source, pos) -> { RailRuntime.stationLimit(source.getWorld(), pos, IntegerArgumentType.getInteger(c, "trains")); return "Station limit updated"; })))));
        var add = literal("add").then(argument("station", BlockPosArgumentType.blockPos()).then(argument("destination", BlockPosArgumentType.blockPos())
                .then(literal("time").then(argument("ticks", IntegerArgumentType.integer(1, 1_000_000)).executes(c -> stop(c, admin, RailWait.Kind.TIME, IntegerArgumentType.getInteger(c, "ticks"), ""))))
                .then(literal("inactivity").then(argument("ticks", IntegerArgumentType.integer(1, 1_000_000)).executes(c -> stop(c, admin, RailWait.Kind.INACTIVITY, IntegerArgumentType.getInteger(c, "ticks"), ""))))
                .then(literal("empty").executes(c -> stop(c, admin, RailWait.Kind.EMPTY, 0, "")))
                .then(literal("full").executes(c -> stop(c, admin, RailWait.Kind.FULL, 0, "")))
                .then(literal("items").then(argument("item", StringArgumentType.string()).then(argument("count", IntegerArgumentType.integer(1, 1_000_000))
                        .executes(c -> stop(c, admin, RailWait.Kind.ITEM_COUNT, IntegerArgumentType.getInteger(c, "count"), StringArgumentType.getString(c, "item"))))))));
        rail.then(add); return rail;
    }
    private static int bind(CommandContext<ServerCommandSource> context, boolean admin, String cars) {
        return run(context, admin, (source, pos) -> {
            var ids = cars.isEmpty() ? List.<UUID>of() : Arrays.stream(cars.split(",", -1)).map(UUID::fromString).toList();
            RailRuntime.bind(source.getWorld(), pos, UUID.fromString(StringArgumentType.getString(context, "engine")), ids);
            return "Train bound and paused; put coal/charcoal in station slots 19-27, add stops, then start";
        });
    }
    private static int stop(CommandContext<ServerCommandSource> context, boolean admin, RailWait.Kind kind, int count, String item) {
        return run(context, admin, (source, pos) -> {
            if (kind == RailWait.Kind.ITEM_COUNT && !Registries.ITEM.containsId(Identifier.of(item))) throw new IllegalArgumentException("Unknown item identifier");
            RailRuntime.addStop(source.getWorld(), pos, BlockPosArgumentType.getLoadedBlockPos(context, "destination"), new RailWait(kind, count, item));
            return "Schedule stop added";
        });
    }
    @FunctionalInterface private interface Action { String execute(ServerCommandSource source, BlockPos pos) throws Exception; }
    private static int run(CommandContext<ServerCommandSource> context, boolean admin, Action action) {
        var source = context.getSource();
        try {
            BlockPos pos = BlockPosArgumentType.getLoadedBlockPos(context, "station"); RailRuntime.station(source.getWorld(), pos);
            if (!admin && (source.getPlayer() == null || source.getPlayer().isSpectator()
                    || source.getPlayer().squaredDistanceTo(Vec3d.ofCenter(pos)) > 64)) throw new IllegalArgumentException("Stand within eight blocks of the controlled station");
            String result = action.execute(source, pos); source.sendFeedback(() -> Text.literal(result), false); return 1;
        } catch (Exception error) { source.sendError(Text.literal("Rail: " + error.getMessage())); return 0; }
    }
}
