/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.FakeRun;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.RecordingEmitter;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.TestSseBridge;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies approval and suspension SSE projection, orderly completion on suspension, and replay
 * after reconnect using Last-Event-ID semantics.
 *
 * @author kongweiguang
 */
class AgentApprovalSseBridgeTest {
    private static final String SESSION_ID = "session-1";
    private static final String RUN_ID = "run-1";
    private static final Instant NOW = Instant.parse("2026-06-01T08:00:00Z");

    /** Serializes every approval and suspension event as a flat, explicit safe DTO. */
    @Test
    void serializesApprovalAndSuspensionEventsSafely() throws Exception {
        AgentEventSerializer serializer = new AgentEventSerializer(MAPPER);
        ApprovalBatchView batch = pendingBatch();
        ApprovalView approved = approvedView();

        AgentEvent.ApprovalRequested requested =
                new AgentEvent.ApprovalRequested(SESSION_ID, RUN_ID, batch);
        AgentEvent.ApprovalResolved resolved =
                new AgentEvent.ApprovalResolved(SESSION_ID, RUN_ID, approved, 2L);
        AgentEvent.RunSuspended suspended =
                new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 2);
        AgentEvent.RunResumed resumed =
                new AgentEvent.RunResumed(SESSION_ID, RUN_ID, "batch-1", 2);

        assertThat(AgentEventSerializer.eventName(requested)).isEqualTo("approval_requested");
        assertThat(AgentEventSerializer.eventName(resolved)).isEqualTo("approval_resolved");
        assertThat(AgentEventSerializer.eventName(suspended)).isEqualTo("run_suspended");
        assertThat(AgentEventSerializer.eventName(resumed)).isEqualTo("run_resumed");

        JsonNode requestedNode = MAPPER.readTree(serializer.serialize(requested));
        assertThat(requestedNode.path("type").asText()).isEqualTo("approval_requested");
        assertThat(requestedNode.path("sessionId").asText()).isEqualTo(SESSION_ID);
        assertThat(requestedNode.path("runId").asText()).isEqualTo(RUN_ID);
        JsonNode batchNode = requestedNode.path("batch");
        assertThat(batchNode.path("batchId").asText()).isEqualTo("batch-1");
        assertThat(batchNode.path("runId").asText()).isEqualTo(RUN_ID);
        assertThat(batchNode.path("batchVersion").asLong()).isEqualTo(1L);
        assertThat(batchNode.path("expectedSessionVersion").asLong()).isEqualTo(7L);
        assertThat(batchNode.path("serverTime").asText()).isEqualTo(NOW.toString());
        JsonNode approval = batchNode.path("approvals").get(0);
        assertThat(approval.path("approvalId").asText()).isEqualTo("approval-1");
        assertThat(approval.path("toolCallId").asText()).isEqualTo("call-1");
        assertThat(approval.path("toolName").asText()).isEqualTo("refund_order");
        assertThat(approval.path("reason").asText()).isEqualTo("Refund exceeds threshold");
        assertThat(approval.path("status").asText()).isEqualTo("PENDING");
        assertThat(approval.path("createdAt").asText()).isEqualTo(NOW.toString());
        assertThat(approval.path("expiresAt").asText())
                .isEqualTo(NOW.plus(Duration.ofMinutes(10)).toString());
        assertThat(approval.path("argumentSummary").path("orderId").asText())
                .isEqualTo("ORD-123");
        assertThat(approval.path("argumentSummary").path("apiKey").asText())
                .isEqualTo("[redacted]");
        assertThat(approval.path("resolution").isNull()).isTrue();

        JsonNode resolvedNode = MAPPER.readTree(serializer.serialize(resolved));
        assertThat(resolvedNode.path("type").asText()).isEqualTo("approval_resolved");
        assertThat(resolvedNode.path("batchVersion").asLong()).isEqualTo(2L);
        JsonNode resolvedApproval = resolvedNode.path("approval");
        assertThat(resolvedApproval.path("approvalId").asText()).isEqualTo("approval-1");
        assertThat(resolvedApproval.path("status").asText()).isEqualTo("APPROVED");
        assertThat(resolvedApproval.path("resolution").path("decision").asText())
                .isEqualTo("APPROVE");
        assertThat(resolvedApproval.path("resolution").path("decidedBy").asText())
                .isEqualTo("alice");
        assertThat(resolvedApproval.path("resolution").path("decidedAt").asText())
                .isEqualTo(NOW.plusSeconds(5).toString());

        JsonNode suspendedNode = MAPPER.readTree(serializer.serialize(suspended));
        assertThat(suspendedNode.path("type").asText()).isEqualTo("run_suspended");
        assertThat(suspendedNode.path("batchId").asText()).isEqualTo("batch-1");
        assertThat(suspendedNode.path("turnIndex").asInt()).isEqualTo(2);

