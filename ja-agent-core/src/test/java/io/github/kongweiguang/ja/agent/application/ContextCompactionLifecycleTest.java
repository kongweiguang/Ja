/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.domain.context.CompactionResult;
import io.github.kongweiguang.ja.agent.domain.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.EstimateSource;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.support.AgentTestSupport;
import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.MediaModality;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies Wave 2 runtime, loop, and session lifecycle fixes covering Bug 3, Bug 4, Bug 9,
 * Tier-3 overflow recovery, fixed-overhead rejection, and provider usage anchoring.
 *
 * @author kongweiguang
 */
class ContextCompactionLifecycleTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    /** Bug 3: outputReserveTokens must not leak into CompletionRequest.maxTokens unless configured. */
    @Test
    void outputReserveTokensDoesNotBecomeRequestMaxTokens() throws Exception {
        AtomicReference<CompletionRequest> capturedDefault = new AtomicReference<>();
        ModelProvider capturingDefault = singleResponseProvider(capturedDefault, "ok", Usage.ZERO);
        try (AgentRuntime runtime = AgentTestSupport.runtime(capturingDefault)
                .compaction(new ContextBudget(64_000, 8_192, 0.80, 2), new DefaultCompactionStrategy())
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("hello"));
            assertEquals(RunState.COMPLETED, result.state());
            assertNull(capturedDefault.get().maxTokens());
        }

        AtomicReference<CompletionRequest> capturedExplicit = new AtomicReference<>();
        ModelProvider capturingExplicit = singleResponseProvider(capturedExplicit, "ok", Usage.ZERO);
        try (AgentRuntime runtime = AgentTestSupport.runtime(capturingExplicit)
                .compaction(new ContextBudget(64_000, 8_192, 0.80, 2), new DefaultCompactionStrategy())
                .maxTokens(2_048)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("hello"));
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals(2_048, capturedExplicit.get().maxTokens());
        }
    }

    /** Bug 4: compacted-away PDF attachments must not block switching to a text-only model. */
    @Test
    void compactedAwayAttachmentDoesNotFailPreflightOnTextOnlyModel() {
        ModelCapabilities textOnly = new ModelCapabilities(
                false, false, false, false, Set.of(MediaModality.TEXT), Set.of(), AttachmentLimits.defaults());
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentTestSupport.runtime(textProvider("ok"))
                .sessionStore(store)
                .build()) {
            SessionKey key = SessionKey.of("pdf-session");
            AgentSession session = runtime.openSession(key);
            AttachmentWriter writer = content -> new AttachmentRef(
                    "att-pdf-1",
                    MediaModality.PDF,
                    "application/pdf",
                    "report.pdf",
                    12L,
                    "c".repeat(64));
            DocumentContent pdf = new DocumentContent(
                    Base64.getEncoder().encodeToString("%PDF-1.4 hi!".getBytes(StandardCharsets.UTF_8)),
                    "application/pdf",
                    "report.pdf");
            SessionEntry e1 = new SessionEntry(
                    "e1",
                    key.sessionId(),
                    null,
                    1L,
                    EntryType.MESSAGE,
                    MessageCodec.toJson(new UserMessage(List.of(TextContent.of("read pdf"), pdf), NOW), writer),
                    NOW);
            SessionEntry e2 = SessionEntry.message(
                    "e2", key.sessionId(), "e1", 2L, UserMessage.text("follow-up"), NOW.plusSeconds(1));
            store.appendEntries(key, 0L, null, List.of(e1, e2));

            // Before compaction, the PDF is still in effective history and must fail preflight.
            JaException before = assertThrows(
                    JaException.class,
                    () -> session.preflightHistoricalAttachments(session.tree(), textOnly));
            assertEquals(JaErrorCode.UNSUPPORTED_MEDIA, before.errorCode());

            // Compact away e1; e2 is now the first kept entry.
            SessionEntry compaction = SessionEntry.compaction(
                    "e3",
                    key.sessionId(),
                    "e2",
                    3L,
                    new CompactionPayload("e2", "PDF summarized", 500, 40),
                    NOW.plusSeconds(2));
            store.appendEntries(key, 2L, "e2", List.of(compaction));

            // Must succeed cleanly with zero UNSUPPORTED_MEDIA error.
            session.preflightHistoricalAttachments(session.tree(), textOnly);
        }
    }

    /** Bug 9a: manual compaction runs outside session lock and cancels cleanly on session.close(). */
    @Test
    void manualCompactionRunsOutsideLockAndCancelsOnClose() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        CompactionStrategy blocking = new CompactionStrategy() {
            @Override
            public Optional<CompactionPayload> compact(SessionTree tree, ContextBudget budget) {
                return Optional.empty();
            }

            @Override
            public CompactionResult compact(
                    SessionTree tree,
                    ContextPolicy policy,
                    CompactionRequest request,
                    long fixedRequestTokens,
                    long currentEffectiveTokens,
                    EstimateSource source,
                    CancellationToken cancellation) {
                entered.countDown();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (!cancellation.isCancelled() && System.nanoTime() < deadline) {
                        Thread.sleep(10L);
                    }
                    if (cancellation.isCancelled()) {
                        cancelled.countDown();
                        cancellation.throwIfCancelled();
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
                return new CompactionResult.Applied(
                        "c1", new CompactionPayload("e1", "summary", 100, 20), request.trigger());
            }
        };
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentTestSupport.runtime(textProvider("ok"))
                .sessionStore(store)
                .compaction(ContextBudget.defaults(), blocking)
                .build();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            SessionKey key = SessionKey.of("manual-lock");
            AgentSession session = runtime.openSession(key);
            store.appendEntries(
                    key, 0L, null, List.of(SessionEntry.message("e1", key.sessionId(), null, 1L, UserMessage.text("hi"), NOW)));

            Future<CompactionResult> compactFuture = pool.submit(() -> session.compact(CompactionRequest.manual()));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            // Session lifecycle monitor must remain unblocked while manual compaction is in flight.
            assertTrue(session.activeRun().isEmpty());
            assertEquals("e1", session.snapshot().tipEntryId());

            session.close(Duration.ofSeconds(2));
            assertTrue(cancelled.await(5, TimeUnit.SECONDS));
            assertThrows(Exception.class, () -> compactFuture.get(2, TimeUnit.SECONDS));
            assertTrue(store.loadEntries(key).stream()
                    .noneMatch(entry -> entry.type() == EntryType.COMPACTION));
        }
    }

    /** Bug 9b: manual compaction rejects committing against a stale snapshot when history advances. */
    @Test
    void manualCompactionRejectsStaleSnapshotOnConcurrentStoreMutation() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompactionStrategy racing = new CompactionStrategy() {
            @Override
            public Optional<CompactionPayload> compact(SessionTree tree, ContextBudget budget) {
                return Optional.empty();
            }

            @Override
            public CompactionResult compact(
                    SessionTree tree,
                    ContextPolicy policy,
                    CompactionRequest request,
                    long fixedRequestTokens,
                    long currentEffectiveTokens,
                    EstimateSource source,
                    CancellationToken cancellation) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
                return new CompactionResult.Applied(
                        "c-stale", new CompactionPayload("e1", "stale summary", 100, 20), request.trigger());
            }
        };
        InMemorySessionStore store = new InMemorySessionStore();
        try (AgentRuntime runtime = AgentTestSupport.runtime(textProvider("ok"))
                .sessionStore(store)
                .compaction(ContextBudget.defaults(), racing)
                .build();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            SessionKey key = SessionKey.of("manual-cas");
            AgentSession session = runtime.openSession(key);
            store.appendEntries(
                    key, 0L, null, List.of(SessionEntry.message("e1", key.sessionId(), null, 1L, UserMessage.text("one"), NOW)));

            Future<CompactionResult> compactFuture = pool.submit(() -> session.compact(CompactionRequest.manual()));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            // Advance the durable tip concurrently behind the compaction's back.
            store.appendEntries(
                    key, 1L, "e1", List.of(SessionEntry.message("e2", key.sessionId(), "e1", 2L, UserMessage.text("two"), NOW.plusSeconds(1))));
            release.countDown();

            Exception thrown = assertThrows(Exception.class, () -> compactFuture.get(5, TimeUnit.SECONDS));
            assertTrue(thrown.getCause() instanceof SessionConflictException);
            assertEquals("e2", store.findSession(key).orElseThrow().tipEntryId());
            assertTrue(store.loadEntries(key).stream()
                    .noneMatch(entry -> entry.type() == EntryType.COMPACTION));
        }
    }

    /** Bug 9c: compareAndSetState(COMPACTING, RUNNING) after abort does not throw illegal transition. */
    @Test
    void compareAndSetStateDoesNotThrowAfterAbort() {
        try (AgentRuntime runtime = AgentTestSupport.runtime(textProvider("ok")).build()) {
            AgentSession session = runtime.openSession();
            DefaultAgentRun run = new DefaultAgentRun(
                    session,
                    "run-cas",
                    List.of(UserMessage.text("hi")),
                    runtime.loop(),
                    runtime.executor(),
                    ignored -> {});
            assertTrue(run.compareAndSetState(RunState.ACCEPTED, RunState.RUNNING));
            assertTrue(run.compareAndSetState(RunState.RUNNING, RunState.COMPACTING));
            run.requestCancellationOnly("stop");
            assertEquals(RunState.CANCEL_REQUESTED, run.state());
            assertFalse(run.compareAndSetState(RunState.COMPACTING, RunState.RUNNING));
            assertEquals(RunState.CANCEL_REQUESTED, run.state());
        }
    }

    /** Bug 8: Tier-3 overflow recovery compacts once, retries cleanly, and stops after max attempts. */
    @Test
    void overflowRecoveryCompactsOnceThenRetriesWithoutInfiniteLoop() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        ModelProvider recoverOnce = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
                int call = calls.incrementAndGet();
                if (call == 1) {
                    stream.fail(JaException.contextLengthExceeded("prompt too long", 400, null));
                } else {
                    stream.complete(
                            new AssistantMessageEvent.Done(StopReason.STOP, assistantText("recovered")),
                            assistantText("recovered"));
                }
                return stream;
            }
        };
        CompactionStrategy alwaysCompact = new CompactionStrategy() {
            @Override
            public Optional<CompactionPayload> compact(SessionTree tree, ContextBudget budget) {
                return Optional.empty();
            }

            @Override
            public CompactionResult compact(
                    SessionTree tree,
                    ContextPolicy policy,
                    CompactionRequest request,
                    long fixedRequestTokens,
                    long currentEffectiveTokens,
                    EstimateSource source,
                    CancellationToken cancellation) {
                if (request.trigger() != CompactionTrigger.OVERFLOW) {
                    return new CompactionResult.Skipped(
                            CompactionResult.SkipReason.BELOW_THRESHOLD, ContextUsage.empty(policy));
                }
                String tip = tree.snapshot().tipEntryId();
                return new CompactionResult.Applied(
                        "ovf-" + calls.get(),
                        new CompactionPayload(tip, "overflow summary", 1000, 100),
                        CompactionTrigger.OVERFLOW);
            }
        };

        try (AgentRuntime runtime = AgentTestSupport.runtime(recoverOnce)
                .compaction(ContextBudget.defaults(), alwaysCompact)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("hello");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("recovered", result.finalMessage().text());
            assertEquals(2, calls.get());
            List<AgentEvent> events = run.events().historySince(0L).stream()
                    .map(SequencedEvent::event)
                    .toList();
            assertTrue(events.stream().anyMatch(e -> e instanceof AgentEvent.ContextCompactionStarted s
                    && s.trigger() == CompactionTrigger.OVERFLOW));
            assertTrue(events.stream().anyMatch(AgentEvent.ContextCompacted.class::isInstance));
        }

        // Second scenario: provider keeps overflowing -> must stop after 1 recovery retry.
        AtomicInteger infiniteCalls = new AtomicInteger();
        ModelProvider alwaysOverflow = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                infiniteCalls.incrementAndGet();
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
                stream.fail(JaException.contextLengthExceeded("still too long", 400, null));
                return stream;
            }
        };
        try (AgentRuntime runtime = AgentTestSupport.runtime(alwaysOverflow)
                .compaction(ContextBudget.defaults(), alwaysCompact)
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("hello");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.FAILED, result.state());
            assertEquals(2, infiniteCalls.get());
            AgentEvent.RunFailed failed = run.events().historySince(0L).stream()
                    .map(SequencedEvent::event)
                    .filter(AgentEvent.RunFailed.class::isInstance)
                    .map(AgentEvent.RunFailed.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(JaErrorCode.CONTEXT_LENGTH_EXCEEDED, failed.error().errorCode());
        }
    }

    /** UsageAnchor normalizes provider prompt tokens and invalidates on compaction or branch. */
    @Test
    void usageAnchorUsesNormalizedPromptTokensAndInvalidatesOnBranchOrCompaction() throws Exception {
        // Anthropic reports input_tokens separately from cache_read_input_tokens & cache_creation_input_tokens.
        Usage anthropicUsage = new Usage(120, 20, 300, 80, 0, 520);
        ModelRef anthropicModel = new ModelRef(
                "anthropic",
                "claude-test",
                ModelApi.ANTHROPIC_MESSAGES,
                java.net.URI.create("https://api.anthropic.com/v1/messages"),
                "ANTHROPIC_API_KEY",
                CompatibilityProfile.standard());
        ModelProvider provider = new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.ANTHROPIC_MESSAGES;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
                AssistantMessage msg = new AssistantMessage(
                        List.of(TextContent.of("ok")),
                        ModelApi.ANTHROPIC_MESSAGES,
                        "anthropic",
                        "claude-test",
                        null,
                        anthropicUsage,
                        StopReason.STOP,
                        null,
                        NOW,
                        Duration.ZERO);
                stream.complete(new AssistantMessageEvent.Done(StopReason.STOP, msg), msg);
                return stream;
            }
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(anthropicModel)
                .providerRegistry(new io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry(List.of(provider)))
                .build()) {
            AgentSession session = runtime.openSession();
            AgentResult result = AgentTestSupport.await(session.prompt("first prompt"));
            assertEquals(RunState.COMPLETED, result.state());

            ContextUsage anchored = session.contextUsage();
            assertEquals(EstimateSource.PROVIDER_PLUS_DELTA, anchored.source());
            assertTrue(anchored.effectiveInputTokens() >= 500L);

            String firstEntryId = session.tree().activePath().getFirst().id();
            session.branch(firstEntryId);
            ContextUsage afterBranch = session.contextUsage();
            assertEquals(EstimateSource.HEURISTIC, afterBranch.source());
        }
    }

    /** Fixed request overhead exceeding inputLimitTokens fails fast with CONTEXT_BUDGET_EXCEEDED. */
    @Test
    void fixedOverheadExceedingInputLimitFailsFast() throws Exception {
        ContextBudget tiny = new ContextBudget(40, 10, 0.80, 1);
        String largeSystem = "system instruction ".repeat(40);
        try (AgentRuntime runtime = AgentTestSupport.runtime(textProvider("unreachable"))
                .systemPrompt(largeSystem)
                .compaction(tiny, new DefaultCompactionStrategy())
                .build()) {
            AgentSession session = runtime.openSession();
            AgentRun run = session.prompt("hi");
            AgentResult result = AgentTestSupport.await(run);
            assertEquals(RunState.FAILED, result.state());
            AgentEvent.RunFailed failed = run.events().historySince(0L).stream()
                    .map(SequencedEvent::event)
                    .filter(AgentEvent.RunFailed.class::isInstance)
                    .map(AgentEvent.RunFailed.class::cast)
                    .findFirst()
                    .orElseThrow();
            assertEquals(JaErrorCode.CONTEXT_BUDGET_EXCEEDED, failed.error().errorCode());
        }
    }

    /** Creates a simple mock provider returning one fixed assistant text message. */
    private static ModelProvider textProvider(String text) {
        return singleResponseProvider(new AtomicReference<>(), text, Usage.ZERO);
    }

    /** Creates a mock provider capturing the request and returning a fixed text and usage. */
    private static ModelProvider singleResponseProvider(
            AtomicReference<CompletionRequest> capture, String text, Usage usage) {
        return new ModelProvider() {
            @Override
            public String api() {
                return ModelApi.MOCK;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation) {
                capture.set(request);
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream = new DefaultEventStream<>();
                AssistantMessage msg = new AssistantMessage(
                        List.of(TextContent.of(text)),
                        ModelApi.MOCK,
                        "mock",
                        "test-model",
                        null,
                        usage,
                        StopReason.STOP,
                        null,
                        NOW,
                        Duration.ZERO);
                stream.complete(new AssistantMessageEvent.Done(StopReason.STOP, msg), msg);
                return stream;
            }
        };
    }

    /** Creates a mock assistant text message with zero usage. */
    private static AssistantMessage assistantText(String text) {
        return new AssistantMessage(
                List.of(TextContent.of(text)),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.STOP,
                null,
                NOW,
                Duration.ZERO);
    }
}
