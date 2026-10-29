package dev.genesis.fabric.industry;

import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.block.BlockState;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.ActionResult;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.WorldChunk;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import static net.minecraft.server.command.CommandManager.literal;
import static net.minecraft.server.command.CommandManager.argument;

/** Event discovery, bounded queues and no chunk tickets or per-item entities. */
public final class IndustryRuntime {
    private static final Map<ServerWorld, State> WORLDS = new IdentityHashMap<>();
    private static final int MAX_DISCOVERY_CHUNKS = 256;
    private IndustryRuntime() { }
    public static boolean active(BlockState state) { return state.getBlock() instanceof IndustryDirectionalBlock; }
    public static void placed(ServerWorld world, BlockPos pos) {
        State state = WORLDS.computeIfAbsent(world, State::new);
        if (state.placements.size() < IndustrySession.MAX_MACHINES) state.placements.add(pos.toImmutable());
        else state.rejected++;
    }
    public static void register() {
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!player.getStackInHand(hand).isEmpty() || !(world instanceof ServerWorld serverWorld)
                    || !active(world.getBlockState(hit.getBlockPos()))) return ActionResult.PASS;
            player.sendMessage(Text.literal(inspect(serverWorld, hit.getBlockPos())), true);
            return ActionResult.SUCCESS;
        });
        ServerChunkEvents.CHUNK_LOAD.register((world, chunk) -> {
            boolean hasMachine = false;
            for (var section : chunk.getSectionArray()) if (section.hasAny(IndustryRuntime::active)) { hasMachine = true; break; }
            if (!hasMachine) return;
            State state = WORLDS.computeIfAbsent(world, State::new);
            if (state.discoveryKeys.contains(chunk.getPos())) return;
            if (state.discovery.size() == MAX_DISCOVERY_CHUNKS) { state.rejected++; return; }
            state.discoveryKeys.add(chunk.getPos());
            state.discovery.addLast(new Discovery(chunk.getPos()));
        });
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            for (ServerWorld world : server.getWorlds()) if (Files.exists(path(world))) {
                State state = WORLDS.computeIfAbsent(world, State::new);
                // Freeze pending endpoints before the first native hopper/player tick.
                try { state.session = IndustrySession.open(world, path(world)); }
                catch (IOException | RuntimeException exception) { state.fail(exception); }
            }
        });
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            PerformanceRuntime runtime = PerformanceRuntime.forServer(server);
            runtime.beginTick(server.getTicks());
            var monitor = runtime.monitor("industry"); var token = monitor.start();
            try {
                var worlds = WORLDS.entrySet().stream().filter(entry -> entry.getKey().getServer() == server)
                        .map(Map.Entry::getValue).toList();
                // Rotate the first dimension for both scan work and the 20-tick production batch.
                for (int offset = 0; offset < worlds.size(); offset++)
                    worlds.get(Math.floorMod(server.getTicks() / 20 + offset, worlds.size())).tick(runtime);
                runtime.backlog("industry", WORLDS.entrySet().stream().filter(entry -> entry.getKey().getServer() == server)
                        .mapToInt(entry -> entry.getValue().backlog()).sum());
            } finally { monitor.end(token); }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> WORLDS.keySet().removeIf(world -> world.getServer() == server));
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> dispatcher.register(
                literal("genesis").requires(source -> source.hasPermissionLevel(2)).then(literal("industry")
                        .executes(context -> status(context.getSource().getWorld(), context.getSource()))
                        .then(literal("status").executes(context -> status(context.getSource().getWorld(), context.getSource())))
                        .then(literal("inspect").then(argument("position", BlockPosArgumentType.blockPos()).executes(context -> {
                            String message = inspect(context.getSource().getWorld(), BlockPosArgumentType.getLoadedBlockPos(context, "position"));
                            context.getSource().sendFeedback(() -> Text.literal(message), false); return 1;
                        })))
                        .then(literal("pause").executes(context -> {
                            State state = WORLDS.get(context.getSource().getWorld());
                            if (state != null && state.session != null) try { state.session.pause(true); }
                            catch (IOException exception) { state.fail(exception); }
                            return status(context.getSource().getWorld(), context.getSource());
                        }))
                        .then(literal("resume").executes(context -> {
                            State state = WORLDS.get(context.getSource().getWorld());
                            if (state != null) try {
                                if (state.session == null) state.session = IndustrySession.open(state.world, path(state.world));
                                if (state.session.recover()) { state.session.pause(false); state.error = null; }
                            } catch (IOException | RuntimeException exception) { state.fail(exception); }
                            return status(context.getSource().getWorld(), context.getSource());
                        })))));
    }
    private static String inspect(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos) || !active(world.getBlockState(pos))) return "Place a Genesis machine or conveyor here.";
        var block = world.getBlockState(pos);
        var facing = block.get(IndustryDirectionalBlock.FACING);
        State state = WORLDS.get(world);
        String result = net.minecraft.registry.Registries.BLOCK.getId(block.getBlock()).toString()
                + "; input=" + pos.offset(facing.getOpposite()).toShortString() + "; output=" + pos.offset(facing).toShortString();
        if (world.isReceivingRedstonePower(pos)) return result + "; disabled by redstone";
        if (block.isOf(IndustryContent.CONVEYOR)) {
            BlockPos output = IndustryNetwork.beltOutput(world, pos);
            return result + "; route=" + (output == null ? "unavailable/cyclic/too long" : output.toShortString());
        }
        var power = IndustryNetwork.power(world, pos);
        long stored = state == null || state.session == null ? 0 : power.generators().stream().mapToLong(state.session::energyAt).sum();
        return result + "; powerNodes=" + power.nodes() + "; complete=" + power.complete() + "; storedEnergy=" + stored;
    }
    private static int status(ServerWorld world, net.minecraft.server.command.ServerCommandSource source) {
        State state = WORLDS.get(world);
        String text = state == null ? "Industry: place Genesis machines with input barrels behind and output barrels in front; connect cables to a fueled generator."
                : state.error != null ? "Industry stopped: " + state.error : state.session == null ? "Industry discovery pending"
                : state.session.status() + "; discovery=" + state.discovery.size() + ", rejected=" + state.rejected;
        source.sendFeedback(() -> Text.literal(text), false); return 1;
    }
    private static Path path(ServerWorld world) {
        String dimension = Base64.getUrlEncoder().withoutPadding().encodeToString(world.getRegistryKey().getValue().toString().getBytes(StandardCharsets.UTF_8));
        return world.getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis/industry/" + dimension + ".json");
    }
    private static final class State {
        final ServerWorld world;
        final Set<BlockPos> placements = new LinkedHashSet<>();
        final Set<ChunkPos> discoveryKeys = new LinkedHashSet<>();
        final ArrayDeque<Discovery> discovery = new ArrayDeque<>();
        IndustrySession session;
        String error;
        long rejected;
        State(ServerWorld world) { this.world = world; }
        int backlog() { return placements.size() + discovery.size() + (session == null ? 0 : session.queued()); }
        void fail(Exception exception) {
            error = exception.getMessage();
            LoggerFactory.getLogger("genesis-industry").error("Industry stopped; journal retained in {}", path(world), exception);
        }
        void tick(PerformanceRuntime runtime) {
            if (error != null) return;
            try {
                if (session == null) session = IndustrySession.open(world, path(world));
                for (BlockPos pos : placements) session.track(pos, true);
                placements.clear();
                int localScans = 0;
                while (!discovery.isEmpty() && localScans < 512) {
                    Discovery job = discovery.peekFirst();
                    WorldChunk chunk = world.getChunkManager().getWorldChunk(job.pos.x, job.pos.z);
                    if (chunk == null || job.section == chunk.getSectionArray().length) {
                        discovery.removeFirst(); discoveryKeys.remove(job.pos); continue;
                    }
                    var section = chunk.getSection(job.section);
                    if (job.cell == 0 && !section.hasAny(IndustryRuntime::active)) { job.section++; continue; }
                    if (!runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL)) break;
                    int cell = job.cell++;
                    int x = cell & 15, z = (cell >> 4) & 15, y = (cell >> 8) & 15;
                    if (active(section.getBlockState(x, y, z))) session.track(new BlockPos(job.pos.getStartX() + x,
                            chunk.getBottomY() + job.section * 16 + y, job.pos.getStartZ() + z), false);
                    if (job.cell == 4096) { job.cell = 0; job.section++; }
                    localScans++;
                }
                if (world.getServer().getTicks() % 20 == 0) session.cycle(runtime);
            } catch (IOException | RuntimeException exception) { fail(exception); }
        }
    }
    private static final class Discovery {
        final ChunkPos pos;
        int section, cell;
        Discovery(ChunkPos pos) { this.pos = pos; }
    }
}
