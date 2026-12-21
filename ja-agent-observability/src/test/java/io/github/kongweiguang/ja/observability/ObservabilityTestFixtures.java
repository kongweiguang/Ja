/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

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
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared event and domain fixtures for observability unit tests.
 *
 * @author kongweiguang
 */
final class ObservabilityTestFixtures {
    static final String SESSION_ID = "session-high-cardinality-7f3a";
    static final String RUN_ID = "run-high-cardinality-91bc";
    static final Instant CREATED = Instant.parse("2026-01-01T00:00:00.000Z");
    static final Instant EXPIRES = Instant.parse("2026-01-02T00:00:00.000Z");

    private static final AtomicLong SEQUENCE = new AtomicLong();

    /** Prevents instantiation. */
    private ObservabilityTestFixtures() {
    }

    /** Wraps one event in a valid sequence envelope. */
    static SequencedEvent<AgentEvent> sequenced(AgentEvent event) {
        return new SequencedEvent<>(SEQUENCE.incrementAndGet(), Instant.now(), event);
    }

    /** Feeds every supplied event to one subscriber in order. */
    static void feed(EventSubscriber<AgentEvent> subscriber, AgentEvent... events) {
        for (AgentEvent event : events) {
            subscriber.onEvent(sequenced(event));
        }
    }

    /** Builds a minimal assistant message for TurnEnd events. */
    static AssistantMessage assistantMessage() {
        return new AssistantMessage(
                List.of(TextContent.of("done")),
                ModelApi.OPENAI_COMPLETIONS,
                "openai",
                "gpt-test",
                "resp-1",
                Usage.ZERO,
                StopReason.STOP,
                null,
                Instant.now(),
                Duration.ZERO);
    }

    /** Builds a completed run result for RunCompleted events. */
    static AgentResult completedResult() {
        return new AgentResult(
                SESSION_ID,
                RUN_ID,
                RunState.COMPLETED,
                assistantMessage(),
                List.of(),
                Usage.ZERO,
                1,
                Duration.ofMillis(1),
                null);
    }

    /** Builds a failed JaException without leaking anything sensitive. */
    static JaException error(String message) {
        return JaException.internalError(message, null);
    }

    /** Builds a pending approval view for one frozen tool call. */
    static ApprovalView pendingView(
            String approvalId,
            String batchId,
            String toolName,
            Instant createdAt) {
        ApprovalRequest request = new ApprovalRequest(
                approvalId,
                batchId,
                SessionKey.of(SESSION_ID),
                RUN_ID,
                0,
                0,
                "call-" + approvalId,
                toolName,
                JsonObject.empty(),
                "requires approval",
                7L,
                "tip-1",
                createdAt,
                createdAt.plus(Duration.ofHours(24)));
        return new ApprovalView(request, ApprovalStatus.PENDING, null);
    }

    /** Builds a resolved approval view with a concrete decision and timestamp. */
    static ApprovalView resolvedView(
            String approvalId,
            String batchId,
            String toolName,
            Instant createdAt,
            ApprovalDecision decision,
            Instant decidedAt) {
        ApprovalRequest request = pendingView(approvalId, batchId, toolName, createdAt).request();
        ApprovalResolution resolution = new ApprovalResolution(
                approvalId,
                decision,
                "user-1",
                "decision",
                decidedAt);
        return new ApprovalView(request, ApprovalStatus.fromDecision(decision), resolution);
    }

    /** Builds a cancelled approval view which has no resolution timestamp. */
    static ApprovalView cancelledView(
            String approvalId,
            String batchId,
            String toolName,
            Instant createdAt) {
        ApprovalRequest request = pendingView(approvalId, batchId, toolName, createdAt).request();
        return new ApprovalView(request, ApprovalStatus.CANCELLED, null);
    }

    /** Builds an approval batch snapshot with the server time fixed to the supplied instant. */
    static ApprovalBatchView batch(
            String batchId,
            List<ApprovalView> approvals,
            Instant serverTime) {
        return new ApprovalBatchView(batchId, RUN_ID, 0L, 7L, approvals, serverTime);
    }
}
