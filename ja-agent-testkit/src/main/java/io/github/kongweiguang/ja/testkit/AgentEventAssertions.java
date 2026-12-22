/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.testkit;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.junit.jupiter.api.Assertions;

/**
 * Fluent JUnit 5 assertions over ordered {@link AgentEvent} sequences verifying lifecycle closure,
 * error codes, compaction balance, tool-call pairing, and event ordering invariants.
 *
 * @author kongweiguang
 */
public final class AgentEventAssertions {
    private final List<AgentEvent> events;

    /** Stores an immutable snapshot so later stream emissions cannot perturb assertions. */
    private AgentEventAssertions(List<? extends AgentEvent> events) {
        Objects.requireNonNull(events, "events");
        this.events = List.copyOf(events);
    }

    /** Creates a fluent assertion wrapper around {@code events}. */
    public static AgentEventAssertions assertThat(List<? extends AgentEvent> events) {
        return new AgentEventAssertions(events);
    }

    /** Returns the immutable event snapshot under assertion. */
    public List<AgentEvent> events() {
        return events;
    }

    /** Asserts that the event stream terminated with {@link RunState#COMPLETED} and no failure event. */
    public AgentEventAssertions assertCompleted() {
        List<AgentEvent.RunFailed> failures = events.stream()
                .filter(AgentEvent.RunFailed.class::isInstance)
                .map(AgentEvent.RunFailed.class::cast)
                .toList();
        Assertions.assertTrue(
                failures.isEmpty(),
                () -> "Expected run completion without RunFailed events, but found: " + failures);
        List<AgentEvent.RunCompleted> completions = events.stream()
                .filter(AgentEvent.RunCompleted.class::isInstance)
                .map(AgentEvent.RunCompleted.class::cast)
                .toList();
        Assertions.assertFalse(
                completions.isEmpty(),
                () -> "Expected a RunCompleted event, but saw: " + eventTypesSummary());
        AgentEvent.RunCompleted terminal = completions.getLast();
        Assertions.assertEquals(
                RunState.COMPLETED,
                terminal.result().state(),
                () -> "Expected COMPLETED terminal state, but got: " + terminal.result().state());
        return this;
    }

    /** Asserts that the event stream contains a {@link AgentEvent.RunFailed} with {@code expectedCode}. */
    public AgentEventAssertions assertFailed(JaErrorCode expectedCode) {
        Objects.requireNonNull(expectedCode, "expectedCode");
        List<AgentEvent.RunFailed> failures = events.stream()
                .filter(AgentEvent.RunFailed.class::isInstance)
                .map(AgentEvent.RunFailed.class::cast)
                .toList();
        Assertions.assertFalse(
                failures.isEmpty(),
                () -> "Expected RunFailed(" + expectedCode + "), but saw: " + eventTypesSummary());
        AgentEvent.RunFailed terminal = failures.getLast();
        Assertions.assertEquals(
                expectedCode,
                terminal.error().errorCode(),
                () -> "Expected error code " + expectedCode + " but got "
                        + terminal.error().errorCode() + ": " + terminal.error().getMessage());
        return this;
    }

    /**
     * Asserts that every started tool execution is closed by a matching end event and that every
     * visible assistant tool call reported in {@link AgentEvent.TurnEnd} carries a corresponding
     * {@link ToolResultMessage} (catching G05 truncation/abort closure defects).
     */
    public AgentEventAssertions assertNoDanglingToolCalls() {
        Map<String, Integer> openCounts = new HashMap<>();
        for (AgentEvent event : events) {
            if (event instanceof AgentEvent.ToolExecutionStart start) {
                openCounts.merge(start.toolCallId(), 1, Integer::sum);
            } else if (event instanceof AgentEvent.ToolExecutionEnd end) {
                int current = openCounts.getOrDefault(end.toolCallId(), 0);
                if (current <= 0) {
                    // G05 truncation/abort/denial closures emit error ToolExecutionEnd without starting tool code.
                    if (!end.result().isError()) {
                        Assertions.fail(
                                "Observed non-error ToolExecutionEnd without matching ToolExecutionStart for toolCallId: "
                                        + end.toolCallId());
                    }
                    continue;
                }
                if (current == 1) {
                    openCounts.remove(end.toolCallId());
                } else {
                    openCounts.put(end.toolCallId(), current - 1);
                }
            } else if (event instanceof AgentEvent.TurnEnd turnEnd) {
                Set<String> closedIds = new HashSet<>();
                for (ToolResultMessage result : turnEnd.toolResults()) {
                    closedIds.add(result.toolCallId());
                }
                for (ToolCall call : turnEnd.assistantMessage().toolCalls()) {
                    if (!closedIds.contains(call.id())) {
                        Assertions.fail(
                                "Turn " + turnEnd.turnIndex() + " left visible tool call '"
                                        + call.id() + "' (" + call.name()
                                        + ") without a closing ToolResultMessage");
                    }
                }
            }
        }
        Assertions.assertTrue(
                openCounts.isEmpty(),
                () -> "Found dangling ToolExecutionStart event(s) without ToolExecutionEnd: "
                        + openCounts.keySet());
        return this;
    }

