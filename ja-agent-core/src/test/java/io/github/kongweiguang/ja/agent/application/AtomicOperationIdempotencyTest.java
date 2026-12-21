/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies atomic append-with-operation idempotency in memory, across JSONL restart, and through AgentSession.
 *
 * @author kongweiguang
 */
class AtomicOperationIdempotencyTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    /** Verifies concurrent retries append exactly one message and converge on one run id in memory. */
    @Test
    void inMemoryConcurrentAppendWithOperationAppendsOnce() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = new SessionKey("tenant", "user", "session");
        store.createSession(key, "title", Map.of());
        int threads = 16;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        Set<String> runIds = ConcurrentHashMap.newKeySet();
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        for (int index = 0; index < threads; index++) {
            String proposedRunId = "run-" + index;
            Thread.startVirtualThread(() -> {
                ready.countDown();
                try {
                    start.await();
                    SessionStore.OperationAppendResult result = store.appendEntriesWithOperation(
                            key,
                            0,
                            null,
                            List.of(entry(key.sessionId(), "e1", null, 1, UserMessage.text("hello"), NOW)),
                            "op-1",
                            proposedRunId);
                    runIds.add(result.runId());
                    if (!result.existingOperation()) {
                        winners.incrementAndGet();
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    failures.incrementAndGet();
                } catch (Throwable error) {
                    failures.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));

        assertEquals(0, failures.get());
        assertEquals(1, winners.get());
        assertEquals(1, runIds.size());
        String winnerRunId = runIds.iterator().next();
        assertEquals(Optional.of(winnerRunId), store.findRunIdByOperationKey(key, "op-1"));
        assertEquals(1, store.loadEntries(key).size());
        assertEquals(1L, store.findSession(key).orElseThrow().version());
    }

    /** Verifies an existing operation key bypasses stale optimistic locks and never mutates entries. */
    @Test
    void repeatedOperationReturnsExistingBindingWithoutVersionAdvance() {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionKey key = SessionKey.of("repeat");
        store.createSession(key, "title", Map.of());
        SessionStore.OperationAppendResult first = store.appendEntriesWithOperation(
                key,
                0,
                null,
                List.of(entry("repeat", "e1", null, 1, UserMessage.text("first"), NOW)),
                "op-1",
                "run-1");
        assertFalse(first.existingOperation());
        assertEquals("run-1", first.runId());
        assertEquals(1L, first.snapshot().version());

        SessionStore.OperationAppendResult retry = store.appendEntriesWithOperation(
                key,
                0,
                null,
                List.of(entry("repeat", "e2", "e1", 2, UserMessage.text("duplicate"), NOW)),
                "op-1",
                "run-other");
        assertTrue(retry.existingOperation());
        assertEquals("run-1", retry.runId());
        assertEquals(1L, retry.snapshot().version());
        assertEquals("e1", retry.snapshot().tipEntryId());
        assertEquals(1, store.loadEntries(key).size());
        assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey(key, "op-1"));
    }

    /** Verifies JSONL writes one transaction line containing entries plus binding and restores both. */
    @Test
    void jsonlPersistsEntriesAndOperationInSingleAtomicRecordAfterRestart(@TempDir Path directory)
            throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        SessionKey key = new SessionKey("tenant", "user", "jsonl-session");
        store.createSession(key, "title", Map.of());
        SessionStore.OperationAppendResult created = store.appendEntriesWithOperation(
                key,
                0,
                null,
                List.of(entry(key.sessionId(), "e1", null, 1, UserMessage.text("hello"), NOW)),
                "op-jsonl",
                "run-jsonl");
        assertFalse(created.existingOperation());
        assertEquals("run-jsonl", created.runId());
        assertEquals(1L, created.snapshot().version());

        Path dataFile;
        try (var files = Files.list(directory)) {
            List<Path> jsonlFiles = files.filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                    .toList();
            assertEquals(1, jsonlFiles.size());
            dataFile = jsonlFiles.getFirst();
        }
        List<String> lines = Files.readAllLines(dataFile, StandardCharsets.UTF_8);
        assertEquals(2, lines.size());
        String transactionLine = lines.get(1);
        assertTrue(transactionLine.contains("\"entries\""));
        assertTrue(transactionLine.contains("\"hello\""));
        assertTrue(transactionLine.contains("\"operationKey\":\"op-jsonl\""));
        assertTrue(transactionLine.contains("\"runId\":\"run-jsonl\""));

        JsonlSessionStore restored = new JsonlSessionStore(directory);
        assertEquals(Optional.of("run-jsonl"), restored.findRunIdByOperationKey(key, "op-jsonl"));
        assertEquals(1, restored.loadEntries(key).size());
        assertEquals(1L, restored.findSession(key).orElseThrow().version());
        SessionStore.OperationAppendResult retry = restored.appendEntriesWithOperation(
                key,
                0,
                null,
                List.of(entry(key.sessionId(), "e2", "e1", 2, UserMessage.text("duplicate"), NOW)),
                "op-jsonl",
                "run-other");
        assertTrue(retry.existingOperation());
        assertEquals("run-jsonl", retry.runId());
        assertEquals(1L, retry.snapshot().version());
        assertEquals(1, new JsonlSessionStore(directory).loadEntries(key).size());
        assertEquals(
                Optional.of("run-jsonl"),
                new JsonlSessionStore(directory).findRunIdByOperationKey(key, "op-jsonl"));
    }

    /** Verifies AgentSession.prompt commits the first user message and operation binding in one JSONL line. */
    @Test
    void agentSessionPromptPersistsFirstMessageWithOperationAtomically(@TempDir Path directory)
            throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        SessionKey key = new SessionKey("tenant", "user", "session-op");
        CountDownLatch requestStarted = new CountDownLatch(1);
        CountDownLatch releaseResponse = new CountDownLatch(1);
        AgentMiddleware blocking = new AgentMiddleware() {
            @Override
            public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
                requestStarted.countDown();
                while (true) {
                    try {
                        releaseResponse.await();
                        return request;
                    } catch (InterruptedException ignored) {
                        // Deliberately retain the request until the test releases it.
                    }
                }
            }
        };
        String runId;
        try (AgentRuntime runtime = AgentTestSupport.runtime(
                        new ScriptedMockProvider().enqueueText("answer"))
                .sessionStore(store)
                .middleware(blocking)
                .build()) {
            AgentSession session = runtime.openSession(key);
            try {
                AgentRun run = session.prompt(UserMessage.text("first-message"), "op-session");
                runId = run.runId();
                assertTrue(requestStarted.await(5, TimeUnit.SECONDS));

                Path dataFile;
                try (var files = Files.list(directory)) {
                    dataFile = files.filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                            .findFirst()
                            .orElseThrow();
                }
                List<String> lines = Files.readAllLines(dataFile, StandardCharsets.UTF_8);
                // Header + run-start transaction + optional run-ownership line from the segment
                // lease heartbeat's initial ACCEPTED->RUNNING renewal.
                assertTrue(lines.size() >= 2, "Expected at least header + run-start transaction");
                String transactionLine = lines.get(1);
                assertTrue(transactionLine.contains("\"entries\""));
                assertTrue(transactionLine.contains("\"first-message\""));
                assertTrue(transactionLine.contains("\"operationKey\":\"op-session\""));
                assertTrue(transactionLine.contains("\"runId\":\"" + runId + "\""));
            } finally {
                releaseResponse.countDown();
            }
            AgentResult result = AgentTestSupport.await(session.prompt(
                    UserMessage.text("first-message"), "op-session"));
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(runId, result.runId());
        }

        try (AgentRuntime restarted = AgentTestSupport.runtime(new ScriptedMockProvider())
                .sessionStore(new JsonlSessionStore(directory))
                .build()) {
            AgentSession session = restarted.openSession(key);
            assertEquals(2, session.tree().allEntries().size());
            AgentRun restored = session.prompt(UserMessage.text("first-message"), "op-session");
            AgentResult result = AgentTestSupport.await(restored);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(runId, result.runId());
            assertEquals(2, session.tree().allEntries().size());
        }
    }

    /** Creates one immutable message entry in the supplied session identity. */
    private static SessionEntry entry(
            String sessionId, String id, String parentId, long revision, UserMessage message, Instant timestamp) {
        return SessionEntry.message(id, sessionId, parentId, revision, message, timestamp);
    }
}
