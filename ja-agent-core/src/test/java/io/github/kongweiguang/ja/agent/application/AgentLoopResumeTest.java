/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies exclusive approval resume executes frozen calls once, restores the original assistant
 * without re-requesting the model, preserves original order, and continues the inner loop.
 *
 * @author kongweiguang
 */
class AgentLoopResumeTest {
    private static final Instant NOW = Instant.parse("2026-09-02T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    /** Approval executes the frozen call once, commits its result, and continues to the final turn. */
    @Test
    void approvedBatchExecutesOnceAndContinuesToCompletion() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = guardedTool("refund_order", executions, "refunded");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-1").build())
                .enqueueText("done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(guarded)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("please refund");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");
            assertEquals(0, executions.get());

            AgentRun resumed = session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "approved"),
                    "alice");
            assertEquals(run, resumed);
            AgentResult result = AgentTestSupport.await(resumed);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done", result.finalMessage().text());
            assertEquals(2, result.turns());
            assertEquals(1, executions.get());
            assertEquals(4, result.newMessages().size());
            assertTrue(result.newMessages().get(1) instanceof AssistantMessage);
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertEquals("call-1", toolResults.getFirst().toolCallId());
            assertFalse(toolResults.getFirst().isError());
            assertEquals("refunded", AgentTestSupport.text(toolResults.getFirst()));

            List<AgentEvent> events = events(run);
            assertTrue(events.stream().anyMatch(event ->
                    event instanceof AgentEvent.RunResumed resumedEvent
                            && resumedEvent.turnIndex() == 1
                            && resumedEvent.batchId().equals(view.batchId())));
            long turnEnds = events.stream().filter(AgentEvent.TurnEnd.class::isInstance).count();
            assertEquals(2, turnEnds);
            assertTrue(events.stream().anyMatch(AgentEvent.RunCompleted.class::isInstance));
            assertFalse(events.stream().anyMatch(AgentEvent.RunFailed.class::isInstance));
        }
    }

    /** Denial executes nothing and feeds an explicit error tool result into the next model turn. */
    @Test
    void deniedBatchContinuesWithErrorResultWithoutExecution() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = guardedTool("refund_order", executions, "must-not-run");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueToolCall(
                        "call-1",
                        "refund_order",
                        JsonObject.builder().put("orderId", "O-2").build())
                .enqueueText("after-deny");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(guarded)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("deny refund");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.DENY,
                            "not allowed"),
                    "alice");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("after-deny", result.finalMessage().text());
            assertEquals(0, executions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(1, toolResults.size());
            assertTrue(toolResults.getFirst().isError());
            assertTrue(AgentTestSupport.text(toolResults.getFirst()).contains("not allowed"));
        }
    }

    /** Multiple approval decisions wait until ready, execute only approved calls, and keep original order. */
    @Test
    void multipleApprovalsResolveMixedDecisionsInOriginalOrder() throws Exception {
        AtomicInteger firstExecutions = new AtomicInteger();
        AtomicInteger secondExecutions = new AtomicInteger();
        AgentTool first = guardedTool("first_action", firstExecutions, "first-ok");
        AgentTool second = guardedTool("second_action", secondExecutions, "second-ok");
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueue(new MockModelProvider()
                        .enqueueToolCall("call-1", "first_action", JsonObject.empty())
                        .enqueueToolCall("call-2", "second_action", JsonObject.empty()))
                .enqueueText("all-done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(first)
                .tool(second)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("two approvals");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");
            assertEquals(2, view.approvals().size());

            AgentRun waiting = session.resume(
                    new ApprovalSubmission(
                            view.approvals().get(0).request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            assertEquals(RunState.WAITING_APPROVAL, waiting.state());
            assertEquals(0, firstExecutions.get());
            assertEquals(0, secondExecutions.get());

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().get(1).request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.DENY,
                            "denied"),
                    "bob");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("all-done", result.finalMessage().text());
            assertEquals(1, firstExecutions.get());
            assertEquals(0, secondExecutions.get());
            List<ToolResultMessage> toolResults = AgentTestSupport.toolResults(session);
            assertEquals(
                    List.of("call-1", "call-2"),
                    toolResults.stream().map(ToolResultMessage::toolCallId).toList());
            assertFalse(toolResults.get(0).isError());
            assertTrue(toolResults.get(1).isError());
            assertEquals("first-ok", AgentTestSupport.text(toolResults.get(0)));
        }
    }

    /** Restores pending steering and follow-up queues captured at suspension before continuing. */
    @Test
    void suspensionRestoresPendingSteeringAndFollowUpForResumedRun() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        AgentTool guarded = guardedTool("guarded_action", executions, "executed");
        ScriptedMockProvider scripts = new ScriptedMockProvider()
                .enqueueToolCall("call-1", "guarded_action", JsonObject.empty())
                .enqueueText("after-steering")
                .enqueueText("after-follow-up");
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<AgentSession> sessionRef = new AtomicReference<>();
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return scripts.api();
            }

            @Override
            public boolean supports(ModelRef model) {
                return scripts.supports(model);
            }

            @Override
            public ModelCapabilities capabilities(ModelRef model) {
                return scripts.capabilities(model);
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                if (calls.incrementAndGet() == 1) {
                    AgentSession active = sessionRef.get();
                    active.steer("queued-steering");
                    active.followUp("queued-follow-up");
                }
                return scripts.stream(request, cancellation);
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .tool(guarded)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession();
            sessionRef.set(session);
            AgentRun run = session.prompt("queue while running");
            ApprovalBatchView view = awaitPending(session);
            awaitCondition(() -> run.state() == RunState.WAITING_APPROVAL, "run did not suspend");

            StoredApprovalBatch stored =
                    runtime.sessionStore().findOpenBatch(session.key()).orElseThrow();
            assertEquals(
                    List.of("queued-steering"),
                    stored.batch().continuation().pendingSteering().stream()
                            .map(AgentLoopResumeTest::userText)
                            .toList());
            assertEquals(
                    List.of("queued-follow-up"),
                    stored.batch().continuation().pendingFollowUps().stream()
                            .map(AgentLoopResumeTest::userText)
                            .toList());

            session.resume(
                    new ApprovalSubmission(
                            view.approvals().getFirst().request().approvalId(),
                            view.expectedSessionVersion(),
                            ApprovalDecision.APPROVE,
                            "ok"),
                    "alice");
            AgentResult result = AgentTestSupport.await(run);

            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("after-follow-up", result.finalMessage().text());
            assertEquals(1, executions.get());
            assertEquals(3, calls.get());
            List<String> userTexts = AgentTestSupport.messages(session).stream()
                    .filter(UserMessage.class::isInstance)
                    .map(UserMessage.class::cast)
                    .map(AgentLoopResumeTest::userText)
                    .toList();
            assertEquals(
                    List.of("queue while running", "queued-steering", "queued-follow-up"),
                    userTexts);
        }
    }

    /** Observers registered before RunStarted receive the terminal lifecycle and isolate broken peers. */
    @Test
    void middlewareObserverReceivesTerminalEventAndIsolatesBrokenRegistration() throws Exception {
        List<AgentEvent> observed = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger completed = new AtomicInteger();
        AgentMiddleware broken = new AgentMiddleware() {
            @Override
            public Optional<EventSubscriber<AgentEvent>> observeRun(SessionKey key, String runId) {
                throw new IllegalStateException("broken observer registration");
            }
        };
        AgentMiddleware observing = new AgentMiddleware() {
            @Override
            public Optional<EventSubscriber<AgentEvent>> observeRun(SessionKey key, String runId) {
                return Optional.of(new EventSubscriber<>() {
                    @Override
                    public void onEvent(SequencedEvent<AgentEvent> event) {
                        observed.add(event.event());
                    }

                    @Override
                    public void onError(Throwable error) {
                        // Terminal failures are asserted through observed events.
                    }

                    @Override
                    public void onComplete() {
                        completed.incrementAndGet();
                    }
                });
            }
        };
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("observer-ok");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .middleware(broken)
                .middleware(observing)
                .clock(CLOCK)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("observe me"));
            assertEquals(RunState.COMPLETED, result.state());
            awaitCondition(() -> completed.get() == 1, "observer completion was not delivered");
            assertTrue(observed.stream().anyMatch(AgentEvent.RunStarted.class::isInstance));
            assertTrue(observed.stream().anyMatch(AgentEvent.RunCompleted.class::isInstance));
            assertFalse(observed.stream().anyMatch(AgentEvent.RunFailed.class::isInstance));
        }
    }

    /** Extracts concatenated visible text blocks from one user message. */
    private static String userText(UserMessage message) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : message.content()) {
            if (block instanceof TextContent content) {
                text.append(content.text());
            }
        }
        return text.toString();
    }

    /** Creates one approval-requiring tool returning fixed text when executed. */
    private static AgentTool guardedTool(
            String name, AtomicInteger executions, String resultText) {
        JsonObject schema = JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
        return Tools.define(
                name,
                "guarded tool " + name,
                schema,
                ToolFlags.builder().requiresApproval(true).build(),
                (context, arguments, cancellation, updates) -> {
                    executions.incrementAndGet();
                    return CompletableFuture.completedFuture(ToolResult.text(resultText));
                });
    }

    /** Waits deterministically for the pending approval batch view. */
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

    /** Polls a condition with a bounded deadline. */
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

    /** Sleeps briefly without leaking interruption. */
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
