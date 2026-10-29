package dev.genesis.fabric.factory;

import dev.genesis.core.runtime.TickBudget;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import java.util.*;

/** Bounded requester selection and explicit provider priorities; observation progress owns no resources. */
public final class FactoryChestRoles {
    public static final Set<String> CHESTS=Set.of("provider_chest","requester_chest","active_provider_chest","storage_chest","buffer_chest");
    public static final int PRIORITIES=4;
    private static final Map<ServerWorld,LinkedHashMap<String,Search>> SEARCHES=new WeakHashMap<>();
    private FactoryChestRoles() { }
    public record Request(BlockPos position,String identity,String item) { }
    public static boolean receiver(String kind,FactoryNodeState node,String filter) {
        return switch(kind) {case "requester_chest","buffer_chest"->!filter.isEmpty() && node.filter.equals(filter);
            case "storage_chest"->!filter.isEmpty() && (node.filter.isEmpty() || node.filter.equals(filter));default->false;};
    }
    public static boolean supplier(String kind,String receiverKind,int priority) {
        if(receiverKind.equals("storage_chest"))return priority==0 && kind.equals("active_provider_chest");
        return switch(priority) {case 0->kind.equals("active_provider_chest");case 1->kind.equals("provider_chest");
            case 2->kind.equals("storage_chest");case 3->kind.equals("buffer_chest") && !receiverKind.equals("buffer_chest");default->false;};
    }
    public static Request select(FactorySession.Batch batch,BlockPos port,FactoryNodeState owner,FactoryRobotNetwork.Network network,List<BlockPos> known) {
        if(known.isEmpty())return null;
        var searches=SEARCHES.computeIfAbsent(batch.world(),ignored->new LinkedHashMap<>());
        long epoch=FactoryRuntime.topologyEpoch(batch.world());Search search=searches.get(owner.identity);
        if(search==null || search.epoch!=epoch || search.size!=known.size()) {
            if(searches.size()>=64)searches.remove(searches.keySet().iterator().next());
            search=new Search(epoch,known.size());searches.put(owner.identity,search);
        }
        for(int reads=0;reads<FactoryLogistics.ROBOT_SCAN_LIMIT;reads++) {
            if(search.seen==known.size() && !search.advance())return null;
            if(batch.runtime!=null && !batch.runtime.budget().tryAcquire(TickBudget.Kind.SCAN_CELL))return null;
            BlockPos candidate=known.get(search.cursor);search.cursor=(search.cursor+1)%known.size();search.seen++;
            if(candidate.equals(port) || !network.covers(candidate) || !batch.world().isChunkLoaded(candidate))continue;
            String kind=batch.kind(candidate);
            String wanted=switch(search.phase) {case 0->"requester_chest";case 1->"buffer_chest";case 2->"active_provider_chest";default->"storage_chest";};
            if(!kind.equals(wanted))continue;
            FactoryNodeState node=batch.node(candidate);if(node==null)continue;
            if(search.phase<2) {
                if(node.filter.isEmpty())continue;
                ItemStack example=new ItemStack(Registries.ITEM.get(net.minecraft.util.Identifier.of(node.filter)));
                if(example.isEmpty() || FactoryPorts.canInsert(node,node.items,example,1)==0 || !hasRoom(node,node.filter))continue;
                return new Request(candidate.toImmutable(),node.identity,node.filter);
            }
            if(search.phase==2) {
                for(var item:node.items)if(!item.isEmpty() && FactoryPorts.canExtract(node,node.items,item,1)>0) {
                    search.source=candidate.toImmutable();search.sourceIdentity=node.identity;search.filter=Registries.ITEM.getId(item.getItem()).toString();
                    search.activeCursor=search.cursor;search.activeSeen=search.seen;search.phase=3;search.cursor=0;search.seen=0;break;
                }
                continue;
            }
            if(!receiver(kind,node,search.filter))continue;
            var source=batch.node(search.source);
            if(source==null || !source.identity.equals(search.sourceIdentity)) {search.advance();continue;}
            if(batch.previewMove(search.source,candidate,FactoryLogistics.ROBOT_CARGO,search.filter)>0) {
                return new Request(candidate.toImmutable(),node.identity,search.filter);
            }
        }
        return null;
    }
    /** Only a successful dispatch returns to the highest priority. Unsupplied requests allow later phases to run. */
    public static void dispatched(FactorySession.Batch batch,FactoryNodeState owner) {
        var searches=SEARCHES.get(batch.world());var search=searches==null?null:searches.get(owner.identity);if(search!=null)search.reset();
    }
    private static boolean hasRoom(FactoryNodeState node,String item) {
        for(int slot=0;slot<Math.min(node.items.size(),FactoryPorts.slotLimit(node));slot++) {
            ItemStack stack=node.items.get(slot);
            if(stack.isEmpty() || Registries.ITEM.getId(stack.getItem()).toString().equals(item)
                    && stack.getCount()<Math.min(64,stack.getMaxCount()))return true;
        }
        return false;
    }
    private static final class Search {
        final long epoch;final int size;int phase,cursor,seen,activeCursor,activeSeen;BlockPos source;String sourceIdentity="",filter="";
        Search(long epoch,int size){this.epoch=epoch;this.size=size;}
        void reset(){phase=0;seen=0;source=null;filter="";sourceIdentity="";}
        boolean advance(){
            if(phase==3 && activeSeen<size){phase=2;cursor=activeCursor;seen=activeSeen;return true;}
            if(phase>=2){reset();return false;}
            phase++;seen=0;return true;
        }
    }
}
