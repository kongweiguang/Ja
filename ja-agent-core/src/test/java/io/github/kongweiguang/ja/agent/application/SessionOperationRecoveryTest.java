/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies durable run-start/finish transactions: terminal reconstruction for keyed and unkeyed
 * runs, live idempotent retries, cancelled/failed outcome recovery, and legacy binding fallback.
 *
 * @author kongweiguang
 */
class SessionOperationRecoveryTest {
    /** An unkeyed prompt persists an exact terminal StoredRun and restores its final message after restart. */
    @Test
    void unkeyedPromptPersistsStoredRunAndRestoresTerminalResult() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("recovery-unkeyed");
        String runId;
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("answer-one"))
                .sessionStore(store)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun run = session.prompt("hello durable world");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("answer-one", result.finalMessage().text());
            runId = run.runId();

            StoredRun stored = store.findRun(key, runId).orElseThrow();
            assertEquals(RunState.COMPLETED, stored.state());
            assertNotNull(stored.firstEntryId());
            assertNotNull(stored.finalEntryId());
            assertEquals(1, stored.turns());
            assertEquals(1, result.turns());
        }

        try (AgentRuntime restarted = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("answer-two"))
                .sessionStore(store)
                .build()) {
            AgentSession session = restarted.openSession(key);
            AgentRun restored = session.findRun(runId).orElseThrow();
            assertInstanceOf(RestoredAgentRun.class, restored);
            AgentResult restoredResult = AgentTestSupport.await(restored);
            assertEquals(RunState.COMPLETED, restoredResult.state());
            assertEquals("answer-one", restoredResult.finalMessage().text());
            assertEquals(2, session.tree().allEntries().size());

            AgentResult next = AgentTestSupport.await(session.prompt("second prompt"));
            assertEquals(RunState.COMPLETED, next.state());
            assertEquals("answer-two", next.finalMessage().text());
            assertEquals(4, session.tree().allEntries().size());
        }
    }

    /** A live keyed retry returns the cached handle and a post-restart retry restores without re-execution. */
    @Test
    void keyedPromptRetryRestoresExactStateAcrossRestartWithoutReexecution() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("recovery-keyed");
        AtomicInteger firstRequests = new AtomicInteger();
        AgentMiddleware firstCounter = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                firstRequests.incrementAndGet();
                return request;
            }
        };
        String runId;
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("first-answer"))
                .sessionStore(store)
                .middleware(firstCounter)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun run = session.prompt(UserMessage.text("start"), "op-1");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("first-answer", result.finalMessage().text());
            runId = run.runId();

            AgentRun liveRetry = session.prompt(UserMessage.text("different payload"), "op-1");
            assertSame(run, liveRetry);
            assertEquals(1, firstRequests.get());
            assertEquals(2, session.tree().allEntries().size());
        }

        AtomicInteger secondRequests = new AtomicInteger();
        AgentMiddleware secondCounter = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                secondRequests.incrementAndGet();
                return request;
            }
        };
        try (AgentRuntime restarted = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("must-not-run"))
                .sessionStore(store)
                .middleware(secondCounter)
                .build()) {
            AgentSession session = restarted.openSession(key);
            AgentRun restored = session.prompt(UserMessage.text("start"), "op-1");
            assertInstanceOf(RestoredAgentRun.class, restored);
            AgentResult result = AgentTestSupport.await(restored);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(runId, result.runId());
            assertEquals("first-answer", result.finalMessage().text());
            assertEquals(0, secondRequests.get());
            assertEquals(2, session.tree().allEntries().size());
        }
    }

    /** A waiting-approval operation key retry returns the live suspended handle without appending input. */
    @Test
    void keyedPromptRetryWhileWaitingApprovalReturnsSameHandle() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool tool = Tools.define(
                "refund_order",
                "approval tool",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text("refunded"));
                });
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-wait").build())
                .enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).tool(tool).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt(UserMessage.text("wait"), "op-wait");
            ApprovalBatchView view = awaitPending(session);
            awaitConditionSafe(
                    () -> run.state() == RunState.WAITING_APPROVAL,
                    5_000,
                    "run did not enter waiting approval");

            int entriesBefore = session.tree().allEntries().size();
            AgentRun retry = session.prompt(UserMessage.text("duplicate payload"), "op-wait");
            assertSame(run, retry);
            assertEquals(entriesBefore, session.tree().allEntries().size());
            assertEquals(0, executions.get());

            AgentRun resumed = session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            assertEquals(RunState.COMPLETED, AgentTestSupport.await(resumed).state());
            assertEquals(1, executions.get());
        }
    }

    /** Cancelling an executing keyed run persists CANCELLED and a retry after restart never re-executes. */
    @Test
    void cancelledRunPersistsCancelledStateAndRestoresWithoutReexecution() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("recovery-cancelled");
        CountDownLatch requestStarted = new CountDownLatch(1);
        AgentMiddleware firstRequest = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requestStarted.countDown();
                return request;
            }
        };
        String runId;
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueDelay(Duration.ofSeconds(10)))
                .sessionStore(store)
                .middleware(firstRequest)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun run = session.prompt(UserMessage.text("long running"), "op-cancel");
            assertTrue(requestStarted.await(5, TimeUnit.SECONDS));
            session.abort("user stopped");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.CANCELLED, result.state());
            runId = run.runId();
            StoredRun stored = store.findRun(key, runId).orElseThrow();
            assertEquals(RunState.CANCELLED, stored.state());
        }

        AtomicInteger restartedRequests = new AtomicInteger();
        AgentMiddleware restartedCounter = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                restartedRequests.incrementAndGet();
                return request;
            }
        };
        try (AgentRuntime restarted = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("must-not-run"))
                .sessionStore(store)
                .middleware(restartedCounter)
                .build()) {
            AgentSession session = restarted.openSession(key);
            AgentRun restored = session.prompt(UserMessage.text("long running"), "op-cancel");
            AgentResult result = AgentTestSupport.await(restored);
            assertEquals(RunState.CANCELLED, result.state());
            assertEquals(runId, result.runId());
            assertEquals(0, restartedRequests.get());
            assertTrue(session.tree().allEntries().size() <= 2);
        }
    }

    /** A failed keyed run persists terminal failure and retry after restart restores the failure. */
    @Test
    void failedRunPersistsTerminalFailureAndRetryDoesNotReexecute() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("recovery-failed");
        String runId;
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider()
                                .enqueueError(JaException.invalidArgument("rejected model request")))
                .sessionStore(store)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun run = session.prompt(UserMessage.text("failing prompt"), "op-fail");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.FAILED, result.state());
            runId = run.runId();
            StoredRun stored = store.findRun(key, runId).orElseThrow();
            assertEquals(RunState.FAILED, stored.state());
            assertNotNull(stored.errorMessage());
            assertEquals(1, session.tree().allEntries().size());
        }

        AtomicInteger restartedRequests = new AtomicInteger();
        AgentMiddleware restartedCounter = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                restartedRequests.incrementAndGet();
                return request;
            }
        };
        try (AgentRuntime restarted = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("must-not-run"))
                .sessionStore(store)
                .middleware(restartedCounter)
                .build()) {
            AgentSession session = restarted.openSession(key);
            AgentRun restored = session.prompt(UserMessage.text("failing prompt"), "op-fail");
            assertInstanceOf(RestoredAgentRun.class, restored);
            AgentResult result = AgentTestSupport.await(restored);
            assertEquals(RunState.FAILED, result.state());
            assertEquals(runId, result.runId());
            assertEquals(0, restartedRequests.get());
            assertEquals(1, session.tree().allEntries().size());
        }
    }

    /** Legacy operation bindings without a StoredRun restore an explicit unknown outcome without executing. */
    @Test
    void legacyOperationBindingWithoutStoredRunRestoresUnknownFailure() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("recovery-legacy");
        store.createSession(key, "title", java.util.Map.of());
        store.recordRunOperation(key, "legacy-op", "legacy-run");
        AtomicInteger requests = new AtomicInteger();
        AgentMiddleware counter = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requests.incrementAndGet();
                return request;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("must-not-run"))
                .sessionStore(store)
                .middleware(counter)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun run = session.prompt(UserMessage.text("start"), "legacy-op");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.FAILED, result.state());
            assertEquals("legacy-run", result.runId());
            assertTrue(result.errorMessage().contains("unknown"));
            assertEquals(0, requests.get());
            assertEquals(0, session.tree().allEntries().size());
            assertTrue(run.result().toCompletableFuture().isDone());
        }
    }

    /** Waits deterministically for a pending approval view to become visible. */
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

    /** Polls a condition with a bounded deadline and fails with the supplied diagnostic. */
    private static void awaitConditionSafe(
            java.util.function.BooleanSupplier condition, long timeoutMillis, String message) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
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
            fail("Test polling was interrupted");
        }
    }
}
