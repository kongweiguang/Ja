/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.Ja;
import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.agent.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.context.SummaryGenerator;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * End-to-end H2 JDBC acceptance tests for manual compaction durability, nullable entry pointers,
 * billable outcome replay, TTFT/deadline accounting, and cross-runtime idempotency (P1-A/B/C).
 *
 * @author kongweiguang
 */
class JdbcManualCompactionTest {
    private static final ModelRef CONVERSATION_MODEL = ModelRef.mock("conv-model");
    private static final ModelRef SUMMARY_MODEL = ModelRef.mock("summary-model");
    private static final String MANUAL_COMPACTION_KIND = "manual_compaction";
    private static final long AWAIT_SECONDS = 15L;

    /**
     * Policy with auto-compaction disabled so multi-turn seeding stays deterministic while manual
     * compaction always finds removable history before the kept tail window.
     */
    private static ContextPolicy manualOnlyPolicy() {
        return new ContextPolicy(
                new ContextBudget(4_000, 400, 0.90, 1),
                false,
                100,
                40,
                0.55,
                100,
                512,
                1,
                false,
                false,
                0);
    }

    /** Verifies APPLIED manual compaction persists entry, accounting, metadata, and replays with 0 calls. */
    @Test
    void appliedManualCompactionPersistsBoundaryAccountingAndReplaysIdempotently() throws Exception {
        JdbcDataSource ds = JdbcTestSupport.dataSource(";MODE=PostgreSQL");
        JdbcAgentStore store = JdbcTestSupport.store(ds);
        SessionKey sessionKey = new SessionKey("t-cmp", "u-1", "s-applied");
        String opKey = "op-compact-applied";
        Usage summaryUsage = new Usage(180L, 40L, 0L, 0L, 0L, 220L);
        AtomicInteger summaryCalls = new AtomicInteger();

        ModelProvider summaryProvider = respondingSummaryProvider(
                summaryCalls, "Concise continuation summary.", summaryUsage);
        CompactionStrategy strategy = modelStrategy(summaryProvider);

        try (AgentRuntime runtime = runtime(store, fastConversationProvider(), strategy).build()) {
            AgentSession session = runtime.openSession(sessionKey);
            seedConversation(session);

            CompactionRequest request = new CompactionRequest(
                    CompactionTrigger.MANUAL, "preserve decisions", opKey);
            CompactionOutcome first = session.compact(request);
            assertEquals(CompactionStatus.APPLIED, first.status());
            assertNotNull(first.payload());
            assertEquals(1, summaryCalls.get());

            StoredOperation op = store.findOperation(sessionKey, opKey).orElseThrow();
            StoredRun run = store.findRun(RunKey.of(sessionKey, op.runId())).orElseThrow();
            assertEquals(RunState.COMPLETED, run.state());
            assertNotNull(run.firstEntryId());
            assertEquals(run.firstEntryId(), run.finalEntryId());
            assertEquals(1, run.accounting().modelCalls());
            assertEquals(220L, run.accounting().consumedUsage().totalTokens());
            assertFalse(run.accounting().unknownUsagePresent());
            assertTerminalJson(run.terminalResultJson(), "MANUAL", "APPLIED", null, false);

            SessionEntry boundary = session.readTree().findEntry(run.finalEntryId()).orElseThrow();
            assertEquals(EntryType.COMPACTION, boundary.type());
            assertEquals(first.payload(), CompactionPayload.fromJson(boundary.payload()));

            CompactionOutcome replay = session.compact(request);
            assertEquals(CompactionStatus.APPLIED, replay.status());
            assertEquals(first.payload(), replay.payload());
            assertEquals(1, summaryCalls.get());
        }
    }

