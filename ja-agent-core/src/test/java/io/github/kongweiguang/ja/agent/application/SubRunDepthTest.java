/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Verifies depth and concurrency policy limits reject spawns before any child session is created.
 *
 * @author kongweiguang
 */
class SubRunDepthTest {
    /** Enforces maxDepth across three generations and leaves zero orphan sessions on rejection. */
    @Test
    void maxDepthRejectsExcessNestingBeforeCreatingChildSession() throws Exception {
        SessionKey rootKey = new SessionKey("tenant-depth", "user-depth", "root-depth");
        ScriptedMockProvider rootScripts = new ScriptedMockProvider().enqueueText("root-done");
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueText("child-done")
                .enqueueText("grandchild-done");
        SessionRoutingProvider provider =
                new SessionRoutingProvider(rootKey.sessionId(), rootScripts, childScripts);
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .subRunPolicy(new SubRunPolicy(2, 4, false, Set.of()))
                .build()) {
            AgentSession root = runtime.openSession(rootKey);
            AgentResult rootResult = AgentTestSupport.await(root.prompt("root-task"));
            assertEquals("root-done", rootResult.finalMessage().text());

            ChildRunHandle child = root.spawnChild(
                    rootResult.runId(), ChildRunRequest.isolated("child-task"));
            ChildRunResult childResult = child.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, childResult.state());
            assertEquals("child-done", childResult.finalMessage().text());
            assertEquals(1, runtime.sessionStore()
                    .findRun(child.sessionKey(), childResult.childRunId())
                    .orElseThrow()
                    .depth());

            AgentSession childSession = runtime.getSession(child.sessionKey());
            ChildRunHandle grandchild = childSession.spawnChild(
                    childResult.childRunId(), ChildRunRequest.isolated("grandchild-task"));
            ChildRunResult grandchildResult =
                    grandchild.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, grandchildResult.state());
            assertEquals("grandchild-done", grandchildResult.finalMessage().text());
            assertEquals(2, runtime.sessionStore()
                    .findRun(grandchild.sessionKey(), grandchildResult.childRunId())
                    .orElseThrow()
                    .depth());

            AgentSession grandchildSession = runtime.getSession(grandchild.sessionKey());
            long sessionsBeforeReject =
                    runtime.listSessions("tenant-depth", "user-depth", 100, 0).size();
            assertEquals(3L, sessionsBeforeReject);
            assertThrows(
                    JaException.class,
                    () -> grandchildSession.spawnChild(
                            grandchildResult.childRunId(),
                            ChildRunRequest.isolated("too-deep-task")));
            assertEquals(
                    sessionsBeforeReject,
                    runtime.listSessions("tenant-depth", "user-depth", 100, 0).size());
            assertTrue(grandchildSession.activeChildren(grandchildResult.childRunId()).isEmpty());
        }
    }

    /** A disabled policy (maxDepth zero) rejects direct children without creating sessions. */
    @Test
    void disabledPolicyRejectsDirectChildWithoutCreatingSession() throws Exception {
        SessionKey rootKey = new SessionKey("tenant-depth", "user-depth", "root-disabled");
        SessionRoutingProvider provider = new SessionRoutingProvider(
                rootKey.sessionId(),
                new ScriptedMockProvider().enqueueText("root-done"),
                new ScriptedMockProvider());
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .subRunPolicy(SubRunPolicy.disabled())
                .build()) {
            AgentSession root = runtime.openSession(rootKey);
            AgentResult rootResult = AgentTestSupport.await(root.prompt("root-task"));
            long sessionsBefore = runtime.listSessions("tenant-depth", "user-depth", 100, 0).size();
            assertThrows(
                    JaException.class,
                    () -> root.spawnChild(
                            rootResult.runId(), ChildRunRequest.isolated("blocked-child")));
            assertEquals(
                    sessionsBefore,
                    runtime.listSessions("tenant-depth", "user-depth", 100, 0).size());
        }
    }

    /** Rejects children above maxConcurrentChildren and releases slots once active children finish. */
    @Test
    void maxConcurrentChildrenRejectedBeforeCreationAndSlotReleasedOnCompletion() throws Exception {
        SessionKey rootKey = new SessionKey("tenant-depth", "user-depth", "root-concurrency");
        ScriptedMockProvider rootScripts = new ScriptedMockProvider().enqueueText("root-done");
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueDelay(Duration.ofSeconds(30))
                .enqueueDelay(Duration.ofSeconds(30))
                .enqueueDelay(Duration.ofSeconds(30));
        SessionRoutingProvider provider =
                new SessionRoutingProvider(rootKey.sessionId(), rootScripts, childScripts);
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .subRunPolicy(new SubRunPolicy(2, 2, false, Set.of()))
                .build()) {
            AgentSession root = runtime.openSession(rootKey);
            AgentResult rootResult = AgentTestSupport.await(root.prompt("root-task"));

            ChildRunHandle first = root.spawnChild(
                    rootResult.runId(), ChildRunRequest.isolated("child-one"));
            ChildRunHandle second = root.spawnChild(
                    rootResult.runId(), ChildRunRequest.isolated("child-two"));
            awaitCondition(
                    () -> root.activeChildren(rootResult.runId()).size() == 2,
                    10,
                    "two active children");
            long sessionsBeforeReject =
                    runtime.listSessions("tenant-depth", "user-depth", 100, 0).size();
            assertEquals(3L, sessionsBeforeReject);

            assertThrows(
                    JaException.class,
                    () -> root.spawnChild(
                            rootResult.runId(), ChildRunRequest.isolated("child-three")));
            assertEquals(
                    sessionsBeforeReject,
                    runtime.listSessions("tenant-depth", "user-depth", 100, 0).size());
            assertEquals(2, root.activeChildren(rootResult.runId()).size());

            first.abort("cleanup first");
            second.abort("cleanup second");
            assertEquals(
                    RunState.CANCELLED,
                    first.result().toCompletableFuture().get(10, TimeUnit.SECONDS).state());
            assertEquals(
                    RunState.CANCELLED,
                    second.result().toCompletableFuture().get(10, TimeUnit.SECONDS).state());
            awaitCondition(
                    () -> root.activeChildren(rootResult.runId()).isEmpty(),
                    10,
                    "active children cleared");

            ChildRunHandle third = root.spawnChild(
                    rootResult.runId(), ChildRunRequest.isolated("child-three"));
            third.abort("cleanup third");
            assertEquals(
                    RunState.CANCELLED,
                    third.result().toCompletableFuture().get(10, TimeUnit.SECONDS).state());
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

    /** Routes root requests to one scripted provider and all child sessions to another. */
    private static final class SessionRoutingProvider implements ModelProvider {
        private final String rootSessionId;
        private final ScriptedMockProvider rootScripts;
        private final ScriptedMockProvider childScripts;

        private SessionRoutingProvider(
                String rootSessionId,
                ScriptedMockProvider rootScripts,
                ScriptedMockProvider childScripts) {
            this.rootSessionId = rootSessionId;
            this.rootScripts = rootScripts;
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
            return rootSessionId.equals(sessionId)
                    ? rootScripts.stream(request, cancellation)
                    : childScripts.stream(request, cancellation);
        }
    }
}
