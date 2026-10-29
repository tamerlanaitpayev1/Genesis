package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import net.minecraft.util.math.Vec3d;
import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Ordinary nearby configuration, without operator privileges or inventory grants. */
public final class FactorySettingsCommands {
    private FactorySettingsCommands() { }
    public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
        var root=literal("factory");
        for(String module:new String[]{"ports","queue"}) root.then(literal(module).then(argument("position",BlockPosArgumentType.blockPos())
                .then(argument("json",StringArgumentType.greedyString()).executes(context->{
                    var source=context.getSource();
                    try {
                        var player=source.getPlayerOrThrow();var pos=BlockPosArgumentType.getLoadedBlockPos(context,"position");
                        if(player.isSpectator()||player.squaredDistanceTo(Vec3d.ofCenter(pos))>64)throw new IllegalArgumentException("Stand within 8 blocks");
                        if(!(source.getWorld().getBlockEntity(pos) instanceof FactoryNodeEntity entity))throw new IllegalArgumentException("Expected factory machine");
                        String text=StringArgumentType.getString(context,"json");if(text.length()>8192)throw new IllegalArgumentException("Configuration exceeds 8KiB");
                        var parsed=JsonParser.parseString(text);JsonObject data;
                        if(module.equals("ports")){if(!parsed.isJsonObject())throw new IllegalArgumentException("Expected port object");data=FactoryPorts.configure(parsed.getAsJsonObject());}
                        else {
                            if(!FactoryContent.kind(entity.getCachedState()).equals("lab")||!parsed.isJsonArray())throw new IllegalArgumentException("Expected lab and technology array");
                            data=new JsonObject();data.addProperty("version",1);data.add("queue",parsed);FactoryResearchQueue.validate(data);
                        }
                        FactoryRuntime.session(source.getWorld()).configure(pos,node->node.data.add(module.equals("ports")?"ports":"science",data));
                        source.sendFeedback(()->Text.literal("Factory " + module + " saved: " + data),false);return 1;
                    } catch(Exception error){source.sendError(Text.literal("Factory: "+error.getMessage()));return 0;}
                }))));
        dispatcher.register(root);
    }
}
