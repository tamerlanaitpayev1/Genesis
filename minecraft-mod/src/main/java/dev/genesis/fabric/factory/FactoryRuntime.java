package dev.genesis.fabric.factory;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Event-indexed, server-thread scheduling. No ticking block entities, chunk tickets or item entities. */
public final class FactoryRuntime {
    private static final Map<ServerWorld, State> WORLDS = new IdentityHashMap<>();
    private FactoryRuntime() { }
    public static void placed(ServerWorld world, BlockPos pos) {
        State state = WORLDS.computeIfAbsent(world, State::new);
        state.topologyEpoch++;
        if (state.discovered.size() < FactorySession.MAX_NODES) state.discovered.add(pos.toImmutable());
        else state.rejected++;
    }
    public static long topologyEpoch(ServerWorld world) { State state = WORLDS.get(world); return state == null ? 0 : state.topologyEpoch; }
    /** No discovery, session creation, disk access or chunk loading: absent and failed factory state is unknown. */
    public static OptionalInt pollutionAt(ServerWorld world, BlockPos pos) {
        Objects.requireNonNull(world); Objects.requireNonNull(pos);
        State state = WORLDS.get(world);
        return state == null || state.error != null || state.session == null
                ? OptionalInt.empty() : state.session.pollutionAt(pos);
    }
    public static void topologyChanged(ServerWorld world) { State state = WORLDS.get(world); if (state != null) state.topologyEpoch++; }
    public static void register() {
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk) -> {
            topologyChanged(world);
            // The existing BE index is bounded by the loaded chunk; no 4096-cell section scan.
            for (BlockPos pos : chunk.getBlockEntityPositions())
                if (chunk.getBlockState(pos).getBlock() instanceof FactoryNodeBlock) placed(world, pos);
        });
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> {
            State state = WORLDS.get(world); if (state == null) return;
            state.topologyEpoch++;
            var unloaded = chunk.getPos();
            state.discovered.removeIf(pos -> new net.minecraft.util.math.ChunkPos(pos).equals(unloaded));
            if (state.session != null) state.session.unload(unloaded);
        });
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            for (ServerWorld world : server.getWorlds()) if (Files.exists(path(world))) {
                State state = WORLDS.computeIfAbsent(world, State::new);
                try { state.session = FactorySession.open(world, path(world)); }
                catch (IOException | RuntimeException error) { state.fail(error); }
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            PerformanceRuntime runtime = PerformanceRuntime.forServer(server); runtime.beginTick(server.getTicks());
            var monitor = runtime.monitor("factory"); var token = monitor.start();
            try {
                var worlds = WORLDS.entrySet().stream().filter(e -> e.getKey().getServer() == server).map(Map.Entry::getValue).toList();
                for (int i = 0; i < worlds.size(); i++) worlds.get(Math.floorMod(server.getTicks() / 20 + i, worlds.size())).tick(runtime);
                runtime.backlog("factory", worlds.stream().mapToInt(s -> s.discovered.size() + (s.session == null ? 0 : s.session.queued())).sum());
            } finally { monitor.end(token); }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            WORLDS.entrySet().removeIf(entry -> {
                if (entry.getKey().getServer() != server) return false;
                if (entry.getValue().session != null) entry.getValue().session.close(); return true;
            });
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            ActionResult circuit = FactorySignalCommands.use(player, world, hand, hit);
            if (circuit != ActionResult.PASS) return circuit;
            ActionResult observation = FactoryEnvironmentCommands.use(player, world, hand, hit);
            if (observation != ActionResult.PASS) return observation;
            BlockPos pos = hit.getBlockPos();
            if (!(world.getBlockState(pos).getBlock() instanceof FactoryNodeBlock)) return ActionResult.PASS;
            var held = player.getStackInHand(hand);
            boolean offhandSelection = player.isSneaking() && player.getMainHandStack().isEmpty()
                    && !player.getOffHandStack().isEmpty();
            // The main-hand click selects the off-hand example once; an off-hand callback never repeats it.
            if (offhandSelection && hand != Hand.MAIN_HAND) return ActionResult.PASS;
            // Wrench retains ordinary block orientation interaction.
            if (held.getItem() instanceof dev.genesis.fabric.industry.WrenchItem) return ActionResult.PASS;
            // Preserve vanilla sneak-placement so machines, pipes and belts can be built against each other.
            if (player.isSneaking() && held.getItem() instanceof net.minecraft.item.BlockItem
                    && !FactoryContent.kind(world.getBlockState(pos)).equals("blueprint_builder")) return ActionResult.PASS;
            if (!(world instanceof ServerWorld serverWorld)) return ActionResult.SUCCESS;
            if (player.isSpectator() || WorldMutationProtection.isProtected(serverWorld, pos)
                    || LiveInventoryProtection.isProtected(serverWorld, pos)) return ActionResult.FAIL;
            if (!(world.getBlockEntity(pos) instanceof FactoryNodeEntity entity)) return ActionResult.FAIL;
            var selected = offhandSelection ? player.getOffHandStack() : held;
            try {
                if (player.isSneaking()) {
                    if (selected.isEmpty()) {
                        var choices = choices(FactoryContent.kind(world.getBlockState(pos)));
                        if (!choices.isEmpty()) {
                            String current = entity.snapshot().recipe;
                            String next = choices.get(Math.floorMod(choices.indexOf(current) + 1, choices.size()));
                            state(serverWorld).configure(pos, node -> { node.recipe = next; node.job = ""; node.readyAt = 0; });
                        } else {
                            String kind = FactoryContent.kind(world.getBlockState(pos));
                            var filters = fluidFilters(kind);
                            state(serverWorld).configure(pos, node -> node.filter = filters.isEmpty() ? ""
                                    : filters.get(Math.floorMod(filters.indexOf(node.filter) + 1, filters.size())));
                        }
                    } else {
                        String id = Registries.ITEM.getId(selected.getItem()).toString();
                        String kind = FactoryContent.kind(world.getBlockState(pos));
                        if (kind.equals("circuit_controller")) state(serverWorld).configure(pos, node -> {
                            node.conditionItem = id; node.conditionBelow = selected.getCount();
                        });
                        else if (kind.equals("blueprint_builder") && selected.getItem() instanceof net.minecraft.item.BlockItem block)
                            state(serverWorld).configure(pos, node -> { node.recipe = Registries.BLOCK.getId(block.getBlock()).toString(); node.cursor = 0; });
                        else state(serverWorld).configure(pos, node -> node.filter = id);
                    }
                    player.sendMessage(Text.literal(inspect(serverWorld, pos)), false);
                } else {
                    player.openHandledScreen(entity);
                    player.sendMessage(Text.translatable(FactorySession.isBelt(FactoryContent.kind(entity.getCachedState()))
                            ? "message.genesis.factory.belt" : "message.genesis.factory.rows"), false);
                }
                return ActionResult.SUCCESS;
            } catch (IOException | RuntimeException error) {
                player.sendMessage(Text.literal("Factory: " + error.getMessage()), false); return ActionResult.FAIL;
            }
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registries, environment) -> {
            FactorySignalCommands.register(dispatcher);
            FactorySettingsCommands.register(dispatcher);
            FactoryEnvironmentCommands.register(dispatcher);
            var root = literal("factory").executes(c -> status(c.getSource()))
                    .then(literal("status").executes(c -> status(c.getSource())))
                    .then(literal("inspect").then(argument("position", BlockPosArgumentType.blockPos()).executes(c ->
                            message(c.getSource(), inspect(c.getSource().getWorld(), BlockPosArgumentType.getLoadedBlockPos(c, "position"))))));
            for (boolean paused : new boolean[]{true, false}) root.then(literal(paused ? "pause" : "resume").executes(c -> {
                try {
                    FactorySession session = state(c.getSource().getWorld());
                    if (!paused && !session.recover()) return message(c.getSource(), "Load the pending factory chunks first.");
                    session.pause(paused); WORLDS.get(c.getSource().getWorld()).error = null; return status(c.getSource());
                } catch (IOException | RuntimeException error) { return message(c.getSource(), "Factory: " + error.getMessage()); }
            }));
            for (String setting : List.of("recipe", "filter")) root.then(literal(setting)
                    .then(argument("position", BlockPosArgumentType.blockPos()).then(argument("id", StringArgumentType.string()).executes(c -> {
                        BlockPos pos = BlockPosArgumentType.getLoadedBlockPos(c, "position"); String id = StringArgumentType.getString(c, "id");
                        String kind = FactoryContent.kind(c.getSource().getWorld().getBlockState(pos));
                        if (setting.equals("recipe") && !choices(kind).contains(id) && !(kind.equals("blueprint_builder") && Registries.BLOCK.containsId(Identifier.tryParse(id))))
                            return message(c.getSource(), "Available recipes: " + choices(kind));
                        return configure(c.getSource(), pos, node -> {
                            if (setting.equals("filter")) node.filter = id.equals("clear") ? "" : id;
                            else { node.recipe = id; node.job = ""; node.readyAt = 0; }
                        });
                    }))));
            root.then(literal("condition").then(argument("position", BlockPosArgumentType.blockPos())
                    .then(argument("item", StringArgumentType.string()).then(argument("below", IntegerArgumentType.integer(0, 1000000)).executes(c ->
                            configure(c.getSource(), BlockPosArgumentType.getLoadedBlockPos(c, "position"), node -> {
                                String id = StringArgumentType.getString(c, "item"); node.conditionItem = id.equals("clear") ? "" : id;
                                node.conditionBelow = IntegerArgumentType.getInteger(c, "below");
                            }))))));
            dispatcher.register(literal("genesis").requires(source -> source.hasPermissionLevel(2)).then(root));
        });
    }
    public static List<String> choices(String kind) {
        if (kind.equals("lab")) return ResearchCatalog.all().keySet().stream().sorted().toList();
        return FactoryCatalog.recipesFor("genesis:" + FactoryAdvanced.recipeKind(kind)).stream().map(r -> r.id()).sorted().toList();
    }
    private static List<String> fluidFilters(String kind) {
        return Set.of("pipe", "underground_pipe", "fluid_tank", "fluid_pump", "offshore_pump", "fluid_filler", "fluid_emptier").contains(kind)
                ? List.of("", "genesis:water", "genesis:steam", "genesis:crude_oil", "genesis:heavy_oil", "genesis:light_oil",
                "genesis:petroleum", "genesis:lubricant", "genesis:sulfuric_acid") : List.of();
    }
    private static int configure(ServerCommandSource source, BlockPos pos, Consumer<FactoryNodeState> change) {
        try { state(source.getWorld()).configure(pos, change); return message(source, inspect(source.getWorld(), pos)); }
        catch (IOException | RuntimeException error) { return message(source, "Factory: " + error.getMessage()); }
    }
    public static String inspect(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos) || !(world.getBlockEntity(pos) instanceof FactoryNodeEntity entity)) return "No loaded factory machine here.";
        var node = entity.snapshot();
        return FactoryContent.kind(world.getBlockState(pos)) + "; recipe=" + node.recipe + "; filter=" + node.filter
                + "; energy=" + node.energy + "; fluids=" + node.fluids + "; completed=" + node.completed
                + "; condition=" + node.conditionItem + "<" + node.conditionBelow + "; job=" + node.job;
    }
    public static FactorySession session(ServerWorld world) throws IOException { return state(world); }
    private static FactorySession state(ServerWorld world) throws IOException {
        State state = WORLDS.computeIfAbsent(world, State::new);
        if (state.session == null) state.session = FactorySession.open(world, path(world));
        return state.session;
    }
    private static int status(ServerCommandSource source) {
        State state = WORLDS.get(source.getWorld());
        return message(source, state == null ? "Factory: place machines; right click opens inventory, sneak + empty hand selects recipe; wrench rotates."
                : state.error != null ? "Factory stopped: " + state.error
                : state.session == null ? "Factory discovering loaded machines" : state.session.status() + "; discoveryRejected=" + state.rejected);
    }
    private static int message(ServerCommandSource source, String text) { source.sendFeedback(() -> Text.literal(text), false); return 1; }
    private static Path path(ServerWorld world) {
        String id = Base64.getUrlEncoder().withoutPadding().encodeToString(world.getRegistryKey().getValue().toString().getBytes(StandardCharsets.UTF_8));
        return world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/factory/" + id + ".json");
    }
    private static final class State {
        final ServerWorld world; final Set<BlockPos> discovered = new LinkedHashSet<>();
        FactorySession session; String error; long rejected, topologyEpoch;
        State(ServerWorld world) { this.world = world; }
        void fail(Exception error) { this.error = error.getMessage(); LoggerFactory.getLogger("genesis-factory").error("Factory stopped; journal preserved", error); }
        void tick(PerformanceRuntime runtime) {
            if (error != null) return;
            try {
                if (session == null && !discovered.isEmpty()) session = FactorySession.open(world, path(world));
                if (session == null) return;
                var iterator = discovered.iterator(); int attempts = 0;
                while (iterator.hasNext() && attempts++ < 64 && runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL)) {
                    session.track(iterator.next()); iterator.remove();
                }
                if (world.getServer().getTicks() % 20 == 10) session.cycle(runtime);
            } catch (IOException | RuntimeException error) { fail(error); }
        }
    }
}