    /**
     * Verifies billable SKIPPED (NO_TOKEN_GAIN) manual compaction commits without INVALID_ARGUMENT,
     * persists null entry pointers with usage accounting, and replays exact status/reason.
     */
    @Test
    void billableSkippedNoTokenGainPersistsEntrylessAccountingAndReplaysExactReason()
            throws Exception {
        JdbcDataSource ds = JdbcTestSupport.dataSource(";MODE=PostgreSQL");
        JdbcAgentStore store = JdbcTestSupport.store(ds);
        SessionKey sessionKey = new SessionKey("t-cmp", "u-1", "s-skipped");
        String opKey = "op-compact-skipped";
        Usage summaryUsage = new Usage(120L, 80L, 0L, 0L, 0L, 200L);
        AtomicInteger summaryCalls = new AtomicInteger();

        // Intentionally longer than removed history to force NO_TOKEN_GAIN after billing.
        String bloatedSummary = "oversized summary detail ".repeat(400);
        ModelProvider summaryProvider = respondingSummaryProvider(
                summaryCalls, bloatedSummary, summaryUsage);
        CompactionStrategy strategy = modelStrategy(summaryProvider);

        try (AgentRuntime runtime = runtime(store, fastConversationProvider(), strategy).build()) {
            AgentSession session = runtime.openSession(sessionKey);
            seedConversation(session);
            String tipBefore = store.find(sessionKey).orElseThrow().tipEntryId();

            CompactionRequest request = new CompactionRequest(CompactionTrigger.MANUAL, null, opKey);
            CompactionOutcome first = session.compact(request);
            assertEquals(CompactionStatus.SKIPPED, first.status());
            assertEquals(CompactionOutcome.SkipReason.NO_TOKEN_GAIN.name(), first.reason());
            assertEquals(1, summaryCalls.get());

            assertEquals(tipBefore, store.find(sessionKey).orElseThrow().tipEntryId());

            StoredOperation op = store.findOperation(sessionKey, opKey).orElseThrow();
            StoredRun run = store.findRun(RunKey.of(sessionKey, op.runId())).orElseThrow();
            assertEquals(RunState.COMPLETED, run.state());
            assertNull(run.firstEntryId());
            assertNull(run.finalEntryId());
            assertEquals(1, run.accounting().modelCalls());
            assertEquals(200L, run.accounting().consumedUsage().totalTokens());
            assertFalse(run.accounting().unknownUsagePresent());
            assertTerminalJson(run.terminalResultJson(), "MANUAL", "SKIPPED", "NO_TOKEN_GAIN", false);

            CompactionOutcome replay = session.compact(request);
            assertEquals(CompactionStatus.SKIPPED, replay.status());
            assertEquals(CompactionOutcome.SkipReason.NO_TOKEN_GAIN.name(), replay.reason());
            assertEquals(1, summaryCalls.get());
        }
    }

