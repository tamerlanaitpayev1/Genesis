package dev.genesis.fabric.factory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.genesis.core.factory.construction.FactoryBlueprint;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.block.BlockState;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.PillarBlock;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.enums.SlabType;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtElement;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.state.property.Property;
import net.minecraft.text.Text;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.io.IOException;
import java.util.*;

import static net.minecraft.server.command.CommandManager.argument;
import static net.minecraft.server.command.CommandManager.literal;

/** Bounded, material-backed blueprints. The legacy 3x3 builder remains available until a blueprint is captured. */
public final class FactoryConstruction {
    public static final int ENERGY = 200, REPAIR_AMOUNT = 20, INTERVAL = 20, LOCAL_RADIUS = 16;
    private static final String MODULE="blueprint";
    public static final String ITEM_DATA = "GenesisBlueprint";
    private static final Set<String> MODES=Set.of("build","repair","remove","upgrade","off");
    private static final Set<Class<?>> INERT_CLASSES=Set.of(Block.class,PillarBlock.class,SlabBlock.class);
    private FactoryConstruction() { }
    private record Plan(FactoryBlueprint blueprint,BlockPos origin,int turns,String mode) { }

    /** True only for the explicit versioned blueprint mode; absent data falls through to the original builder. */
    public static boolean process(FactorySession.Batch batch,BlockPos builder) {
        if(!batch.kind(builder).equals("blueprint_builder"))return false;
        FactoryNodeState node=batch.node(builder);
        if(node==null)return true;
        if(!node.data.has(MODULE))return false;
        Plan plan=decode(node.data.getAsJsonObject(MODULE));
        if(plan.mode.equals("off") || FactoryProduction.now(batch)<node.readyAt
                || FactorySession.count(node.items,FactoryProduction.AUX,"genesis:construction_robot")==0
                || !hasBlueprint(node))return true;
        int cursor=Math.floorMod(batch.scanCursor(builder,node),plan.blueprint.cells().size());
        var cell=plan.blueprint.cells().get(cursor); var offset=cell.offset().rotate(plan.turns);
        BlockPos target=plan.origin.add(offset.x(),offset.y(),offset.z());
        if(target.equals(builder) || !served(batch,builder,target) || !FactoryProduction.observe(batch,target))return true;
        batch.scanCursor(builder,node,(cursor+1)%plan.blueprint.cells().size());
        if(!FactorySession.neighborhoodLoaded(batch.world(),target) || batch.changedBlock(target)
                || WorldMutationProtection.isProtected(batch.world(),target) || LiveInventoryProtection.isBound(batch.world(),target))return true;
        BlockState desired=block(cell).rotate(rotation(plan.turns));
        BlockState existing=batch.world().getBlockState(target);
        if(!supported(batch.world(),target,desired))return true;
        boolean done=switch(plan.mode) {
            case "build" -> build(batch,builder,node,target,existing,desired,cell.configuration());
            case "upgrade" -> upgrade(batch,builder,node,target,existing,desired,cell.configuration());
            case "remove" -> dismantle(batch,builder,node,target,existing,desired);
            case "repair" -> repair(batch,builder,node,target,existing,desired);
            default -> false;
        };
        if(done) {node.cursor=(cursor+1)%plan.blueprint.cells().size();node.readyAt=Math.addExact(FactoryProduction.now(batch),INTERVAL);node.completed=Math.addExact(node.completed,1);batch.operation();}
        return true;
    }

