/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.governance.RunBudget;
import io.github.kongweiguang.ja.agent.domain.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.domain.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ItemState;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.domain.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for Ja 1.0 lifecycle event records, milestone classification, and middleware observation.
 *
 * @author kongweiguang
 */
class AgentLifecycleEventTest {
    private static final SessionKey SESSION_KEY = SessionKey.of("session-1");
    private static final RunKey RUN_KEY = RunKey.of(SESSION_KEY, "run-1");
    private static final RunKey CHILD_RUN_KEY = RunKey.of(SessionKey.of("child-session-1"), "child-run-1");
    private static final ModelRef MODEL = ModelRef.mock("test-model");
    private static final Instant CREATED = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant EXPIRES = Instant.parse("2026-01-01T00:05:00Z");

    /** Verifies suspension opened and item resolved events carry valid batches, items, and versions. */
    @Test
    void validatesSuspensionLifecycleEvents() {
        SuspensionBatch batch = suspensionBatch();
        AgentEvent.SuspensionOpened opened = new AgentEvent.SuspensionOpened(RUN_KEY, batch);
        assertInstanceOf(AgentEvent.class, opened);
        assertEquals(RUN_KEY, opened.runKey());
        assertEquals("session-1", opened.sessionId());
        assertEquals("run-1", opened.runId());
        assertSame(batch, opened.batch());
        assertEquals("suspension.opened", AgentEvent.eventType(opened));
        assertTrue(opened.isMilestone());
        assertThrows(NullPointerException.class, () -> new AgentEvent.SuspensionOpened(null, batch));
        assertThrows(NullPointerException.class, () -> new AgentEvent.SuspensionOpened(RUN_KEY, null));

        SuspensionItem item = resolvedItem();
        AgentEvent.SuspensionItemResolved resolved =
                new AgentEvent.SuspensionItemResolved(RUN_KEY, "batch-1", item, 3L);
        assertInstanceOf(AgentEvent.class, resolved);
        assertSame(item, resolved.item());
        assertEquals(3L, resolved.batchRevision());
        assertEquals("suspension.item_resolved", AgentEvent.eventType(resolved));
        new AgentEvent.SuspensionItemResolved(RUN_KEY, "batch-1", item, 0L);
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.SuspensionItemResolved(RUN_KEY, "batch-1", item, -1L));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.SuspensionItemResolved(RUN_KEY, " ", item, 1L));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.SuspensionItemResolved(RUN_KEY, "batch-1", null, 1L));
    }

    /** Verifies suspension and resume events require identity, reason/batch, and non-negative turn index. */
    @Test
    void validatesSuspendedAndResumedEvents() {
        AgentEvent.RunSuspended suspended = new AgentEvent.RunSuspended(RUN_KEY, "batch-1", 0);
        AgentEvent.RunResumed resumed = new AgentEvent.RunResumed(RUN_KEY, "batch resolved", 2);
        assertEquals("batch-1", suspended.batchId());
        assertEquals(0, suspended.turnIndex());
        assertEquals("run.suspended", AgentEvent.eventType(suspended));
        assertEquals("batch resolved", resumed.reason());
        assertEquals(2, resumed.turnIndex());
        assertEquals("run.resumed", AgentEvent.eventType(resumed));

        assertThrows(NullPointerException.class, () -> new AgentEvent.RunSuspended(null, "batch-1", 1));
        assertThrows(IllegalArgumentException.class, () -> new AgentEvent.RunSuspended(RUN_KEY, " ", 1));
        assertThrows(IllegalArgumentException.class, () -> new AgentEvent.RunSuspended(RUN_KEY, "batch-1", -1));
        assertThrows(NullPointerException.class, () -> new AgentEvent.RunResumed(null, "reason", 1));
        assertThrows(IllegalArgumentException.class, () -> new AgentEvent.RunResumed(RUN_KEY, " ", 1));
        assertThrows(IllegalArgumentException.class, () -> new AgentEvent.RunResumed(RUN_KEY, "reason", -1));
    }

    /** Verifies model call start and end events validate attempt correlation, model, usage, and duration. */
    @Test
    void validatesModelCallEvents() {
        AgentEvent.ModelCallStarted started =
                new AgentEvent.ModelCallStarted(RUN_KEY, 0, "attempt-1", MODEL, "turn");
        assertEquals("model.call_started", AgentEvent.eventType(started));
        assertEquals(0, started.turnIndex());
        assertEquals("attempt-1", started.attemptId());
        assertEquals(MODEL, started.model());
        assertEquals("turn", started.purpose());

        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallStarted(RUN_KEY, -1, "attempt-1", MODEL, "turn"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallStarted(RUN_KEY, 0, " ", MODEL, "turn"));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ModelCallStarted(RUN_KEY, 0, "attempt-1", null, "turn"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallStarted(RUN_KEY, 0, "attempt-1", MODEL, ""));

        Usage usage = new Usage(10, 5, 2, 1, 3, 15);
        Duration duration = Duration.ofMillis(250L);
        AgentEvent.ModelCallEnded ended = new AgentEvent.ModelCallEnded(
                RUN_KEY, 0, "attempt-1", MODEL, "turn", usage, duration, "STOP", null);
        assertEquals("model.call_ended", AgentEvent.eventType(ended));
        assertSame(usage, ended.usage());
        assertSame(duration, ended.duration());
        assertEquals("STOP", ended.stopReason());

        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallEnded(
                        RUN_KEY, -1, "attempt-1", MODEL, "turn", usage, duration, "STOP", null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallEnded(
                        RUN_KEY, 0, "attempt-1", MODEL, "turn", null, Duration.ofMillis(-1L), null, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ModelCallEnded(
                        RUN_KEY, 0, "attempt-1", MODEL, "turn", usage, duration, " ", null));
    }

    /** Verifies unknown outcome, resolution, compaction, budget, loop-guard, and correction events. */
    @Test
    void validatesOutcomeCompactionGovernanceAndCorrectionEvents() {
        AgentEvent.ToolOutcomeUnknown unknown = new AgentEvent.ToolOutcomeUnknown(
                RUN_KEY, "batch-1", 0, "call-1", "charge_card", "exec-1", "crash during execution");
        assertEquals("tool.outcome_unknown", AgentEvent.eventType(unknown));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.ToolOutcomeUnknown(
                        RUN_KEY, "batch-1", -1, "call-1", "charge_card", "exec-1", "reason"));

        AgentEvent.ToolOutcomeResolved resolved = new AgentEvent.ToolOutcomeResolved(
                RUN_KEY, "batch-1", 0, "call-1", OutcomeDisposition.CONFIRM_SUCCEEDED, "ops-1", "verified");
        assertEquals("tool.outcome_resolved", AgentEvent.eventType(resolved));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.ToolOutcomeResolved(
                        RUN_KEY, "batch-1", 0, "call-1", null, "ops-1", "verified"));

        CompactionOutcome outcome = CompactionOutcome.skipped("BELOW_THRESHOLD");
        AgentEvent.ContextCompactionStarted compStart =
                new AgentEvent.ContextCompactionStarted(RUN_KEY, CompactionTrigger.THRESHOLD, 500L);
        AgentEvent.ContextCompactionEnded compEnd =
                new AgentEvent.ContextCompactionEnded(RUN_KEY, CompactionTrigger.THRESHOLD, outcome);
        assertEquals("context.compaction_started", AgentEvent.eventType(compStart));
        assertEquals("context.compaction_ended", AgentEvent.eventType(compEnd));

        AgentEvent.BudgetUpdated budgetUpdated =
                new AgentEvent.BudgetUpdated(RUN_KEY, RunAccounting.ZERO, RunBudget.unlimited());
        assertEquals("budget.updated", AgentEvent.eventType(budgetUpdated));

        AgentEvent.LoopGuardTriggered loopGuard =
                new AgentEvent.LoopGuardTriggered(RUN_KEY, 3, "SELF_CORRECT", "repeated call");
        assertEquals("loop_guard.triggered", AgentEvent.eventType(loopGuard));

        AgentEvent.OutputCorrectionRequested correction = new AgentEvent.OutputCorrectionRequested(
                RUN_KEY, 1, 2, 3, "order.v1", "missing required field");
        assertEquals("output.correction_requested", AgentEvent.eventType(correction));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.OutputCorrectionRequested(
                        RUN_KEY, 1, 1, 2, " ", "missing required field"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.OutputCorrectionRequested(
                        RUN_KEY, 1, -1, 2, "order.v1", "missing required field"));
    }

    /** Verifies delegated sub-run ended events require terminal child states and non-blank codes. */
    @Test
    void validatesSubRunEndedEvent() {
        AgentEvent.SubRunEnded ended =
                new AgentEvent.SubRunEnded(RUN_KEY, CHILD_RUN_KEY, RunState.COMPLETED, null);
        assertEquals("sub_run.ended", AgentEvent.eventType(ended));
        assertEquals(CHILD_RUN_KEY, ended.childRunKey());
        assertEquals(RunState.COMPLETED, ended.terminalState());

        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.SubRunEnded(RUN_KEY, CHILD_RUN_KEY, RunState.RUNNING, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.SubRunEnded(RUN_KEY, CHILD_RUN_KEY, RunState.SUSPENDED, null));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.SubRunEnded(RUN_KEY, CHILD_RUN_KEY, RunState.FAILED, " "));
        assertThrows(
                NullPointerException.class,
                () -> new AgentEvent.SubRunEnded(RUN_KEY, null, RunState.COMPLETED, null));
    }

    /** Verifies streaming deltas are excluded from durable journal milestones. */
    @Test
    void classifiesTransientDeltasAsNonMilestones() {
        AssistantMessage partial = new AssistantMessage(
                List.of(TextContent.of("hi")),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.STOP,
                null,
                CREATED,
                Duration.ZERO);
        AgentEvent.MessageDelta delta =
                new AgentEvent.MessageDelta(RUN_KEY, "attempt-1", new AssistantMessageEvent.TextDelta(0, "hi", partial));
        AgentEvent.ToolExecutionUpdate update =
                new AgentEvent.ToolExecutionUpdate(RUN_KEY, "call-1", "read", ToolResult.text("partial"));
        AgentEvent.RunFailed failed =
                new AgentEvent.RunFailed(RUN_KEY, JaException.internalError("boom", null), RunState.FAILED);

        assertFalse(delta.isMilestone());
        assertFalse(update.isMilestone());
        assertTrue(failed.isMilestone());
        assertEquals("message.delta", AgentEvent.eventType(delta));
        assertEquals("tool.execution_update", AgentEvent.eventType(update));
        assertEquals("run.failed", AgentEvent.eventType(failed));
        assertThrows(
                IllegalArgumentException.class,
                () -> new AgentEvent.RunFailed(
                        RUN_KEY, JaException.internalError("boom", null), RunState.COMPLETED));
    }

    /** Verifies the default middleware observeRun hook is empty and can be overridden using RunKey. */
    @Test
    void defaultObserveRunReturnsEmptyOptional() {
        AgentMiddleware defaults = new AgentMiddleware() {};

        assertEquals(0, defaults.order());
        Optional<EventSubscriber<AgentEvent>> observed = defaults.observeRun(RUN_KEY);
        assertTrue(observed.isEmpty());

        EventSubscriber<AgentEvent> observer = event -> {};
        AgentMiddleware custom = new AgentMiddleware() {
            @Override
            public Optional<EventSubscriber<AgentEvent>> observeRun(RunKey key) {
                return Optional.of(observer);
            }
        };
        assertEquals(Optional.of(observer), custom.observeRun(RUN_KEY));
    }

    /** Creates one pending suspension item backed by a redacted approval request. */
    private static SuspensionItem pendingItem() {
        return new SuspensionItem(
                "item-1",
                0,
                "batch-1:0",
                new ApprovalRequest("call-1", "refund_order", JsonObject.empty(), "requires approval"),
                EXPIRES,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
    }

    /** Creates one resolved approval item matching the request kind. */
    private static SuspensionItem resolvedItem() {
        return new SuspensionItem(
                "item-1",
                0,
                "batch-1:0",
                new ApprovalRequest("call-1", "refund_order", JsonObject.empty(), "requires approval"),
                EXPIRES,
                ItemState.ANSWERED,
                new ApprovalAnswer(true, "approved"),
                "user-1",
                "op-1",
                CREATED);
    }

    /** Creates one immutable open suspension batch fixture. */
    private static SuspensionBatch suspensionBatch() {
        return new SuspensionBatch(
                "batch-1",
                RUN_KEY,
                0L,
                SuspensionState.OPEN,
                List.of(pendingItem()),
                CREATED,
                null);
    }
}
