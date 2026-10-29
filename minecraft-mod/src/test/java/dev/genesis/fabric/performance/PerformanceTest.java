package dev.genesis.fabric.performance;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.nio.charset.StandardCharsets;
import dev.genesis.core.runtime.TickBudget;
import static org.junit.jupiter.api.Assertions.*;

class PerformanceTest {
    @TempDir Path directory;

    @Test void missingConfigUsesBalancedWithoutCreatingFiles() {
        Path path = directory.resolve("missing.json");
        assertEquals(PerformanceConfig.balanced(), PerformanceConfig.load(path, message -> fail(message)));
        assertFalse(Files.exists(path));
    }

    @Test void presetsAndCustomAreStrictAndFinite() throws Exception {
        Path path = directory.resolve("profile.json");
        Files.writeString(path, "{\"profile\":\"low\"}");
        assertEquals(PerformanceConfig.low(), PerformanceConfig.load(path, message -> fail(message)));
        Files.writeString(path, "{\"profile\":\"custom\",\"scanCellsPerTick\":64,\"pathProbesPerTick\":1,\"machineOperationsPerTick\":2,\"structuralNodesPerTick\":16,\"metricSamples\":32}");
        assertEquals(64, PerformanceConfig.load(path, message -> fail(message)).scanCellsPerTick());
    }

    @Test void invalidConfigFallsBackWithDiagnosticAndPreservesBytes() throws Exception {
        for (String json : java.util.List.of("{", "[]", "{\"profile\":\"unlimited\"}",
                "{\"profile\":\"low\",\"scanCellsPerTick\":999999999}",
                "{\"profile\":\"custom\",\"scanCellsPerTick\":1e9,\"pathProbesPerTick\":1,\"machineOperationsPerTick\":2,\"structuralNodesPerTick\":16,\"metricSamples\":32}")) {
            Path path = directory.resolve("bad.json"); Files.writeString(path, json);
            var errors = new ArrayList<String>();
            assertEquals(PerformanceConfig.balanced(), PerformanceConfig.load(path, errors::add));
            assertEquals(1, errors.size()); assertEquals(json, Files.readString(path));
        }
    }

    @Test void rollingPercentilesForgetOldOutliersAndHandleUnavailableCpu() {
        var monitor = new PerformanceMonitor(4);
        monitor.record(999_000_000, -1);
        monitor.record(1_000_000, 500_000); monitor.record(2_000_000, 1_000_000);
        monitor.record(3_000_000, -1); monitor.record(4_000_000, 2_000_000);
        var report = monitor.snapshot();
        assertEquals(5, report.totalSamples()); assertEquals(4, report.elapsed().samples());
        assertEquals(2, report.elapsed().p50Millis()); assertEquals(4, report.elapsed().p95Millis());
        assertEquals(4, report.elapsed().maxMillis()); assertEquals(3, report.cpu().samples());
        assertEquals(1, report.cpu().p50Millis()); assertEquals(2, report.cpu().maxMillis());
    }

    @Test void emptyMetricsAndInvalidSamplesAreExplicit() {
        var monitor = new PerformanceMonitor(2);
        assertEquals(0, monitor.snapshot().cpu().samples());
        assertThrows(IllegalArgumentException.class, () -> monitor.record(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> monitor.record(1, -2));
    }

    @Test void observingMissingLiveMetricsDoesNotConsumeScopeSlotsOrTouchBudgets() {
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        runtime.beginTick(10);
        assertTrue(runtime.budget().tryAcquire(TickBudget.Kind.PATH_PROBE, 2));
        assertFalse(runtime.budget().tryAcquire(TickBudget.Kind.PATH_PROBE, 3));
        var used = runtime.budget().used(); var denied = runtime.budget().denied();
        for (int index = 0; index < 20; index++) {
            var report = runtime.liveTelemetry();
            assertTrue(report.get("observed").getAsBoolean());
            assertFalse(report.get("liveMonitorPresent").getAsBoolean());
            assertFalse(report.has("elapsedMs"));
        }
        // All eight slots are still available; an observational monitor("live") would break this.
        for (int index = 0; index < 8; index++) runtime.monitor("scope" + index);
        assertThrows(IllegalArgumentException.class, () -> runtime.monitor("ninth"));
        assertFalse(runtime.liveTelemetry().get("liveMonitorPresent").getAsBoolean());
        assertEquals(used, runtime.budget().used()); assertEquals(denied, runtime.budget().denied());
    }

    @Test void liveObservationUsesTheBoundedWindowAndCannotMutateSamplesOrOtherScopes() {
        var runtime = new PerformanceRuntime(PerformanceConfig.low());
        var monitor = runtime.monitor("live");
        monitor.record(999_000_000, 999_000_000);
        for (int index = 0; index < 256; index++) monitor.record(1_000_000, index % 2 == 0 ? 500_000 : -1);
        runtime.monitor("unrelated").record(Long.MAX_VALUE, Long.MAX_VALUE);
        var report = runtime.liveTelemetry(); var before = monitor.snapshot();
        assertEquals(257, report.get("totalSamples").getAsLong());
        assertEquals(256, report.getAsJsonObject("elapsedMs").get("samples").getAsInt());
        assertEquals(1, report.getAsJsonObject("elapsedMs").get("max").getAsDouble());
        assertEquals(128, report.getAsJsonObject("cpuMs").get("samples").getAsInt());
        assertEquals(.5, report.getAsJsonObject("cpuMs").get("p95").getAsDouble());
        assertFalse(report.toString().contains("unrelated"));
        report.getAsJsonObject("elapsedMs").addProperty("max", 77);
        assertEquals(1, runtime.liveTelemetry().getAsJsonObject("elapsedMs").get("max").getAsDouble());
        assertEquals(before, monitor.snapshot());
        for (int index = 0; index < 256; index++) monitor.record(2_000_000, -1);
        var unavailable = runtime.liveTelemetry().getAsJsonObject("cpuMs");
        assertFalse(unavailable.get("available").getAsBoolean());
        assertEquals(0, unavailable.get("samples").getAsInt());
        assertFalse(unavailable.has("p50"), "Unavailable CPU must not be reported as measured zero");
    }

    @Test void maximumConfigurationAndDurationsStillProduceASmallSingleScopeObservation() {
        var runtime = new PerformanceRuntime(new PerformanceConfig("custom", 65536, 64, 256, 4096, 4096));
        runtime.monitor("live").record(Long.MAX_VALUE, Long.MAX_VALUE);
        var report = runtime.liveTelemetry();
        assertTrue(report.toString().getBytes(StandardCharsets.UTF_8).length < 1024);
        assertEquals(65536, report.getAsJsonObject("sharedPerTickLimits").get("scanCells").getAsInt());
        assertEquals(4096, report.get("windowCapacity").getAsInt());
    }
}
