package dev.genesis.fabric.factory.rail;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.core.factory.rail.RailTopology.Cell;
import dev.genesis.core.factory.rail.RailWait;
import dev.genesis.fabric.factory.FactoryNodeState;
import net.minecraft.util.math.BlockPos;

import java.util.*;

/** Station-owned control metadata only. Native minecart inventories and entity NBT never enter this WAL. */
public final class RailState {
    public static final int MAX_STOPS = 16, MAX_CARS = 4;
    public String engine = "";
    public List<String> cars = List.of();
    public List<Stop> stops = List.of();
    public int stopIndex, stationLimit = 1;
    public boolean paused = true, atStop;
    public long arrivedAt, cargoChangedAt;
    public String cargoSignature = "";
    public Permit permit;
    public record Stop(BlockPos station, String identity, RailWait waitCondition) {
        public Stop { station = station.toImmutable(); uuid(identity); Objects.requireNonNull(waitCondition); }
    }
    public record Permit(String engine, String destination, int stopIndex, List<Cell> route,
                         List<String> order, List<Integer> offsets, List<Integer> progress) {
        public Permit {
            uuid(engine); uuid(destination);
            route = List.copyOf(route); order = List.copyOf(order); offsets = List.copyOf(offsets); progress = List.copyOf(progress);
            if (stopIndex < 0 || stopIndex >= MAX_STOPS || route.size() < 1 || route.size() > 256
                    || new HashSet<>(route).size() != route.size() || order.isEmpty() || order.size() > MAX_CARS + 1
                    || new HashSet<>(order).size() != order.size() || !order.contains(engine)
                    || offsets.size() != order.size() || progress.size() != order.size() || offsets.getFirst() != 0)
                throw new IllegalArgumentException("Invalid rail permit");
            order.forEach(RailState::uuid);
            for (int i = 0; i < order.size(); i++) {
                if (offsets.get(i) < 0 || offsets.get(i) > 24 || progress.get(i) < 0 || progress.get(i) >= route.size()
                        || i > 0 && offsets.get(i) <= offsets.get(i - 1)) throw new IllegalArgumentException("Invalid rail progress");
            }
        }
        public Permit progress(List<Integer> values) { return new Permit(engine, destination, stopIndex, route, order, offsets, values); }
    }
    public List<String> members() {
        if (engine.isEmpty()) return List.of();
        var result = new ArrayList<String>(); result.add(engine); result.addAll(cars); return List.copyOf(result);
    }
    public JsonObject encode() {
        validate(); var json = new JsonObject(); json.addProperty("version", 1);
        json.addProperty("engine", engine); json.add("cars", strings(cars)); json.addProperty("paused", paused); json.addProperty("atStop", atStop);
        json.addProperty("stopIndex", stopIndex); json.addProperty("stationLimit", stationLimit);
        json.addProperty("arrivedAt", arrivedAt); json.addProperty("cargoChangedAt", cargoChangedAt); json.addProperty("cargoSignature", cargoSignature);
        var schedule = new JsonArray();
        for (Stop stop : stops) {
            var next = new JsonObject(); next.addProperty("station", cell(cell(stop.station()))); next.addProperty("identity", stop.identity());
            next.addProperty("wait", stop.waitCondition().kind().name()); next.addProperty("threshold", stop.waitCondition().threshold()); next.addProperty("item", stop.waitCondition().item()); schedule.add(next);
        }
        json.add("stops", schedule);
        if (permit != null) {
            var paid = new JsonObject(); paid.addProperty("engine", permit.engine()); paid.addProperty("destination", permit.destination());
            paid.addProperty("stopIndex", permit.stopIndex()); paid.add("route", strings(permit.route().stream().map(RailState::cell).toList()));
            paid.add("order", strings(permit.order())); paid.add("offsets", integers(permit.offsets())); paid.add("progress", integers(permit.progress())); json.add("permit", paid);
        }
        return json;
    }
    public static RailState read(FactoryNodeState node) {
        if (!node.data.has("rail")) return new RailState();
        return decode(node.data.getAsJsonObject("rail"));
    }
    public static RailState decode(JsonObject json) {
        var fields = new HashSet<>(Set.of("version", "engine", "cars", "paused", "atStop", "stopIndex", "stationLimit", "arrivedAt", "cargoChangedAt", "cargoSignature", "stops"));
        if (json.has("permit")) fields.add("permit"); keys(json, fields);
        if (number(json, "version") != 1) throw new IllegalArgumentException("Unsupported rail state");
        var state = new RailState(); state.engine = text(json, "engine"); state.cars = strings(json.getAsJsonArray("cars"));
        if (!json.get("paused").isJsonPrimitive() || !json.get("paused").getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Invalid rail pause");
        if (!json.get("atStop").isJsonPrimitive() || !json.get("atStop").getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("Invalid rail docking state");
        state.paused = json.get("paused").getAsBoolean(); state.atStop = json.get("atStop").getAsBoolean(); state.stopIndex = Math.toIntExact(number(json, "stopIndex"));
        state.stationLimit = Math.toIntExact(number(json, "stationLimit")); state.arrivedAt = number(json, "arrivedAt");
        state.cargoChangedAt = number(json, "cargoChangedAt"); state.cargoSignature = text(json, "cargoSignature");
        var stops = new ArrayList<Stop>();
        for (var value : json.getAsJsonArray("stops")) {
            var stop = value.getAsJsonObject(); keys(stop, Set.of("station", "identity", "wait", "threshold", "item"));
            stops.add(new Stop(pos(cell(text(stop, "station"))), text(stop, "identity"),
                    new RailWait(RailWait.Kind.valueOf(text(stop, "wait")), Math.toIntExact(number(stop, "threshold")), text(stop, "item"))));
        }
        state.stops = List.copyOf(stops);
        if (json.has("permit")) {
            var paid = json.getAsJsonObject("permit"); keys(paid, Set.of("engine", "destination", "stopIndex", "route", "order", "offsets", "progress"));
            state.permit = new Permit(text(paid, "engine"), text(paid, "destination"), Math.toIntExact(number(paid, "stopIndex")),
                    strings(paid.getAsJsonArray("route")).stream().map(RailState::cell).toList(), strings(paid.getAsJsonArray("order")),
                    numbers(paid.getAsJsonArray("offsets")), numbers(paid.getAsJsonArray("progress")));
        }
        state.validate(); return state;
    }
    public void write(FactoryNodeState node) { node.data.add("rail", encode()); }
    private void validate() {
        if (!engine.isEmpty()) uuid(engine);
        if (cars.size() > MAX_CARS || cars.contains(engine) || new HashSet<>(cars).size() != cars.size()
                || engine.isEmpty() && !cars.isEmpty() || stops.size() > MAX_STOPS || stopIndex < 0 || stopIndex >= Math.max(1, stops.size())
                || stationLimit < 1 || stationLimit > 4 || arrivedAt < 0 || cargoChangedAt < 0
                || cargoSignature == null || cargoSignature.length() > 64) throw new IllegalArgumentException("Invalid station state");
        cars.forEach(RailState::uuid);
        if (permit != null && (atStop || !permit.engine().equals(engine) || permit.stopIndex() != stopIndex || stops.isEmpty()
                || !permit.destination().equals(stops.get(stopIndex).identity())
                || !new HashSet<>(permit.order()).equals(new HashSet<>(members())))) throw new IllegalArgumentException("Rail permit no longer matches its bound train/schedule");
    }
    public static Cell cell(BlockPos pos) { return new Cell(pos.getX(), pos.getY(), pos.getZ()); }
    public static BlockPos pos(Cell cell) { return new BlockPos(cell.x(), cell.y(), cell.z()); }
    public static String cell(Cell cell) { return cell.x() + "," + cell.y() + "," + cell.z(); }
    private static Cell cell(String encoded) {
        if (!encoded.matches("-?(0|[1-9][0-9]*),-?(0|[1-9][0-9]*),-?(0|[1-9][0-9]*)")) throw new IllegalArgumentException("Invalid rail position");
        String[] values = encoded.split(","); var cell = new Cell(Integer.parseInt(values[0]), Integer.parseInt(values[1]), Integer.parseInt(values[2]));
        if (Math.abs((long) cell.x()) > 30_000_000 || Math.abs((long) cell.z()) > 30_000_000 || Math.abs((long) cell.y()) > 4096) throw new IllegalArgumentException("Rail position out of bounds");
        return cell;
    }
    private static void uuid(String value) { if (!UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException("Noncanonical train identity"); }
    private static String text(JsonObject object, String key) { return FactoryNodeState.string(object, key); }
    private static long number(JsonObject object, String key) { return FactoryNodeState.integer(object, key); }
    private static void keys(JsonObject object, Set<String> expected) { if (!object.keySet().equals(expected)) throw new IllegalArgumentException("Unknown rail metadata"); }
    private static JsonArray strings(List<String> values) { var result = new JsonArray(); values.forEach(result::add); return result; }
    private static List<String> strings(JsonArray values) {
        var result = new ArrayList<String>(); for (var value : values) {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("Invalid rail string"); result.add(value.getAsString());
        } return List.copyOf(result);
    }
    private static JsonArray integers(List<Integer> values) { var result = new JsonArray(); values.forEach(result::add); return result; }
    private static List<Integer> numbers(JsonArray values) {
        var result = new ArrayList<Integer>(); for (var value : values) {
            var wrapped = new JsonObject(); wrapped.add("n", value); result.add(Math.toIntExact(number(wrapped, "n")));
        } return List.copyOf(result);
    }
}
