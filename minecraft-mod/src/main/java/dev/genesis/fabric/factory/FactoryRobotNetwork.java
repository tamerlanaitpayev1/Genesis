package dev.genesis.fabric.factory;

import dev.genesis.core.factory.construction.RoboportNetwork;
import dev.genesis.core.runtime.TickBudget;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.util.*;

/** Incremental observations only: no chunk tickets, persistent idle cursors or whole-world block scans. */
public final class FactoryRobotNetwork {
    private static final Map<ServerWorld,LinkedHashMap<String,Discovery>> CACHE = new WeakHashMap<>();
    private static final Map<ServerWorld,LinkedHashMap<String,Nearest>> NEAR = new WeakHashMap<>();
    private static final int SCANS = 64, CACHE_LIMIT = 64;
    private FactoryRobotNetwork() { }
    public record Network(String origin, RoboportNetwork model) {
        public OptionalLong distance(BlockPos target) { return model.distance(origin,point(target)); }
        public boolean covers(BlockPos target) { return distance(target).isPresent(); }
    }
    /** A builder may extend its working area through a physically nearby, connected port. */
    public static Network near(FactorySession.Batch batch,BlockPos position) {
        FactoryNodeState node=batch.node(position);if(node==null)return null;
        long epoch=FactoryRuntime.topologyEpoch(batch.world());var known=batch.knownNodes();
        var entries=NEAR.computeIfAbsent(batch.world(),ignored->new LinkedHashMap<>());
        Nearest search=entries.get(node.identity);
        if(search==null || search.epoch!=epoch || search.size!=known.size()) {
            if(entries.size()>=CACHE_LIMIT)entries.remove(entries.keySet().iterator().next());
            search=new Nearest(epoch,known.size());entries.put(node.identity,search);
        }
        if(search.selected!=null)return resolve(batch,search.selected);
        for(int i=0;i<Math.min(SCANS,known.size());i++) {
            if(!acquire(batch,TickBudget.Kind.SCAN_CELL))return null;
            BlockPos candidate=known.get(search.cursor);search.cursor=(search.cursor+1)%known.size();
            if(distance(position,candidate)<=RoboportNetwork.SERVICE_RADIUS && batch.world().isChunkLoaded(candidate)
                    && batch.kind(candidate).equals("roboport")) {search.selected=candidate;return resolve(batch,candidate);}
        }
        return null;
    }
    private static final class Nearest {final long epoch;final int size;int cursor;BlockPos selected;Nearest(long epoch,int size){this.epoch=epoch;this.size=size;}}

    public static Network resolve(FactorySession.Batch batch, BlockPos origin) {
        if (!batch.kind(origin).equals("roboport")) return null;
        FactoryNodeState node=batch.node(origin); if(node==null)return null;
        long epoch=FactoryRuntime.topologyEpoch(batch.world()); List<BlockPos> known=batch.knownNodes();
        var caches=CACHE.computeIfAbsent(batch.world(),ignored->new LinkedHashMap<>());
        Discovery discovery=caches.get(node.identity);
        if(discovery==null || discovery.epoch!=epoch || discovery.known.size()!=known.size()) {
            if(caches.size()>=CACHE_LIMIT)caches.remove(caches.keySet().iterator().next());
            discovery=new Discovery(epoch,known,origin,node.identity); caches.put(node.identity,discovery);
        }
        if(discovery.failed)return null;
        int scans=0;
        while(discovery.frontier<discovery.ports.size()) {
            if(discovery.cursor==discovery.known.size()) { discovery.frontier++; discovery.cursor=0; continue; }
            if(scans++>=SCANS || !acquire(batch,TickBudget.Kind.SCAN_CELL))return null;
            BlockPos candidate=discovery.known.get(discovery.cursor++);
            if(discovery.positions.contains(candidate) || distance(discovery.ports.get(discovery.frontier).position,candidate)>RoboportNetwork.LINK_RADIUS
                    || !batch.world().isChunkLoaded(candidate) || !batch.kind(candidate).equals("roboport"))continue;
            FactoryNodeState other=batch.node(candidate);
            if(other==null) { caches.remove(node.identity); return null; }
            if(discovery.ports.size()==RoboportNetwork.MAX_PORTS) { discovery.failed=true;return null; }
            discovery.ports.add(new Observed(candidate.toImmutable(),other.identity)); discovery.positions.add(candidate.toImmutable());
        }
        // Cached connectivity is only a hint: every participant is checked again immediately before use.
        for(Observed port:discovery.ports) {
            if(!acquire(batch,TickBudget.Kind.STRUCTURE_NODE))return null;
            FactoryNodeState current=batch.node(port.position);
            if(!batch.world().isChunkLoaded(port.position) || !batch.kind(port.position).equals("roboport") || current==null
                    || !current.identity.equals(port.identity) || FactorySession.redstoneStopped(batch.world(),port.position)
                    || !batch.condition(port.position,current)) { caches.remove(node.identity);return null; }
        }
        return new Network(node.identity,new RoboportNetwork(discovery.ports.stream()
                .map(port->new RoboportNetwork.Port(port.identity,point(port.position))).toList()));
    }
    private static final class Discovery {
        final long epoch; final List<BlockPos> known; final List<Observed> ports=new ArrayList<>(); final Set<BlockPos> positions=new HashSet<>();
        int cursor,frontier; boolean failed;
        Discovery(long epoch,List<BlockPos> known,BlockPos pos,String identity) {
            this.epoch=epoch;this.known=List.copyOf(known);ports.add(new Observed(pos.toImmutable(),identity));positions.add(pos.toImmutable());
        }
    }
    private record Observed(BlockPos position,String identity) { }
    private static boolean acquire(FactorySession.Batch batch,TickBudget.Kind kind) { return batch.runtime==null || batch.runtime.budget().tryAcquire(kind); }
    private static long distance(BlockPos a,BlockPos b) {return point(a).distance(point(b));}
    private static RoboportNetwork.Point point(BlockPos pos) { return new RoboportNetwork.Point(pos.getX(),pos.getY(),pos.getZ()); }
}
