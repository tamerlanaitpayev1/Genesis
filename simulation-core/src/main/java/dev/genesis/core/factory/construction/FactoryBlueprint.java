package dev.genesis.core.factory.construction;

import java.util.*;
import java.util.regex.Pattern;

/** Resource-free construction instructions. No saved inventory, identity, work or energy can enter a copy. */
public record FactoryBlueprint(List<Cell> cells) {
    public static final int MAX_CELLS = 64, MAX_OFFSET = 16;
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]+:[a-z0-9/._-]+");
    public record Offset(int x, int y, int z) {
        public Offset { if (Math.abs((long)x) > MAX_OFFSET || Math.abs((long)y) > MAX_OFFSET || Math.abs((long)z) > MAX_OFFSET) throw new IllegalArgumentException("Blueprint exceeds its bounds"); }
        public Offset rotate(int turns) {
            return switch (Math.floorMod(turns, 4)) { case 1 -> new Offset(-z,y,x); case 2 -> new Offset(-x,y,-z); case 3 -> new Offset(z,y,-x); default -> this; };
        }
    }
    public record Ports(int slots, Map<String,Integer> reserve, Map<String,Integer> request,
                        String priority,String splitItem,String input,String output) {
        public static final Ports DEFAULT=new Ports(27,Map.of(),Map.of(),"none","","back","front");
        public Ports {
            if(slots<0 || slots>27 || !Set.of("none","left","right").contains(priority))throw new IllegalArgumentException("Invalid blueprint ports");
            if(!splitItem.isEmpty())id(splitItem);
            for(String side:List.of(input,output))if(!Set.of("front","back","left","right","up","down").contains(side))throw new IllegalArgumentException("Invalid blueprint side");
            if(input.equals(output))throw new IllegalArgumentException("Blueprint input and output coincide");
            reserve=quotas(reserve);request=quotas(request);
        }
    }
    public record Configuration(String recipe, String filter, String conditionItem, int conditionBelow, Ports ports) {
        public static final Configuration EMPTY = new Configuration("", "", "", 0);
        public Configuration(String recipe,String filter,String conditionItem,int conditionBelow) {this(recipe,filter,conditionItem,conditionBelow,Ports.DEFAULT);}
        public Configuration {
            Objects.requireNonNull(ports);
            for (String value : List.of(recipe, filter, conditionItem)) if (!value.isEmpty()) id(value);
            if (conditionBelow < 0 || conditionBelow > 1_000_000) throw new IllegalArgumentException("Invalid blueprint condition");
        }
    }
    private static Map<String,Integer> quotas(Map<String,Integer> supplied) {
        if(supplied==null || supplied.size()>32)throw new IllegalArgumentException("Invalid blueprint quotas");
        var result=new TreeMap<String,Integer>();supplied.forEach((key,value)->{id(key);if(value==null || value<0 || value>1728)throw new IllegalArgumentException("Invalid blueprint quota");result.put(key,value);});
        return Collections.unmodifiableMap(result);
    }
    public record Cell(Offset offset, String block, Map<String,String> properties, Configuration configuration) {
        public Cell {
            Objects.requireNonNull(offset); id(block); Objects.requireNonNull(configuration);
            if (block.equals("minecraft:air") || properties == null || properties.size() > 16) throw new IllegalArgumentException("Invalid blueprint block");
            var copy = new TreeMap<String,String>();
            properties.forEach((key,value) -> {
                if (key == null || value == null || !key.matches("[a-z0-9_]{1,64}") || !value.matches("[a-z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid block property");
                copy.put(key,value);
            });
            properties = Collections.unmodifiableMap(copy);
        }
    }
    public FactoryBlueprint {
        Objects.requireNonNull(cells);
        if (cells.isEmpty() || cells.size() > MAX_CELLS) throw new IllegalArgumentException("Blueprint must contain 1..64 cells");
        var offsets = new HashSet<Offset>();
        for (var cell : cells) if (cell == null || !offsets.add(cell.offset())) throw new IllegalArgumentException("Duplicate blueprint position");
        cells = cells.stream().sorted(Comparator.comparingInt((Cell cell)->cell.offset().y())
                .thenComparingInt(cell->cell.offset().x()).thenComparingInt(cell->cell.offset().z())).toList();
    }
    private static void id(String id) { if (id == null || id.length() > 160 || !ID.matcher(id).matches()) throw new IllegalArgumentException("Invalid blueprint identifier"); }
}
