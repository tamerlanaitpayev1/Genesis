package dev.genesis.fabric.factory;

import dev.genesis.core.factory.MiningCatalog;
import dev.genesis.core.runtime.TickBudget;
import dev.genesis.fabric.industry.IndustryContent;
import dev.genesis.fabric.industry.OilReservoirBlock;
import dev.genesis.fabric.performance.PerformanceRuntime;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.registry.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import java.util.*;

/** Observational 9x9x9 geological scan. No resource mutation, persisted queue or chunk ticket. */
public final class FactorySurvey {
    public static final int CELLS=729, MAX_JOBS=16, CELLS_PER_TICK=32;
    private static final Map<MinecraftServer,ArrayDeque<Job>> JOBS=new IdentityHashMap<>();
    private record Job(UUID player,ServerWorld world,Scan scan) { }
    private FactorySurvey() { }
    public static boolean start(ServerPlayerEntity player,BlockPos origin) {
        if(player.isSpectator()||player.squaredDistanceTo(Vec3d.ofCenter(origin))>64||!player.getServerWorld().isChunkLoaded(origin))return false;
        var jobs=JOBS.computeIfAbsent(player.getServer(),ignored->new ArrayDeque<>());
        if(jobs.size()>=MAX_JOBS||jobs.stream().anyMatch(job->job.player.equals(player.getUuid())))return false;
        jobs.addLast(new Job(player.getUuid(),player.getServerWorld(),new Scan(origin)));
        player.sendMessage(Text.translatable("message.genesis.survey.started"),false);return true;
    }
    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(server->{
            var jobs=JOBS.get(server);if(jobs==null||jobs.isEmpty())return;
            var runtime=PerformanceRuntime.forServer(server);runtime.beginTick(server.getTicks());
            int remaining=CELLS_PER_TICK, visits=jobs.size();
            while(remaining>0&&visits-->0&&!jobs.isEmpty()){
                Job job=jobs.removeFirst();var player=server.getPlayerManager().getPlayer(job.player);
                if(player==null||player.getServerWorld()!=job.world)continue;
                remaining-=job.scan.step(job.world,runtime,Math.min(8,remaining));
                if(job.scan.done())player.sendMessage(Text.translatable("message.genesis.survey.result",job.scan.blocks.toString(),job.scan.oilUnits,job.scan.unloaded),false);
                else jobs.addLast(job);
            }
            if(jobs.isEmpty())JOBS.remove(server);
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(JOBS::remove);
    }
    public static final class Scan {
        private final BlockPos origin;
        private final Map<String,Integer> blocks=new TreeMap<>();
        private int cursor,unloaded,oilUnits;
        public Scan(BlockPos origin){this.origin=origin.toImmutable();}
        public int step(ServerWorld world,PerformanceRuntime runtime,int maximum){
            if(maximum<0||maximum>CELLS_PER_TICK)throw new IllegalArgumentException("Survey step exceeds budget");
            int visited=0;
            while(cursor<CELLS&&visited<maximum){
                if(runtime!=null&&!runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL))break;
                int cell=cursor++;visited++;
                BlockPos pos=origin.add(cell%9-4,-cell/81,(cell/9)%9-4);
                if(!world.isInBuildLimit(pos)||!world.isChunkLoaded(pos)){unloaded++;continue;}
                var state=world.getBlockState(pos);String id=Registries.BLOCK.getId(state.getBlock()).toString();
                if(MiningCatalog.ore(id).isPresent()||state.isOf(IndustryContent.OIL_DEPOSIT)||state.isOf(IndustryContent.OIL_RESERVOIR))blocks.merge(id,1,Math::addExact);
                if(state.isOf(IndustryContent.OIL_DEPOSIT))oilUnits+=1000;
                else if(state.isOf(IndustryContent.OIL_RESERVOIR))oilUnits+=OilReservoirBlock.remaining(state);
            }
            return visited;
        }
        public boolean done(){return cursor==CELLS;}
        public int visited(){return cursor;}
        public int unavailable(){return unloaded;}
        public int oilUnits(){return oilUnits;}
        public Map<String,Integer> blocks(){return Map.copyOf(blocks);}
    }
}