    /** Verifies billable FAILED and CANCELLED outcomes persist entryless runs and replay exact state. */
    @Test
    void billableFailedAndCancelledCompactionsPersistEntrylessAccountingAndReplayExactStatus()
            throws Exception {
        JdbcDataSource ds = JdbcTestSupport.dataSource(";MODE=PostgreSQL");
        JdbcAgentStore store = JdbcTestSupport.store(ds);

        // FAILED after billing.
        SessionKey failedSessionKey = new SessionKey("t-cmp", "u-1", "s-failed");
        String failedOpKey = "op-compact-failed";
        AtomicInteger failedCalls = new AtomicInteger();
        Usage failedUsage = new Usage(90L, 10L, 0L, 0L, 0L, 100L);
        CompactionStrategy failingStrategy = (tree, policy, req, fixed, current, source, cancel) -> {
            failedCalls.incrementAndGet();
            return CompactionOutcome.failed(
                    "summary provider boom", failedUsage, Duration.ofMillis(12L));
        };
        try (AgentRuntime runtime = runtime(store, fastConversationProvider(), failingStrategy).build()) {
            AgentSession session = runtime.openSession(failedSessionKey);
            seedConversation(session);

            CompactionRequest request = new CompactionRequest(
                    CompactionTrigger.MANUAL, null, failedOpKey);
            CompactionOutcome first = session.compact(request);
            assertEquals(CompactionStatus.FAILED, first.status());
            assertEquals("summary provider boom", first.reason());
            assertEquals(1, failedCalls.get());

            StoredOperation op = store.findOperation(failedSessionKey, failedOpKey).orElseThrow();
            StoredRun run = store.findRun(RunKey.of(failedSessionKey, op.runId())).orElseThrow();
            assertEquals(RunState.FAILED, run.state());
            assertNull(run.firstEntryId());
            assertNull(run.finalEntryId());
            assertEquals(1, run.accounting().modelCalls());
            assertEquals(100L, run.accounting().consumedUsage().totalTokens());
            assertTerminalJson(
                    run.terminalResultJson(), "MANUAL", "FAILED", "summary provider boom", false);

            CompactionOutcome replay = session.compact(request);
            assertEquals(CompactionStatus.FAILED, replay.status());
            assertEquals("summary provider boom", replay.reason());
            assertEquals(1, failedCalls.get());
        }

        // CANCELLED after billing.
        SessionKey cancelledSessionKey = new SessionKey("t-cmp", "u-1", "s-cancelled");
        String cancelledOpKey = "op-compact-cancelled";
        AtomicInteger cancelledCalls = new AtomicInteger();
        Usage cancelledUsage = new Usage(70L, 5L, 0L, 0L, 0L, 75L);
        CompactionStrategy cancellingStrategy = (tree, policy, req, fixed, current, source, cancel) -> {
            cancelledCalls.incrementAndGet();
            return CompactionOutcome.cancelled(
                    "caller cancelled", cancelledUsage, Duration.ofMillis(8L));
        };
        try (AgentRuntime runtime = runtime(store, fastConversationProvider(), cancellingStrategy).build()) {
            AgentSession session = runtime.openSession(cancelledSessionKey);
            seedConversation(session);

            CompactionRequest request = new CompactionRequest(
                    CompactionTrigger.MANUAL, null, cancelledOpKey);
            CompactionOutcome first = session.compact(request);
            assertEquals(CompactionStatus.CANCELLED, first.status());
            assertEquals("caller cancelled", first.reason());
            assertEquals(1, cancelledCalls.get());

            StoredOperation op = store.findOperation(cancelledSessionKey, cancelledOpKey).orElseThrow();
            StoredRun run = store.findRun(RunKey.of(cancelledSessionKey, op.runId())).orElseThrow();
            assertEquals(RunState.CANCELLED, run.state());
            assertNull(run.firstEntryId());
            assertNull(run.finalEntryId());
            assertEquals(1, run.accounting().modelCalls());
            assertEquals(75L, run.accounting().consumedUsage().totalTokens());
            assertTerminalJson(
                    run.terminalResultJson(), "MANUAL", "CANCELLED", "caller cancelled", false);

            CompactionOutcome replay = session.compact(request);
            assertEquals(CompactionStatus.CANCELLED, replay.status());
            assertEquals("caller cancelled", replay.reason());
            assertEquals(1, cancelledCalls.get());
        }
    }

    /**
     * Verifies TTFT timeout (NETWORK_TIMEOUT) and total-deadline maxActiveDuration expiry
     * (BUDGET_EXCEEDED) both persist unknown-usage accounting with null entry pointers.
     */
    @Test
    void ttftTimeoutAndTotalDeadlinePersistUnknownAccountingWithNullFirstEntryId()
            throws Exception {
        JdbcDataSource ds = JdbcTestSupport.dataSource(";MODE=PostgreSQL");
        JdbcAgentStore store = JdbcTestSupport.store(ds);

        // Seed both sessions with an unlimited runtime so seeding never races short timeouts.
        SessionKey ttftKey = new SessionKey("t-cmp", "u-1", "s-ttft");
        SessionKey deadlineKey = new SessionKey("t-cmp", "u-1", "s-deadline");
        try (AgentRuntime seeder = runtime(
                store, fastConversationProvider(), new DefaultCompactionStrategy()).build()) {
            seedConversation(seeder.openSession(ttftKey));
            seedConversation(seeder.openSession(deadlineKey));
        }

        // Part A: TTFT watchdog fires before any effective output arrives.
        String ttftOpKey = "op-compact-ttft";
        CompactionStrategy stallingStrategy = modelStrategy(stallingUntilCancelledProvider());
        try (AgentRuntime ttftRuntime = runtime(store, fastConversationProvider(), stallingStrategy)
                .ttftTimeout(Duration.ofMillis(120L))
                .build()) {
            AgentSession session = ttftRuntime.openSession(ttftKey);
            JaException error = assertThrows(
                    JaException.class,
                    () -> session.compact(new CompactionRequest(
                            CompactionTrigger.MANUAL, null, ttftOpKey)));
            assertEquals(JaErrorCode.NETWORK_TIMEOUT, error.errorCode());

            StoredOperation op = store.findOperation(ttftKey, ttftOpKey).orElseThrow();
            StoredRun run = store.findRun(RunKey.of(ttftKey, op.runId())).orElseThrow();
            assertEquals(RunState.FAILED, run.state());
            assertNull(run.firstEntryId());
            assertNull(run.finalEntryId());
            assertTrue(run.accounting().unknownUsagePresent());
            assertTerminalJson(run.terminalResultJson(), "MANUAL", "FAILED", null, false);
        }

        // Part B: maxActiveDuration total-deadline expires mid-flight.
        String deadlineOpKey = "op-compact-deadline";
        RunBudget shortDeadline = new RunBudget(
                null, null, null, null, null, Duration.ofMillis(150L), null, null);
        try (AgentRuntime deadlineRuntime = runtime(
                store, fastConversationProvider(), stallingStrategy)
                .budget(shortDeadline)
                .build()) {
            AgentSession session = deadlineRuntime.openSession(deadlineKey);
            JaException error = assertThrows(
                    JaException.class,
                    () -> session.compact(new CompactionRequest(
                            CompactionTrigger.MANUAL, null, deadlineOpKey)));
            assertEquals(JaErrorCode.BUDGET_EXCEEDED, error.errorCode());

            StoredOperation op = store.findOperation(deadlineKey, deadlineOpKey).orElseThrow();
            StoredRun run = store.findRun(RunKey.of(deadlineKey, op.runId())).orElseThrow();
            assertEquals(RunState.FAILED, run.state());
            assertEquals(JaErrorCode.BUDGET_EXCEEDED.code(), run.errorCode());
            assertNull(run.firstEntryId());
            assertNull(run.finalEntryId());
            assertTrue(run.accounting().unknownUsagePresent());
            assertTerminalJson(run.terminalResultJson(), "MANUAL", "FAILED", null, true);
        }
    }

