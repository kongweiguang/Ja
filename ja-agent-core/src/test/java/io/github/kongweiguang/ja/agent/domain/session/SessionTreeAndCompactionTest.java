/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.domain.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.domain.context.EstimateSource;
import io.github.kongweiguang.ja.agent.domain.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.domain.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.domain.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.domain.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.domain.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.domain.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfile;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.agent.support.ScriptedMockProvider;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies Ja 1.0 tree/CAS storage semantics, JSONL replay, and append-only safe compaction.
 *
 * @author kongweiguang
 */
class SessionTreeAndCompactionTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant LEASE_UNTIL = NOW.plusSeconds(300L);
    private static final ModelRef MODEL = ModelRef.mock("test-model");

    /** Verifies facade branch switches, stable history, CAS conflicts, and operation-key idempotency. */
    @Test
    void inMemoryTreeBranchesWithoutCopyAndRejectsStaleVersions() {
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentTestSupport.runtime(new ScriptedMockProvider())
                .store(store)
                .build()) {
            SessionKey key = SessionKey.of("s");
            AgentSession session = runtime.openSession(key);
            ExecutionFence fence1 = new ExecutionFence("owner-1", 1L, LEASE_UNTIL);
            RunKey run1 = RunKey.of(key, "run-1");

            CommitResult started = store.start(startCommand(
                    key, 0L, null, run1, "op-1", "fp-1", fence1,
                    entry(key.sessionId(), "e1", null, 1L, UserMessage.text("one"))));
            CommitResult finished1 = store.commit(finishRun(
                    run1, started.run().revision(), "e1", fence1,
                    entry(key.sessionId(), "e2", "e1", 2L, UserMessage.text("two"))));

            SessionSnapshot branchedTip = session.branch("e1");
            assertEquals("e1", branchedTip.tipEntryId());

            ExecutionFence fence2 = new ExecutionFence("owner-1", 2L, LEASE_UNTIL);
            RunKey run2 = RunKey.of(key, "run-2");
            CommitResult started2 = store.start(startCommand(
                    key, branchedTip.version(), "e1", run2, "op-2", "fp-2", fence2,
                    entry(key.sessionId(), "e3", "e1", branchedTip.version() + 1L, UserMessage.text("three"))));
            CommitResult finished2 = store.commit(finishRun(
                    run2, started2.run().revision(), "e3", fence2, null));

            SessionTree tree = session.readTree();
            assertEquals(List.of("e1", "e3"), ids(tree.activePath()));
            assertEquals(3, tree.allEntries().size());
            assertEquals(2, tree.branches().size());
            assertEquals(List.of("e2", "e3"), ids(tree.childrenOf("e1")));

            SessionSnapshot backToE2 = session.branch("e2");
            assertEquals(List.of("e1", "e2"), ids(session.readTree().activePath()));
            assertEquals(3, session.readTree().allEntries().size());

            SessionConflictException conflict = assertThrows(
                    SessionConflictException.class,
                    () -> store.branch(key, finished1.session().version(), "e1"));
            assertEquals("A0409", conflict.code());

            CommitResult replayed = store.start(startCommand(
                    key, backToE2.version(), "e2", RunKey.of(key, "run-replay"), "op-1", "fp-1", fence2,
                    entry(key.sessionId(), "e-dup", "e2", backToE2.version() + 1L, UserMessage.text("dup"))));
            assertTrue(replayed.idempotentReplay());
            assertEquals("run-1", replayed.run().runId());

            assertThrows(
                    SessionConflictException.class,
                    () -> store.start(startCommand(
                            key, backToE2.version(), "e2", RunKey.of(key, "run-conflict"), "op-1", "fp-other",
                            fence2,
                            entry(key.sessionId(), "e-bad", "e2", backToE2.version() + 1L, UserMessage.text("bad")))));
            assertEquals(1, store.listSessions("default", "default", 10, 0).size());
            assertEquals(RunState.COMPLETED, finished2.run().state());
        }
    }

    /** Verifies a fresh JSONL store restores entries, branches, tip, version, and idempotent operations. */
    @Test
    void jsonlStoreRestoresCompleteTreeAfterRestart(@TempDir Path directory) throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        SessionKey key = new SessionKey("tenant", "user", "session/一");
        store.create(key, "title", Map.of("key", "value"));
        ExecutionFence fence1 = new ExecutionFence("owner-1", 1L, LEASE_UNTIL);
        RunKey run1 = RunKey.of(key, "run-1");

        CommitResult started = store.start(startCommand(
                key, 0L, null, run1, "operation", "fp-1", fence1,
                entry(key.sessionId(), "e1", null, 1L, UserMessage.text("one"))));
        CommitResult finished1 = store.commit(finishRun(
                run1, started.run().revision(), "e1", fence1,
                entry(key.sessionId(), "e2", "e1", 2L, UserMessage.text("two"))));
        SessionSnapshot branched = store.branch(key, finished1.session().version(), "e1");

        ExecutionFence fence2 = new ExecutionFence("owner-1", 2L, LEASE_UNTIL);
        RunKey run2 = RunKey.of(key, "run-2");
        CommitResult started2 = store.start(startCommand(
                key, branched.version(), "e1", run2, "operation-2", "fp-2", fence2,
                entry(key.sessionId(), "e3", "e1", branched.version() + 1L, UserMessage.text("three"))));
        CommitResult finished2 = store.commit(finishRun(
                run2, started2.run().revision(), "e3", fence2, null));

        JsonlSessionStore restored = new JsonlSessionStore(directory);
        SessionSnapshot restoredTip = restored.find(key).orElseThrow();
        assertEquals(finished2.session(), restoredTip);
        SessionTree restoredTree = restored.readTree(key);
        assertEquals(store.readTree(key).allEntries(), restoredTree.allEntries());
        assertEquals(List.of("e1", "e3"), ids(restoredTree.activePath()));
        assertTrue(restored.findRun(run1).isPresent());
        assertEquals(1, restored.listSessions("tenant", "user", 10, 0).size());
        assertTrue(restored.listSessions("other", "user", 10, 0).isEmpty());

        CommitResult replayed = restored.start(startCommand(
                key, restoredTip.version(), "e3", RunKey.of(key, "run-replay"), "operation", "fp-1", fence2,
                entry(key.sessionId(), "e-dup", "e3", restoredTip.version() + 1L, UserMessage.text("dup"))));
        assertTrue(replayed.idempotentReplay());
        assertEquals("run-1", replayed.run().runId());

        assertThrows(
                SessionConflictException.class,
                () -> restored.branch(key, 0L, "e1"));
        try (var files = Files.list(directory)) {
            assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")));
        }
    }

    /** Verifies distinct session ids cannot collide through case-insensitive JSONL filenames. */
    @Test
    void jsonlFilenamesAreCaseInsensitiveSafe(@TempDir Path directory) {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        store.create(SessionKey.of("a"), "lower", Map.of());
        store.create(SessionKey.of("A"), "upper", Map.of());

        assertEquals(2, store.listSessions("default", "default", 10, 0).size());
        assertEquals("lower", store.find(SessionKey.of("a")).orElseThrow().title());
        assertEquals("upper", store.find(SessionKey.of("A")).orElseThrow().title());
    }

    /** Verifies two concurrent start commands cannot both win the same JSONL compare-and-set version. */
    @Test
    void jsonlConcurrentStartHasSingleCasWinner(@TempDir Path directory) throws Exception {
        JsonlSessionStore store = new JsonlSessionStore(directory);
        SessionKey key = SessionKey.of("s");
        store.create(key, "title", Map.of());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        AtomicInteger failures = new AtomicInteger();
        for (int index = 0; index < 2; index++) {
            String entryId = "e" + index;
            String runId = "run-" + index;
            String opKey = "op-" + index;
            Thread.startVirtualThread(() -> {
                ready.countDown();
                try {
                    start.await();
                    store.start(startCommand(
                            key, 0L, null, RunKey.of(key, runId), opKey, "fp-" + runId,
                            new ExecutionFence("owner-" + runId, 1L, LEASE_UNTIL),
                            entry(key.sessionId(), entryId, null, 1L, UserMessage.text(entryId))));
                    successes.incrementAndGet();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    failures.incrementAndGet();
                } catch (SessionConflictException | SessionBusyException error) {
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
        assertEquals(1, store.readTree(key).allEntries().size());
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
                SessionKey.of("s"), 9, "e9", null, "title", Map.of(), NOW, NOW, null);
        SessionTree tree = new SessionTree(snapshot, entries);

        CompactionOutcome outcome = new DefaultCompactionStrategy().compact(
                tree,
                ContextPolicy.fromBudget(new ContextBudget(100, 10, 0.80, 3)),
                CompactionRequest.manual(),
                0L,
                1_000L,
                EstimateSource.HEURISTIC,
                CancellationToken.none());

        assertEquals(CompactionStatus.APPLIED, outcome.status());
        assertEquals("e6", outcome.payload().firstKeptEntryId());
        SessionEntry compaction = SessionEntry.compaction(
                "e10", "s", "e9", 10, outcome.payload(), NOW.plusSeconds(10));
        List<SessionEntry> updatedEntries = new ArrayList<>(entries);
        updatedEntries.add(compaction);
        SessionTree updated = new SessionTree(
                new SessionSnapshot(SessionKey.of("s"), 10, "e10", null, "title", Map.of(), NOW, NOW, null),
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
                new SessionSnapshot(SessionKey.of("s"), 1, "e1", null, null, Map.of(), NOW, NOW, null),
                List.of(call));

        List<Message> projected = new ContextProjection().project(tree);

        assertEquals(2, projected.size());
        assertTrue(projected.get(1) instanceof ToolResultMessage result && result.isError());
    }

    /** Verifies abort cancels a model-backed summary running in-turn without committing compaction. */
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
                provider, MODEL, ThinkingLevel.OFF);
        DefaultCompactionStrategy compaction = new DefaultCompactionStrategy(
                new DefaultTokenEstimator(), summaryGenerator);
        try (AgentRuntime runtime = AgentTestSupport.runtime(provider)
                .store(store)
                .enableAskUserTool(false)
                .compaction(ContextPolicy.fromBudget(new ContextBudget(10, 1, 0.80, 1)), compaction)
                .build()) {
            SessionKey key = SessionKey.of("s");
            AgentSession session = runtime.openSession(key);
            ExecutionFence fence = new ExecutionFence("seed-owner", 1L, LEASE_UNTIL);
            RunKey seedRun = RunKey.of(key, "seed-run");
            CommitResult started = store.start(startCommand(
                    key, 0L, null, seedRun, "seed-op", "seed-fp", fence,
                    entry("e1", null, 1, UserMessage.text("old one"))));
            CommitResult c1 = store.commit(commitModel(
                    seedRun, started.run().revision(), "e1", fence,
                    entry("e2", "e1", 2, assistant("old answer"))));
            CommitResult c2 = store.commit(commitModel(
                    seedRun, c1.run().revision(), "e2", fence,
                    entry("e3", "e2", 3, UserMessage.text("recent one"))));
            store.commit(finishRun(
                    seedRun, c2.run().revision(), "e3", fence,
                    entry("e4", "e3", 4, assistant("recent answer"))));

            AgentRun<String> run = session.prompt("new");
            assertTrue(summaryStarted.await(5, TimeUnit.SECONDS));
            assertEquals(RunState.RUNNING, run.state());

            run.abort("stop summary");
            AgentResult<String> result = run.result().toCompletableFuture().get(2, TimeUnit.SECONDS);

            assertEquals(RunState.CANCELLED, result.state());
            assertTrue(session.readTree().allEntries().stream()
                    .noneMatch(entry -> entry.type() == EntryType.COMPACTION));
        }
    }

    /** Creates a minimal StartRunCommand appending one initial entry. */
    private static StartRunCommand startCommand(
            SessionKey key,
            long expectedVersion,
            String expectedTip,
            RunKey runKey,
            String operationKey,
            String fingerprint,
            ExecutionFence fence,
            SessionEntry initialEntry) {
        RunProfileSnapshot profile = RunProfileSnapshot.fromProfile(
                RunProfile.defaults("default", MODEL), "1.0", "fp-profile", key);
        StoredRun run = new StoredRun(
                runKey, RunState.RUNNING, ExecutionPhase.CALL_MODEL, 0L, fence,
                initialEntry.id(), null, profile, RunAccounting.ZERO,
                null, null, null, null, 0, null, null, null, NOW, NOW, null);
        RunCheckpoint checkpoint = new RunCheckpoint(
                runKey, 0L, ExecutionPhase.CALL_MODEL, 0, expectedTip, null, null,
                profile, TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        return new StartRunCommand(
                key, expectedVersion, expectedTip, EntryBatch.single(initialEntry),
                run, checkpoint, operationKey, fingerprint, fence, List.of());
    }

    /** Creates a CommitModelResponse appending one assistant entry while staying in RUNNING. */
    private static RunCommit.CommitModelResponse commitModel(
            RunKey runKey, long expectedRevision, String expectedTip, ExecutionFence fence, SessionEntry nextEntry) {
        RunProfileSnapshot profile = RunProfileSnapshot.fromProfile(
                RunProfile.defaults("default", MODEL), "1.0", "fp-profile", runKey.sessionKey());
        RunCheckpoint checkpoint = new RunCheckpoint(
                runKey, expectedRevision + 1L, ExecutionPhase.FINALIZE_TURN, 0, nextEntry.id(), null, null,
                profile, TurnSnapshot.initial(0), RunAccounting.ZERO, OutputProgress.none(), PendingQueues.empty());
        return new RunCommit.CommitModelResponse(
                runKey, expectedRevision, expectedTip, fence, EntryBatch.single(nextEntry),
                RunState.RUNNING, ExecutionPhase.FINALIZE_TURN, checkpoint, RunAccounting.ZERO, List.of());
    }

    /** Creates a FinishRun commit completing the run and releasing the session write slot. */
    private static RunCommit.FinishRun finishRun(
            RunKey runKey, long expectedRevision, String expectedTip, ExecutionFence fence, SessionEntry finalEntry) {
        RunProfileSnapshot profile = RunProfileSnapshot.fromProfile(
                RunProfile.defaults("default", MODEL), "1.0", "fp-profile", runKey.sessionKey());
        EntryBatch batch = finalEntry == null ? EntryBatch.of(List.of()) : EntryBatch.single(finalEntry);
        String finalId = finalEntry == null ? expectedTip : finalEntry.id();
        StoredRun terminal = new StoredRun(
                runKey, RunState.COMPLETED, ExecutionPhase.FINALIZE_RUN, expectedRevision + 1L, fence,
                expectedTip, finalId, profile, RunAccounting.ZERO,
                null, null, null, null, 0, null, null, null, NOW, NOW, NOW);
        return new RunCommit.FinishRun(
                runKey, expectedRevision, expectedTip, fence, batch, terminal, null, null, null, List.of());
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