    /** Asserts that at least one event is an instance of {@code eventType}. */
    public AgentEventAssertions assertContainsEvent(Class<? extends AgentEvent> eventType) {
        Objects.requireNonNull(eventType, "eventType");
        boolean found = events.stream().anyMatch(eventType::isInstance);
        Assertions.assertTrue(
                found,
                () -> "Expected at least one " + eventType.getSimpleName()
                        + " event, but saw: " + eventTypesSummary());
        return this;
    }

    /** Asserts that no event in the sequence is an instance of {@code eventType}. */
    public AgentEventAssertions assertDoesNotContainEvent(Class<? extends AgentEvent> eventType) {
        Objects.requireNonNull(eventType, "eventType");
        boolean found = events.stream().anyMatch(eventType::isInstance);
        Assertions.assertFalse(
                found,
                () -> "Expected no " + eventType.getSimpleName()
                        + " event, but saw: " + eventTypesSummary());
        return this;
    }

    /**
     * Asserts that every {@link AgentEvent.ContextCompactionStarted} event is closed by a matching
     * {@link AgentEvent.ContextCompactionEnded} event without orphans or underflows.
     */
    public AgentEventAssertions assertCompactionClosed() {
        int openCompactions = 0;
        for (AgentEvent event : events) {
            if (event instanceof AgentEvent.ContextCompactionStarted) {
                openCompactions++;
            } else if (event instanceof AgentEvent.ContextCompactionEnded) {
                openCompactions--;
                if (openCompactions < 0) {
                    Assertions.fail(
                            "Observed ContextCompactionEnded without matching ContextCompactionStarted");
                }
            }
        }
        int unclosed = openCompactions;
        Assertions.assertEquals(
                0,
                unclosed,
                () -> "Expected all compactions to close, but " + unclosed
                        + " remained open in: " + eventTypesSummary());
        return this;
    }

    /**
     * Asserts that the supplied event types appear in order as a subsequence of the stream.
     */
    @SafeVarargs
    public final AgentEventAssertions assertOrder(Class<? extends AgentEvent>... expectedSequence) {
        Objects.requireNonNull(expectedSequence, "expectedSequence");
        return assertOrder(List.of(expectedSequence));
    }

    /**
     * Asserts that the supplied event types appear in order as a subsequence of the stream.
     */
    public AgentEventAssertions assertOrder(List<Class<? extends AgentEvent>> expectedSequence) {
        Objects.requireNonNull(expectedSequence, "expectedSequence");
        int searchFrom = 0;
        for (Class<? extends AgentEvent> expected : expectedSequence) {
            Objects.requireNonNull(expected, "expected event type");
            int matchedIndex = -1;
            for (int index = searchFrom; index < events.size(); index++) {
                if (expected.isInstance(events.get(index))) {
                    matchedIndex = index;
                    break;
                }
            }
            if (matchedIndex < 0) {
                Assertions.fail(
                        "Expected event " + expected.getSimpleName() + " at or after index "
                                + searchFrom + " in sequence: " + eventTypesSummary());
            }
            searchFrom = matchedIndex + 1;
        }
        return this;
    }

    /** Formats a concise ordered list of event class names for assertion failure diagnostics. */
    private String eventTypesSummary() {
        return events.stream()
                .map(event -> event.getClass().getSimpleName())
                .toList()
                .toString();
    }
}