        JsonNode resumedNode = MAPPER.readTree(serializer.serialize(resumed));
        assertThat(resumedNode.path("type").asText()).isEqualTo("run_resumed");
        assertThat(resumedNode.path("batchId").asText()).isEqualTo("batch-1");
        assertThat(resumedNode.path("turnIndex").asInt()).isEqualTo(2);
    }

    /** Completes the SSE response after run_suspended without cancelling the run, then reconnects. */
    @Test
    void completesOnSuspendAndReplaysAfterSequenceOnReconnect() throws Exception {
        FakeRun run = new FakeRun(SESSION_ID, RUN_ID);
        RecordingEmitter first = new RecordingEmitter();
        RecordingEmitter second = new RecordingEmitter();
        try (TestSseBridge bridge = new TestSseBridge(Duration.ofSeconds(15), first, second)) {
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER, true);
            run.emit(new AgentEvent.ApprovalRequested(SESSION_ID, RUN_ID, pendingBatch()));
            run.emit(new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 1));

            first.awaitFrames(2);
            first.awaitCompletion();
            assertThat(first.frames()).extracting(AgentSseTestSupport::eventNameOf)
                    .containsExactly("approval_requested", "run_suspended");
            assertThat(first.frames().get(1)).contains("\"batchId\":\"batch-1\"").contains("\"turnIndex\":1");
            long suspendedSequence = AgentSseTestSupport.sequenceOf(first.frames().get(1));
            assertThat(run.abortInvocations).hasValue(0);

            run.emit(new AgentEvent.ApprovalResolved(SESSION_ID, RUN_ID, approvedView(), 2L));
            run.emit(new AgentEvent.RunResumed(SESSION_ID, RUN_ID, "batch-1", 1));
            run.emit(new AgentEvent.TurnStarted(SESSION_ID, RUN_ID, 2));
            AssistantMessage finalMessage = new AssistantMessage(
                    List.of(TextContent.of("refund approved")),
                    ModelApi.MOCK,
                    "mock",
                    "test-model",
                    null,
                    new Usage(10, 5, 0, 0, 0, 15),
                    StopReason.STOP,
                    null,
                    NOW,
                    Duration.ofMillis(25));
            run.complete(new AgentResult(
                    SESSION_ID,
                    RUN_ID,
                    RunState.COMPLETED,
                    finalMessage,
                    List.of(),
                    new Usage(10, 5, 0, 0, 0, 15),
                    2,
                    Duration.ofMillis(100),
                    null));
            assertThat(run.abortInvocations).hasValue(0);

            bridge.bridge(run, suspendedSequence, Duration.ofSeconds(5), MAPPER, false);
            second.awaitFrames(4);
            second.awaitCompletion();
            assertThat(second.frames()).extracting(AgentSseTestSupport::eventNameOf)
                    .containsExactly(
                            "approval_resolved", "run_resumed", "turn_started", "run_completed");
            assertThat(second.frames())
                    .extracting(AgentSseTestSupport::sequenceOf)
                    .containsExactly(
                            suspendedSequence + 1,
                            suspendedSequence + 2,
                            suspendedSequence + 3,
                            suspendedSequence + 4);
            assertThat(run.abortInvocations).hasValue(0);
        } finally {
            run.close();
        }
    }

    /** Replay of an already suspended run emits run_suspended and completes without subscribing live. */
    @Test
    void replayOfSuspendedHistoryCompletesWhenEnabled() throws Exception {
        FakeRun run = new FakeRun(SESSION_ID, RUN_ID);
        run.emit(new AgentEvent.ApprovalRequested(SESSION_ID, RUN_ID, pendingBatch()));
        run.emit(new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 1));
        RecordingEmitter emitter = new RecordingEmitter();
        try (TestSseBridge bridge = new TestSseBridge(Duration.ofSeconds(15), emitter)) {
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER, true);
            emitter.awaitFrames(2);
            emitter.awaitCompletion();
            assertThat(emitter.frames()).extracting(AgentSseTestSupport::eventNameOf)
                    .containsExactly("approval_requested", "run_suspended");
            assertThat(run.abortInvocations).hasValue(0);
        } finally {
            run.close();
        }
    }

    /** Explicit keep-open mode still follows the same response after run_suspended on demand. */
    @Test
    void explicitKeepOpenModeStaysOpenAcrossSuspensionAndResume() throws Exception {
        FakeRun run = new FakeRun(SESSION_ID, RUN_ID);
        RecordingEmitter emitter = new RecordingEmitter();
        try (TestSseBridge bridge = new TestSseBridge(Duration.ofSeconds(15), emitter)) {
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER, false);
            run.emit(new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 1));
            emitter.awaitFrames(1);
            assertThat(emitter.isCompleted()).isFalse();
            assertThat(emitter.frames().get(0)).contains("event:run_suspended");
            bridge.awaitNoActiveWriters();

            run.emit(new AgentEvent.RunResumed(SESSION_ID, RUN_ID, "batch-1", 1));
            emitter.awaitFrames(2);
            assertThat(emitter.isCompleted()).isFalse();
            assertThat(emitter.frames().get(1)).contains("event:run_resumed");
            bridge.awaitNoActiveWriters();

            run.completeSuccessfully();
            emitter.awaitFrames(3);
            emitter.awaitCompletion();
            assertThat(emitter.frames()).extracting(AgentSseTestSupport::eventNameOf)
                    .containsExactly("run_suspended", "run_resumed", "run_completed");
            assertThat(run.abortInvocations).hasValue(0);
        } finally {
            run.close();
        }
    }

    /** Verifies every SSE frame emitted by the bridge carries the same stream epoch. */
    @Test
    void everySseFrameCarriesStableStreamEpoch() throws Exception {
        FakeRun run = new FakeRun(SESSION_ID, RUN_ID);
        RecordingEmitter emitter = new RecordingEmitter();
        try (TestSseBridge bridge = new TestSseBridge(Duration.ofSeconds(15), emitter)) {
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER, false);
            run.emit(new AgentEvent.RunStarted(SESSION_ID, RUN_ID));
            run.emit(new AgentEvent.RunSuspended(SESSION_ID, RUN_ID, "batch-1", 1));
            run.completeSuccessfully();

            emitter.awaitFrames(3);
            emitter.awaitCompletion();
            assertThat(emitter.frames()).hasSize(3);
            String epoch = bridge.streamEpoch();
            assertThat(epoch).isNotBlank();
            for (String frame : emitter.frames()) {
                String data = frame.lines()
                        .filter(line -> line.startsWith("data:"))
                        .findFirst()
                        .orElseThrow()
                        .substring(5)
                        .trim();
                JsonNode node = MAPPER.readTree(data);
                assertThat(node.path("streamEpoch").asText()).isEqualTo(epoch);
            }
        } finally {
            run.close();
        }
    }

    /** Verifies an explicitly configured stream epoch is emitted on every connection frame. */
    @Test
    void explicitStreamEpochIsEmittedOnStreamEvents() throws Exception {
        FakeRun run = new FakeRun(SESSION_ID, RUN_ID);
        RecordingEmitter emitter = new RecordingEmitter();
        try (TestSseBridge bridge =
                new TestSseBridge(Duration.ofSeconds(15), "epoch-explicit-1", emitter)) {
            assertThat(bridge.streamEpoch()).isEqualTo("epoch-explicit-1");
            bridge.bridge(run, 0, Duration.ofSeconds(5));
            run.emit(new AgentEvent.RunStarted(SESSION_ID, RUN_ID));
            run.completeSuccessfully();

            emitter.awaitFrames(2);
            emitter.awaitCompletion();
            for (String frame : emitter.frames()) {
                String data = frame.lines()
                        .filter(line -> line.startsWith("data:"))
                        .findFirst()
                        .orElseThrow()
                        .substring(5)
                        .trim();
                assertThat(MAPPER.readTree(data).path("streamEpoch").asText())
                        .isEqualTo("epoch-explicit-1");
            }
        } finally {
            run.close();
        }
    }

    /** Builds one pending approval batch with a safe projected argument summary. */
    private static ApprovalBatchView pendingBatch() {
        return new ApprovalBatchView(
                "batch-1", RUN_ID, 1L, 7L, List.of(pendingView()), NOW);
    }

    /** Builds one pending approval view fixture. */
    private static ApprovalView pendingView() {
        return new ApprovalView(request(), ApprovalStatus.PENDING, null);
    }

    /** Builds one approved approval view fixture with its recorded resolution. */
    private static ApprovalView approvedView() {
        ApprovalResolution resolution = new ApprovalResolution(
                "approval-1",
                ApprovalDecision.APPROVE,
                "alice",
                "approved by operator",
                NOW.plusSeconds(5));
        return new ApprovalView(request(), ApprovalStatus.APPROVED, resolution);
    }

    /** Builds one valid approval request fixture. */
    private static ApprovalRequest request() {
        JsonObject summary = JsonObject.builder()
                .put("orderId", "ORD-123")
                .put("apiKey", "[redacted]")
                .build();
        return new ApprovalRequest(
                "approval-1",
                "batch-1",
                SessionKey.of(SESSION_ID),
                RUN_ID,
                1,
                0,
                "call-1",
                "refund_order",
                summary,
                "Refund exceeds threshold",
                7L,
                "entry-7",
                NOW,
                NOW.plus(Duration.ofMinutes(10)));
    }
}
