import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.social.DecisionTrace;
import dev.genesis.core.social.SocialSimulation;
import dev.genesis.core.social.SocialState;
import dev.genesis.persistence.SocialStateStore;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Separate production disk smoke. Preserves every fixture; does not run or replace JUnit. */
public final class SocialDiskValidation {
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final Path root = Path.of("").toAbsolutePath().normalize();
    private final Path output;
    private final List<Map<String, Object>> cases = new ArrayList<>();
    private final List<Path> artifacts = new ArrayList<>();

    private SocialDiskValidation(String directory) throws IOException {
        output = within(directory);
        if (!output.startsWith(root.resolve("runs")) || output.equals(root.resolve("runs")))
            throw new IOException("Output must be a new directory below workspace runs/");
        Files.createDirectory(output); // Existing output is never reused, even if empty.
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 3)
            throw new IllegalArgumentException("Expected NEW output directory, optional archived schema-4 snapshot, and optional prior pretty schema-5 snapshot");
        new SocialDiskValidation(args[0]).run(args.length >= 2 ? args[1] : null, args.length == 3 ? args[2] : null);
    }

    private void run(String archive, String previousPretty) throws Exception {
        Instant started = Instant.now();
        long timer = System.nanoTime();
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", "genesis-production-social-disk-smoke-v1");
        manifest.put("scope", "Separate smoke using production SocialStateStore save/load and exact state continuation");
        manifest.put("junit", false);
        manifest.put("minecraft", false);
        manifest.put("in_memory_replay_only", false);
        manifest.put("network", false);
        manifest.put("permission_changes", false);
        manifest.put("recursive_deletion", false);
        manifest.put("seed", 19);
        manifest.put("initial_population", 10);
        manifest.put("checkpoint_tick", 150);
        manifest.put("continuation_ticks", 90);
        manifest.put("current_schema", SocialState.SCHEMA_VERSION);
        manifest.put("generated_v4_fixture", "Derived explicitly from this smoke's new schema-6 snapshot; not an archival run");
        manifest.put("optional_archived_v4_source", archive == null ? "not requested" : within(archive).toString());
        manifest.put("optional_pretty_v5_source", previousPretty == null ? "not requested" : within(previousPretty).toString());
        manifest.put("pretty_v5_scope", "Real archived schema-5 migration to schema 6, then exact new-policy disk continuation; not old-policy replay");
        manifest.put("java_version", System.getProperty("java.version"));
        manifest.put("java_heap_max_bytes", Runtime.getRuntime().maxMemory());
        manifest.put("java_available_processors", Runtime.getRuntime().availableProcessors());
        manifest.put("started_utc", started.toString());
        writeJson("manifest.json", manifest);

        Throwable setupFailure = null;
        try {
            check("schema6_checkpoint_exact_disk_continuation", this::checkpoint);
            check("generated_v4_empty_trace_and_same_behavior", this::generatedMigration);
            if (archive != null) check("archived_v4_copy_migration", () -> archivedMigration(within(archive)));
            if (previousPretty != null) check("archived_schema5_migration_and_disk_continuation",
                    () -> compactRoundtrip(within(previousPretty)));
            SocialSimulation initial = SocialSimulation.create(19, 10);
            initial.tick();
            Path basePath = save("corruption-base-valid-schema6.json", initial.state());
            JsonObject base = parse(basePath);
            String compactBase = Files.readString(basePath, StandardCharsets.UTF_8);
            duplicateField(compactBase, "schemaVersion", SocialState.SCHEMA_VERSION);
            duplicateField(compactBase, "tick", 1);
            require(context(base).getAsJsonObject("inventory").get("food").getAsInt() == 0
                    && context(base).getAsJsonObject("inventory").get("water").getAsInt() == 0,
                    "Corruption fixture must have genuinely empty recorded inventory");
            invalid(base, "missing_trace", object -> person(object).remove("decisionTrace"));
            invalid(base, "null_trace", object -> person(object).add("decisionTrace", JsonNull.INSTANCE));
            invalid(base, "cursor_wrong_type", object -> trace(object).addProperty("nextSequence", "2"));
            invalid(base, "cursor_gap", object -> trace(object).addProperty("nextSequence", 999));
            invalid(base, "zero_sequence", object -> first(object).addProperty("sequence", 0));
            invalid(base, "future_tick", object -> first(object).addProperty("tick", 999999));
            invalid(base, "invented_action", object -> first(object).addProperty("action", "INVENTED_ACTION"));
            invalid(base, "incompatible_reason", object -> first(object).addProperty("reason", "OWN_THIRST"));
            invalid(base, "unknown_resident_reference", object -> {
                targetless(object);
                first(object).addProperty("goal", "SHARE_INFORMATION");
                first(object).addProperty("action", "SHARE_MEMORY");
                first(object).addProperty("reason", "REMEMBERED_EVENT");
                first(object).addProperty("targetResidentId", 31);
            });
            invalid(base, "unknown_patch_reference", object -> {
                targetless(object);
                first(object).addProperty("action", "MOVE_TO_PATCH");
                first(object).addProperty("reason", "KNOWN_RESOURCE");
                first(object).addProperty("targetPatchId", 31);
                context(object).addProperty("knownPatchCount", 1);
                context(object).addProperty("patchAmount", 1);
                context(object).addProperty("patchObservedAt", 1);
            });
            invalid(base, "invalid_proposal_reference", object -> first(object).addProperty("proposalId", 999999));
            invalid(base, "nonunit_belief", object -> context(object).addProperty("cooperationBelief", 1e300));
            invalid(base, "too_many_known_patches", object -> context(object).addProperty("knownPatchCount", 33));
            invalid(base, "dead_decision_context", object -> context(object).getAsJsonObject("needs").addProperty("health", 0));
            invalid(base, "extra_context_field", object -> context(object).addProperty("extra", 1));
            invalid(base, "extra_trace_field", object -> trace(object).addProperty("extra", true));
            invalid(base, "v4_with_new_trace_field", object -> {
                object.addProperty("schemaVersion", 4);
                object.getAsJsonObject("state").addProperty("schemaVersion", 4);
            });
            for (String reason : List.of("CARRY_CAPACITY_REACHED", "RESERVE_SATISFIED")) {
                invalid(base, "explore_empty_inventory_" + reason.toLowerCase(java.util.Locale.ROOT), object -> {
                    targetless(object);
                    first(object).addProperty("goal", "BUILD_RESERVE");
                    first(object).addProperty("action", "EXPLORE");
                    first(object).addProperty("reason", reason);
                });
            }
        } catch (Throwable failure) {
            setupFailure = failure;
            failure.printStackTrace(System.err);
        } finally {
            boolean passed = setupFailure == null && !cases.isEmpty()
                    && cases.stream().allMatch(row -> "PASSED".equals(row.get("status")));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", passed ? "PASSED" : "FAILED");
            result.put("scope", "Separate production disk smoke, not JUnit or Minecraft");
            result.put("started_utc", started.toString());
            result.put("finished_utc", Instant.now().toString());
            result.put("wall_seconds", (System.nanoTime() - timer) / 1e9);
            result.put("cases", cases);
            result.put("passed_cases", cases.stream().filter(row -> "PASSED".equals(row.get("status"))).count());
            result.put("failed_cases", cases.stream().filter(row -> "FAILED".equals(row.get("status"))).count());
            result.put("setup_failure", setupFailure == null ? "" : stack(setupFailure));
            List<Map<String, Object>> files = new ArrayList<>();
            for (Path file : artifacts) {
                byte[] bytes = Files.readAllBytes(file);
                files.add(Map.of("path", output.relativize(file).toString(), "bytes", bytes.length, "sha256", hash(bytes)));
            }
            result.put("artifacts", files);
            writeJson("result.json", result);
            System.out.println("Production disk smoke: " + result.get("status") + ", cases=" + cases.size());
            if (!passed) System.exit(1);
        }
    }

    private Map<String, Object> checkpoint() throws Exception {
        SocialSimulation continuous = SocialSimulation.create(19, 10);
        continuous.advance(150);
        Path checkpoint = save("checkpoint-schema6.json", continuous.state());
        byte[] before = Files.readAllBytes(checkpoint);
        SocialState loaded = SocialStateStore.load(checkpoint);
        require(loaded.schemaVersion() == SocialState.SCHEMA_VERSION && loaded.equals(continuous.state()), "Disk checkpoint changed state");
        require(loaded.residents().stream().allMatch(person -> person.decisionTrace().entries().size() == DecisionTrace.CAPACITY),
                "Expected full bounded decision histories at checkpoint");
        SocialSimulation resumed = SocialSimulation.restore(loaded);
        continuous.advance(90);
        resumed.advance(90);
        require(continuous.state().equals(resumed.state()), "Continuation after disk restore diverged");
        Path full = save("continuous-final-schema6.json", continuous.state());
        Path replay = save("resumed-final-schema6.json", resumed.state());
        require(Arrays.equals(Files.readAllBytes(full), Files.readAllBytes(replay)), "Canonical saved final bytes diverged");
        require(Arrays.equals(before, Files.readAllBytes(checkpoint)), "Reading changed checkpoint file");
        return Map.of("checkpoint_tick", loaded.tick(), "final_tick", resumed.state().tick(),
                "equal_states", true, "equal_final_file_bytes", true, "checkpoint_unchanged", true,
                "checkpoint_sha256", hash(before));
    }

    private Map<String, Object> generatedMigration() throws Exception {
        SocialSimulation baseline = SocialSimulation.create(19, 10);
        baseline.advance(150);
        Path source = save("migration-generated-source-schema6.json", baseline.state());
        JsonObject envelope = parse(source);
        envelope.addProperty("schemaVersion", 4);
        envelope.getAsJsonObject("state").addProperty("schemaVersion", 4);
        envelope.getAsJsonObject("state").getAsJsonArray("residents")
                .forEach(person -> {
                    person.getAsJsonObject().remove("decisionTrace");
                    person.getAsJsonObject().remove("careObservations");
                });
        Path legacy = writeJson("generated-fixture-schema4.json", envelope);
        byte[] before = Files.readAllBytes(legacy);
        SocialState migrated = SocialStateStore.load(legacy);
        require(migrated.schemaVersion() == SocialState.SCHEMA_VERSION, "Migration did not produce the current schema");
        require(migrated.residents().stream().allMatch(person -> person.decisionTrace().equals(DecisionTrace.empty())),
                "Migration invented past decision traces");
        require(withoutTrace(baseline.state()).equals(migrated), "Migration changed preexisting simulation state");
        require(migrated.residents().stream().allMatch(person -> person.careObservations().isEmpty()),
                "Migration invented direct care observations");
        save("generated-fixture-migrated-schema6.json", migrated);
        SocialSimulation resumed = SocialSimulation.restore(migrated);
        baseline.advance(1);
        resumed.advance(1);
        require(withoutTrace(baseline.state()).equals(withoutTrace(resumed.state())), "Migration changed future behavior");
        require(resumed.state().residents().stream().allMatch(person -> person.decisionTrace().entries().size() == 1
                        && person.decisionTrace().entries().getFirst().tick() == 151),
                "New traces must describe only the actual first post-migration step");
        save("generated-fixture-continued-schema6.json", resumed.state());
        require(Arrays.equals(before, Files.readAllBytes(legacy)), "Migration rewrote original schema-4 input");
        return Map.of("provenance", "Generated compatibility fixture, not an archived run", "input_unchanged", true,
                "input_sha256", hash(before), "trace_initially_empty", true, "same_next_step_without_trace", true);
    }

    private Map<String, Object> archivedMigration(Path archive) throws Exception {
        byte[] original = Files.readAllBytes(archive);
        JsonObject envelope = JsonParser.parseString(new String(original, StandardCharsets.UTF_8)).getAsJsonObject();
        require(envelope.get("schemaVersion").getAsInt() == 4, "Optional archive must actually be schema 4");
        Path copy = output.resolve("archived-input-schema4.json");
        Files.write(copy, original, StandardOpenOption.CREATE_NEW);
        artifacts.add(copy);
        SocialState migrated = SocialStateStore.load(copy);
        require(migrated.schemaVersion() == SocialState.SCHEMA_VERSION, "Archived migration did not produce the current schema");
        require(migrated.residents().stream().allMatch(person -> person.decisionTrace().equals(DecisionTrace.empty())),
                "Archived migration invented decision histories");
        require(migrated.residents().stream().allMatch(person -> person.careObservations().isEmpty()),
                "Archived migration invented direct care observations");
        save("archived-migrated-schema6.json", migrated);
        require(Arrays.equals(original, Files.readAllBytes(archive)), "Archived source was changed");
        require(Arrays.equals(original, Files.readAllBytes(copy)), "Reading rewrote the archived input copy");
        return Map.of("provenance", "Copied existing archived input", "source", archive.toString(),
                "source_sha256", hash(original), "source_and_copy_unchanged", true,
                "migrated_tick", migrated.tick(), "trace_initially_empty", true);
    }

    private Map<String, Object> compactRoundtrip(Path previousPretty) throws Exception {
        byte[] original = Files.readAllBytes(previousPretty);
        JsonObject originalTree = JsonParser.parseString(new String(original, StandardCharsets.UTF_8)).getAsJsonObject();
        require(originalTree.get("schemaVersion").getAsInt() == 5
                && originalTree.getAsJsonObject("state").get("schemaVersion").getAsInt() == 5,
                "Archived migration requires an actual existing schema-5 snapshot");
        Path preserved = output.resolve("prior-pretty-input-schema5.json");
        Files.write(preserved, original, StandardOpenOption.CREATE_NEW);
        artifacts.add(preserved);
        SocialState originalState = SocialStateStore.load(previousPretty);
        require(originalState.residents().stream().allMatch(person -> person.careObservations().isEmpty()),
                "Version-5 migration invented personal care observations");
        require(originalState.residents().stream().flatMap(person -> person.decisionTrace().entries().stream())
                        .allMatch(entry -> entry.context().careEvidence().isEmpty()),
                "Version-5 migration invented historical care evidence");
        Path compact = save("archived-v5-migrated-schema6.json", originalState);
        byte[] compactBytes = Files.readAllBytes(compact);
        SocialState compactState = SocialStateStore.load(compact);
        require(originalState.equals(compactState), "Compact serialization changed exact state");
        JsonObject projected = parse(compact);
        projected.addProperty("schemaVersion", 5);
        projected.getAsJsonObject("state").addProperty("schemaVersion", 5);
        projected.getAsJsonObject("state").getAsJsonArray("residents").forEach(element -> {
            var person = element.getAsJsonObject();
            person.remove("careObservations");
            person.getAsJsonObject("decisionTrace").getAsJsonArray("entries")
                    .forEach(entry -> entry.getAsJsonObject().getAsJsonObject("context").remove("careEvidence"));
        });
        require(originalTree.equals(projected), "Migration changed preexisting schema-5 fields");
        SocialSimulation originalBranch = SocialSimulation.restore(originalState);
        SocialSimulation compactBranch = SocialSimulation.restore(compactState);
        originalBranch.advance(100);
        compactBranch.advance(100);
        require(originalBranch.state().equals(compactBranch.state()), "Migrated disk roundtrip changed new-policy 100-step continuation");
        Path originalFinal = save("migrated-source-continued-schema6.json", originalBranch.state());
        Path compactFinal = save("reopened-source-continued-schema6.json", compactBranch.state());
        require(Arrays.equals(Files.readAllBytes(originalFinal), Files.readAllBytes(compactFinal)),
                "Continued branches produced different saved bytes");
        require(Arrays.equals(original, Files.readAllBytes(previousPretty)), "Prior schema-5 source changed");
        require(Arrays.equals(original, Files.readAllBytes(preserved)), "Preserved input copy changed");
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("scope", "Actual schema-5 migration to schema 6 followed by exact new-policy disk replay; not equivalence to old global-care behavior");
        evidence.put("input_schema", 5);
        evidence.put("output_schema", SocialState.SCHEMA_VERSION);
        evidence.put("care_observations_initially_empty", true);
        evidence.put("care_evidence_initially_empty", true);
        evidence.put("source", previousPretty.toString());
        evidence.put("original_bytes", original.length);
        evidence.put("compact_bytes", compactBytes.length);
        evidence.put("bytes_saved", original.length - compactBytes.length);
        evidence.put("original_sha256", hash(original));
        evidence.put("compact_sha256", hash(compactBytes));
        evidence.put("source_and_copy_unchanged", true);
        evidence.put("preexisting_json_fields_unchanged", true);
        evidence.put("new_schema_disk_state_equal", true);
        evidence.put("start_tick", originalState.tick());
        evidence.put("final_tick", compactBranch.state().tick());
        evidence.put("continuation_steps", 100);
        evidence.put("continued_states_and_saved_bytes_equal", true);
        return evidence;
    }

    private void duplicateField(String original, String field, int value) {
        check("reject_compact_duplicate_" + field, () -> {
            require(original.strip().indexOf('\n') < 0 && original.strip().indexOf('\r') < 0,
                    "Duplicate-field fixture must come from the new compact writer");
            String pattern = "(\"" + field + "\"\\s*:\\s*" + value + ")(?=\\s*[,}])";
            String corrupted = original.replaceFirst(pattern, "$1,$1");
            require(!corrupted.equals(original), "Duplicate mutation was a no-op: " + field);
            Path input = output.resolve("invalid-compact-duplicate-" + field + ".json");
            Files.writeString(input, corrupted, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
            artifacts.add(input);
            byte[] before = Files.readAllBytes(input);
            IOException rejection = null;
            try { SocialStateStore.load(input); }
            catch (IOException expected) { rejection = expected; }
            require(Arrays.equals(before, Files.readAllBytes(input)), "Duplicate input changed during load");
            require(rejection != null, "Duplicate field was accepted: " + field);
            return Map.of("field", field, "mutation_not_noop", true, "rejected_as", rejection.getClass().getName(),
                    "message", String.valueOf(rejection.getMessage()), "input_unchanged", true, "input_sha256", hash(before));
        });
    }

    private void invalid(JsonObject base, String name, Consumer<JsonObject> mutation) {
        check("reject_" + name, () -> {
            JsonObject corrupted = base.deepCopy();
            mutation.accept(corrupted);
            Path input = writeJson("invalid-" + name + ".json", corrupted);
            byte[] before = Files.readAllBytes(input);
            IOException rejection = null;
            try { SocialStateStore.load(input); }
            catch (IOException expected) { rejection = expected; }
            require(Arrays.equals(before, Files.readAllBytes(input)), "Loading changed corrupted input " + name);
            require(rejection != null, "Corrupted snapshot was accepted: " + name);
            return Map.of("rejected_as", rejection.getClass().getName(), "message", String.valueOf(rejection.getMessage()),
                    "input_unchanged", true, "input_sha256", hash(before));
        });
    }

    @FunctionalInterface private interface CheckedCase { Map<String, Object> run() throws Exception; }
    private void check(String name, CheckedCase body) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        long started = System.nanoTime();
        try { row.put("evidence", body.run()); row.put("status", "PASSED"); }
        catch (Exception | AssertionError failure) { row.put("status", "FAILED"); row.put("failure", stack(failure)); failure.printStackTrace(System.err); }
        row.put("seconds", (System.nanoTime() - started) / 1e9);
        cases.add(row);
        System.out.println(row.get("status") + " " + name);
    }

    private Path save(String name, SocialState state) throws IOException {
        Path path = output.resolve(name);
        if (Files.exists(path)) throw new IOException("Refusing to overwrite " + path);
        SocialStateStore.save(path, state);
        artifacts.add(path);
        return path;
    }
    private Path writeJson(String name, Object value) throws IOException {
        Path path = output.resolve(name);
        Files.writeString(path, JSON.toJson(value) + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        artifacts.add(path);
        return path;
    }
    private Path within(String name) throws IOException {
        Path path = root.resolve(name).toAbsolutePath().normalize();
        if (!path.startsWith(root) || path.equals(root)) throw new IOException("Path outside the project: " + name);
        return path;
    }
    private static JsonObject parse(Path path) throws IOException { return JsonParser.parseString(Files.readString(path)).getAsJsonObject(); }
    private static JsonObject person(JsonObject root) { return root.getAsJsonObject("state").getAsJsonArray("residents").get(0).getAsJsonObject(); }
    private static JsonObject trace(JsonObject root) { return person(root).getAsJsonObject("decisionTrace"); }
    private static JsonObject first(JsonObject root) { return trace(root).getAsJsonArray("entries").get(0).getAsJsonObject(); }
    private static JsonObject context(JsonObject root) { return first(root).getAsJsonObject("context"); }
    private static void targetless(JsonObject root) {
        first(root).addProperty("targetResidentId", -1);
        first(root).addProperty("targetPatchId", -1);
        first(root).addProperty("proposalId", -1);
        context(root).addProperty("partnerTrust", 0);
        context(root).addProperty("otherFood", -1);
        context(root).addProperty("otherWater", -1);
        context(root).addProperty("patchAmount", -1);
        context(root).addProperty("patchObservedAt", -1);
    }
    private static SocialState withoutTrace(SocialState state) {
        var people = state.residents().stream().map(person -> new SocialState.Resident(person.id(), person.position(),
                person.hunger(), person.thirst(), person.fatigue(), person.health(), person.inventory(), person.memory(),
                person.knowledge(), person.relationships(), person.beliefs(), person.reflection(), person.knownPatches(),
                person.nextSocialTick(), person.lastAction(), person.biology(), person.autonomy(), person.lastDecision(),
                DecisionTrace.empty(), person.careObservations())).toList();
        return new SocialState(state.schemaVersion(), state.seed(), state.tick(), state.randomState(), state.nextEventId(),
                state.nextInteractionId(), state.condition(), state.memoryEnabled(), people, state.patches(), state.ledger(),
                state.metrics(), state.events(), state.lifecycle(), state.dynamics());
    }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    private static String hash(byte[] bytes) throws Exception { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    private static String stack(Throwable error) { var text = new StringWriter(); error.printStackTrace(new PrintWriter(text)); return text.toString(); }
}
