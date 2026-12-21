/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies that child runs own isolated sessions, histories, queues, and event streams.
 *
 * @author kongweiguang
 */
class SubRunIsolationTest {
    /** Spawns a child from a parent tool call and verifies fully independent state. */
    @Test
    void childRunHasIndependentSessionHistoryQueuesAndEvents() throws Exception {
        SessionKey parentKey = new SessionKey("tenant-iso", "user-iso", "parent-iso");
        ScriptedMockProvider parentScripts = new ScriptedMockProvider()
                .enqueueToolCall("call-spawn", "spawn_child", JsonObject.empty())
                .enqueueText("parent-private-answer");
        ScriptedMockProvider childScripts = new ScriptedMockProvider()
                .enqueueText("child-private-answer");
        SessionRoutingProvider provider = new SessionRoutingProvider(
                parentKey.sessionId(), parentScripts, childScripts);
        CountDownLatch allowParentFinal = new CountDownLatch(1);
        AtomicInteger parentRequests = new AtomicInteger();
        AtomicReference<ChildRunHandle> handleRef = new AtomicReference<>();
        AtomicReference<Throwable> spawnError = new AtomicReference<>();

        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .middleware(new io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware() {
                    @Override
                    public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                        if (context.sessionId().equals(parentKey.sessionId())
                                && parentRequests.incrementAndGet() == 2) {
                            awaitLatch(allowParentFinal);
                        }
                        return request;
                    }
                })
                .tool(Tools.define(
                        "spawn_child",
                        "spawns an isolated child run",
                        permissiveSchema(),
                        (context, arguments, cancellation, updates) -> {
                            try {
                                AgentSession parentSession = runtimeRef.get().getSession(context.sessionKey());
                                handleRef.set(parentSession.spawnChild(
                                        context.runId(),
                                        ChildRunRequest.isolated("child-private-task")));
                                return CompletableFuture.completedFuture(
                                        io.github.kongweiguang.ja.agent.domain.tool.ToolResult.text("spawned"));
                            } catch (Throwable error) {
                                spawnError.set(error);
                                return CompletableFuture.completedFuture(
                                        io.github.kongweiguang.ja.agent.domain.tool.ToolResult.error("spawn failed"));
                            }
                        }))
                .subRunPolicy(new io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy(
                        2, 4, false, Set.of()))
                .build()) {
            // The runtime is only referenced inside the tool callback after build completes.
            runtimeRef.set(runtime);
            AgentSession parentSession = runtime.openSession(parentKey);
            AgentRun parentRun = parentSession.prompt("parent-private-input");

            awaitCondition(() -> handleRef.get() != null || spawnError.get() != null, 10, "child handle");
            assertNull(spawnError.get(), () -> "spawn failed: " + spawnError.get());
            ChildRunHandle handle = handleRef.get();
            assertNotNull(handle);
            ChildRunResult childResult = handle.result().toCompletableFuture().get(10, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, childResult.state());
            assertEquals("child-private-answer", childResult.finalMessage().text());

            allowParentFinal.countDown();
            AgentResult parentResult = AgentTestSupport.await(parentRun);
            assertEquals(RunState.COMPLETED, parentResult.state());
            assertEquals("parent-private-answer", parentResult.finalMessage().text());

            assertTrue(handle.sessionKey().sessionId().startsWith("sub-"));
            assertEquals(parentKey.tenantId(), handle.sessionKey().tenantId());
            assertEquals(parentKey.userId(), handle.sessionKey().userId());
            assertFalse(parentKey.equals(handle.sessionKey()));
            AgentSession childSession = runtime.getSession(handle.sessionKey());
            assertNotSame(parentSession, childSession);

            String parentText = visibleText(AgentTestSupport.messages(parentSession));
            String childText = visibleText(AgentTestSupport.messages(childSession));
            assertTrue(parentText.contains("parent-private-input"));
            assertTrue(parentText.contains("parent-private-answer"));
            assertFalse(parentText.contains("child-private-answer"));
            assertFalse(parentText.contains("child-private-task"));
            assertTrue(childText.contains("child-private-task"));
            assertTrue(childText.contains("child-private-answer"));
            assertFalse(childText.contains("parent-private-input"));
            assertFalse(childText.contains("parent-private-answer"));

            List<AgentEvent> parentEvents = events(parentRun);
            List<AgentEvent> childEvents = events(handle.run());
            assertTrue(parentEvents.stream().anyMatch(event -> event instanceof AgentEvent.SubRunEnded ended
                    && ended.sessionId().equals(parentKey.sessionId())
                    && ended.runId().equals(parentRun.runId())
                    && ended.childSessionId().equals(handle.sessionKey().sessionId())
                    && ended.childRunId().equals(handle.run().runId())
                    && ended.outcome().equals("COMPLETED")));
            assertTrue(childEvents.stream().anyMatch(event -> event instanceof AgentEvent.RunCompleted completed
                    && completed.sessionId().equals(handle.sessionKey().sessionId())));
            assertTrue(parentEvents.stream().noneMatch(event -> event instanceof AgentEvent.RunCompleted completed
                    && completed.sessionId().equals(handle.sessionKey().sessionId())));
            assertTrue(childEvents.stream().noneMatch(event -> event instanceof AgentEvent.RunStarted started
                    && started.sessionId().equals(parentKey.sessionId())));

            assertNotSame(parentSession.steeringQueue(), childSession.steeringQueue());
            assertNotSame(parentSession.followUpQueue(), childSession.followUpQueue());
            childSession.steer("child-only-steer");
            childSession.followUp("child-only-follow-up");
            assertEquals(1, childSession.steeringQueue().size());
            assertEquals(1, childSession.followUpQueue().size());
            assertTrue(parentSession.steeringQueue().isEmpty());
            assertTrue(parentSession.followUpQueue().isEmpty());
        } finally {
            allowParentFinal.countDown();
        }
    }

    /** Mutable holder avoids capturing a not-yet-assigned runtime in the tool lambda. */
    private final AtomicReference<AgentRuntime> runtimeRef = new AtomicReference<>();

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

    /** Extracts all visible text blocks from projected messages. */
    private static String visibleText(List<io.github.kongweiguang.ja.ai.domain.model.Message> messages) {
        StringBuilder text = new StringBuilder();
        for (io.github.kongweiguang.ja.ai.domain.model.Message message : messages) {
            if (message instanceof UserMessage user) {
                user.content().stream()
                        .filter(TextContent.class::isInstance)
                        .map(TextContent.class::cast)
                        .forEach(block -> text.append('\n').append(block.text()));
            } else if (message instanceof AssistantMessage assistant) {
                text.append('\n').append(assistant.text());
            } else if (message instanceof io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage result) {
                result.content().stream()
                        .filter(TextContent.class::isInstance)
                        .map(TextContent.class::cast)
                        .forEach(block -> text.append('\n').append(block.text()));
            }
        }
        return text.toString();
    }

    /** Returns the event history of one run. */
    private static List<AgentEvent> events(AgentRun run) {
        return run.events().historySince(0).stream()
                .map(SequencedEvent::event)
                .toList();
    }

    /** Returns a permissive object schema for synthetic tools. */
    private static JsonObject permissiveSchema() {
        return JsonObject.builder()
                .put("type", "object")
                .put("properties", JsonObject.empty())
                .put("additionalProperties", true)
                .build();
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