    /**
     * Verifies two independent AgentRuntime instances sharing the same H2 store and operationKey
     * invoke the summary provider strictly once and return identical committed outcomes.
     */
    @Test
    void concurrentManualCompactionAcrossTwoRuntimesInvokesProviderOnceAndReturnsIdenticalOutcome()
            throws Exception {
        JdbcDataSource ds = JdbcTestSupport.dataSource(";MODE=PostgreSQL");
        JdbcAgentSchema.install(ds);
        JdbcAgentStore storeOne = new JdbcAgentStore(ds);
        JdbcAgentStore storeTwo = new JdbcAgentStore(ds);
        SessionKey sessionKey = new SessionKey("t-cmp", "u-1", "s-concurrent");
        String sharedOpKey = "op-compact-concurrent";
        Usage summaryUsage = new Usage(150L, 35L, 0L, 0L, 0L, 185L);

        AtomicInteger summaryCalls = new AtomicInteger();
        CountDownLatch providerEntered = new CountDownLatch(1);
        CountDownLatch releaseProvider = new CountDownLatch(1);

        ModelProvider gatedSummaryProvider = barrierSummaryProvider(
                summaryCalls,
                providerEntered,
                releaseProvider,
                "Single committed summary.",
                summaryUsage);
        CompactionStrategy sharedStrategy = modelStrategy(gatedSummaryProvider);

        try (AgentRuntime runtimeOne = runtime(
                storeOne, fastConversationProvider(), sharedStrategy).build();
                AgentRuntime runtimeTwo = runtime(
                        storeTwo, fastConversationProvider(), sharedStrategy).build();
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            AgentSession sessionOne = runtimeOne.openSession(sessionKey);
            AgentSession sessionTwo = runtimeTwo.openSession(sessionKey);
            seedConversation(sessionOne);

            CompactionRequest request = new CompactionRequest(
                    CompactionTrigger.MANUAL, "dedup across runtimes", sharedOpKey);
            Future<CompactionOutcome> firstFuture = executor.submit(() -> sessionOne.compact(request));
            assertTrue(
                    providerEntered.await(AWAIT_SECONDS, TimeUnit.SECONDS),
                    "Timed out waiting for first runtime to enter summary provider");

            Future<CompactionOutcome> secondFuture = executor.submit(() -> sessionTwo.compact(request));
            // Allow the second runtime to hit the durable IN_PROGRESS reservation while the first holds it.
            Thread.sleep(150L);
            releaseProvider.countDown();

            CompactionOutcome first = firstFuture.get(AWAIT_SECONDS, TimeUnit.SECONDS);
            CompactionOutcome second = secondFuture.get(AWAIT_SECONDS, TimeUnit.SECONDS);

            assertEquals(1, summaryCalls.get());
            assertEquals(CompactionStatus.APPLIED, first.status());
            assertEquals(first.status(), second.status());
            assertEquals(first.payload(), second.payload());
            assertEquals(first.reason(), second.reason());
        }
    }