    private static boolean build(FactorySession.Batch batch,BlockPos builder,FactoryNodeState node,BlockPos target,
                                 BlockState existing,BlockState desired,FactoryBlueprint.Configuration configuration) {
        if(!existing.isAir() || !desired.canPlaceAt(batch.world(),target))return false;
        String material=Registries.ITEM.getId(desired.getBlock().asItem()).toString();
        int amount=materialCount(desired);
        var after=FactorySession.copy(node.items);
        if(!FactorySession.remove(after,FactoryProduction.INPUT,material,amount) || !batch.spendEnergy(builder,ENERGY))return false;
        batch.replaceCell(target,desired,placedNode(desired,configuration));node.items=after;
        FactoryStatistics.record(batch,"item",Map.of(),Map.of(material,amount));return true;
    }
    private static boolean upgrade(FactorySession.Batch batch,BlockPos builder,FactoryNodeState node,BlockPos target,
                                   BlockState existing,BlockState desired,FactoryBlueprint.Configuration configuration) {
        if(existing.equals(desired) || !supported(batch.world(),target,existing) || !desired.canPlaceAt(batch.world(),target))return false;
        if(existing.hasBlockEntity()) {FactoryNodeState current=batch.node(target);if(current==null || !FactoryCellCodec.empty(current))return false;}
        String material=Registries.ITEM.getId(desired.getBlock().asItem()).toString();
        String returned=Registries.ITEM.getId(existing.getBlock().asItem()).toString();
        int amount=materialCount(desired),returnedAmount=materialCount(existing);
        var after=FactorySession.copy(node.items);
        if(!FactorySession.remove(after,FactoryProduction.INPUT,material,amount)
                || FactorySession.insert(after,FactoryProduction.OUTPUT,new ItemStack(existing.getBlock().asItem()),returnedAmount,64)!=returnedAmount
                || !batch.spendEnergy(builder,ENERGY))return false;
        batch.replaceCell(target,desired,placedNode(desired,configuration));node.items=after;
        FactoryStatistics.record(batch,"item",Map.of(returned,returnedAmount),Map.of(material,amount));return true;
    }
    private static FactoryNodeState placedNode(BlockState desired,FactoryBlueprint.Configuration configuration) {
        if(!(desired.getBlock() instanceof FactoryNodeBlock))return null;
        var placed=new FactoryNodeState();placed.recipe=configuration.recipe();placed.filter=configuration.filter();
        placed.conditionItem=configuration.conditionItem();placed.conditionBelow=configuration.conditionBelow();
        if(!configuration.ports().equals(FactoryBlueprint.Ports.DEFAULT))placed.data.add("ports",ports(configuration.ports()));
        return placed;
    }
    private static boolean hasBlueprint(FactoryNodeState node) {
        for(int slot:FactoryProduction.AUX)if(node.items.get(slot).isOf(FactoryContent.ITEMS.get("blueprint")))return true;
        return false;
    }
    private static boolean dismantle(FactorySession.Batch batch,BlockPos builder,FactoryNodeState node,BlockPos target,
                                     BlockState existing,BlockState desired) {
        if(!existing.equals(desired))return false;
        if(existing.hasBlockEntity()) { FactoryNodeState current=batch.node(target); if(current==null || !FactoryCellCodec.empty(current))return false; }
        int amount=materialCount(existing);
        var after=FactorySession.copy(node.items);
        if(FactorySession.insert(after,FactoryProduction.OUTPUT,new ItemStack(existing.getBlock().asItem()),amount,64)!=amount
                || !batch.spendEnergy(builder,ENERGY))return false;
        batch.replaceCell(target,Blocks.AIR.getDefaultState(),null);node.items=after;
        FactoryStatistics.record(batch,"item",Map.of(Registries.ITEM.getId(existing.getBlock().asItem()).toString(),amount),Map.of());return true;
    }
    private static boolean repair(FactorySession.Batch batch,BlockPos builder,FactoryNodeState node,BlockPos target,
                                  BlockState existing,BlockState desired) {
        if(!existing.equals(desired))return false;
        FactoryNodeState damaged=batch.node(target);
        if(damaged==null || FactoryDefense.damage(damaged)==0)return false;
        var after=FactorySession.copy(node.items);
        if(!FactorySession.remove(after,FactoryProduction.INPUT,"genesis:repair_pack",1) || !batch.spendEnergy(builder,ENERGY))return false;
        if(FactoryDefense.repair(damaged,REPAIR_AMOUNT)==0)throw new IllegalStateException("Repair changed after preflight");
        node.items=after;FactoryStatistics.record(batch,"item",Map.of(),Map.of("genesis:repair_pack",1));return true;
    }
    private static boolean served(FactorySession.Batch batch,BlockPos builder,BlockPos target) {
        if(Math.max(Math.max(Math.abs((long)builder.getX()-target.getX()),Math.abs((long)builder.getY()-target.getY())),Math.abs((long)builder.getZ()-target.getZ()))<=LOCAL_RADIUS)return true;
        var network=FactoryRobotNetwork.near(batch,builder);
        return network!=null && network.covers(target);
    }

