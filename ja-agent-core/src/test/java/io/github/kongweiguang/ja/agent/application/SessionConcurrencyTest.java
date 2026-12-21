/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.RoutingMockProvider;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Verifies per-session serial execution, idempotent prompt retry, and cross-session isolation.
 *
 * @author kongweiguang
 */
class SessionConcurrencyTest {
    /** Rejects a different concurrent prompt but allows a new prompt after the active run completes. */
    @Test
    void sameSessionRejectsConcurrentPrompt() throws Exception {
        CountDownLatch firstRequest = new CountDownLatch(1);
        CountDownLatch allowResponse = new CountDownLatch(1);
        ScriptedMockProvider provider = new ScriptedMockProvider()
                .enqueueText("first-done")
                .enqueueText("second-done");
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .middleware(blockFirstRequest(firstRequest, allowResponse))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun first = session.prompt("first");
            assertTrue(firstRequest.await(5, TimeUnit.SECONDS));

            assertThrows(SessionBusyException.class, () -> session.prompt("concurrent"));
            allowResponse.countDown();
            assertEquals("first-done", AgentTestSupport.await(first).finalMessage().text());
            AgentResult second = AgentTestSupport.await(session.prompt("second"));
            assertEquals("second-done", second.finalMessage().text());
        } finally {
            allowResponse.countDown();
        }
    }

    /** Returns the same run for an operation key without duplicating input or model requests. */
    @Test
    void operationKeyReturnsSameRunWithoutDuplicateAppend() throws Exception {
        CountDownLatch firstRequest = new CountDownLatch(1);
        CountDownLatch allowResponse = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        ScriptedMockProvider provider = new ScriptedMockProvider().enqueueText("done");
        AgentMiddleware middleware = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requests.incrementAndGet();
                firstRequest.countDown();
                await(allowResponse);
                return request;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).middleware(middleware).build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt(UserMessage.text("start"), "operation");
            assertTrue(firstRequest.await(5, TimeUnit.SECONDS));

            AgentRun retry = session.prompt(UserMessage.text("start"), "operation");
            assertSame(run, retry);
            assertThrows(SessionBusyException.class, () -> session.prompt("different"));
            allowResponse.countDown();
            assertEquals(RunState.COMPLETED, AgentTestSupport.await(run).state());
            assertSame(run, session.prompt(UserMessage.text("start"), "operation"));
            assertEquals(1, requests.get());
            assertEquals(2, session.tree().allEntries().size());
        } finally {
            allowResponse.countDown();
        }
    }

    /** proves two sessions reach model requests concurrently and keep messages/results fully isolated. */
    @Test
    void differentSessionsRunConcurrentlyAndIsolated() throws Exception {
        CountDownLatch bothReady = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        Set<String> requestSessions = ConcurrentHashMap.newKeySet();
        RoutingMockProvider provider = new RoutingMockProvider()
                .register("a", new ScriptedMockProvider().enqueueText("A-response"))
                .register("b", new ScriptedMockProvider().enqueueText("B-response"));
        AgentMiddleware barrier = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requestSessions.add(context.sessionId());
                bothReady.countDown();
                await(release);
                return request;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider).middleware(barrier).build()) {
            AgentSession first = runtime.openSession(SessionKey.of("a"));
            AgentSession second = runtime.openSession(SessionKey.of("b"));
            AgentRun firstRun = first.prompt("A-input");
            AgentRun secondRun = second.prompt("B-input");
            assertTrue(bothReady.await(5, TimeUnit.SECONDS));
            release.countDown();

            AgentResult firstResult = AgentTestSupport.await(firstRun);
            AgentResult secondResult = AgentTestSupport.await(secondRun);
            assertEquals(Set.of("a", "b"), requestSessions);
            assertEquals("A-response", firstResult.finalMessage().text());
            assertEquals("B-response", secondResult.finalMessage().text());
            assertEquals("a", firstResult.sessionId());
            assertEquals("b", secondResult.sessionId());
            String firstText = allText(AgentTestSupport.messages(first));
            String secondText = allText(AgentTestSupport.messages(second));
            assertTrue(firstText.contains("A-input"));
            assertFalse(firstText.contains("B-input"));
            assertTrue(secondText.contains("B-input"));
            assertFalse(secondText.contains("A-input"));
            assertEquals(2, runtime.listSessions("default", "default", 10, 0).size());
        } finally {
            release.countDown();
        }
    }

    /** Verifies an operation key restored from the store cannot execute or append a second run. */
    @Test
    void restoredOperationKeyDoesNotReexecute() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("restored");
        String runId;
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("done"))
                .sessionStore(store)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentResult result = AgentTestSupport.await(
                    session.prompt(UserMessage.text("start"), "operation"));
            runId = result.runId();
        }

        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .sessionStore(store)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentRun restored = session.prompt(UserMessage.text("start"), "operation");
            AgentResult result = AgentTestSupport.await(restored);

            assertEquals(runId, result.runId());
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("done", result.finalMessage().text());
            assertEquals(2, session.tree().allEntries().size());
        }
    }

    /** Verifies an old operation without a completion marker never fabricates success or re-executes work. */
    @Test
    void missingCompletionMarkerRestoresUnknownFailure() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("unknown");
        store.createSession(key, "title", java.util.Map.of());
        store.recordRunOperation(key.sessionId(), "operation", "run-missing");
        AtomicInteger requests = new AtomicInteger();
        AgentMiddleware countdown = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requests.incrementAndGet();
                return request;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("must-not-run"))
                .sessionStore(store)
                .middleware(countdown)
                .build()) {
            AgentSession session = runtime.openSession(key);
            AgentResult result = AgentTestSupport.await(
                    session.prompt(UserMessage.text("start"), "operation"));

            assertEquals(RunState.FAILED, result.state());
            assertEquals("run-missing", result.runId());
            assertNull(result.finalMessage());
            assertTrue(result.errorMessage().contains("unknown"));
            assertEquals(0, requests.get());
            assertEquals(0, session.tree().allEntries().size());
        }
    }

    /** Blocks the first request until the test has attempted concurrent entry. */
    private static AgentMiddleware blockFirstRequest(CountDownLatch firstRequest, CountDownLatch allowResponse) {
        AtomicInteger requests = new AtomicInteger();
        return new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                if (requests.incrementAndGet() == 1) {
                    firstRequest.countDown();
                    await(allowResponse);
                }
                return request;
            }
        };
    }

    /** Concatenates visible user and assistant text for isolation assertions. */
    private static String allText(List<Message> messages) {
        StringBuilder text = new StringBuilder();
        for (Message message : messages) {
            if (message instanceof UserMessage user) {
                user.content().stream()
                        .filter(TextContent.class::isInstance)
                        .map(TextContent.class::cast)
                        .forEach(block -> text.append(block.text()));
            } else if (message instanceof AssistantMessage assistant) {
                text.append(assistant.text());
            }
        }
        return text.toString();
    }

    /** Waits for a latch and preserves interruption. */
    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", error);
        }
    }
}
