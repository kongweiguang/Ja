/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.context.EstimateSource;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CompactionDetails;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SlowSubscriberException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.noear.solon.web.sse.SseEmitter;
import org.noear.solon.web.sse.SseEvent;

/**
 * Verifies Solon {@link AgentSseBridge} replay, epoch resets, history gaps, disconnect keepalive,
 * heartbeat, slow-consumer isolation, and recursive secret redaction.
 *
 * @author kongweiguang
 */
class AgentSseBridgeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-06-01T08:00:00Z");

    /** Replays events after the cursor, follows live events, and completes on terminal event. */
    @Test
    void replaysHistoryAndFollowsLiveEvents() throws Exception {
        DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>(64, 64);
        FakeRun run = new FakeRun(stream);
        stream.emit(new AgentEvent.RunStarted("s1", "r1"));
        stream.emit(new AgentEvent.TurnStarted("s1", "r1", 1));

        try (RecordingBridge bridge = new RecordingBridge(Duration.ofSeconds(10), "epoch-1")) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(run, 1L, Duration.ofSeconds(5));

            AgentResult result = completedResult();
            stream.complete(new AgentEvent.RunCompleted("s1", "r1", result), result);

            assertThat(emitter.awaitCompleted(5)).isTrue();
            assertThat(emitter.events)
                    .hasSize(2)
                    .extracting(SseEvent::toString)
                    .anyMatch(s -> s.contains("event:turn_started") && s.contains("id:2"))
                    .anyMatch(s -> s.contains("event:run_completed") && s.contains("id:3"));
            assertThat(run.aborted).isFalse();
            awaitWorkersDrained(bridge);
        } finally {
            stream.close();
        }
    }

    /** Disconnect or timeout only releases the subscription and never aborts the background run. */
    @Test
    void disconnectAndTimeoutNeverAbortRun() throws Exception {
        DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>(64, 64);
        FakeRun run = new FakeRun(stream);
        stream.emit(new AgentEvent.RunStarted("s1", "r1"));

        try (RecordingBridge bridge = new RecordingBridge(Duration.ofSeconds(10), "epoch-1")) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(run, 0L, Duration.ofMillis(120));
            assertThat(emitter.awaitCompleted(5)).isTrue();
            assertThat(run.aborted).isFalse();
            assertThat(bridge.activeConnectionCount()).isZero();
            awaitWorkersDrained(bridge);
        } finally {
            stream.close();
        }
    }

    /** Parses epoch-qualified and legacy Last-Event-ID cursors with header precedence. */
    @Test
    void parsesEpochAwareCursors() {
        assertThat(AgentSseBridge.parseLastEventId("ep1:42"))
                .isEqualTo(new AgentSseBridge.StreamCursor("ep1", 42L));
        assertThat(AgentSseBridge.parseLastEventId("ep1:42", "ep2"))
                .isEqualTo(new AgentSseBridge.StreamCursor("ep2", 42L));
        assertThat(AgentSseBridge.parseLastEventId("7"))
                .isEqualTo(new AgentSseBridge.StreamCursor(null, 7L));
        assertThat(AgentSseBridge.parseLastEventId("invalid"))
                .isEqualTo(new AgentSseBridge.StreamCursor(null, 0L));
    }

    /** Epoch mismatch resets replay to sequence zero and attaches reset metadata to first frame. */
    @Test
    void epochMismatchResetsReplayWithMetadata() throws Exception {
        DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>(64, 64);
        FakeRun run = new FakeRun(stream);
        stream.emit(new AgentEvent.RunStarted("s1", "r1"));
        AgentResult result = completedResult();
        stream.complete(new AgentEvent.RunCompleted("s1", "r1", result), result);

        try (RecordingBridge bridge = new RecordingBridge(Duration.ofSeconds(10), "epoch-new")) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    run, "epoch-old:99", Duration.ofSeconds(5));
            assertThat(emitter.awaitCompleted(5)).isTrue();
            String first = emitter.events.getFirst().toString();
            assertThat(first)
                    .contains("id:1")
                    .contains("\"streamReset\":true")
                    .contains("\"previousStreamEpoch\":\"epoch-old\"")
                    .contains("\"requestedAfterSequence\":99")
                    .contains("\"streamEpoch\":\"epoch-new\"");
        } finally {
            stream.close();
        }
    }

    /** Same-epoch cursor older than retained history emits an explicit stream_gap frame first. */
    @Test
    void evictedHistoryEmitsStreamGapFrame() throws Exception {
        DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>(64, 2);
        FakeRun run = new FakeRun(stream);
        stream.emit(new AgentEvent.RunStarted("s1", "r1"));
        stream.emit(new AgentEvent.TurnStarted("s1", "r1", 1));
        stream.emit(new AgentEvent.TurnStarted("s1", "r1", 2));
        stream.emit(new AgentEvent.TurnStarted("s1", "r1", 3));
        AgentResult result = completedResult();
        stream.complete(new AgentEvent.RunCompleted("s1", "r1", result), result);

        try (RecordingBridge bridge = new RecordingBridge(Duration.ofSeconds(10), "epoch-1")) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    run, "epoch-1:1", Duration.ofSeconds(5));
            assertThat(emitter.awaitCompleted(5)).isTrue();
            assertThat(emitter.events.getFirst().toString())
                    .contains("event:stream_gap")
                    .contains("\"requestedAfterSequence\":1")
                    .contains("\"earliestAvailableSequence\":4")
                    .contains("\"reason\":\"history_evicted\"");
        } finally {
            stream.close();
        }
    }

    /** Suspension completes by default and remains open when completeOnSuspend=false. */
    @Test
    void respectsCompleteOnSuspendPolicy() throws Exception {
        DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>(64, 64);
        FakeRun run = new FakeRun(stream);
        stream.emit(new AgentEvent.RunSuspended("s1", "r1", "batch-1", 1));

        try (RecordingBridge bridge = new RecordingBridge(Duration.ofSeconds(10), "epoch-1")) {
            RecordingEmitter autoClose = (RecordingEmitter) bridge.bridge(
                    run, 0L, Duration.ofSeconds(5), true);
            assertThat(autoClose.awaitCompleted(5)).isTrue();
            assertThat(autoClose.events).hasSize(1);
            assertThat(autoClose.events.getFirst().toString()).contains("event:run_suspended");

            RecordingEmitter keepOpen = (RecordingEmitter) bridge.bridge(
                    run, 0L, Duration.ofSeconds(5), false);
            assertThat(keepOpen.awaitEventCount(1, 5)).isTrue();
            assertThat(keepOpen.isCompleted()).isFalse();
            AgentResult result = completedResult();
            stream.complete(new AgentEvent.RunCompleted("s1", "r1", result), result);
            assertThat(keepOpen.awaitCompleted(5)).isTrue();
        } finally {
            stream.close();
        }
    }

    /** Emits SSE keep-alive comment frames periodically without advancing sequence numbers. */
    @Test
    void emitsHeartbeatCommentFrames() throws Exception {
        DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>(64, 64);
        FakeRun run = new FakeRun(stream);

        try (RecordingBridge bridge = new RecordingBridge(Duration.ofMillis(40), "epoch-1")) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(run, 0L, Duration.ofSeconds(5));
            assertThat(emitter.awaitEventCount(1, 5)).isTrue();
            assertThat(emitter.events.getFirst().toString()).contains(":keep-alive");
            emitter.complete();
        } finally {
            stream.close();
        }
    }

    /** Slow consumer exceeding outbound capacity is closed with SlowSubscriberException. */
    @Test
    void slowConsumerIsIsolatedWithError() throws Exception {
        DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>(256, 256);
        FakeRun run = new FakeRun(stream);
        CountDownLatch blockSend = new CountDownLatch(1);
        CountDownLatch sendEntered = new CountDownLatch(1);

        try (BlockingBridge bridge = new BlockingBridge(blockSend, sendEntered)) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(run, 0L, Duration.ofSeconds(5));
            stream.emit(new AgentEvent.TurnStarted("s1", "r1", 1));
            assertThat(sendEntered.await(5, TimeUnit.SECONDS)).isTrue();

            for (int i = 2; i <= 160; i++) {
                stream.emit(new AgentEvent.TurnStarted("s1", "r1", i));
            }
            blockSend.countDown();
            assertThat(emitter.awaitCompleted(5)).isTrue();
            assertThat(emitter.error.get()).isInstanceOf(SlowSubscriberException.class);
        } finally {
            stream.close();
        }
    }

    /** Serializes tool arguments, details, errors, and approvals with recursive secret redaction. */
    @Test
    void redactsSecretsAcrossSerializedEvents() {
        AgentEventSerializer serializer = new AgentEventSerializer(MAPPER);

        JsonObject args = JsonObject.builder()
                .put("orderId", "ORD-1")
                .put("apiKey", "sk-top-secret-123")
                .put("customField", "private-value")
                .build();
        JsonNode toolStart = serializer.toJsonNode(
                new AgentEvent.ToolExecutionStart("s1", "r1", "c1", "refund", args));
        assertThat(toolStart.get("arguments").get("orderId").asText()).isEqualTo("ORD-1");
        assertThat(toolStart.get("arguments").get("apiKey").asText()).isEqualTo("[redacted]");
        assertThat(toolStart.get("arguments").get("customField").get("redacted").asBoolean()).isTrue();

        JsonObject details = JsonObject.builder()
                .put("authorizationHeader", "Bearer sk-secret")
                .put("payload", "raw-binary")
                .build();
        JsonNode toolEnd = serializer.toJsonNode(new AgentEvent.ToolExecutionEnd(
                "s1", "r1", "c1", "refund",
                ToolResult.of(List.of(TextContent.of("ok")), details, false)));
        assertThat(toolEnd.get("details").get("authorizationHeader").asText()).isEqualTo("[redacted]");
        assertThat(toolEnd.get("details").get("payload").asText()).isEqualTo("[redacted]");

        ApprovalRequest request = new ApprovalRequest(
                "ap-1", "batch-1", SessionKey.of("s1"), "r1", 1, 0, "c1", "refund",
                JsonObject.builder().put("secretToken", "tok-123").build(),
                "reason Bearer sk-abc", 1L, "entry-1", NOW, NOW.plus(Duration.ofMinutes(10)));
        ApprovalBatchView batch = new ApprovalBatchView(
                "batch-1", "r1", 1L, 1L,
                List.of(new ApprovalView(request, ApprovalStatus.PENDING, null)), NOW);
        String approvalJson = serializer.serialize(new AgentEvent.ApprovalRequested("s1", "r1", batch));
        assertThat(approvalJson).doesNotContain("tok-123").doesNotContain("sk-abc");

        JaException failure = JaException.of(
                JaErrorCode.OUTPUT_VALIDATION_FAILED,
                false,
                null,
                null,
                "Authorization: Bearer sk-xyz",
                null);
        String errorJson = serializer.serialize(
                new AgentEvent.RunFailed("s1", "r1", failure, RunState.FAILED));
        assertThat(errorJson).doesNotContain("sk-xyz");
    }

    /** Serializes all compaction lifecycle events, preserving legacy fields and sanitizing text. */
    @Test
    void serializesCompactionLifecycleEvents() {
        AgentEventSerializer serializer = new AgentEventSerializer(MAPPER);

        ContextUsage usage = new ContextUsage(
                100L, 200L, 50L, 1000L, 300L, 40L,
                1690L, 1800L, 10_000L, 8_000L, 5_500L,
                12_000L, 2_000L, EstimateSource.CALIBRATED, "cmp-1", 2L);
        JsonNode usageNode = serializer.toJsonNode(
                new AgentEvent.ContextUsageUpdated("s1", "r1", usage));
        assertThat(usageNode.get("type").asText()).isEqualTo("context_usage_updated");
        assertThat(usageNode.get("systemTokens").asLong()).isEqualTo(100L);
        assertThat(usageNode.get("toolSchemaTokens").asLong()).isEqualTo(200L);
        assertThat(usageNode.get("responseSchemaTokens").asLong()).isEqualTo(50L);
        assertThat(usageNode.get("conversationTokens").asLong()).isEqualTo(1000L);
        assertThat(usageNode.get("toolObservationTokens").asLong()).isEqualTo(300L);
        assertThat(usageNode.get("attachmentTokens").asLong()).isEqualTo(40L);
        assertThat(usageNode.get("estimatedInputTokens").asLong()).isEqualTo(1690L);
        assertThat(usageNode.get("effectiveInputTokens").asLong()).isEqualTo(1800L);
        assertThat(usageNode.get("inputLimitTokens").asLong()).isEqualTo(10_000L);
        assertThat(usageNode.get("triggerTokens").asLong()).isEqualTo(8_000L);
        assertThat(usageNode.get("targetTokens").asLong()).isEqualTo(5_500L);
        assertThat(usageNode.get("contextWindowTokens").asLong()).isEqualTo(12_000L);
        assertThat(usageNode.get("outputReserveTokens").asLong()).isEqualTo(2_000L);
        assertThat(usageNode.get("utilizationRatio").asDouble()).isEqualTo(0.18);
        assertThat(usageNode.get("estimateSource").asText()).isEqualTo("CALIBRATED");
        assertThat(usageNode.get("latestCompactionEntryId").asText()).isEqualTo("cmp-1");
        assertThat(usageNode.get("compactionCount").asLong()).isEqualTo(2L);

        ContextUsage noCompactionUsage = new ContextUsage(
                0L, 0L, 0L, 10L, 0L, 0L,
                10L, 10L, 100L, 80L, 55L,
                120L, 20L, EstimateSource.HEURISTIC, null, 0L);
        JsonNode nullEntryNode = serializer.toJsonNode(
                new AgentEvent.ContextUsageUpdated("s1", "r1", noCompactionUsage));
        assertThat(nullEntryNode.has("latestCompactionEntryId")).isTrue();
        assertThat(nullEntryNode.get("latestCompactionEntryId").isNull()).isTrue();

        JsonNode startedNode = serializer.toJsonNode(
                new AgentEvent.ContextCompactionStarted("s1", "r1", CompactionTrigger.THRESHOLD, 8500L));
        assertThat(startedNode.get("type").asText()).isEqualTo("context_compaction_started");
        assertThat(startedNode.get("trigger").asText()).isEqualTo("THRESHOLD");
        assertThat(startedNode.get("tokensBefore").asLong()).isEqualTo(8500L);

        CompactionDetails details = new CompactionDetails(
                CompactionDetails.CURRENT_VERSION,
                "THRESHOLD",
                "model",
                "cmp-0",
                true,
                6,
                4,
                "CALIBRATED",
                42L,
                "keep Authorization: Bearer sk-custom-secret",
                Usage.ZERO);
        CompactionPayload payload = new CompactionPayload(
                "entry-9", "summary Bearer sk-summary-secret", 8500L, 3200L, details);
        JsonNode compactedNode = serializer.toJsonNode(
                new AgentEvent.ContextCompacted("s1", "r1", payload));
        assertThat(compactedNode.get("type").asText()).isEqualTo("context_compacted");
        assertThat(compactedNode.get("firstKeptEntryId").asText()).isEqualTo("entry-9");
        assertThat(compactedNode.get("summary").asText()).doesNotContain("sk-summary-secret");
        assertThat(compactedNode.get("tokensBefore").asLong()).isEqualTo(8500L);
        assertThat(compactedNode.get("tokensAfter").asLong()).isEqualTo(3200L);
        assertThat(compactedNode.get("savedTokens").asLong()).isEqualTo(5300L);
        JsonNode detailsNode = compactedNode.get("details");
        assertThat(detailsNode.get("trigger").asText()).isEqualTo("THRESHOLD");
        assertThat(detailsNode.get("strategy").asText()).isEqualTo("model");
        assertThat(detailsNode.get("splitTurn").asBoolean()).isTrue();
        assertThat(detailsNode.get("removedMessages").asInt()).isEqualTo(6);
        assertThat(detailsNode.get("retainedMessages").asInt()).isEqualTo(4);
        assertThat(detailsNode.get("durationMillis").asLong()).isEqualTo(42L);
        assertThat(detailsNode.get("estimateSource").asText()).isEqualTo("CALIBRATED");
        assertThat(detailsNode.get("customInstructions").asText()).doesNotContain("sk-custom-secret");

        JsonNode legacyCompacted = serializer.toJsonNode(new AgentEvent.ContextCompacted(
                "s1", "r1", new CompactionPayload("entry-1", "legacy", 500L, 700L)));
        assertThat(legacyCompacted.get("savedTokens").asLong()).isZero();
        assertThat(legacyCompacted.has("details")).isFalse();

        JsonNode failedNode = serializer.toJsonNode(new AgentEvent.ContextCompactionFailed(
                "s1", "r1", CompactionTrigger.OVERFLOW, "failed Authorization: Bearer sk-fail", true));
        assertThat(failedNode.get("type").asText()).isEqualTo("context_compaction_failed");
        assertThat(failedNode.get("trigger").asText()).isEqualTo("OVERFLOW");
        assertThat(failedNode.get("reason").asText()).doesNotContain("sk-fail");
        assertThat(failedNode.get("recoverable").asBoolean()).isTrue();
    }

    private static void awaitWorkersDrained(AgentSseBridge bridge) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (bridge.activeWriterThreadCount() == 0 && bridge.activeReplayThreadCount() == 0) {
                return;
            }
            Thread.sleep(10L);
        }
        assertThat(bridge.activeWriterThreadCount()).isZero();
        assertThat(bridge.activeReplayThreadCount()).isZero();
    }

    private static AgentResult completedResult() {
        return new AgentResult(
                "s1", "r1", RunState.COMPLETED, null, List.of(), Usage.ZERO, 1, Duration.ZERO, null);
    }

    private static final class RecordingBridge extends AgentSseBridge {
        RecordingBridge(Duration heartbeatInterval, String epoch) {
            super(MAPPER, heartbeatInterval, epoch);
        }

        @Override
        protected SseEmitter createEmitter(Duration timeout) {
            return new RecordingEmitter(timeout.toMillis());
        }
    }

    private static final class BlockingBridge extends AgentSseBridge {
        private final CountDownLatch blockSend;
        private final CountDownLatch sendEntered;

        BlockingBridge(CountDownLatch blockSend, CountDownLatch sendEntered) {
            super(MAPPER, Duration.ofSeconds(10), "epoch-1");
            this.blockSend = blockSend;
            this.sendEntered = sendEntered;
        }

        @Override
        protected SseEmitter createEmitter(Duration timeout) {
            return new RecordingEmitter(timeout.toMillis()) {
                private final AtomicBoolean blockedOnce = new AtomicBoolean();

                @Override
                public void send(SseEvent event) {
                    if (blockedOnce.compareAndSet(false, true)) {
                        sendEntered.countDown();
                        try {
                            blockSend.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    super.send(event);
                }
            };
        }
    }

    private static class RecordingEmitter extends SseEmitter {
        final List<SseEvent> events = new CopyOnWriteArrayList<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        private final CountDownLatch completedLatch = new CountDownLatch(1);

        RecordingEmitter(long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEvent event) {
            events.add(event);
        }

        @Override
        public void error(Throwable cause) {
            error.compareAndSet(null, cause);
            if (onError != null) {
                onError.accept(cause);
            }
        }

        @Override
        public void complete() {
            super.complete();
            completedLatch.countDown();
        }

        boolean awaitCompleted(long seconds) throws InterruptedException {
            return completedLatch.await(seconds, TimeUnit.SECONDS);
        }

        boolean awaitEventCount(int expected, long seconds) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (System.nanoTime() < deadline) {
                if (events.size() >= expected) {
                    return true;
                }
                Thread.sleep(10L);
            }
            return events.size() >= expected;
        }
    }

    private static final class FakeRun implements AgentRun {
        private final EventStream<AgentEvent, AgentResult> stream;
        volatile boolean aborted;

        FakeRun(EventStream<AgentEvent, AgentResult> stream) {
            this.stream = stream;
        }

        @Override
        public String runId() {
            return "r1";
        }

        @Override
        public String sessionId() {
            return "s1";
        }

        @Override
        public RunState state() {
            return RunState.RUNNING;
        }

        @Override
        public EventStream<AgentEvent, AgentResult> events() {
            return stream;
        }

        @Override
        public void abort(String reason) {
            aborted = true;
        }
    }
}