    public static void validate(JsonObject module) {decode(module);}
    private static Plan decode(JsonObject module) {
        if(module==null || !module.keySet().equals(Set.of("version","origin","turns","mode","cells"))
                || FactoryNodeState.integer(module,"version")!=1 || !module.get("cells").isJsonArray())throw new IllegalArgumentException("Invalid blueprint schema");
        String mode=FactoryNodeState.string(module,"mode");if(!MODES.contains(mode))throw new IllegalArgumentException("Invalid construction mode");
        String origin=FactoryNodeState.string(module,"origin");if(!origin.startsWith("cell/"))throw new IllegalArgumentException("Invalid blueprint origin");
        BlockPos position=FactorySession.position(origin);
        int turns=(int)FactoryModuleData.integer(module,"turns",0,3);
        if(module.getAsJsonArray("cells").size()>FactoryBlueprint.MAX_CELLS)throw new IllegalArgumentException("Oversized blueprint");
        var cells=new ArrayList<FactoryBlueprint.Cell>();
        for(var entry:module.getAsJsonArray("cells")) {
            if(!entry.isJsonObject())throw new IllegalArgumentException("Invalid blueprint cell");var cell=entry.getAsJsonObject();
            if(!cell.keySet().equals(Set.of("x","y","z","block","properties","recipe","filter","conditionItem","conditionBelow","ports"))
                    || !cell.get("properties").isJsonObject())throw new IllegalArgumentException("Invalid blueprint cell schema");
            var properties=new TreeMap<String,String>();for(var property:cell.getAsJsonObject("properties").entrySet())properties.put(property.getKey(),FactoryNodeState.string(cell.getAsJsonObject("properties"),property.getKey()));
            var offset=new FactoryBlueprint.Offset(signed(cell,"x"),signed(cell,"y"),signed(cell,"z"));
            var config=new FactoryBlueprint.Configuration(FactoryNodeState.string(cell,"recipe"),FactoryNodeState.string(cell,"filter"),
                    FactoryNodeState.string(cell,"conditionItem"),(int)FactoryModuleData.integer(cell,"conditionBelow",0,1_000_000),ports(cell.getAsJsonObject("ports")));
            var value=new FactoryBlueprint.Cell(offset,FactoryNodeState.string(cell,"block"),properties,config);block(value);cells.add(value);
        }
        return new Plan(new FactoryBlueprint(cells),position,turns,mode);
    }
    private static int signed(JsonObject object,String key) {return (int)FactoryModuleData.integer(object,key,-FactoryBlueprint.MAX_OFFSET,FactoryBlueprint.MAX_OFFSET);}
    private static JsonObject encode(Plan plan) {
        var module=new JsonObject();module.addProperty("version",1);module.addProperty("origin",FactorySession.key("cell",plan.origin));
        module.addProperty("turns",plan.turns);module.addProperty("mode",plan.mode);var cells=new JsonArray();
        for(var value:plan.blueprint.cells()) {
            var cell=new JsonObject();cell.addProperty("x",value.offset().x());cell.addProperty("y",value.offset().y());cell.addProperty("z",value.offset().z());
            cell.addProperty("block",value.block());var properties=new JsonObject();value.properties().forEach(properties::addProperty);cell.add("properties",properties);
            cell.addProperty("recipe",value.configuration().recipe());cell.addProperty("filter",value.configuration().filter());
            cell.addProperty("conditionItem",value.configuration().conditionItem());cell.addProperty("conditionBelow",value.configuration().conditionBelow());
            cell.add("ports",ports(value.configuration().ports()));cells.add(cell);
        }
        module.add("cells",cells);return module;
    }
    private static FactoryBlueprint.Ports ports(JsonObject config) {
        if(config==null)throw new IllegalArgumentException("Missing blueprint ports");FactoryPorts.validate(config);
        var reserve=new TreeMap<String,Integer>();var request=new TreeMap<String,Integer>();
        for(var entry:config.getAsJsonObject("reserve").entrySet())reserve.put(entry.getKey(),entry.getValue().getAsInt());
        for(var entry:config.getAsJsonObject("request").entrySet())request.put(entry.getKey(),entry.getValue().getAsInt());
        return new FactoryBlueprint.Ports(config.get("slots").getAsInt(),reserve,request,FactoryNodeState.string(config,"priority"),
                FactoryNodeState.string(config,"splitItem"),FactoryNodeState.string(config,"input"),FactoryNodeState.string(config,"output"));
    }
    private static JsonObject ports(FactoryBlueprint.Ports ports) {
        var result=FactoryPorts.defaults();result.addProperty("slots",ports.slots());result.addProperty("priority",ports.priority());
        result.addProperty("splitItem",ports.splitItem());result.addProperty("input",ports.input());result.addProperty("output",ports.output());
        ports.reserve().forEach(result.getAsJsonObject("reserve")::addProperty);ports.request().forEach(result.getAsJsonObject("request")::addProperty);return result;
    }
    private static BlockState block(FactoryBlueprint.Cell cell) {
        Identifier id=Identifier.tryParse(cell.block());if(id==null || !Registries.BLOCK.containsId(id))throw new IllegalArgumentException("Unknown blueprint block");
        BlockState state=Registries.BLOCK.get(id).getDefaultState();
        for(var entry:cell.properties().entrySet()) {
            Property<?> property=state.getBlock().getStateManager().getProperty(entry.getKey());
            if(property==null)throw new IllegalArgumentException("Unknown blueprint property");state=property(state,property,entry.getValue());
        }
        return state;
    }
    private static <T extends Comparable<T>> BlockState property(BlockState state,Property<T> property,String value) {
        return state.with(property,property.parse(value).orElseThrow(()->new IllegalArgumentException("Invalid blueprint property value")));
    }
    private static <T extends Comparable<T>> String propertyName(Property<T> property,Comparable<?> value) {return property.name((T)value);}
    static boolean supported(ServerWorld world,BlockPos pos,BlockState state) {
        return !state.isAir() && state.getFluidState().isEmpty() && state.getBlock().asItem()!=Items.AIR
                && (state.getBlock() instanceof FactoryNodeBlock || Registries.BLOCK.getId(state.getBlock()).getNamespace().equals("minecraft")
                    && INERT_CLASSES.contains(state.getBlock().getClass()) && !state.hasBlockEntity() && state.isFullCube(world,pos))
                && state.getHardness(world,pos)>=0;
    }
    /** Composite solid states cost the same number of physical placement items they contain. */
    private static int materialCount(BlockState state) {
        if(state.getBlock() instanceof SlabBlock && state.get(SlabBlock.TYPE)==SlabType.DOUBLE)return 2;
        return 1;
    }
    private static BlockRotation rotation(int turns) {return switch(turns) {case 1->BlockRotation.CLOCKWISE_90;case 2->BlockRotation.CLOCKWISE_180;case 3->BlockRotation.COUNTERCLOCKWISE_90;default->BlockRotation.NONE;};}

