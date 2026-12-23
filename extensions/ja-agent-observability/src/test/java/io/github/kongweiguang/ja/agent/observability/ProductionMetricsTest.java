/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.observability;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.observability.micrometer.MicrometerAgentMetrics;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Verifies production operational metrics helpers (lease renewals, recovery scans/backlog,
 * admission waits, active SSE subscriptions, MCP sessions, and sandbox containers).
 *
 * @author kongweiguang
 */
class ProductionMetricsTest {
    /** Verifies all 6 production metric families record accurately via push and supplier-bound gauges. */
    @Test
    void recordsProductionMetricsAndSupportsBoundGauges() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ObservabilityMiddleware middleware = JaObservability.create(
                registry, null, JaObservabilityOptions.defaults());
        MicrometerAgentMetrics metrics = middleware.metrics();

        metrics.recordLeaseRenewFailure();
        metrics.recordLeaseRenewFailure();

        metrics.recordRecoveryScan(Duration.ofMillis(42), 7L);
        metrics.recordRecoveryScan(Duration.ofMillis(-5));
        metrics.recordAdmissionWait(Duration.ofMillis(15));
        metrics.recordAdmissionWait("timeout", Duration.ofMillis(30));

        metrics.setActiveSseSubscriptions(5L);
        metrics.setActiveMcpSessions(3L);
        metrics.setActiveSandboxContainers(2L);

        assertAll(
                () -> assertEquals(
                        2.0,
                        registry.get(MicrometerAgentMetrics.LEASE_RENEW_FAILURES).counter().count()),
                () -> assertEquals(
                        2L,
                        registry.get(MicrometerAgentMetrics.RECOVERY_SCAN_DURATION).timer().count()),
                () -> assertTimerMillis(
                        registry.get(MicrometerAgentMetrics.RECOVERY_SCAN_DURATION).timer(), 42.0),
                () -> assertEquals(
                        7.0,
                        registry.get(MicrometerAgentMetrics.RECOVERY_BACKLOG).gauge().value()),
                () -> assertEquals(7L, metrics.recoveryBacklog()),
                () -> assertTimerMillis(
                        registry.get(MicrometerAgentMetrics.ADMISSION_WAIT)
                                .tag("outcome", "success")
                                .timer(),
                        15.0),
                () -> assertTimerMillis(
                        registry.get(MicrometerAgentMetrics.ADMISSION_WAIT)
                                .tag("outcome", "error")
                                .timer(),
                        30.0),
                () -> assertEquals(
                        5.0,
                        registry.get(MicrometerAgentMetrics.SSE_SUBSCRIPTIONS_ACTIVE).gauge().value()),
                () -> assertEquals(
                        3.0,
                        registry.get(MicrometerAgentMetrics.MCP_SESSIONS_ACTIVE).gauge().value()),
                () -> assertEquals(
                        2.0,
                        registry.get(MicrometerAgentMetrics.SANDBOX_CONTAINERS_ACTIVE).gauge().value()));

        // Negative push values clamp to zero.
        metrics.setRecoveryBacklog(-3L);
        metrics.setActiveSseSubscriptions(-1L);
        metrics.setActiveMcpSessions(-2L);
        metrics.setActiveSandboxContainers(-4L);
        assertAll(
                () -> assertEquals(0L, metrics.recoveryBacklog()),
                () -> assertEquals(0L, metrics.activeSseSubscriptions()),
                () -> assertEquals(0L, metrics.activeMcpSessions()),
                () -> assertEquals(0L, metrics.activeSandboxContainers()));

        // Bound live suppliers override push values and isolate exceptions safely.
        AtomicLong liveSse = new AtomicLong(11L);
        AtomicLong liveMcp = new AtomicLong(4L);
        AtomicLong liveSandbox = new AtomicLong(6L);
        metrics.bindActiveSseSubscriptions(liveSse::get);
        metrics.bindActiveMcpSessions(liveMcp::get);
        metrics.bindActiveSandboxContainers(liveSandbox::get);
        metrics.bindRecoveryBacklog((LongSupplier) () -> {
            throw new IllegalStateException("supplier failed");
        });

