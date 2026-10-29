package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.Direction;
import java.util.Set;

/** Configurable insertion limits, extraction reserves and local transport routing. */
public final class FactoryPorts {
    private static final Set<String> KEYS = Set.of("version", "slots", "reserve", "request", "priority", "splitItem", "input", "output");
    private FactoryPorts() { }
    public static JsonObject defaults() {
        var value = new JsonObject(); value.addProperty("version", 1); value.addProperty("slots", 27);
        value.add("reserve", new JsonObject()); value.add("request", new JsonObject()); value.addProperty("priority", "none");
        value.addProperty("splitItem", ""); value.addProperty("input", "back"); value.addProperty("output", "front"); return value;
    }
    public static JsonObject configure(JsonObject supplied) {
        if (!KEYS.containsAll(supplied.keySet())) throw new IllegalArgumentException("Unknown port setting");
        var value = defaults(); supplied.entrySet().forEach(e -> value.add(e.getKey(), e.getValue().deepCopy())); validate(value); return value;
    }
    public static void validate(JsonObject value) {
        if (!value.keySet().equals(KEYS)) throw new IllegalArgumentException("Invalid port fields");
        FactoryModuleData.integer(value, "version", 1, 1); FactoryModuleData.integer(value, "slots", 0, 27);
        for(String field : new String[]{"reserve", "request"}) {
            if (!value.get(field).isJsonObject() || value.getAsJsonObject(field).size() > 32) throw new IllegalArgumentException("Invalid port quotas");
            var quotas = value.getAsJsonObject(field);
            for(String item:quotas.keySet()) { id(item, false); FactoryModuleData.integer(quotas,item,0,1728); }
        }
        if (!Set.of("none","left","right").contains(FactoryNodeState.string(value,"priority"))) throw new IllegalArgumentException("Unknown output priority");
        id(FactoryNodeState.string(value,"splitItem"),true);
        for(String field:new String[]{"input","output"}) if(!Set.of("front","back","left","right","up","down").contains(FactoryNodeState.string(value,field))) throw new IllegalArgumentException("Unknown inserter side");
        if (value.get("input").equals(value.get("output"))) throw new IllegalArgumentException("Inserter input and output must differ");
    }
    private static void id(String text,boolean empty){if(empty&&text.isEmpty())return;Identifier id=Identifier.tryParse(text);if(id==null||!Registries.ITEM.containsId(id))throw new IllegalArgumentException("Unknown port item: "+text);}
    public static int slotLimit(FactoryNodeState node) { return node==null||!node.data.has("ports")?27:node.data.getAsJsonObject("ports").get("slots").getAsInt(); }
    public static int canExtract(FactoryNodeState node, DefaultedList<ItemStack> inventory, ItemStack item, int maximum) {
        if(node==null||!node.data.has("ports"))return maximum;
        var reserve=node.data.getAsJsonObject("ports").getAsJsonObject("reserve");String id=Registries.ITEM.getId(item.getItem()).toString();
        return reserve.has(id)?Math.min(maximum,Math.max(0,total(inventory,id)-reserve.get(id).getAsInt())):maximum;
    }
    public static int canInsert(FactoryNodeState node, DefaultedList<ItemStack> inventory, ItemStack item, int maximum) {
        if(node==null||!node.data.has("ports"))return maximum;
        var request=node.data.getAsJsonObject("ports").getAsJsonObject("request");String id=Registries.ITEM.getId(item.getItem()).toString();
        return request.has(id)?Math.min(maximum,Math.max(0,request.get(id).getAsInt()-total(inventory,id))):maximum;
    }
    private static int total(DefaultedList<ItemStack> inventory,String id){int count=0;for(var stack:inventory)if(!stack.isEmpty()&&Registries.ITEM.getId(stack.getItem()).toString().equals(id))count+=stack.getCount();return count;}
    public static Direction side(FactoryNodeState node,Direction facing,boolean input) {
        String side=node.data.has("ports")?node.data.getAsJsonObject("ports").get(input?"input":"output").getAsString():input?"back":"front";
        return switch(side){case "back"->facing.getOpposite();case "left"->facing.rotateYCounterclockwise();case "right"->facing.rotateYClockwise();case "up"->Direction.UP;case "down"->Direction.DOWN;default->facing;};
    }
    /** -1 fair, 0 left priority, 1 right priority, 2/3 strict filtered left/right. */
    public static int split(FactoryNodeState node,ItemStack item) {
        if(!node.data.has("ports"))return -1;var config=node.data.getAsJsonObject("ports");String filter=config.get("splitItem").getAsString();
        if(!filter.isEmpty())return !item.isEmpty()&&Registries.ITEM.getId(item.getItem()).toString().equals(filter)?2:3;
        return switch(config.get("priority").getAsString()){case "left"->0;case "right"->1;default->-1;};
    }
}
