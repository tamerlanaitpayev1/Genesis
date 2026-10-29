package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.genesis.fabric.industry.WrenchItem;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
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
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;
import static dev.genesis.core.factory.circuit.CircuitLogic.*;
import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Survival configuration is limited to a nearby loaded, unprotected machine, like opening its inventory. */
public final class FactorySignalCommands {
    private FactorySignalCommands() { }
    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        dispatcher.register(literal("factory").then(branch(false)));
        dispatcher.register(literal("genesis").requires(source -> source.hasPermissionLevel(2)).then(branch(true)));
    }
    private static LiteralArgumentBuilder<ServerCommandSource> branch(boolean operator) {
        return literal("circuit")
                .then(literal("inspect").then(argument("position", BlockPosArgumentType.blockPos()).executes(context -> {
                    try {
                        BlockPos pos = BlockPosArgumentType.getBlockPos(context, "position");
                        var node = access(context.getSource(), pos, operator);
                        var config = FactorySignalConfig.get(node.snapshot(), FactoryContent.kind(node.getCachedState()));
                        context.getSource().sendFeedback(() -> Text.literal(config.encode() + " | previous-batch output; 128 wires, 32 endpoints/signals; int32 wrap"), false);
                        return 1;
                    } catch (Exception error) { return failure(context.getSource(), error); }
                })))
                .then(literal("configure").then(argument("position", BlockPosArgumentType.blockPos())
                        .then(argument("configuration", StringArgumentType.greedyString()).executes(context -> {
                            try {
                                BlockPos pos = BlockPosArgumentType.getBlockPos(context, "position"); access(context.getSource(), pos, operator);
                                String json = StringArgumentType.getString(context, "configuration");
                                if (json.length() > 32_768) throw new IllegalArgumentException("Circuit configuration exceeds 32768 characters");
                                var parsed = JsonParser.parseString(json);
                                if (!parsed.isJsonObject()) throw new IllegalArgumentException("Circuit configuration must be an object");
                                configure(context.getSource().getWorld(), pos, FactorySignalConfig.configuration(parsed.getAsJsonObject()));
                                context.getSource().sendFeedback(() -> Text.literal("Circuit configuration saved; new previous frame starts from zero."), false);
                                return 1;
                            } catch (Exception error) { return failure(context.getSource(), error); }
                        }))))
                .then(literal("clear").then(argument("position", BlockPosArgumentType.blockPos()).executes(context -> {
                    try {
                        BlockPos pos = BlockPosArgumentType.getBlockPos(context, "position"); access(context.getSource(), pos, operator);
                        FactoryRuntime.session(context.getSource().getWorld()).configure(pos, node -> node.data.remove(FactorySignalConfig.NAMESPACE));
                        FactoryRuntime.topologyChanged(context.getSource().getWorld());
                        context.getSource().sendFeedback(() -> Text.literal("Circuit configuration cleared."), false); return 1;
                    } catch (Exception error) { return failure(context.getSource(), error); }
                })));
    }
    private static FactoryNodeEntity access(ServerCommandSource source, BlockPos pos, boolean operator) throws Exception {
        if (!operator) {
            var player = source.getPlayerOrThrow();
            if (player.isSpectator() || player.squaredDistanceTo(Vec3d.ofCenter(pos)) > 64)
                throw new IllegalArgumentException("Stand within 8 blocks of the circuit machine");
        }
        return accessible(source.getWorld(), pos);
    }
    private static FactoryNodeEntity accessible(ServerWorld world, BlockPos pos) {
        if (!world.isInBuildLimit(pos) || !world.isChunkLoaded(pos) || WorldMutationProtection.isProtected(world, pos)
                || LiveInventoryProtection.isProtected(world, pos)) throw new IllegalArgumentException("Circuit position is unloaded or protected");
        if (!(world.getBlockEntity(pos) instanceof FactoryNodeEntity node)) throw new IllegalArgumentException("Expected a Genesis machine");
        return node;
    }
    public static void configure(ServerWorld world, BlockPos pos, FactorySignalConfig config) throws IOException {
        FactoryNodeEntity node = accessible(world, pos);
        if (!FactorySignalConfig.matchesKind(FactoryContent.kind(node.getCachedState()), config.type()))
            throw new IllegalArgumentException("Circuit type does not match this machine");
        FactoryRuntime.session(world).configure(pos, state -> FactorySignalConfig.put(state, config));
        FactoryRuntime.topologyChanged(world);
    }
    private static int failure(ServerCommandSource source, Exception error) {
        source.sendError(Text.literal("Circuit: " + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage()))); return 0;
    }

    /** Call before generic factory sneak gestures. Ordinary block placement and nonsneaking inventory access pass through. */
    public static ActionResult use(PlayerEntity player, World world, Hand hand, BlockHitResult hit) {
        if (!player.isSneaking() || hand != Hand.MAIN_HAND) return ActionResult.PASS;
        BlockPos pos = hit.getBlockPos(); String kind = FactoryContent.kind(world.getBlockState(pos));
        if (kind.isEmpty()) return ActionResult.PASS;
        ItemStack held = player.getMainHandStack();
        // Comparator and redstone are also BlockItems, but are explicit circuit configuration tools.
        if (held.getItem() instanceof BlockItem && !held.isOf(Items.COMPARATOR) && !held.isOf(Items.REDSTONE)) return ActionResult.PASS;
        boolean gateTool = held.isOf(Items.COMPARATOR);
        boolean configuredGate = world.getBlockEntity(pos) instanceof FactoryNodeEntity entity
                && entity.snapshot().data.has(FactorySignalConfig.NAMESPACE) && !FactorySignals.isSignalBlock(kind);
        if (!FactorySignals.isSignalBlock(kind) && !configuredGate && !gateTool) return ActionResult.PASS;
        if (!(world instanceof ServerWorld server)) return ActionResult.SUCCESS;
        if (player.isSpectator() || player.squaredDistanceTo(Vec3d.ofCenter(pos)) > 64) return ActionResult.FAIL;
        try {
            var entity = accessible(server, pos); var config = FactorySignalConfig.get(entity.snapshot(), kind);
            ItemStack sample = (held.isEmpty() || gateTool) && !player.getOffHandStack().isEmpty() ? player.getOffHandStack() : held;
            if (gateTool && !FactorySignals.isSignalBlock(kind)) {
                if (player.getOffHandStack().isEmpty()) throw new IllegalArgumentException("Hold the item to monitor in your off hand");
                var condition = new Condition(Operand.channel(itemSignal(sample)), Comparison.LESS, Operand.value(sample.getCount()));
                config = new FactorySignalConfig("gate", config.channel(), FactorySignalConfig.condition(condition), Signals.empty(), true);
            } else if (held.getItem() instanceof WrenchItem) {
                config = config.withChannel(config.channel().equals("red") ? "green" : "red");
            } else if (sample.isEmpty()) {
                config = cycle(config);
            } else {
                config = sample(config, sample);
            }
            configure(server, pos, config);
            player.sendMessage(Text.literal("Circuit: " + config.configuration() + " | /factory circuit inspect/configure/clear (within 8 blocks)"), false);
            return ActionResult.SUCCESS;
        } catch (IOException | RuntimeException error) {
            player.sendMessage(Text.literal("Circuit: " + error.getMessage()), false); return ActionResult.FAIL;
        }
    }
    private static String itemSignal(ItemStack item) { return "item:" + Registries.ITEM.getId(item.getItem()); }
    private static FactorySignalConfig cycle(FactorySignalConfig config) {
        JsonObject program = config.program();
        switch (config.type()) {
            case "wire" -> { return config.withChannel(config.channel().equals("red") ? "green" : "red"); }
            case "constant" -> program.add("signals", new JsonObject());
            case "reader" -> {
                var modes = List.of("items", "fluids", "energy", "all");
                program.addProperty("mode", modes.get((modes.indexOf(config.readerMode()) + 1) % modes.size()));
            }
            case "arithmetic" -> {
                var operators = Operator.values(); int current = Operator.valueOf(program.get("operator").getAsString().toUpperCase(Locale.ROOT)).ordinal();
                program.addProperty("operator", operators[(current + 1) % operators.length].name().toLowerCase(Locale.ROOT));
            }
            case "decider", "gate" -> {
                var comparisons = Comparison.values(); int current = Comparison.valueOf(program.get("comparison").getAsString().toUpperCase(Locale.ROOT)).ordinal();
                program.addProperty("comparison", comparisons[(current + 1) % comparisons.length].name().toLowerCase(Locale.ROOT));
            }
            default -> throw new IllegalArgumentException("Unknown circuit type");
        }
        return new FactorySignalConfig(config.type(), config.channel(), program, Signals.empty(), !config.type().equals("reader"));
    }
    private static FactorySignalConfig sample(FactorySignalConfig config, ItemStack item) {
        JsonObject program = config.program(); String signal = itemSignal(item);
        switch (config.type()) {
            case "constant" -> {
                var values = new TreeMap<>(FactorySignalConfig.signals(program.getAsJsonObject("signals")).values());
                values.put(signal, item.getCount()); program.add("signals", FactorySignalConfig.signals(new Signals(values)));
            }
            case "arithmetic", "decider", "gate" -> {
                program.add("left", FactorySignalConfig.operand(Operand.channel(signal)));
                program.add("right", FactorySignalConfig.operand(Operand.value(item.getCount())));
                if (!config.type().equals("gate")) program.addProperty("output", signal);
            }
            case "reader" -> program.addProperty("mode", item.isOf(Items.REDSTONE) ? "energy"
                    : item.isOf(Items.WATER_BUCKET) || item.isOf(Items.LAVA_BUCKET) ? "fluids" : "items");
            case "wire" -> { return config.withChannel(config.channel().equals("red") ? "green" : "red"); }
            default -> throw new IllegalArgumentException("Unknown circuit type");
        }
        return new FactorySignalConfig(config.type(), config.channel(), program, Signals.empty(), !config.type().equals("reader"));
    }
}
