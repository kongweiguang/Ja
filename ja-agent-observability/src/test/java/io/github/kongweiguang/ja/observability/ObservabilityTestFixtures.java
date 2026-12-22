/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.governance.RunBudget;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Shared Ja 1.0 event and domain fixtures for observability unit tests.
 *
 * @author kongweiguang
 */
final class ObservabilityTestFixtures {
    static final String SESSION_ID = "session-high-cardinality-7f3a";
    static final String RUN_ID = "run-high-cardinality-91bc";
    static final RunKey RUN_KEY = runKey(SESSION_ID, RUN_ID);
    static final Instant CREATED = Instant.parse("2026-01-01T00:00:00.000Z");
    static final Instant EXPIRES = Instant.parse("2026-01-02T00:00:00.000Z");
    static final ModelRef OPENAI_COMPLETIONS = ModelRef.openAi("gpt-secret-model");
    static final ModelRef OPENAI_RESPONSES = ModelRef.openAiResponses("gpt-5");
    static final ModelRef ANTHROPIC_MODEL = ModelRef.anthropic("claude-sonnet-4");

    private static final AtomicLong SEQUENCE = new AtomicLong();

    /** Prevents instantiation. */
    private ObservabilityTestFixtures() {
    }

    /** Creates a default-partition {@link RunKey} for tests. */
    static RunKey runKey(String sessionId, String runId) {
        return RunKey.of(SessionKey.of(sessionId), runId);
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
    static AgentResult<String> completedResult() {
        return completedResult(RUN_KEY);
    }

    /** Builds a completed run result bound to the supplied run key. */
    static AgentResult<String> completedResult(RunKey key) {
        return new AgentResult<>(
                key,
                RunState.COMPLETED,
                assistantMessage(),
                "done",
                Usage.ZERO,
                RunAccounting.ZERO,
                1,
                Duration.ofMillis(1),
                null,
                null);
    }

    /** Builds a failed JaException without leaking anything sensitive. */
    static JaException error(String message) {
        return JaException.internalError(message, null);
    }

    /** Builds an accounting snapshot with an explicit USD estimated cost. */
    static RunAccounting accountingWithCost(String amount, boolean unknownUsage) {
        return new RunAccounting(
                1,
                0,
                new Usage(10, 5, 0, 0, 0, 15),
                Usage.ZERO,
                unknownUsage,
                1,
                Duration.ofMillis(10),
                new MoneyAmount(new BigDecimal(amount), "USD"));
    }

    /** Builds an accounting snapshot with no pricing configured. */
    static RunAccounting accountingWithoutCost(boolean unknownUsage) {
        return new RunAccounting(
                1,
                0,
                Usage.ZERO,
                Usage.ZERO,
                unknownUsage,
                1,
                Duration.ofMillis(10),
                null);
    }

    /** Returns an unlimited run budget for test events. */
    static RunBudget unlimitedBudget() {
        return RunBudget.unlimited();
    }

    /** Builds a pending approval {@link SuspensionItem}. */
    static SuspensionItem pendingApprovalItem(
            String itemId, int ordinal, String toolName, Instant expiresAt) {
        return new SuspensionItem(
                itemId,
                ordinal,
                "intent-" + itemId,
                new ApprovalRequest("call-" + itemId, toolName, JsonObject.empty(), "needs review"),
                expiresAt,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
    }

    /** Builds a resolved approval {@link SuspensionItem}. */
    static SuspensionItem resolvedApprovalItem(
            String itemId,
            int ordinal,
            String toolName,
            ItemState state,
            boolean approved,
            Instant decidedAt) {
        return new SuspensionItem(
                itemId,
                ordinal,
                "intent-" + itemId,
                new ApprovalRequest("call-" + itemId, toolName, JsonObject.empty(), "needs review"),
                EXPIRES,
                state,
                state == ItemState.EXPIRED || state == ItemState.CANCELLED
                        ? null
                        : new ApprovalAnswer(approved, "decision"),
                "operator-1",
                "op-" + itemId,
                decidedAt);
    }

    /** Builds a pending user-input {@link SuspensionItem}. */
    static SuspensionItem pendingInputItem(String itemId, int ordinal) {
        return new SuspensionItem(
                itemId,
                ordinal,
                "intent-" + itemId,
                new InputRequest("Refund Reason", "Select reason", JsonObject.empty()),
                EXPIRES,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
    }

    /** Builds an answered user-input {@link SuspensionItem}. */
    static SuspensionItem answeredInputItem(String itemId, int ordinal, Instant decidedAt) {
        return new SuspensionItem(
                itemId,
                ordinal,
                "intent-" + itemId,
                new InputRequest("Refund Reason", "Select reason", JsonObject.empty()),
                EXPIRES,
                ItemState.ANSWERED,
                new InputSubmission(JsonObject.empty()),
                "user-1",
                "op-" + itemId,
                decidedAt);
    }

    /** Builds an open {@link SuspensionBatch}. */
    static SuspensionBatch openBatch(
            RunKey key, String batchId, List<SuspensionItem> items, Instant createdAt) {
        return new SuspensionBatch(
                batchId, key, 1L, SuspensionState.OPEN, items, createdAt, null);
    }
}