        assertAll(
                () -> assertEquals(
                        11.0,
                        registry.get(MicrometerAgentMetrics.SSE_SUBSCRIPTIONS_ACTIVE).gauge().value()),
                () -> assertEquals(
                        4.0,
                        registry.get(MicrometerAgentMetrics.MCP_SESSIONS_ACTIVE).gauge().value()),
                () -> assertEquals(
                        6.0,
                        registry.get(MicrometerAgentMetrics.SANDBOX_CONTAINERS_ACTIVE).gauge().value()),
                () -> assertEquals(
                        0.0,
                        registry.get(MicrometerAgentMetrics.RECOVERY_BACKLOG).gauge().value()));

        // Passing null unbinds and restores push mode cleanly.
        metrics.bindActiveSseSubscriptions((LongSupplier) null);
        metrics.setActiveSseSubscriptions(1L);
        assertEquals(
                1.0,
                registry.get(MicrometerAgentMetrics.SSE_SUBSCRIPTIONS_ACTIVE).gauge().value());
    }

    /** Verifies OperationalMetrics SPI adapters preserve bound suppliers and update gauges cleanly. */
    @Test
    void implementsOperationalMetricsSpiAdapters() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerAgentMetrics concrete = new MicrometerAgentMetrics(
                registry, JaObservabilityOptions.defaults());
        OperationalMetrics spi = concrete;

        spi.recordLeaseRenewFailure();
        spi.recordRecoveryScan(5, 2);
        spi.recordAdmissionWait(Duration.ofMillis(9));

        assertAll(
                () -> assertEquals(
                        1.0,
                        registry.get(MicrometerAgentMetrics.LEASE_RENEW_FAILURES).counter().count()),
                () -> assertEquals(
                        1L,
                        registry.get(MicrometerAgentMetrics.RECOVERY_SCAN_DURATION).timer().count()),
                () -> assertEquals(
                        3.0,
                        registry.get(MicrometerAgentMetrics.RECOVERY_BACKLOG).gauge().value()),
                () -> assertTimerMillis(
                        registry.get(MicrometerAgentMetrics.ADMISSION_WAIT)
                                .tag("outcome", "success")
                                .timer(),
                        9.0));

        // 3-arg recovery scan records real duration; boolean admission overload separates rejected.
        spi.recordRecoveryScan(3, 1, Duration.ofMillis(42));
        spi.recordAdmissionWait(Duration.ofMillis(15), false);
        Timer scanTimer = registry.get(MicrometerAgentMetrics.RECOVERY_SCAN_DURATION).timer();
        Timer rejectedAdmissionWait = registry.get(MicrometerAgentMetrics.ADMISSION_WAIT)
                .tag("outcome", "rejected")
                .timer();
        assertAll(
                () -> assertEquals(2L, scanTimer.count()),
                () -> assertTrue(scanTimer.totalTime(TimeUnit.MILLISECONDS) > 0.0),
                () -> assertTimerMillis(scanTimer, 42.0),
                () -> assertEquals(
                        2.0,
                        registry.get(MicrometerAgentMetrics.RECOVERY_BACKLOG).gauge().value()),
                () -> assertEquals(1L, rejectedAdmissionWait.count()),
                () -> assertTimerMillis(rejectedAdmissionWait, 15.0));

        // Bound IntSupplier gauges stay intact even when subsequent scan passes report counts.
        AtomicInteger liveBacklog = new AtomicInteger(12);
        AtomicInteger liveSse = new AtomicInteger(4);
        AtomicInteger liveMcp = new AtomicInteger(2);
        AtomicInteger liveSandbox = new AtomicInteger(3);
        spi.bindRecoveryBacklog(liveBacklog::get);
        spi.bindActiveSseSubscriptions(liveSse::get);
        spi.bindActiveMcpSessions(liveMcp::get);
        spi.bindActiveSandboxContainers(liveSandbox::get);
        spi.recordRecoveryScan(1, 1);

        assertAll(
                () -> assertEquals(
                        12.0,
                        registry.get(MicrometerAgentMetrics.RECOVERY_BACKLOG).gauge().value()),
                () -> assertEquals(
                        4.0,
                        registry.get(MicrometerAgentMetrics.SSE_SUBSCRIPTIONS_ACTIVE).gauge().value()),
                () -> assertEquals(
                        2.0,
                        registry.get(MicrometerAgentMetrics.MCP_SESSIONS_ACTIVE).gauge().value()),
                () -> assertEquals(
                        3.0,
                        registry.get(MicrometerAgentMetrics.SANDBOX_CONTAINERS_ACTIVE).gauge().value()));
    }

    /** Verifies high-cardinality inputs never leak into production metric tags or inflate meter count. */
    @Test
    void keepsProductionMetricCardinalityStrictlyBounded() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerAgentMetrics metrics = new MicrometerAgentMetrics(
                registry, JaObservabilityOptions.defaults());

        int baseline = registry.getMeters().size();
        for (int index = 0; index < 100; index++) {
            metrics.recordLeaseRenewFailure();
            metrics.recordRecoveryScan(Duration.ofMillis(1), index);
            metrics.recordAdmissionWait("tenant-" + index + ":session-" + index, Duration.ofMillis(2));
        }
        int afterWarm = registry.getMeters().size();
        assertTrue(afterWarm >= baseline);
        assertEquals(afterWarm, registry.getMeters().size());

        Set<String> allowedKeys = Set.of("outcome");
        for (Meter meter : registry.getMeters()) {
            for (Tag tag : meter.getId().getTags()) {
                assertTrue(
                        allowedKeys.contains(tag.getKey()),
                        "Unexpected tag key " + tag.getKey() + " on " + meter.getId());
                assertTrue(
                        !tag.getValue().contains("tenant-") && !tag.getValue().contains("session-"),
                        "High-cardinality value leaked into " + meter.getId());
            }
        }
    }

    /** Verifies disabled metrics avoid registering meters and never throw on null registries. */
    @Test
    void recoveryBacklogDescriptionAndSkippedOnlyFallbackMatchScannerSemantics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerAgentMetrics metrics = new MicrometerAgentMetrics(
                registry, JaObservabilityOptions.defaults());
        OperationalMetrics spi = metrics;

        assertEquals(
                "Recovery candidates skipped during the most recent scan",
                registry.get(MicrometerAgentMetrics.RECOVERY_BACKLOG).gauge().getId().getDescription());

        // 5 scanned = 2 claimed + 2 rejected + 1 skipped -> backlog reports only the 1 skipped.
        spi.recordRecoveryScan(5, 2, 1, Duration.ofMillis(12));
        assertAll(
                () -> assertEquals(
                        1.0,
                        registry.get(MicrometerAgentMetrics.RECOVERY_BACKLOG).gauge().value()),
                () -> assertEquals(1L, metrics.recoveryBacklog()),
                () -> assertTimerMillis(
                        registry.get(MicrometerAgentMetrics.RECOVERY_SCAN_DURATION).timer(),
                        12.0));
    }

    @Test
    void disabledOrNullRegistryIsSafeNoOp() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerAgentMetrics disabled = new MicrometerAgentMetrics(
                registry,
                JaObservabilityOptions.builder().metricsEnabled(false).build());
        MicrometerAgentMetrics nullRegistry = new MicrometerAgentMetrics(
                null, JaObservabilityOptions.defaults());

        assertDoesNotThrow(() -> {
            disabled.recordLeaseRenewFailure();
            disabled.recordRecoveryScan(Duration.ofMillis(10), 2L);
            disabled.recordAdmissionWait("failed", Duration.ofMillis(10));
            disabled.setActiveSseSubscriptions(1L);
            disabled.setActiveMcpSessions(1L);
            disabled.setActiveSandboxContainers(1L);
            nullRegistry.recordLeaseRenewFailure();
            nullRegistry.recordRecoveryScan(Duration.ofMillis(10), 2L);
            nullRegistry.recordAdmissionWait("cancelled", Duration.ofMillis(10));
        });

        assertEquals(
                Set.of(),
                registry.getMeters().stream()
                        .map(meter -> meter.getId().getName())
                        .collect(Collectors.toSet()));
    }

    private static void assertTimerMillis(Timer timer, double expectedMillis) {
        double actual = timer.totalTime(TimeUnit.MILLISECONDS);
        assertTrue(
                Math.abs(actual - expectedMillis) <= 0.01,
                "expected " + expectedMillis + "ms but was " + actual + "ms");
    }
}
