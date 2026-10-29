package dev.genesis.fabric.factory;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.*;
import net.minecraft.inventory.Inventories;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SidedInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.StringNbtReader;
import net.minecraft.recipe.RecipeType;
import net.minecraft.recipe.input.SingleStackRecipeInput;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/** Exact, explicitly supported vanilla block inventories. Double chests expose each physical half separately. */
public final class FactoryVanillaInventory {
    private static final Map<String,Integer> TYPES=Map.of("minecraft:chest",27,"minecraft:trapped_chest",27,
            "minecraft:hopper",5,"minecraft:dispenser",9,"minecraft:dropper",9,"minecraft:shulker_box",27,
            "minecraft:furnace",3,"minecraft:blast_furnace",3,"minecraft:smoker",3);
    public record Snapshot(BlockState block,String type,int size,String nbt) { }
    private FactoryVanillaInventory() { }

    public static boolean supported(BlockEntity entity) {
        if(!(entity instanceof Inventory inventory))return false;
        String id=Registries.BLOCK_ENTITY_TYPE.getId(entity.getType()).toString();
        if(TYPES.getOrDefault(id,0)!=inventory.size())return false;
        // Exact native classes only. Another mod cannot acquire the vanilla whitelist through inheritance.
        return entity.getClass()==ChestBlockEntity.class || entity.getClass()==TrappedChestBlockEntity.class
                || entity.getClass()==HopperBlockEntity.class || entity.getClass()==DispenserBlockEntity.class
                || entity.getClass()==DropperBlockEntity.class || entity.getClass()==ShulkerBoxBlockEntity.class
                || entity.getClass()==FurnaceBlockEntity.class || entity.getClass()==BlastFurnaceBlockEntity.class
                || entity.getClass()==SmokerBlockEntity.class;
    }
    public static Snapshot capture(ServerWorld world,BlockPos pos) {
        if(!world.isChunkLoaded(pos))return null;BlockEntity entity=world.getBlockEntity(pos);
        if(!supported(entity) || entity instanceof LootableContainerBlockEntity loot && loot.getLootTable()!=null)return null;
        Inventory inventory=(Inventory)entity;
        return new Snapshot(world.getBlockState(pos),Registries.BLOCK_ENTITY_TYPE.getId(entity.getType()).toString(),inventory.size(),
                entity.createNbtWithIdentifyingData(world.getRegistryManager()).toString());
    }
    public static DefaultedList<ItemStack> items(ServerWorld world,Snapshot snapshot) {
        var result=DefaultedList.ofSize(snapshot.size(),ItemStack.EMPTY);Inventories.readNbt(parse(snapshot.nbt()),result,world.getRegistryManager());return result;
    }
    public static Snapshot after(ServerWorld world,Snapshot original,DefaultedList<ItemStack> items) {
        if(items.size()!=original.size())throw new IllegalArgumentException("Container size changed");
        var nbt=parse(original.nbt());nbt.remove("Items");Inventories.writeNbt(nbt,items,world.getRegistryManager());
        if(original.size()==3 && !ItemStack.areItemsAndComponentsEqual(items(world,original).get(0),items.get(0))) {
            nbt.putShort("CookTime",(short)0);
            var input=new SingleStackRecipeInput(items.get(0));
            int ticks=switch(original.type()) {
                case "minecraft:blast_furnace"->world.getRecipeManager().getFirstMatch(RecipeType.BLASTING,input,world).map(recipe->recipe.value().getCookingTime()).orElse(200);
                case "minecraft:smoker"->world.getRecipeManager().getFirstMatch(RecipeType.SMOKING,input,world).map(recipe->recipe.value().getCookingTime()).orElse(200);
                default->world.getRecipeManager().getFirstMatch(RecipeType.SMELTING,input,world).map(recipe->recipe.value().getCookingTime()).orElse(200);
            };
            nbt.putShort("CookTimeTotal",(short)Math.min(Short.MAX_VALUE,ticks));
        }
        return new Snapshot(original.block(),original.type(),original.size(),nbt.toString());
    }
    public static String encode(Snapshot snapshot) {
        var value=new JsonObject();value.addProperty("version",1);value.addProperty("type",snapshot.type());value.addProperty("size",snapshot.size());
        value.addProperty("block",NbtHelper.fromBlockState(snapshot.block()).toString());value.addProperty("nbt",snapshot.nbt());
        String result=value.toString();if(result.length()>FactoryNodeState.MAX_SNAPSHOT_CHARS)throw new IllegalArgumentException("Oversized vanilla container snapshot");return result;
    }
    public static Snapshot decode(ServerWorld world,BlockPos pos,String text) {
        try {
            if(text==null || text.length()>FactoryNodeState.MAX_SNAPSHOT_CHARS)throw new IllegalArgumentException("Oversized vanilla container");
            var value=JsonParser.parseString(text).getAsJsonObject();
            if(!value.keySet().equals(Set.of("version","type","size","block","nbt")) || FactoryNodeState.integer(value,"version")!=1)throw new IllegalArgumentException("Unknown container schema");
            String type=FactoryNodeState.string(value,"type"),nbtText=FactoryNodeState.string(value,"nbt"),blockText=FactoryNodeState.string(value,"block");
            int size=Math.toIntExact(FactoryNodeState.integer(value,"size"));if(size!=TYPES.getOrDefault(type,0) || size==0)throw new IllegalArgumentException("Unsupported container size/type");
            var block=NbtHelper.toBlockState(world.getRegistryManager().getWrapperOrThrow(RegistryKeys.BLOCK),StringNbtReader.parse(blockText));
            var nbt=parse(nbtText);
            if(!pos.equals(BlockEntity.posFromNbt(nbt)) || !type.equals(nbt.getString("id")) || nbt.contains("LootTable"))throw new IllegalArgumentException("Invalid container identity or unopened loot");
            var entity=BlockEntity.createFromNbt(pos,block,nbt,world.getRegistryManager());
            if(!supported(entity) || !entity.createNbtWithIdentifyingData(world.getRegistryManager()).toString().equals(nbtText))throw new IllegalArgumentException("Noncanonical container NBT");
            var snapshot=new Snapshot(block,type,size,nbtText);
            for(var stack:items(world,snapshot))if(!stack.isEmpty() && (stack.getCount()<1 || stack.getCount()>Math.min(64,stack.getMaxCount())))throw new IllegalArgumentException("Invalid container stack");
            if(!encode(snapshot).equals(text))throw new IllegalArgumentException("Noncanonical container snapshot");return snapshot;
        }catch(Exception error){throw new IllegalArgumentException("Invalid vanilla container",error);}
    }
    public static void write(ServerWorld world,BlockPos pos,Snapshot next)throws IOException {
        var current=capture(world,pos);
        if(current==null || !current.block().equals(next.block()) || !current.type().equals(next.type()) || current.size()!=next.size())throw new IOException("Vanilla container identity changed");
        BlockEntity entity=world.getBlockEntity(pos);entity.read(parse(next.nbt()),world.getRegistryManager());entity.markDirty();
        if(!encode(capture(world,pos)).equals(encode(next)))throw new IOException("Vanilla container write did not match its journal");
    }
    public static int[] slots(ServerWorld world,BlockPos pos,Direction side) {
        if(!world.isChunkLoaded(pos) || !supported(world.getBlockEntity(pos)))return new int[0];
        Inventory inventory=(Inventory)world.getBlockEntity(pos);
        return inventory instanceof SidedInventory sided ? side==null?new int[0]:sided.getAvailableSlots(side):FactorySession.range(0,inventory.size());
    }
    public static boolean canInsert(ServerWorld world,BlockPos pos,int slot,ItemStack item,Direction side) {
        Inventory inventory=(Inventory)world.getBlockEntity(pos);
        return slot>=0 && slot<inventory.size() && inventory.isValid(slot,item)
                && (!(inventory instanceof SidedInventory sided) || side!=null && sided.canInsert(slot,item,side));
    }
    public static boolean canExtract(ServerWorld world,BlockPos pos,int slot,ItemStack item,Direction side) {
        Inventory inventory=(Inventory)world.getBlockEntity(pos);
        return slot>=0 && slot<inventory.size() && (!(inventory instanceof SidedInventory sided) || side!=null && sided.canExtract(slot,item,side));
    }
    /** Vanilla permits only one empty bucket in a furnace fuel slot, despite the item's stack limit of sixteen. */
    public static int slotCapacity(ServerWorld world,BlockPos pos,int slot,ItemStack item) {
        return slot==1 && item.isOf(Items.BUCKET) && world.getBlockEntity(pos) instanceof AbstractFurnaceBlockEntity ? 1 : 64;
    }
    public static Direction side(BlockPos from,BlockPos toward) {
        long x=(long)toward.getX()-from.getX(),y=(long)toward.getY()-from.getY(),z=(long)toward.getZ()-from.getZ();
        if(x!=0 && y==0 && z==0)return x>0?Direction.EAST:Direction.WEST;
        if(y!=0 && x==0 && z==0)return y>0?Direction.UP:Direction.DOWN;
        if(z!=0 && x==0 && y==0)return z>0?Direction.SOUTH:Direction.NORTH;
        return null;
    }
    private static NbtCompound parse(String text){try{return StringNbtReader.parse(text);}catch(Exception error){throw new IllegalArgumentException("Invalid container NBT",error);}}
}