    /** Creates an AgentRuntime builder pre-wired to manual-only compaction and mock routing. */
    private static AgentRuntime.Builder runtime(
            JdbcAgentStore store, ModelProvider conversationProvider, CompactionStrategy strategy) {
        return Ja.agent()
                .model(CONVERSATION_MODEL)
                .providerRegistry(new ProviderRegistry(List.of(conversationProvider)))
                .store(store)
                .enableAskUserTool(false)
                .compaction(manualOnlyPolicy(), strategy);
    }

    /** Builds a DefaultCompactionStrategy backed by ModelSummaryGenerator with a single chunk call. */
    private static CompactionStrategy modelStrategy(ModelProvider summaryProvider) {
        SummaryGenerator generator = new ModelSummaryGenerator(
                summaryProvider, SUMMARY_MODEL, ThinkingLevel.OFF, SummaryGenerator.deterministic(), 1);
        return new DefaultCompactionStrategy(new DefaultTokenEstimator(), generator);
    }

    /** Seeds three verbose turns so manual compaction always finds removable groups before the tail. */
    private static void seedConversation(AgentSession session) throws Exception {
        for (int turn = 1; turn <= 3; turn++) {
            String prompt = "turn-" + turn + " user context " + "detail ".repeat(60);
            AgentResult<String> result = session.prompt(prompt)
                    .result()
                    .toCompletableFuture()
                    .get(AWAIT_SECONDS, TimeUnit.SECONDS);
            assertEquals(RunState.COMPLETED, result.state());
        }
    }

    /** Asserts the Frozen Contract #2 fields on a manual compaction run's terminalResultJson. */
    private static void assertTerminalJson(
            JsonObject terminalJson,
            String expectedTrigger,
            String expectedStatus,
            String expectedReason,
            boolean expectedDeadlineExceeded) {
        assertNotNull(terminalJson, "terminalResultJson must be persisted for manual compaction runs");
        assertEquals(MANUAL_COMPACTION_KIND, stringField(terminalJson, "kind"));
        assertEquals(expectedTrigger, stringField(terminalJson, "trigger"));
        assertEquals(expectedStatus, stringField(terminalJson, "status"));
        if (expectedReason != null) {
            assertEquals(expectedReason, stringField(terminalJson, "reason"));
        }
        JsonValue deadlineValue = terminalJson.get("deadlineExceeded");
        assertTrue(deadlineValue instanceof JsonBoolean, "deadlineExceeded must be a boolean");
        assertEquals(expectedDeadlineExceeded, ((JsonBoolean) deadlineValue).value());
    }

    /** Reads a string field from a JSON object or returns null when absent. */
    private static String stringField(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return value instanceof JsonString string ? string.value() : null;
    }

    /** Creates a fast mock provider returning verbose assistant text for conversation seeding. */
    private static ModelProvider fastConversationProvider() {
        return new SimpleMockProvider((request, cancellation, sink, stream) -> {
            String reply = "assistant reply " + "record ".repeat(60);
            AssistantMessage message = assistantMessage(request.model(), reply, Usage.ZERO);
            sink.accept(new AssistantMessageEvent.TextDelta(0, reply, message));
            AssistantMessageEvent.Done done = new AssistantMessageEvent.Done(StopReason.STOP, message);
            sink.accept(done);
            stream.complete(done, message);
        });
    }

    /** Creates a mock summary provider counting invocations and returning a fixed response and usage. */
    private static ModelProvider respondingSummaryProvider(
            AtomicInteger calls, String summaryText, Usage usage) {
        return new SimpleMockProvider((request, cancellation, sink, stream) -> {
            calls.incrementAndGet();
            AssistantMessage message = assistantMessage(request.model(), summaryText, usage);
            sink.accept(new AssistantMessageEvent.TextDelta(0, summaryText, message));
            AssistantMessageEvent.Done done = new AssistantMessageEvent.Done(StopReason.STOP, message);
            sink.accept(done);
            stream.complete(done, message);
        });
    }

