/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.testkit;

import io.github.kongweiguang.ja.agent.domain.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.opentest4j.AssertionFailedError;

/**
 * Unit tests verifying every fluent assertion in {@link AgentEventAssertions}.
 *
 * @author kongweiguang
 */
final class AgentEventAssertionsTest {
    private static final RunKey RUN_KEY = RunKey.of(SessionKey.of("s-assert"), "r-assert");
    private static final Instant T0 = ManualClock.DEFAULT_INITIAL;

    /** Verifies happy-path assertions pass for a properly closed event timeline. */
    @Test
    void passesOnBalancedCompletedTimeline() {
        List<AgentEvent> events = List.of(
                new AgentEvent.RunStarted(RUN_KEY, "default"),
                new AgentEvent.ContextCompactionStarted(RUN_KEY, CompactionTrigger.THRESHOLD, 500L),
                new AgentEvent.ContextCompactionEnded(
                        RUN_KEY, CompactionTrigger.THRESHOLD, CompactionOutcome.skipped("BELOW_THRESHOLD")),
                new AgentEvent.ToolExecutionStart(
                        RUN_KEY, "c-1", "lookup", "exec-1", 0, JsonObject.empty()),
                new AgentEvent.ToolExecutionEnd(
                        RUN_KEY, "c-1", "lookup", "exec-1", ToolResult.text("ok")),
                new AgentEvent.RunCompleted(RUN_KEY, completedResult()));

        AgentEventAssertions.assertThat(events)
                .assertCompleted()
                .assertContainsEvent(AgentEvent.ToolExecutionEnd.class)
                .assertDoesNotContainEvent(AgentEvent.RunFailed.class)
                .assertNoDanglingToolCalls()
                .assertCompactionClosed()
                .assertOrder(
                        AgentEvent.RunStarted.class,
                        AgentEvent.ContextCompactionStarted.class,
                        AgentEvent.ContextCompactionEnded.class,
                        AgentEvent.ToolExecutionStart.class,
                        AgentEvent.ToolExecutionEnd.class,
                        AgentEvent.RunCompleted.class);
    }

    /** Verifies {@code assertFailed} checks typed error codes. */
    @Test
    void assertsFailedErrorCode() {
        List<AgentEvent> events = List.of(
                new AgentEvent.RunStarted(RUN_KEY, "default"),
                new AgentEvent.RunFailed(RUN_KEY, JaException.budgetExceeded("over cap"), RunState.FAILED));

        AgentEventAssertions.assertThat(events).assertFailed(JaErrorCode.BUDGET_EXCEEDED);
        Assertions.assertThrows(
                AssertionFailedError.class,
                () -> AgentEventAssertions.assertThat(events).assertFailed(JaErrorCode.INTERNAL_ERROR));
        Assertions.assertThrows(
                AssertionFailedError.class,
                () -> AgentEventAssertions.assertThat(events).assertCompleted());
    }

    /** Verifies dangling starts and unclosed TurnEnd tool calls are caught. */
    @Test
    void detectsDanglingToolCallsAndUnclosedCompactions() {
        List<AgentEvent> danglingStart = List.of(
                new AgentEvent.ToolExecutionStart(
                        RUN_KEY, "c-open", "lookup", "exec-open", 0, JsonObject.empty()));
        Assertions.assertThrows(
                AssertionFailedError.class,
                () -> AgentEventAssertions.assertThat(danglingStart).assertNoDanglingToolCalls());

        AssistantMessage callMessage = new AssistantMessage(
                List.of(ToolCall.of("c-unclosed", "lookup", JsonObject.empty())),
                "mock",
                "mock",
                "m",
                null,
                Usage.ZERO,
                StopReason.LENGTH,
                null,
                T0,
                Duration.ZERO);
        List<AgentEvent> missingClosure = List.of(
                new AgentEvent.TurnEnd(RUN_KEY, 0, callMessage, List.of()));
        Assertions.assertThrows(
                AssertionFailedError.class,
                () -> AgentEventAssertions.assertThat(missingClosure).assertNoDanglingToolCalls());

        List<AgentEvent> closedTurn = List.of(
                new AgentEvent.TurnEnd(
                        RUN_KEY,
                        0,
                        callMessage,
                        List.of(ToolResultMessage.error("c-unclosed", "lookup", "truncated"))));
        AgentEventAssertions.assertThat(closedTurn).assertNoDanglingToolCalls();

        List<AgentEvent> openCompaction = List.of(
                new AgentEvent.ContextCompactionStarted(RUN_KEY, CompactionTrigger.MANUAL, 100L));
        Assertions.assertThrows(
                AssertionFailedError.class,
                () -> AgentEventAssertions.assertThat(openCompaction).assertCompactionClosed());

        Assertions.assertThrows(
                AssertionFailedError.class,
                () -> AgentEventAssertions.assertThat(closedTurn)
                        .assertOrder(AgentEvent.RunStarted.class, AgentEvent.TurnEnd.class));
    }

    /** Creates a minimal terminal {@link AgentResult} for assertions. */
    private static AgentResult<String> completedResult() {
        return new AgentResult<>(
                RUN_KEY,
                RunState.COMPLETED,
                null,
                "done",
                Usage.ZERO,
                RunAccounting.ZERO,
                1,
                Duration.ZERO,
                null,
                null);
    }
}
