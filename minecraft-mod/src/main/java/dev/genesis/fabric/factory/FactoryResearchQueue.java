package dev.genesis.fabric.factory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.factory.ResearchCatalog;
import java.util.HashSet;
import java.util.Set;

/** Each laboratory owns a short persisted queue; shared paid research remains world-wide. */
public final class FactoryResearchQueue {
    private FactoryResearchQueue() { }
    public static void validate(JsonObject data) {
        if(!data.keySet().equals(Set.of("version","queue")))throw new IllegalArgumentException("Invalid research queue fields");
        FactoryModuleData.integer(data,"version",1,1);
        if(!data.get("queue").isJsonArray()||data.getAsJsonArray("queue").size()>16)throw new IllegalArgumentException("Research queue limit16");
        var seen=new HashSet<String>();
        for(var entry:data.getAsJsonArray("queue")) if(!entry.isJsonPrimitive()||!entry.getAsJsonPrimitive().isString()||ResearchCatalog.technology(entry.getAsString()).isEmpty()||!seen.add(entry.getAsString()))throw new IllegalArgumentException("Unknown or repeated technology");
    }
    public static void select(FactorySession.Batch batch, FactoryNodeState node) {
        if(!node.data.has("science"))return;
        var queue=node.data.getAsJsonObject("science").getAsJsonArray("queue");
        while(!queue.isEmpty()&&batch.technologies().contains(queue.get(0).getAsString()))queue.remove(0);
        String next=queue.isEmpty()?"":queue.get(0).getAsString();
        if(!node.recipe.equals(next)){node.recipe=next;FactoryProduction.clearJob(node);node.productivityProgress=0;}
    }
}
