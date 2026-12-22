/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.observability;

import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.CREATED;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.EXPIRES;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.feed;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.openBatch;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.pendingApprovalItem;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.resolvedApprovalItem;
import static io.github.kongweiguang.ja.agent.observability.ObservabilityTestFixtures.runKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.observability.micrometer.MicrometerAgentMetrics;
import io.github.kongweiguang.ja.agent.observability.micrometer.RunEventSubscriber;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link RunEventSubscriber} records approval and suspension resolution metrics safely
 * when {@link AgentEvent.SuspensionOpened} was never observed in memory (for example after restart)
 * and keeps creation timestamps isolated across distinct batches sharing item IDs.
 *
 * @author kongweiguang
 */
class SuspensionResolutionMetricsTest {

    /**
     * P1-07: records {@code APPROVAL_RESOLVED} and {@code APPROVAL_WAIT_DURATION} with
     * {@code Duration.ZERO} fallback even without a prior {@code SuspensionOpened} event.
     */
    @Test
    void recordsApprovalResolutionMetricsWithoutPriorSuspensionOpened() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerAgentMetrics metrics = new MicrometerAgentMetrics(
                registry, JaObservabilityOptions.defaults());
        RunEventSubscriber subscriber = new RunEventSubscriber(
                metrics,
                null,
                System::nanoTime,
                Clock.fixed(CREATED.plusSeconds(30L), ZoneOffset.UTC));
        RunKey key = runKey("s-restart", "r-restart");
        SuspensionItem approved = resolvedApprovalItem(
                "item-0", 0, "deploy", ItemState.ANSWERED, true, CREATED.plusSeconds(30L));

        feed(subscriber, new AgentEvent.SuspensionItemResolved(key, "batch-restart", approved, 2L));

        Counter approvalCounter = registry.find(MicrometerAgentMetrics.APPROVAL_RESOLVED)
                .tag("decision", "approve")
                .counter();
        Timer approvalWait = registry.find(MicrometerAgentMetrics.APPROVAL_WAIT_DURATION)
                .tag("decision", "approve")
                .timer();
        assertNotNull(approvalCounter);
        assertNotNull(approvalWait);
        assertEquals(1.0, approvalCounter.count());
        assertEquals(1L, approvalWait.count());
        assertEquals(0.0, approvalWait.totalTime(TimeUnit.MILLISECONDS), 0.001);

        Counter suspensionCounter = registry.find(MicrometerAgentMetrics.SUSPENSION_RESOLVED)
                .tag("kind", "approval")
                .tag("decision", "approve")
                .counter();
        assertNotNull(suspensionCounter);
        assertEquals(1.0, suspensionCounter.count());
    }

    /** Verifies two batches reusing the same itemId compute independent wait durations. */
    @Test
    void isolatesCreationTimestampsAcrossBatchesWithSameItemId() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MicrometerAgentMetrics metrics = new MicrometerAgentMetrics(
                registry, JaObservabilityOptions.defaults());
        RunEventSubscriber subscriber = new RunEventSubscriber(
                metrics,
                null,
                System::nanoTime,
                Clock.fixed(CREATED, ZoneOffset.UTC));
        RunKey key = runKey("s-batches", "r-batches");

        Instant batch1Created = CREATED;
        Instant batch2Created = CREATED.plusSeconds(10L);
        SuspensionBatch batch1 = openBatch(
                key, "batch-1", List.of(pendingApprovalItem("item-0", 0, "tool-a", EXPIRES)), batch1Created);
        SuspensionBatch batch2 = openBatch(
                key, "batch-2", List.of(pendingApprovalItem("item-0", 0, "tool-b", EXPIRES)), batch2Created);
        SuspensionItem resolved1 = resolvedApprovalItem(
                "item-0", 0, "tool-a", ItemState.ANSWERED, true, batch1Created.plusSeconds(5L));
        SuspensionItem resolved2 = resolvedApprovalItem(
                "item-0", 0, "tool-b", ItemState.ANSWERED, true, batch2Created.plusSeconds(7L));

        feed(
                subscriber,
                new AgentEvent.SuspensionOpened(key, batch1),
                new AgentEvent.SuspensionOpened(key, batch2),
                new AgentEvent.SuspensionItemResolved(key, "batch-1", resolved1, 2L),
                new AgentEvent.SuspensionItemResolved(key, "batch-2", resolved2, 2L));

        Timer approvalWait = registry.find(MicrometerAgentMetrics.APPROVAL_WAIT_DURATION)
                .tag("decision", "approve")
                .timer();
        assertNotNull(approvalWait);
        assertEquals(2L, approvalWait.count());
        assertEquals(12.0, approvalWait.totalTime(TimeUnit.SECONDS), 0.001);
    }
}
