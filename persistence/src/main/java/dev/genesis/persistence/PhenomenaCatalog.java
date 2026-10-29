package dev.genesis.persistence;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Research/planning data only: reading a phenomenon never activates it in a simulation. */
public final class PhenomenaCatalog {
    public static final int MAX_BYTES = 1024 * 1024;
    private static final Set<String> ENTRY_FIELDS = Set.of("id", "name_ru", "domain", "category", "status",
            "onset_or_drivers", "affected_systems", "effects", "prevention_or_adaptation", "society_links",
            "time_scale", "model_limits", "sources");

    public enum Domain { HEALTH, NATURE }
    public enum Transmission { NONE, CONTACT, AIR, VECTOR, WATER_FOOD, MULTIPLE }
    public record Entry(String id, String name, Domain domain, String category, String status,
                        List<String> drivers, List<String> systems, List<String> effects,
                        List<String> adaptations, List<String> societyLinks, String timeScale,
                        String limits, List<String> sources, Transmission transmission) {
        public Entry {
            drivers = List.copyOf(drivers); systems = List.copyOf(systems); effects = List.copyOf(effects);
            adaptations = List.copyOf(adaptations); societyLinks = List.copyOf(societyLinks);
            sources = List.copyOf(sources);
        }
    }
    public record Catalog(String description, List<String> constraints, List<Entry> entries) {
        public Catalog { constraints = List.copyOf(constraints); entries = List.copyOf(entries); }
    }

    private PhenomenaCatalog() { }

    public static Catalog load(Path path) throws IOException {
        if (path == null) throw new IOException("Catalog path is required");
        try {
            byte[] bytes;
            try (var input = Files.newInputStream(path)) { bytes = input.readNBytes(MAX_BYTES + 1); }
            if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("Catalog exceeds 1 MiB");
            try (var reader = new JsonReader(new InputStreamReader(new ByteArrayInputStream(bytes),
                    StandardCharsets.UTF_8.newDecoder()))) {
                reader.setLenient(false);
                JsonElement parsed = StateStore.readUnique(reader, 0);
                if (!parsed.isJsonObject() || reader.peek() != JsonToken.END_DOCUMENT)
                    throw new IllegalArgumentException("Expected one catalog object");
                JsonObject root = parsed.getAsJsonObject();
                exactFields(root, Set.of("schema_version", "catalog_id", "description_ru", "constraints", "entries"));
                StateStore.validateShape(root.get("schema_version"), int.class, "schema_version");
                if (root.get("schema_version").getAsInt() != 1 || !text(root, "catalog_id").equals("genesis_phenomena"))
                    throw new IllegalArgumentException("Unsupported catalog");
                JsonElement entriesNode = root.get("entries");
                if (!entriesNode.isJsonArray() || entriesNode.getAsJsonArray().size() < 2
                        || entriesNode.getAsJsonArray().size() > 100)
                    throw new IllegalArgumentException("Catalog must contain 2..100 phenomena");
                Set<String> ids = new HashSet<>();
                List<Entry> entries = new ArrayList<>();
                for (JsonElement node : entriesNode.getAsJsonArray()) {
                    if (!node.isJsonObject()) throw new IllegalArgumentException("Entry must be an object");
                    JsonObject entry = node.getAsJsonObject();
                    Domain domain = Domain.valueOf(text(entry, "domain"));
                    Set<String> fields = new HashSet<>(ENTRY_FIELDS);
                    if (domain == Domain.HEALTH) fields.add("transmission");
                    exactFields(entry, fields);
                    String id = text(entry, "id");
                    if (!id.matches("[a-z][a-z0-9_]{1,63}") || !ids.add(id))
                        throw new IllegalArgumentException("Invalid/duplicate phenomenon ID");
                    String status = text(entry, "status");
                    if (!status.equals("PLANNED"))
                        throw new IllegalArgumentException("This catalog lists planned phenomena, not implemented engines");
                    List<String> sources = strings(entry, "sources");
                    for (String source : sources) {
                        URI uri = URI.create(source);
                        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null)
                            throw new IllegalArgumentException("Sources must be HTTPS document URLs without user info");
                    }
                    Transmission transmission = domain == Domain.HEALTH
                            ? Transmission.valueOf(text(entry, "transmission")) : null;
                    entries.add(new Entry(id, text(entry, "name_ru"), domain, text(entry, "category"), status,
                            strings(entry, "onset_or_drivers"), strings(entry, "affected_systems"),
                            strings(entry, "effects"), strings(entry, "prevention_or_adaptation"),
                            strings(entry, "society_links"), text(entry, "time_scale"),
                            text(entry, "model_limits"), sources, transmission));
                }
                return new Catalog(text(root, "description_ru"), strings(root, "constraints"), entries);
            }
        } catch (RuntimeException exception) {
            throw new IOException("Invalid phenomenon catalog: " + exception.getMessage(), exception);
        }
    }

    private static void exactFields(JsonObject object, Set<String> expected) {
        if (!object.keySet().equals(expected)) throw new IllegalArgumentException("Unexpected/missing catalog fields");
    }

    private static String text(JsonObject object, String key) {
        JsonElement node = object.get(key);
        if (node == null || !node.isJsonPrimitive() || !node.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("Expected string: " + key);
        String value = node.getAsString();
        if (value.isBlank() || value.length() > 2400) throw new IllegalArgumentException("Invalid text length: " + key);
        return value;
    }

    private static List<String> strings(JsonObject object, String key) {
        JsonElement node = object.get(key);
        if (node == null || !node.isJsonArray() || node.getAsJsonArray().isEmpty()
                || node.getAsJsonArray().size() > 24) throw new IllegalArgumentException("Invalid list: " + key);
        List<String> result = new ArrayList<>();
        for (JsonElement item : node.getAsJsonArray()) {
            JsonObject wrapper = new JsonObject();
            wrapper.add(key, item);
            result.add(text(wrapper, key));
        }
        return List.copyOf(result);
    }
}
