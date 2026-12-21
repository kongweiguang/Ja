/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies aborting a parent run cleanly cancels a child run suspended in WAITING_APPROVAL and
 * closes its persisted approval batch.
 *
 * @author kongweiguang
 */
class SubRunApprovalCancellationTest {
    /** Parent abort cascades into the waiting child's approval batch closure and cancellation result. */
    @Test
    void parentAbortCancelsChildWaitingApprovalBatch() throws Exception {
        SessionKey parentKey = new SessionKey("tenant-approval", "user-approval", "parent-approval");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall("call-spawn", "spawn_child", JsonObject.empty())
                .enqueueDelay(Duration.ofSeconds(30));
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueToolCall("call-ask", "ask_tool", JsonObject.empty());
        SessionRoutingProvider provider = new SessionRoutingProvider(
                parentKey.sessionId(), parentScripts, childScripts);
        AtomicReference<ChildRunHandle> handleRef = new AtomicReference<>();
        AtomicReference<Throwable> spawnError = new AtomicReference<>();
        AtomicReference<AgentSession> parentSessionRef = new AtomicReference<>();
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .approvalPolicy(ApprovalPolicy.defaults())
                .guardrail((context, tool, arguments) -> tool.definition().name().equals("ask_tool")
                        ? new GuardrailDecision.Ask("Needs human approval")
                        : new GuardrailDecision.Allow())
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .tool(spawnTool(parentSessionRef, handleRef, spawnError))
                .tool(Tools.define(
                        "ask_tool",
                        "requires approval before execution",
                        JsonObject.builder()
                                .put("type", "object")
                                .put("properties", JsonObject.empty())
                                .put("additionalProperties", true)
                                .build(),
                        (context, arguments, cancellation, updates) ->
                                CompletableFuture.completedFuture(ToolResult.text("approved-tool-result"))))
                .build()) {
            AgentSession parentSession = runtime.openSession(parentKey);
            parentSessionRef.set(parentSession);
            AgentRun parentRun = parentSession.prompt("parent-approval-input");
            awaitCondition(() -> handleRef.get() != null || spawnError.get() != null, 10, "child handle");
            assertNull(spawnError.get(), () -> "spawn failed: " + spawnError.get());
            ChildRunHandle handle = handleRef.get();
            assertNotNull(handle);
            AgentSession childSession = runtime.getSession(handle.sessionKey());

            awaitCondition(
                    () -> handle.run().state() == RunState.WAITING_APPROVAL
                            && childSession.pendingApprovals().isPresent(),
                    10,
                    "child waiting approval");
            assertTrue(runtime.sessionStore().findOpenBatch(handle.sessionKey()).isPresent());
            assertFalse(parentRun.state().isTerminal(), "parent should still be active before abort");

            parentSession.abort("parent cancel while child waits");
            ChildRunResult childResult = handle.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.CANCELLED, childResult.state());
            assertEquals(RunState.CANCELLED, handle.run().state());
            assertTrue(childSession.pendingApprovals().isEmpty());
            assertTrue(runtime.sessionStore().findOpenBatch(handle.sessionKey()).isEmpty());
            assertTrue(runtime.sessionStore()
                    .findRun(handle.sessionKey(), handle.run().runId())
                    .orElseThrow()
                    .state()
                    .isTerminal());
            AgentResult parentResult = AgentTestSupport.await(parentRun);
            assertEquals(RunState.CANCELLED, parentResult.state());
        }
    }

    /** Builds a synthetic tool which spawns one isolated child run for approval suspension. */
    private static io.github.kongweiguang.ja.agent.domain.tool.AgentTool spawnTool(
            AtomicReference<AgentSession> parentSessionRef,
            AtomicReference<ChildRunHandle> handleRef,
            AtomicReference<Throwable> spawnError) {
        return Tools.define(
                "spawn_child",
                "spawns a child run",
                JsonObject.builder()
                        .put("type", "object")
                        .put("properties", JsonObject.empty())
                        .put("additionalProperties", true)
                        .build(),
                (context, arguments, cancellation, updates) -> {
                    try {
                        handleRef.set(parentSessionRef.get().spawnChild(
                                context.runId(),
                                ChildRunRequest.isolated("child-approval-task")));
                        return CompletableFuture.completedFuture(ToolResult.text("spawned"));
                    } catch (Throwable error) {
                        spawnError.set(error);
                        return CompletableFuture.completedFuture(ToolResult.error("spawn failed"));
                    }
                });
    }

    /** Polls a condition with a bounded timeout for asynchronous run transitions. */
    private static void awaitCondition(
            java.util.function.BooleanSupplier condition, long seconds, String description) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted while waiting for " + description, error);
            }
        }
        throw new AssertionError("Timed out waiting for " + description);
    }

    /** Routes parent requests to one scripted provider and all child sessions to another. */
    private static final class SessionRoutingProvider implements ModelProvider {
        private final String parentSessionId;
        private final ScriptedMockProvider parentScripts;
        private final ScriptedMockProvider childScripts;

        private SessionRoutingProvider(
                String parentSessionId,
                ScriptedMockProvider parentScripts,
                ScriptedMockProvider childScripts) {
            this.parentSessionId = parentSessionId;
            this.parentScripts = parentScripts;
            this.childScripts = childScripts;
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation) {
            Object sessionId = request.metadata().get("sessionId");
            return parentSessionId.equals(sessionId)
                    ? parentScripts.stream(request, cancellation)
                    : childScripts.stream(request, cancellation);
        }
    }
}
