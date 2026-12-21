/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies parent cancellation cascades through linked tokens and child aborts leave the parent
 * running to completion.
 *
 * @author kongweiguang
 */
class SubRunCancellationTest {
    /** Parent abort cancels both the parent and its delayed child run. */
    @Test
    void parentAbortCascadesToChildRun() throws Exception {
        SessionKey parentKey = new SessionKey("tenant-cancel", "user-cancel", "parent-cancel");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall("call-spawn", "spawn_child", JsonObject.empty())
                .enqueueDelay(Duration.ofSeconds(30));
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueDelay(Duration.ofSeconds(30));
        SessionRoutingProvider provider = new SessionRoutingProvider(
                parentKey.sessionId(), parentScripts, childScripts);
        CountDownLatch childRequestStarted = new CountDownLatch(1);
        AtomicReference<ChildRunHandle> handleRef = new AtomicReference<>();
        AtomicReference<Throwable> spawnError = new AtomicReference<>();
        AtomicReference<AgentSession> parentSessionRef = new AtomicReference<>();
        AgentMiddleware observer = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                if (!context.sessionId().equals(parentKey.sessionId())) {
                    childRequestStarted.countDown();
                }
                return request;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .middleware(observer)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .tool(spawnTool(parentSessionRef, handleRef, spawnError))
                .build()) {
            AgentSession parentSession = runtime.openSession(parentKey);
            parentSessionRef.set(parentSession);
            AgentRun parentRun = parentSession.prompt("parent-cancel-input");
            awaitCondition(() -> handleRef.get() != null || spawnError.get() != null, 10, "child handle");
            assertNull(spawnError.get(), () -> "spawn failed: " + spawnError.get());
            ChildRunHandle handle = handleRef.get();
            assertNotNull(handle);
            assertTrue(childRequestStarted.await(10, TimeUnit.SECONDS));
            assertFalse(parentRun.state().isTerminal());
            assertFalse(handle.run().state().isTerminal());

            parentSession.abort("parent abort");
            AgentResult parentResult = AgentTestSupport.await(parentRun);
            assertEquals(RunState.CANCELLED, parentResult.state());
            ChildRunResult childResult = handle.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.CANCELLED, childResult.state());
            assertEquals(RunState.CANCELLED, handle.run().state());
            assertEquals(parentRun.runId(), childResult.parentRunId());
        }
    }

    /** Aborting one child leaves its parent run untouched so it continues to a normal completion. */
    @Test
    void childAbortLetsParentContinueToCompletion() throws Exception {
        SessionKey parentKey = new SessionKey("tenant-cancel", "user-cancel", "parent-continue");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall("call-spawn", "spawn_child", JsonObject.empty())
                .enqueueText("parent-continued");
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueDelay(Duration.ofSeconds(30));
        SessionRoutingProvider provider = new SessionRoutingProvider(
                parentKey.sessionId(), parentScripts, childScripts);
        CountDownLatch childRequestStarted = new CountDownLatch(1);
        CountDownLatch allowParentFinish = new CountDownLatch(1);
        AtomicInteger parentRequests = new AtomicInteger();
        AtomicReference<ChildRunHandle> handleRef = new AtomicReference<>();
        AtomicReference<Throwable> spawnError = new AtomicReference<>();
        AtomicReference<AgentSession> parentSessionRef = new AtomicReference<>();
        AgentMiddleware gate = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                if (context.sessionId().equals(parentKey.sessionId())) {
                    if (parentRequests.incrementAndGet() == 2) {
                        awaitLatch(allowParentFinish);
                    }
                } else {
                    childRequestStarted.countDown();
                }
                return request;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .middleware(gate)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .tool(spawnTool(parentSessionRef, handleRef, spawnError))
                .build()) {
            AgentSession parentSession = runtime.openSession(parentKey);
            parentSessionRef.set(parentSession);
            AgentRun parentRun = parentSession.prompt("parent-continue-input");
            awaitCondition(() -> handleRef.get() != null || spawnError.get() != null, 10, "child handle");
            assertNull(spawnError.get(), () -> "spawn failed: " + spawnError.get());
            ChildRunHandle handle = handleRef.get();
            assertNotNull(handle);
            assertTrue(childRequestStarted.await(10, TimeUnit.SECONDS));

            handle.abort("child stop");
            ChildRunResult childResult = handle.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.CANCELLED, childResult.state());
            assertFalse(parentRun.state().isTerminal(), "parent should still be running after child abort");

            allowParentFinish.countDown();
            AgentResult parentResult = AgentTestSupport.await(parentRun);
            assertEquals(RunState.COMPLETED, parentResult.state());
            assertEquals("parent-continued", parentResult.finalMessage().text());
        } finally {
            allowParentFinish.countDown();
        }
    }

    /** Builds a synthetic tool which spawns one child run from the calling parent context. */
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
                                context.runId(), ChildRunRequest.of("child-cancellation-task")));
                        return CompletableFuture.completedFuture(ToolResult.text("spawned"));
                    } catch (Throwable error) {
                        spawnError.set(error);
                        return CompletableFuture.completedFuture(ToolResult.error("spawn failed"));
                    }
                });
    }

    /** Waits for one latch with a bounded test timeout. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for latch");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting for latch", error);
        }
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
