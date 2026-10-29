import com.google.gson.GsonBuilder;
import org.junit.jupiter.engine.JupiterTestEngine;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestIdentifier;
import org.junit.platform.launcher.TestPlan;
import org.junit.platform.launcher.core.LauncherConfig;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Explicit source-selected JUnit execution: no classpath-root scan or archive filesystem. */
public final class LocalJUnitLauncher {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("Expected test-class-list and new report directory");
        Path output = Path.of(args[1]);
        Files.createDirectory(output);
        List<String> classes = Files.readAllLines(Path.of(args[0]), StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank()).toList();
        if (classes.isEmpty()) throw new IllegalArgumentException("No explicit test classes supplied");
        var request = LauncherDiscoveryRequestBuilder.request()
                .selectors(classes.stream().map(DiscoverySelectors::selectClass).toList())
                .configurationParameter("junit.jupiter.execution.parallel.enabled", "false").build();
        var config = LauncherConfig.builder().enableTestEngineAutoRegistration(false)
                .addTestEngines(new JupiterTestEngine()).enableTestExecutionListenerAutoRegistration(false)
                .enableLauncherSessionListenerAutoRegistration(false)
                .enableLauncherDiscoveryListenerAutoRegistration(false).build();
        var summary = new SummaryGeneratingListener();
        var evidence = new Evidence();
        long started = System.nanoTime();
        Throwable runnerFailure = null;
        try { LauncherFactory.create(config).execute(request, summary, evidence); }
        catch (Throwable failure) { runnerFailure = failure; failure.printStackTrace(System.err); }
        var result = summary.getSummary();
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(output.resolve("summary.txt"), StandardCharsets.UTF_8))) {
            result.printTo(writer); result.printFailuresTo(writer);
            if (runnerFailure != null) runnerFailure.printStackTrace(writer);
        }
        result.printTo(new PrintWriter(System.out, true));
        result.printFailuresTo(new PrintWriter(System.out, true));
        boolean passed = runnerFailure == null && result.getTestsFoundCount() > 0
                && result.getTotalFailureCount() == 0 && result.getTestsAbortedCount() == 0;
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("status", passed ? "PASSED" : "FAILED");
        report.put("selectors", classes);
        report.put("tests_found", result.getTestsFoundCount());
        report.put("tests_succeeded", result.getTestsSucceededCount());
        report.put("tests_failed", result.getTestsFailedCount());
        report.put("tests_skipped", result.getTestsSkippedCount());
        report.put("tests_aborted", result.getTestsAbortedCount());
        report.put("containers_failed", result.getContainersFailedCount());
        report.put("wall_seconds", (System.nanoTime() - started) / 1e9);
        report.put("runner_failure", runnerFailure == null ? "" : stack(runnerFailure));
        report.put("executions", evidence.rows);
        Files.writeString(output.resolve("results.json"), new GsonBuilder().setPrettyPrinting().disableHtmlEscaping()
                .create().toJson(report) + "\n", StandardCharsets.UTF_8);
        evidence.xml(output.resolve("TEST-headless.xml"), runnerFailure);
        if (!passed) System.exit(1);
    }

    static final class Row {
        String id, name, className, status, detail;
        double seconds;
        Row(TestIdentifier test) {
            id = test.getUniqueId(); name = test.getDisplayName(); className = "junit.container";
            test.getSource().ifPresent(source -> {
                if (source instanceof MethodSource method) className = method.getClassName();
                else if (source instanceof ClassSource type) className = type.getClassName();
            });
        }
    }
    static final class Evidence implements TestExecutionListener {
        final Map<String, Long> starts = new LinkedHashMap<>();
        final List<Row> rows = new ArrayList<>();
        @Override public void testPlanExecutionStarted(TestPlan plan) {
            System.out.println("Discovered test plan: " + plan.countTestIdentifiers(TestIdentifier::isTest) + " static tests");
        }
        @Override public void executionStarted(TestIdentifier test) { starts.put(test.getUniqueId(), System.nanoTime()); }
        @Override public void executionSkipped(TestIdentifier test, String reason) {
            Row row = new Row(test); row.status = "SKIPPED"; row.detail = reason; rows.add(row);
            System.out.println("SKIPPED " + row.id + ": " + reason);
        }
        @Override public void executionFinished(TestIdentifier test, TestExecutionResult result) {
            if (!test.isTest() && result.getStatus() == TestExecutionResult.Status.SUCCESSFUL) return;
            Row row = new Row(test);
            row.status = result.getStatus().name();
            row.detail = result.getThrowable().map(LocalJUnitLauncher::stack).orElse("");
            row.seconds = (System.nanoTime() - starts.getOrDefault(test.getUniqueId(), System.nanoTime())) / 1e9;
            rows.add(row);
            System.out.println(row.status + " " + row.id);
            if (!row.detail.isEmpty()) System.out.print(row.detail);
        }
        void xml(Path file, Throwable failure) throws Exception {
            long failures = rows.stream().filter(r -> r.status.equals("FAILED")).count() + (failure == null ? 0 : 1);
            long skipped = rows.stream().filter(r -> r.status.equals("SKIPPED") || r.status.equals("ABORTED")).count();
            var xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<testsuite name=\"headless-direct\" tests=\"")
                    .append(rows.size() + (failure == null ? 0 : 1)).append("\" failures=\"").append(failures)
                    .append("\" skipped=\"").append(skipped).append("\" errors=\"0\">\n");
            for (Row row : rows) {
                xml.append("  <testcase classname=\"").append(escape(row.className)).append("\" name=\"")
                        .append(escape(row.name)).append("\" time=\"").append(row.seconds).append("\">");
                if (row.status.equals("FAILED")) xml.append("<failure>").append(escape(row.detail)).append("</failure>");
                else if (row.status.equals("SKIPPED") || row.status.equals("ABORTED"))
                    xml.append("<skipped>").append(escape(row.detail)).append("</skipped>");
                xml.append("<system-out>").append(escape(row.id)).append("</system-out></testcase>\n");
            }
            if (failure != null) xml.append("<testcase classname=\"launcher\" name=\"runner failure\"><failure>")
                    .append(escape(stack(failure))).append("</failure></testcase>\n");
            Files.writeString(file, xml.append("</testsuite>\n").toString(), StandardCharsets.UTF_8);
        }
    }
    static String stack(Throwable failure) {
        StringWriter text = new StringWriter(); failure.printStackTrace(new PrintWriter(text)); return text.toString();
    }
    static String escape(String text) {
        // XML 1.0 forbids most controls even when escaped; retain normal whitespace.
        return text.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "?")
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