    /** Capturing never changes the selected world blocks or copies their economic state. */
    public static void capture(FactorySession session,ServerWorld world,BlockPos builder,BlockPos first,BlockPos second) throws IOException {
        BlockPos minimum=new BlockPos(Math.min(first.getX(),second.getX()),Math.min(first.getY(),second.getY()),Math.min(first.getZ(),second.getZ()));
        BlockPos maximum=new BlockPos(Math.max(first.getX(),second.getX()),Math.max(first.getY(),second.getY()),Math.max(first.getZ(),second.getZ()));
        long dx=(long)maximum.getX()-minimum.getX(),dy=(long)maximum.getY()-minimum.getY(),dz=(long)maximum.getZ()-minimum.getZ();
        if(dx>16 || dy>16 || dz>16 || (dx+1)*(dy+1)*(dz+1)>FactoryBlueprint.MAX_CELLS)
            throw new IllegalArgumentException("Select at most 64 cells and 16 blocks along any axis");
        var cells=new ArrayList<FactoryBlueprint.Cell>();
        for(BlockPos target:BlockPos.iterate(minimum,maximum)) {
            if(!world.isChunkLoaded(target) || WorldMutationProtection.isProtected(world,target) || LiveInventoryProtection.isBound(world,target))throw new IllegalArgumentException("Blueprint cell is not available");
            BlockState state=world.getBlockState(target);if(state.isAir())continue;
            if(!supported(world,target,state))throw new IllegalArgumentException("Blueprint supports ordinary solid blocks and Genesis factory machines");
            var config=FactoryBlueprint.Configuration.EMPTY;
            if(state.getBlock() instanceof FactoryNodeBlock) {
                if(!(world.getBlockEntity(target) instanceof FactoryNodeEntity entity) || WorldMutationProtection.isProtected(world,target))throw new IllegalArgumentException("Blueprint machine unavailable");
                var node=entity.snapshot();config=new FactoryBlueprint.Configuration(node.recipe,node.filter,node.conditionItem,node.conditionBelow,
                        node.data.has("ports")?ports(node.data.getAsJsonObject("ports")):FactoryBlueprint.Ports.DEFAULT);
            }
            var properties=new TreeMap<String,String>();for(var entry:state.getEntries().entrySet())properties.put(entry.getKey().getName(),propertyName(entry.getKey(),entry.getValue()));
            cells.add(new FactoryBlueprint.Cell(new FactoryBlueprint.Offset(target.getX()-minimum.getX(),target.getY()-minimum.getY(),target.getZ()-minimum.getZ()),Registries.BLOCK.getId(state.getBlock()).toString(),properties,config));
        }
        var plan=new Plan(new FactoryBlueprint(cells),minimum,0,"off");
        configure(session,world,builder,node->node.data.add(MODULE,encode(plan)));
    }
    public static void place(FactorySession session,ServerWorld world,BlockPos builder,BlockPos origin,int turns) throws IOException {
        if(turns<0 || turns>3)throw new IllegalArgumentException("Rotation must be 0..3");
        configure(session,world,builder,node->{Plan previous=decode(node.data.getAsJsonObject(MODULE));node.data.add(MODULE,encode(new Plan(previous.blueprint,origin,turns,"build")));});
    }
    public static void mode(FactorySession session,ServerWorld world,BlockPos builder,String mode) throws IOException {
        if(!MODES.contains(mode))throw new IllegalArgumentException("Modes: build, repair, remove, upgrade, off");
        configure(session,world,builder,node->{Plan previous=decode(node.data.getAsJsonObject(MODULE));node.data.add(MODULE,encode(new Plan(previous.blueprint,previous.origin,previous.turns,mode)));});
    }
    public static void copy(FactorySession session,ServerWorld world,BlockPos source,BlockPos target) throws IOException {
        Plan plan=sourcePlan(world,source);
        configure(session,world,target,node->node.data.add(MODULE,encode(new Plan(plan.blueprint,target.offset(world.getBlockState(target).get(FactoryNodeBlock.FACING)),0,"off"))));
    }
    /** The physical paid item stores only reusable instructions, never stock, charge, identity or world coordinates. */
    public static void exportToStack(ServerWorld world,BlockPos builder,ItemStack item) {
        requireBlueprint(item);String value=portable(sourcePlan(world,builder).blueprint).toString();
        if(value.length()>FactoryModuleData.MAX_CHARS)throw new IllegalArgumentException("Portable blueprint exceeds 32 KiB");
        NbtComponent.set(DataComponentTypes.CUSTOM_DATA,item,root->root.putString(ITEM_DATA,value));
    }
    public static void importFromStack(FactorySession session,ServerWorld world,BlockPos builder,ItemStack item)throws IOException {
        var blueprint=readPortable(item);
        configure(session,world,builder,node->node.data.add(MODULE,encode(new Plan(blueprint,builder.offset(world.getBlockState(builder).get(FactoryNodeBlock.FACING)),0,"off"))));
    }
    private static Plan sourcePlan(ServerWorld world,BlockPos source) {
        if(!FactorySession.neighborhoodLoaded(world,source) || WorldMutationProtection.isProtected(world,source)
                || LiveInventoryProtection.isBound(world,source) || !FactoryContent.kind(world.getBlockState(source)).equals("blueprint_builder")
                || !(world.getBlockEntity(source) instanceof FactoryNodeEntity entity))throw new IllegalArgumentException("Blueprint source unavailable");
        return decode(entity.snapshot().data.getAsJsonObject(MODULE));
    }
    private static void requireBlueprint(ItemStack item) {
        if(item==null || item.getCount()!=1 || !item.isOf(FactoryContent.ITEMS.get("blueprint")))throw new IllegalArgumentException("Hold one crafted blueprint in the main hand");
    }
    private static JsonObject portable(FactoryBlueprint blueprint) {
        var result=new JsonObject();result.addProperty("version",1);
        result.add("cells",encode(new Plan(blueprint,BlockPos.ORIGIN,0,"off")).getAsJsonArray("cells"));return result;
    }
    private static FactoryBlueprint readPortable(ItemStack item) {
        requireBlueprint(item);var root=item.getOrDefault(DataComponentTypes.CUSTOM_DATA,NbtComponent.DEFAULT).getNbt();
        if(!root.contains(ITEM_DATA,NbtElement.STRING_TYPE))throw new IllegalArgumentException("This blueprint has no captured plan");
        String value=root.getString(ITEM_DATA);
        if(value.length()>FactoryModuleData.MAX_CHARS)throw new IllegalArgumentException("Portable blueprint exceeds 32 KiB");
        try {
            var saved=JsonParser.parseString(value).getAsJsonObject();
            if(!saved.keySet().equals(Set.of("version","cells")) || FactoryNodeState.integer(saved,"version")!=1)throw new IllegalArgumentException("Invalid portable blueprint schema");
            var module=saved;module.addProperty("origin",FactorySession.key("cell",BlockPos.ORIGIN));module.addProperty("turns",0);module.addProperty("mode","off");
            var data=new JsonObject();data.add(MODULE,module);FactoryModuleData.validate(data);
            var blueprint=decode(module).blueprint;
            if(!portable(blueprint).toString().equals(value))throw new IllegalArgumentException("Noncanonical portable blueprint");
            return blueprint;
        }catch(RuntimeException error){throw new IllegalArgumentException("Invalid portable blueprint",error);}
    }
    private static ItemStack heldBlueprint(ServerCommandSource source) {
        if(!(source.getEntity() instanceof PlayerEntity player) || player.isSpectator())throw new IllegalArgumentException("A non-spectator player holding a blueprint is required");
        ItemStack item=player.getMainHandStack();requireBlueprint(item);return item;
    }
    private static void configure(FactorySession session,ServerWorld world,BlockPos builder,java.util.function.Consumer<FactoryNodeState> operation) throws IOException {
        if(!world.isChunkLoaded(builder) || !FactoryContent.kind(world.getBlockState(builder)).equals("blueprint_builder"))throw new IllegalArgumentException("Expected a loaded blueprint builder");
        session.configure(builder,node->{operation.accept(node);node.cursor=0;node.job="";node.readyAt=0;});
    }
    @FunctionalInterface private interface Command {void run()throws Exception;}
    private static int execute(ServerCommandSource source,Command command) {
        try {command.run();source.sendFeedback(()->Text.literal("Factory blueprint updated. Construction uses real materials and power."),false);return 1;}
        catch(Exception error){source.sendError(Text.literal("Factory blueprint: "+error.getMessage()));return 0;}
    }
    static void requireAccess(ServerCommandSource source,boolean administrator,BlockPos...builders) {
        if(administrator)return;
        if(!(source.getEntity() instanceof PlayerEntity player) || player.isSpectator())throw new IllegalArgumentException("A nearby non-spectator player is required");
        for(BlockPos builder:builders)if(player.squaredDistanceTo(Vec3d.ofCenter(builder))>64)throw new IllegalArgumentException("Stand within eight blocks of each builder");
    }
    private static boolean captureNearby(BlockPos builder,BlockPos pos) {
        return Math.abs((long)builder.getX()-pos.getX())<=16 && Math.abs((long)builder.getY()-pos.getY())<=16 && Math.abs((long)builder.getZ()-pos.getZ())<=16;
    }
    private static LiteralArgumentBuilder<ServerCommandSource> commands(boolean administrator) {
        var root=literal("blueprint");
        root.then(literal("capture").then(argument("builder",BlockPosArgumentType.blockPos()).then(argument("from",BlockPosArgumentType.blockPos()).then(argument("to",BlockPosArgumentType.blockPos()).executes(c->execute(c.getSource(),()->{
            var source=c.getSource();BlockPos builder=BlockPosArgumentType.getLoadedBlockPos(c,"builder"),from=BlockPosArgumentType.getLoadedBlockPos(c,"from"),to=BlockPosArgumentType.getLoadedBlockPos(c,"to");
            requireAccess(source,administrator,builder);
            if(!administrator && (!captureNearby(builder,from)||!captureNearby(builder,to)))throw new IllegalArgumentException("Capture within sixteen blocks of the builder");
            capture(FactoryRuntime.session(source.getWorld()),source.getWorld(),builder,from,to);
        }))))));
        root.then(literal("place").then(argument("builder",BlockPosArgumentType.blockPos()).then(argument("origin",BlockPosArgumentType.blockPos()).then(argument("turns",IntegerArgumentType.integer(0,3)).executes(c->execute(c.getSource(),()->{
            var source=c.getSource();BlockPos builder=BlockPosArgumentType.getLoadedBlockPos(c,"builder");requireAccess(source,administrator,builder);
            place(FactoryRuntime.session(source.getWorld()),source.getWorld(),builder,BlockPosArgumentType.getLoadedBlockPos(c,"origin"),IntegerArgumentType.getInteger(c,"turns"));
        }))))));
        root.then(literal("mode").then(argument("builder",BlockPosArgumentType.blockPos()).then(argument("mode",StringArgumentType.word()).executes(c->execute(c.getSource(),()->{
            var source=c.getSource();BlockPos builder=BlockPosArgumentType.getLoadedBlockPos(c,"builder");requireAccess(source,administrator,builder);
            mode(FactoryRuntime.session(source.getWorld()),source.getWorld(),builder,StringArgumentType.getString(c,"mode"));
        })))));
        root.then(literal("copy").then(argument("source",BlockPosArgumentType.blockPos()).then(argument("target",BlockPosArgumentType.blockPos()).executes(c->execute(c.getSource(),()->{
            var source=c.getSource();BlockPos first=BlockPosArgumentType.getLoadedBlockPos(c,"source"),second=BlockPosArgumentType.getLoadedBlockPos(c,"target");requireAccess(source,administrator,first,second);
            copy(FactoryRuntime.session(source.getWorld()),source.getWorld(),first,second);
        })))));
        root.then(literal("export").then(argument("builder",BlockPosArgumentType.blockPos()).executes(c->execute(c.getSource(),()->{
            var source=c.getSource();BlockPos builder=BlockPosArgumentType.getLoadedBlockPos(c,"builder");requireAccess(source,administrator,builder);
            exportToStack(source.getWorld(),builder,heldBlueprint(source));((PlayerEntity)source.getEntity()).getInventory().markDirty();
            ((PlayerEntity)source.getEntity()).currentScreenHandler.sendContentUpdates();
        }))));
        root.then(literal("import").then(argument("builder",BlockPosArgumentType.blockPos()).executes(c->execute(c.getSource(),()->{
            var source=c.getSource();BlockPos builder=BlockPosArgumentType.getLoadedBlockPos(c,"builder");requireAccess(source,administrator,builder);
            importFromStack(FactoryRuntime.session(source.getWorld()),source.getWorld(),builder,heldBlueprint(source));
        }))));
        return root;
    }
    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher,registries,environment)->{
            dispatcher.register(literal("factory").then(commands(false)));
            dispatcher.register(literal("genesis").requires(source->source.hasPermissionLevel(2)).then(literal("factory").then(commands(true))));
        });
    }
}