    /** Creates a mock summary provider that emits no effective output and waits until cancelled. */
    private static ModelProvider stallingUntilCancelledProvider() {
        return new SimpleMockProvider((request, cancellation, sink, stream) -> {
            AssistantMessage empty = assistantMessage(request.model(), "", Usage.ZERO);
            sink.accept(new AssistantMessageEvent.Start(empty));
            AutoCloseable registration = cancellation.onCancel(() -> {
                JaException cancelled = JaException.cancelled(
                        cancellation.reason() == null ? "Summary stream cancelled" : cancellation.reason(),
                        null);
                AssistantMessage errorMessage = assistantMessage(request.model(), "", Usage.ZERO);
                AssistantMessageEvent.Error errorEvent = new AssistantMessageEvent.Error(
                        StopReason.ABORTED, errorMessage, cancelled);
                sink.accept(errorEvent);
                stream.fail(errorEvent, cancelled);
            });
            stream.result().whenComplete((ignored, error) -> closeQuietly(registration));
        });
    }

    /**
     * Creates a mock summary provider holding the first invocation behind a latch barrier so a
     * second runtime deterministically contends against the persisted IN_PROGRESS reservation.
     */
    private static ModelProvider barrierSummaryProvider(
            AtomicInteger calls,
            CountDownLatch entered,
            CountDownLatch release,
            String summaryText,
            Usage usage) {
        return new SimpleMockProvider((request, cancellation, sink, stream) -> {
            calls.incrementAndGet();
            entered.countDown();
            Thread.ofVirtual().start(() -> {
                try {
                    if (!release.await(AWAIT_SECONDS, TimeUnit.SECONDS)) {
                        JaException timeout = JaException.internalError(
                                "Timed out waiting for barrier release", null);
                        AssistantMessage errorMessage = assistantMessage(request.model(), "", Usage.ZERO);
                        AssistantMessageEvent.Error errorEvent = new AssistantMessageEvent.Error(
                                StopReason.ERROR, errorMessage, timeout);
                        sink.accept(errorEvent);
                        stream.fail(errorEvent, timeout);
                        return;
                    }
                    AssistantMessage message = assistantMessage(request.model(), summaryText, usage);
                    sink.accept(new AssistantMessageEvent.TextDelta(0, summaryText, message));
                    AssistantMessageEvent.Done done = new AssistantMessageEvent.Done(StopReason.STOP, message);
                    sink.accept(done);
                    stream.complete(done, message);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    JaException cancelled = JaException.cancelled("Interrupted waiting on barrier", interrupted);
                    AssistantMessage errorMessage = assistantMessage(request.model(), "", Usage.ZERO);
                    AssistantMessageEvent.Error errorEvent = new AssistantMessageEvent.Error(
                            StopReason.ABORTED, errorMessage, cancelled);
                    sink.accept(errorEvent);
                    stream.fail(errorEvent, cancelled);
                }
            });
        });
    }

    /** Builds a minimal assistant message fixture tagged with the requested model route. */
    private static AssistantMessage assistantMessage(ModelRef model, String text, Usage usage) {
        return new AssistantMessage(
                text.isEmpty() ? List.of() : List.of(TextContent.of(text)),
                model.api(),
                model.provider(),
                model.model(),
                "resp-" + System.nanoTime(),
                usage,
                StopReason.STOP,
                null,
                Instant.EPOCH,
                Duration.ZERO);
    }

    /** Closes cancellation hook registrations without hiding provider or timeout failures. */
    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
            // Cleanup must not mask the stream outcome.
        }
    }

    @FunctionalInterface
    private interface StreamHandler {
        void handle(
                CompletionRequest request,
                CancellationToken cancellation,
                ModelEventSink sink,
                DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream);
    }

    private static final class SimpleMockProvider implements ModelProvider {
        private final StreamHandler handler;

        private SimpleMockProvider(StreamHandler handler) {
            this.handler = Objects.requireNonNull(handler, "handler");
        }

        @Override
        public String api() {
            return ModelApi.MOCK;
        }

        @Override
        public ModelCapabilities capabilities(ModelRef model) {
            return ModelCapabilities.openAiOfficialDefaults();
        }

        @Override
        public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
            DefaultEventStream<AssistantMessageEvent, AssistantMessage> stream =
                    new DefaultEventStream<>();
            handler.handle(request, cancellation, sink, stream);
            return stream;
        }
    }
}
