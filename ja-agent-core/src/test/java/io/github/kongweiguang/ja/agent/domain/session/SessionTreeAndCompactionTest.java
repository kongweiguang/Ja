/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.domain.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies tree/cas storage semantics, JSONL replay, and append-only safe compaction.
 *
 * @author kongweiguang
 */
class SessionTreeAndCompactionTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    /** Verifies facade branch switches, stable history, CAS conflicts, and operation-key idempotency. */
    @Test
    void inMemoryTreeBranchesWithoutCopyAndRejectsStaleVersions() {
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .sessionStore(store)
                .build()) {
            SessionKey key = SessionKey.of("s");
            AgentSession session = runtime.openSession(key);
            SessionSnapshot first = store.appendEntries(
                    key, 0, null, List.of(entry("e1", null, 1, UserMessage.text("one"))));
            SessionSnapshot second = store.appendEntries(
                    key, first.version(), "e1", List.of(entry("e2", "e1", 2, UserMessage.text("two"))));
            session.branch("e1");
            SessionSnapshot branched = store.appendEntries(
                    key,
                    second.version() + 1,
                    "e1",
                    List.of(entry("e3", "e1", 4, UserMessage.text("three"))));

            assertEquals(List.of("e1", "e3"), ids(session.tree().activePath()));
            assertEquals(3, session.tree().allEntries().size());
            assertEquals(2, session.tree().branches().size());
            session.branch("e2");
            assertEquals(List.of("e1", "e2"), ids(session.tree().activePath()));
            assertEquals(3, session.tree().allEntries().size());
            assertEquals(List.of("e3"), ids(session.tree().childrenOf("e1").stream()
                    .filter(entry -> entry.id().equals("e3"))
                    .toList()));

            SessionConflictException conflict = assertThrows(
                    SessionConflictException.class,
                    () -> store.appendEntries(
                            key,
                            branched.version(),
                            "e3",
                            List.of(entry("stale", "e3", branched.version() + 1, UserMessage.text("stale")))));
            assertEquals("A0409", conflict.code());

            store.recordRunOperation(key, "operation", "run-1");
            store.recordRunOperation(key, "operation", "run-1");
            assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey(key, "operation"));
            assertThrows(
                    SessionConflictException.class,
                    () -> store.recordRunOperation(key, "operation", "run-2"));
            assertEquals(Optional.of("run-1"), store.findRunIdByOperationKey(key, "operation"));
            assertEquals(1, store.listSessions("default", "default", 10, 0).size());
        }
    }

    /** Verifies a fresh JSONL store restores entries, branches, tip, version, and operation keys. */
    @Test
    void jsonlStoreRestoresCompleteTreeAfterRestart(@TempDir Path directory) throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        SessionKey key = new SessionKey("tenant", "user", "session/一");
        store.createSession(key, "title", Map.of("key", "value"));
        SessionSnapshot first = store.appendEntries(
                key, 0, null, List.of(entry(key.sessionId(), "e1", null, 1, UserMessage.text("one"))));
        SessionSnapshot second = store.appendEntries(
                key,
                first.version(),
                "e1",
                List.of(entry(key.sessionId(), "e2", "e1", 2, UserMessage.text("two"))));
        store.switchTip(key, second.version(), "e1");
        SessionSnapshot tip = store.appendEntries(
                key,
                second.version() + 1,
                "e1",
                List.of(entry(key.sessionId(), "e3", "e1", 4, UserMessage.text("three"))));
        store.recordRunOperation(key, "operation", "run-1");

        JsonlSessionStore restored = new JsonlSessionStore(directory);
        SessionSnapshot restoredTip = restored.findSession(key).orElseThrow();
        assertEquals(tip, restoredTip);
        assertEquals(store.loadEntries(key), restored.loadEntries(key));
        assertEquals(
                List.of("e1", "e3"),
                ids(new SessionTree(restoredTip, restored.loadEntries(key)).activePath()));
        assertEquals(
                Optional.of("run-1"),
                restored.findRunIdByOperationKey(key, "operation"));
        assertEquals(1, restored.listSessions("tenant", "user", 10, 0).size());
        assertTrue(restored.listSessions("other", "user", 10, 0).isEmpty());
        assertThrows(
                SessionConflictException.class,
                () -> restored.appendEntries(key, 0, null, List.of()));
        try (var files = Files.list(directory)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    /** Verifies distinct session ids cannot collide through case-insensitive JSONL filenames. */
    @Test
    void jsonlFilenamesAreCaseInsensitiveSafe(@TempDir Path directory) {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        store.createSession(SessionKey.of("a"), "lower", Map.of());
        store.createSession(SessionKey.of("A"), "upper", Map.of());

        assertEquals(2, store.listSessions("default", "default", 10, 0).size());
        assertEquals("lower", store.findSession(SessionKey.of("a")).orElseThrow().title());
        assertEquals("upper", store.findSession(SessionKey.of("A")).orElseThrow().title());
    }

    /** Verifies two concurrent writers cannot both win the same JSONL compare-and-set append. */
    @Test
    void jsonlConcurrentAppendHasSingleCasWinner(@TempDir Path directory) throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        store.createSession(SessionKey.of("s"), "title", Map.of());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        for (int index = 0; index < 2; index++) {
            String entryId = "e" + index;
            Thread.startVirtualThread(() -> {
                ready.countDown();
                try {
                    start.await();
                    store.appendEntries(
                            SessionKey.of("s"),
                            0,
                            null,
                            List.of(entry(entryId, null, 1, UserMessage.text(entryId))));
                    successes.incrementAndGet();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    failures.incrementAndGet();
                } catch (SessionConflictException error) {
                    conflicts.incrementAndGet();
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
        assertEquals(1, successes.get());
        assertEquals(1, conflicts.get());
        assertEquals(1, store.loadEntries(SessionKey.of("s")).size());
    }

    /** Verifies compaction skips an unsafe user boundary and appends rather than rewriting old entries. */
    @Test
    void compactionSkipsOpenToolPairAndPreservesHistory() {
        SessionEntry e1 = entry("e1", null, 1, UserMessage.text("old-1 " + "historical context detail ".repeat(120)));
        SessionEntry e2 = entry("e2", "e1", 2, assistant("call", toolCall("c1")));
        SessionEntry e3 = entry("e3", "e2", 3, UserMessage.text("unsafe-cut"));
        SessionEntry e4 = entry("e4", "e3", 4, toolResult("c1"));
        SessionEntry e5 = entry("e5", "e4", 5, assistant("old-answer " + "historical response detail ".repeat(120)));
        SessionEntry e6 = entry("e6", "e5", 6, UserMessage.text("recent-1"));
        SessionEntry e7 = entry("e7", "e6", 7, assistant("answer-1"));
        SessionEntry e8 = entry("e8", "e7", 8, UserMessage.text("recent-2"));
        SessionEntry e9 = entry("e9", "e8", 9, assistant("answer-2"));
        List<SessionEntry> entries = List.of(e1, e2, e3, e4, e5, e6, e7, e8, e9);
        SessionSnapshot snapshot = new SessionSnapshot(
                SessionKey.of("s"), 9, "e9", "title", Map.of(), NOW, NOW);
        SessionTree tree = new SessionTree(snapshot, entries);

        Optional<CompactionPayload> payload = new DefaultCompactionStrategy()
                .compactNow(tree, new ContextBudget(100, 10, 0.80, 3));

        assertTrue(payload.isPresent());
        assertEquals("e6", payload.get().firstKeptEntryId());
        SessionEntry compaction = SessionEntry.compaction(
                "e10", "s", "e9", 10, payload.get(), NOW.plusSeconds(10));
        List<SessionEntry> updatedEntries = new ArrayList<>(entries);
        updatedEntries.add(compaction);
        SessionTree updated = new SessionTree(
                new SessionSnapshot(SessionKey.of("s"), 10, "e10", "title", Map.of(), NOW, NOW),
                updatedEntries);
        List<Message> projected = new ContextProjection().project(updated);

        assertEquals(10, updated.allEntries().size());
        assertEquals(e2, updated.allEntries().get(1));
        assertEquals(5, projected.size());
        assertTrue(projected.getFirst() instanceof UserMessage);
        String summaryText = ((TextContent) ((UserMessage) projected.getFirst()).content().getFirst()).text();
        assertTrue(summaryText.contains("<previous-context-summary>"));
        assertTrue(projected.stream().noneMatch(message -> message instanceof AssistantMessage assistant
                && assistant.hasToolCalls()));
        assertEquals(
                "recent-1",
                ((TextContent) ((UserMessage) projected.get(1)).content().getFirst()).text());
    }

    /** Verifies projection closes a dangling call with an explicit error instead of sending it alone. */
    @Test
    void projectionClosesDanglingToolCall() {
        SessionEntry call = entry("e1", null, 1, assistant("call", toolCall("c1")));
        SessionTree tree = new SessionTree(
                new SessionSnapshot(SessionKey.of("s"), 1, "e1", null, Map.of(), NOW, NOW),
                List.of(call));

        List<Message> projected = new ContextProjection().project(tree);

        assertEquals(2, projected.size());
        assertTrue(projected.get(1) instanceof ToolResultMessage result && result.isError());
    }

    /** Verifies abort cancels a model-backed summary instead of waiting for its delayed response. */
    @Test
    void abortCancelsModelBackedCompaction() throws Exception {
        CountDownLatch summaryStarted = new CountDownLatch(1);
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                summaryStarted.countDown();
                return new MockModelProvider()
                        .enqueueDelay(Duration.ofSeconds(5))
                        .enqueueText("summary")
                        .stream(request, cancellation);
            }
        };
        InMemorySessionStore store = new InMemorySessionStore();
        ModelSummaryGenerator summaryGenerator = new ModelSummaryGenerator(
                provider, ModelRef.mock("test-model"), ThinkingLevel.OFF);
        DefaultCompactionStrategy compaction = new DefaultCompactionStrategy(
                new DefaultTokenEstimator(), summaryGenerator);
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .sessionStore(store)
                .compaction(new ContextBudget(10, 1, 0.80, 1), compaction)
                .build()) {
            SessionKey key = SessionKey.of("s");
            AgentSession session = runtime.openSession(key);
            store.appendEntries(key, 0, null, List.of(entry("e1", null, 1, UserMessage.text("old one"))));
            store.appendEntries(key, 1, "e1", List.of(entry("e2", "e1", 2, assistant("old answer"))));
            store.appendEntries(key, 2, "e2", List.of(entry("e3", "e2", 3, UserMessage.text("recent one"))));
            store.appendEntries(key, 3, "e3", List.of(entry("e4", "e3", 4, assistant("recent answer"))));
            AgentRun run = session.prompt("new");
            assertTrue(summaryStarted.await(5, TimeUnit.SECONDS));
            assertEquals(RunState.COMPACTING, run.state());

            run.abort("stop summary");
            AgentResult result = run.result().toCompletableFuture().get(2, TimeUnit.SECONDS);

            assertEquals(RunState.CANCELLED, result.state());
            assertTrue(session.tree().allEntries().stream()
                    .noneMatch(entry -> entry.type() == EntryType.COMPACTION));
        }
    }

    /** Creates a deterministic message entry in session {@code s}. */
    private static SessionEntry entry(String id, String parentId, long revision, Message message) {
        return entry("s", id, parentId, revision, message);
    }

    /** Creates a deterministic message entry in an explicit session. */
    private static SessionEntry entry(
            String sessionId, String id, String parentId, long revision, Message message) {
        return SessionEntry.message(id, sessionId, parentId, revision, message, NOW.plusSeconds(revision));
    }

    /** Creates an assistant message with optional tool calls. */
    private static AssistantMessage assistant(String text, ToolCall... calls) {
        List<ContentBlock> content = new ArrayList<>();
        if (text != null && !text.isBlank()) {
            content.add(TextContent.of(text));
        }
        content.addAll(List.of(calls));
        return new AssistantMessage(
                content,
                "mock",
                "mock",
                "test",
                null,
                Usage.ZERO,
                calls.length == 0 ? StopReason.STOP : StopReason.TOOL_USE,
                null,
                NOW,
                Duration.ZERO);
    }

    /** Creates one valid tool call. */
    private static ToolCall toolCall(String id) {
        return ToolCall.of(id, "tool", JsonObject.empty());
    }

    /** Creates one successful tool result. */
    private static ToolResultMessage toolResult(String callId) {
        return new ToolResultMessage(
                callId,
                "tool",
                List.of(TextContent.of("ok")),
                false,
                NOW,
                Duration.ZERO);
    }

    /** Extracts entry ids for readable tree assertions. */
    private static List<String> ids(List<SessionEntry> entries) {
        return entries.stream().map(SessionEntry::id).toList();
    }
}
