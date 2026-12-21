/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies approval-requiring batches suspend without executing tools, publish the frozen recovery
 * checkpoint, release the execution slot, and cancel cleanly while waiting.
 *
 * @author kongweiguang
 */
class AgentLoopSuspensionTest {
    private static final Instant NOW = Instant.parse("2026-09-01T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Usage USAGE = new Usage(11, 7, 2, 1, 3, 18);

    /** Suspends before any tool execution, persists the assistant entry, and emits no terminal event. */
    @Test
    void approvalBatchSuspendsWithoutExecutingOrCompleting() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = guardedTool("guarded", executions);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueUsage(USAGE)
                        .enqueueToolCall(
                                "call-1",
                                "guarded",
                                JsonObject.builder().put("secret", "do-not-expose").build()))
                .enqueueText("never-before-approval");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(guarded)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("run guarded tool");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");

            assertEquals(0, executions.get());
            assertEquals(RunState.WAITING_APPROVAL, run.state());
            assertTrue(session.activeRun().isEmpty());
            assertFalse(run.result().toCompletableFuture().isDone());
            assertEquals(1, view.approvals().size());
            assertEquals("guarded", view.approvals().getFirst().request().toolName());

            List<AgentEvent> events = events(run);
            assertTrue(events.stream().anyMatch(AgentEvent.RunStarted.class::isInstance));
            assertTrue(events.stream().anyMatch(AgentEvent.TurnStarted.class::isInstance));
            assertTrue(events.stream().anyMatch(AgentEvent.ModelCallStarted.class::isInstance));
            assertTrue(events.stream().anyMatch(AgentEvent.MessageEnd.class::isInstance));
            assertTrue(events.stream().anyMatch(AgentEvent.ApprovalRequested.class::isInstance));
            assertTrue(events.stream().anyMatch(AgentEvent.RunSuspended.class::isInstance));
            assertFalse(events.stream().anyMatch(AgentEvent.RunCompleted.class::isInstance));
            assertFalse(events.stream().anyMatch(AgentEvent.RunFailed.class::isInstance));

            List<SessionEntry> path = session.tree().activePath();
            List<Message> messages = path.stream()
                    .filter(entry -> entry.type() == EntryType.MESSAGE)
                    .map(entry -> io.github.kongweiguang.ja.agent.domain.session.MessageCodec.fromJson(
                            entry.payload(), session.attachmentResolver()))
                    .toList();
            assertEquals(2, messages.size());
            assertTrue(messages.get(1) instanceof AssistantMessage);
            assertTrue(((AssistantMessage) messages.get(1)).hasToolCalls());
            assertTrue(AgentTestSupport.toolResults(session).isEmpty());

            StoredApprovalBatch storedBatch =
                    runtime.sessionStore().findOpenBatch(session.key()).orElseThrow();
            assertEquals(ApprovalBatchStatus.WAITING, storedBatch.state());
            assertEquals(1, storedBatch.batch().continuation().turnIndex());
            assertEquals(USAGE, storedBatch.batch().continuation().totalUsage());
            assertEquals(java.time.Duration.ZERO, storedBatch.batch().continuation().activeDuration());
            assertNotNull(storedBatch.batch().continuation().firstEntryId());

            StoredRun storedRun =
                    runtime.sessionStore().findRun(session.key(), run.runId()).orElseThrow();
            assertEquals(RunState.WAITING_APPROVAL, storedRun.state());

            // Abort while waiting closes every frozen call without executing it.
            session.abort("cancel waiting approval");
            AgentResult cancelled = AgentTestSupport.await(run);
            assertEquals(RunState.CANCELLED, cancelled.state());
            assertEquals(0, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("cancelled"));
            assertTrue(runtime.sessionStore().findOpenBatch(session.key()).isEmpty());
        }
    }

    /** Session-level abort during suspension completes the same handle once with explicit cancelled state. */
    @Test
    void abortWhileWaitingClosesFrozenBatchAndAllowsFutureRuns() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = guardedTool("guarded", executions);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "guarded", JsonObject.empty())
                .enqueueText("after-abort");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(guarded)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("approval then cancel");
            awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");

            session.abort("user cancelled");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(0, executions.get());
            assertTrue(session.pendingApprovals().isEmpty());
            assertTrue(session.activeRun().isEmpty());
            assertTrue(events(run).stream().anyMatch(event ->
                    event instanceof AgentEvent.RunFailed failed
                            && failed.terminalState() == RunState.CANCELLED));

            AgentResult next = AgentTestSupport.await(session.prompt("next run"));
            assertEquals(RunState.COMPLETED, next.state());
            assertEquals("after-abort", next.finalMessage().text());
        }
    }

    /** Creates one approval-requiring tool which records real invocations. */
    private static AgentTool guardedTool(String name, AtomicInteger executions) {
        JsonObject schema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
        return Tools.define(
                name,
                "guarded tool",
                schema,
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("executed"));
                });
    }

    /** Waits deterministically for the session's pending approval batch to appear. */
    private static ApprovalBatchView awaitPending(AgentSession session) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Optional<ApprovalBatchView> pending = session.pendingApprovals();
            if (pending.isPresent()) {
                return pending.get();
            }
            sleepQuietly();
        }
        fail("Timed out waiting for pending approval");
        return null;
    }

    /** Polls a condition with a bounded deadline and fails with the supplied message. */
    private static void awaitCondition(java.util.function.BooleanSupplier condition, String message) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            sleepQuietly();
        }
        fail(message);
    }

    /** Sleeps briefly without leaking interruption into polling loops. */
    private static void sleepQuietly() {
        try {
            Thread.sleep(5);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            fail("Polling interrupted");
        }
    }

    /** Returns retained run events in sequence order. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream().map(event -> event.event()).toList();
    }
}
