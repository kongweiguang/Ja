/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.context.DefaultTokenEstimator;
import io.github.kongweiguang.ja.agent.context.ModelSummaryGenerator;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.delivery.DeliverySubscription;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.EventDeliveryOptions;
import io.github.kongweiguang.ja.agent.delivery.EventSink;
import io.github.kongweiguang.ja.agent.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.WireFrame;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.execution.internal.RunRecoveryScanner;
import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.extension.ExtensionRegistry;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.ValidationReport;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.CancellationIntent;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.RunStateSummary;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.internal.NetworkntJsonSchemaValidator;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.provider.OpenAiCompletionsProvider;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.spi.SseEventListener;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;
import org.junit.jupiter.api.Test;

/**
 * Verifies core lifecycle, observability, extension ownership, recovery shutdown, cursor parsing,
 * store summary, and session cancel ergonomics added in the hardening pass.
 *
 * @author kongweiguang
 */
class CoreHardeningRegressionTest {
    private static final Instant T0 = Instant.parse("2026-12-24T00:00:00Z");

    /** Verifies {@link AgentExtension#borrowed} keeps delegate open and forwards snapshot changes. */
    @Test
    void borrowedExtensionDelegatesSnapshotChangesWithoutClosingDelegate() throws Exception {
        AtomicBoolean delegateClosed = new AtomicBoolean();
        AtomicReference<Runnable> listenerRef = new AtomicReference<>();
        AtomicInteger notifications = new AtomicInteger();
        ExtensionSnapshot snapshot = new ExtensionSnapshot("ext-shared", 1L, List.of(), List.of());

        AgentExtension delegate = new AgentExtension() {
            @Override
            public String name() {
                return "ext-shared";
            }

            @Override
            public ResourceOwnership ownership() {
                return ResourceOwnership.OWNED;
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return snapshot;
            }

            @Override
            public AutoCloseable onSnapshotChanged(Runnable listener) {
                listenerRef.set(listener);
                return () -> listenerRef.set(null);
            }

            @Override
            public void close() {
                delegateClosed.set(true);
            }
        };

        AgentExtension borrowed = AgentExtension.borrowed(delegate);
        assertEquals("ext-shared", borrowed.name());
        assertEquals(ResourceOwnership.BORROWED, borrowed.ownership());
        assertEquals(snapshot, borrowed.snapshot());

        AutoCloseable reg = borrowed.onSnapshotChanged(notifications::incrementAndGet);
        listenerRef.get().run();
        assertEquals(1, notifications.get());

        borrowed.close();
        assertFalse(delegateClosed.get());
        reg.close();
    }

    /** Verifies manual compaction emits {@link OperationalMetrics#recordCompactionEnded}. */
    @Test
    void manualCompactionEmitsOperationalMetrics() {
        List<String> recorded = new CopyOnWriteArrayList<>();
        OperationalMetrics metrics = new OperationalMetrics() {
            @Override
            public void recordCompactionEnded(
                    String provider,
                    String trigger,
                    String status,
                    String summarySource,
                    long tokensSaved,
                    long durationMs,
                    long summaryInputTokens,
                    long summaryOutputTokens) {
                recorded.add(provider + "|" + trigger + "|" + status + "|" + summarySource);
            }
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .operationalMetrics(metrics)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession();
            CompactionOutcome outcome = session.compact(CompactionRequest.manual());
            assertFalse(outcome.isApplied());
            assertEquals(1, recorded.size());
            assertTrue(recorded.getFirst().startsWith("mock|MANUAL|SKIPPED|"));
        }
    }

    /** Verifies {@link EventDelivery#parseCursor} accepts plain non-negative journal sequences. */
    @Test
    void eventDeliveryParseCursorAcceptsPlainAndDualCursors() {
        assertEquals(new DeliveryCursor(42L, 0L, 0L), EventDelivery.parseCursor("42"));
        assertEquals(DeliveryCursor.START, EventDelivery.parseCursor("0"));
        assertEquals(new DeliveryCursor(3L, 7L, 9L), EventDelivery.parseCursor("3:7:9"));
        assertEquals(DeliveryCursor.START, EventDelivery.parseCursor("-1"));
        assertEquals(DeliveryCursor.START, EventDelivery.parseCursor("not-a-cursor"));
        assertEquals(DeliveryCursor.START, EventDelivery.parseCursor("1:2"));
        assertEquals(DeliveryCursor.START, EventDelivery.parseCursor(null));
    }

    /** Verifies {@link StoredRun#effectiveState()} and {@link InMemoryAgentStore#summarizeRunStates()}. */
    @Test
    void storedRunEffectiveStateAndStoreSummaryAggregateAccurately() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("mock-model");
        RunProfile profile = RunProfile.defaults("default", model);
        SessionKey sessionKey = new SessionKey("t", "u", "s-sum");
        store.create(sessionKey, "summary", Map.of());
        RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(profile, "1.0", "fp", sessionKey);

        StoredRun running = storeRun(store, sessionKey, "r-run", RunState.RUNNING, snapshot,
                new BigDecimal("1.25"), null);
        assertEquals(RunState.RUNNING, running.effectiveState());
        StoredRun cancelledIntent = new StoredRun(
                running.key(), running.state(), running.phase(), running.revision(), running.fence(),
                null, null, snapshot, running.accounting(), null, null, null, null, 0,
                null, null, null, T0, T0, null,
                new CancellationIntent("op-c", "user", "stop", T0));
        assertEquals(RunState.CANCEL_REQUESTED, cancelledIntent.effectiveState());
        StoredRun completedWithIntent = new StoredRun(
                running.key(), RunState.COMPLETED, ExecutionPhase.FINALIZE_RUN, 2L, null,
                null, null, snapshot, running.accounting(), null, null, null, null, 0,
                null, null, null, T0, T0, T0,
                new CancellationIntent("op-c", "user", "stop", T0));
        assertEquals(RunState.COMPLETED, completedWithIntent.effectiveState());

        SessionKey waitSession = new SessionKey("t", "u", "s-wait");
        SessionKey unkSession = new SessionKey("t", "u", "s-unk");
        SessionKey doneSession = new SessionKey("t", "u", "s-done");
        store.create(waitSession, "wait", Map.of());
        store.create(unkSession, "unk", Map.of());
        store.create(doneSession, "done", Map.of());
        storeRun(store, waitSession, "r-wait", RunState.SUSPENDED, snapshot,
                new BigDecimal("2.50"), null);
        storeRun(store, unkSession, "r-unk", RunState.OUTCOME_UNKNOWN, snapshot, (MoneyAmount) null, null);
        storeRun(store, doneSession, "r-done", RunState.COMPLETED, snapshot,
                new BigDecimal("0.25"), T0);

        RunStateSummary summary = store.summarizeRunStates();
        assertEquals(1, summary.activeRuns());
        assertEquals(1, summary.waitingRuns());
        assertEquals(1, summary.unknownOutcomeRuns());
        assertEquals(0, new BigDecimal("4.00").compareTo(summary.totalEstimatedCost()));
    }

    /** Verifies {@link AgentSession#cancel} and {@link AgentSession#cancelChild} validate keys and delegate. */
    @Test
    void sessionCancelAndCancelChildValidateKeysAndPersist() {
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(new SessionKey("t", "u", "s-cancel"));
            RunKey runKey = RunKey.of(session.key(), "run-1");
            ModelRef model = ModelRef.mock("mock-model");
            RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                    RunProfile.defaults("default", model), "1.0", "fp", session.key());
            ExecutionFence fence = new ExecutionFence("other-node", 0L, T0.plusSeconds(60));
            StoredRun stored = new StoredRun(
                    runKey, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, fence,
                    null, null, snapshot, RunAccounting.ZERO, null, null, null, null, 0,
                    null, null, null, T0, T0, null, null);
            RunCheckpoint checkpoint = new RunCheckpoint(
                    runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null,
                    snapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            runtime.store().start(new StartRunCommand(
                    session.key(), 0L, null, EntryBatch.of(List.of()), stored, checkpoint,
                    "op-1", "fp-1", fence, List.of()));

            assertThrows(
                    JaException.class,
                    () -> session.cancel(
                            "other-run",
                            new CancelRequest(runKey, "c-bad", "actor", "reason")));
            CancelResult result = session.cancel(
                    "run-1",
                    new CancelRequest(runKey, "c-1", "actor", "stop please"));
            assertTrue(result.newlyRequested());

            RunKey wrongChild = RunKey.of(session.key(), "child-x");
            assertThrows(
                    JaException.class,
                    () -> session.cancelChild(
                            "run-1",
                            "child-y",
                            new CancelRequest(wrongChild, "cc-bad", "actor", "stop")));
        }
    }

    /** Verifies {@link RunRecoveryScanner} accepts {@code Duration.ZERO} shutdown timeout. */
    @Test
    void recoveryScannerAllowsZeroShutdownTimeout() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        SuspensionService suspensionService = new SuspensionService(
                store, new NetworkntJsonSchemaValidator(), clock, ignored -> {
                });
        RecoveryValidator validator = new RecoveryValidator(
                id -> Optional.empty(),
                id -> Optional.empty(),
                model -> true);
        try (RunRecoveryScanner scanner = new RunRecoveryScanner(
                store,
                store,
                store,
                suspensionService,
                validator,
                "rt-zero",
                Duration.ofSeconds(30),
                Duration.ofSeconds(10),
                Duration.ZERO,
                16,
                clock,
                (key, fence) -> {
                },
                null)) {
            scanner.close(Duration.ZERO);
        }
    }

    /** Verifies borrowed {@link EventDelivery} stays usable after {@link AgentRuntime#close()}. */
    @Test
    void borrowedEventDeliveryIsNotClosedOnRuntimeClose() {
        InMemoryAgentStore store = new InMemoryAgentStore();
        LiveEventChannel channel = new InMemoryLiveEventChannel();
        EventDelivery borrowedDelivery = new EventDelivery(
                store,
                store,
                channel,
                new AgentEventWireCodec(new JacksonJsonCodec()),
                EventDeliveryOptions.defaults(),
                77L);
        AtomicReference<IntSupplier> boundGauge = new AtomicReference<>();
        OperationalMetrics metrics = new OperationalMetrics() {
            @Override
            public void bindActiveSseSubscriptions(IntSupplier countSupplier) {
                boundGauge.set(countSupplier);
            }
        };
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .store(store)
                .liveEventChannel(channel)
                .eventDelivery(borrowedDelivery)
                .operationalMetrics(metrics)
                .autoRecovery(false)
                .build()) {
            assertEquals(77L, runtime.streamEpoch());
            assertEquals(0, boundGauge.get().getAsInt());
        }
        // Borrowed delivery remains open and usable after runtime shutdown.
        EventSink noopSink = new EventSink() {
            @Override
            public void send(WireFrame frame) {
                // No-op sink for lifecycle assertion.
            }

            @Override
            public void complete() {
                // No-op sink for lifecycle assertion.
            }

            @Override
            public void fail(Throwable error) {
                // No-op sink for lifecycle assertion.
            }
        };
        try (DeliverySubscription subscription = borrowedDelivery.open(
                RunKey.of(new SessionKey("t", "u", "s"), "r"),
                DeliveryCursor.START,
                noopSink,
                Duration.ofSeconds(5),
                Duration.ofSeconds(1))) {
            assertTrue(borrowedDelivery.activeSubscriptionCount() >= 0);
        } finally {
            borrowedDelivery.close();
        }
    }

    /** Verifies failed runtime construction rolls back already-registered owned extensions and listeners. */
    @Test
    void constructorFailureRollsBackOwnedExtensions() {
        AtomicBoolean ownedClosed = new AtomicBoolean();
        AtomicBoolean listenerClosed = new AtomicBoolean();
        AgentExtension owned = new AgentExtension() {
            @Override
            public String name() {
                return "owned-ext";
            }

            @Override
            public ResourceOwnership ownership() {
                return ResourceOwnership.OWNED;
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return new ExtensionSnapshot("owned-ext", 1L, List.of(), List.of());
            }

            @Override
            public AutoCloseable onSnapshotChanged(Runnable listener) {
                return () -> listenerClosed.set(true);
            }

            @Override
            public void close() {
                ownedClosed.set(true);
            }
        };
        AgentExtension failing = new AgentExtension() {
            @Override
            public String name() {
                return "failing-ext";
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return new ExtensionSnapshot("failing-ext", 1L, List.of(), List.of());
            }

            @Override
            public AutoCloseable onSnapshotChanged(Runnable listener) {
                throw new IllegalStateException("listener registration failed");
            }
        };
        assertThrows(
                IllegalStateException.class,
                () -> AgentRuntime.builder()
                        .model(ModelRef.mock("mock-model"))
                        .extension(owned)
                        .extension(failing)
                        .autoRecovery(false)
                        .build());
        assertTrue(ownedClosed.get());
        assertTrue(listenerClosed.get());
    }

    /** Verifies shared {@link EventDelivery} inherits live channel and rejects mismatched wiring. */
    @Test
    void borrowedEventDeliveryInheritsLiveChannelAndRejectsMismatches() {
        InMemoryAgentStore store = new InMemoryAgentStore();
        InMemoryAgentStore otherStore = new InMemoryAgentStore();
        LiveEventChannel sharedChannel = new InMemoryLiveEventChannel();
        LiveEventChannel otherChannel = new InMemoryLiveEventChannel();
        try (EventDelivery sharedDelivery = new EventDelivery(
                store,
                store,
                sharedChannel,
                new AgentEventWireCodec(new JacksonJsonCodec()),
                EventDeliveryOptions.defaults(),
                91L)) {
            try (AgentRuntime runtime = AgentRuntime.builder()
                    .model(ModelRef.mock("mock-model"))
                    .store(store)
                    .eventDelivery(sharedDelivery)
                    .autoRecovery(false)
                    .build()) {
                assertSame(sharedChannel, runtime.liveEventChannel());
                assertEquals(91L, runtime.streamEpoch());
            }

            assertThrows(
                    IllegalArgumentException.class,
                    () -> AgentRuntime.builder()
                            .model(ModelRef.mock("mock-model"))
                            .store(store)
                            .liveEventChannel(otherChannel)
                            .eventDelivery(sharedDelivery)
                            .autoRecovery(false)
                            .build());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> AgentRuntime.builder()
                            .model(ModelRef.mock("mock-model"))
                            .store(otherStore)
                            .eventDelivery(sharedDelivery)
                            .autoRecovery(false)
                            .build());
        }
    }

    /** Verifies monotonic live sequences survive runtime hot-swap over a shared {@link EventDelivery}. */
    @Test
    void sharedEventDeliveryPreservesMonotonicSequencesAcrossHotSwap() throws Exception {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        LiveEventChannel channel = new InMemoryLiveEventChannel();
        long epoch = 123L;
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "s-swap"), "r-swap");
        ModelRef mockModel = ModelRef.mock("mock-model");
        try (EventDelivery sharedDelivery = new EventDelivery(
                store,
                store,
                channel,
                new AgentEventWireCodec(new JacksonJsonCodec()),
                EventDeliveryOptions.defaults(),
                epoch)) {
            try (AgentRuntime runtimeA = AgentRuntime.builder()
                    .model(mockModel)
                    .store(store)
                    .eventDelivery(sharedDelivery)
                    .autoRecovery(false)
                    .build()) {
                runtimeA.publishLiveEnvelope(runKey, null, new AgentEvent.RunStarted(runKey, "default"));
                runtimeA.publishLiveEnvelope(runKey, null, new AgentEvent.TurnStarted(runKey, 0, mockModel));
            }
            // Reconnect strictly after seq 2 under the same epoch.
            CountDownLatch receivedTwo = new CountDownLatch(2);
            List<String> receivedIds = new CopyOnWriteArrayList<>();
            EventSink sink = new EventSink() {
                @Override
                public void send(WireFrame frame) {
                    if (frame.id() != null && !frame.id().isBlank()) {
                        receivedIds.add(frame.id());
                        receivedTwo.countDown();
                    }
                }

                @Override
                public void complete() {
                }

                @Override
                public void fail(Throwable error) {
                }
            };
            try (DeliverySubscription sub = sharedDelivery.open(
                    runKey,
                    new DeliveryCursor(0L, epoch, 2L),
                    sink,
                    Duration.ofSeconds(5),
                    Duration.ofSeconds(1));
                    AgentRuntime runtimeB = AgentRuntime.builder()
                            .model(mockModel)
                            .store(store)
                            .eventDelivery(sharedDelivery)
                            .autoRecovery(false)
                            .build()) {
                runtimeB.publishLiveEnvelope(runKey, null, new AgentEvent.TurnStarted(runKey, 1, mockModel));
                runtimeB.publishLiveEnvelope(runKey, null, new AgentEvent.TurnStarted(runKey, 2, mockModel));
                assertTrue(receivedTwo.await(5, TimeUnit.SECONDS));
                assertEquals(List.of("0:123:3", "0:123:4"), receivedIds);
            }
        }
    }

    /** Verifies {@link AgentRuntime#validate()} checks {@link ModelSummaryGenerator}'s concrete provider. */
    @Test
    void validateUsesConcreteModelSummaryProvider() {
        ModelProvider keylessSummaryProvider = new ModelProvider() {
            @Override
            public String api() {
                return "custom-summary-keyless";
            }

            @Override
            public boolean requiresCredential(ModelRef model) {
                return false;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                throw new UnsupportedOperationException("not called");
            }
        };
        ModelRef summaryModel = new ModelRef(
                "standalone-summary",
                "sum-1",
                "custom-summary-keyless",
                java.net.URI.create("http://localhost:9999/summary"),
                null,
                CompatibilityProfile.conservative(),
                ModelCapabilities.conservative());
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .compaction(
                        ContextPolicy.defaults(),
                        new DefaultCompactionStrategy(
                                new DefaultTokenEstimator(),
                                new ModelSummaryGenerator(keylessSummaryProvider, summaryModel, ThinkingLevel.OFF)))
                .autoRecovery(false)
                .build()) {
            ValidationReport report = runtime.validate();
            assertTrue(report.issues().stream()
                    .noneMatch(issue -> issue.field().equals("compaction.summaryModel")
                            || issue.field().startsWith("compaction.summaryModel.")));
        }

        ModelProvider keyedSummaryProvider = new ModelProvider() {
            @Override
            public String api() {
                return "custom-summary-keyed";
            }

            @Override
            public boolean requiresCredential(ModelRef model) {
                return true;
            }

            @Override
            public EventStream<AssistantMessageEvent, AssistantMessage> stream(
                    CompletionRequest request, CancellationToken cancellation, ModelEventSink sink) {
                throw new UnsupportedOperationException("not called");
            }
        };
        ModelRef keyedModel = new ModelRef(
                "standalone-summary-keyed",
                "sum-2",
                "custom-summary-keyed",
                java.net.URI.create("http://localhost:9999/summary"),
                "MISSING_SUMMARY_KEY_FOR_TEST",
                CompatibilityProfile.conservative(),
                ModelCapabilities.conservative());
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .compaction(
                        ContextPolicy.defaults(),
                        new DefaultCompactionStrategy(
                                new DefaultTokenEstimator(),
                                new ModelSummaryGenerator(keyedSummaryProvider, keyedModel, ThinkingLevel.OFF)))
                .autoRecovery(false)
                .build()) {
            ValidationReport report = runtime.validate();
            assertTrue(report.issues().stream()
                    .noneMatch(issue -> issue.code().equals("PROVIDER_NOT_FOUND")));
            assertTrue(report.issues().stream()
                    .anyMatch(issue -> issue.code().equals("CREDENTIAL_MISSING")
                            && issue.field().equals("compaction.summaryModel.credentialId")));
        }
    }

    /** Verifies a failing {@link ResourceOwnership#OWNED} extension is closed exactly once with suppressed error. */
    @Test
    void failingOwnedExtensionIsClosedExactlyOnceDuringRollback() {
        AtomicInteger closeCount = new AtomicInteger();
        AgentExtension failingOwned = new AgentExtension() {
            @Override
            public String name() {
                return "failing-owned";
            }

            @Override
            public ResourceOwnership ownership() {
                return ResourceOwnership.OWNED;
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return new ExtensionSnapshot("failing-owned", 1L, List.of(), List.of());
            }

            @Override
            public AutoCloseable onSnapshotChanged(Runnable listener) {
                throw new IllegalStateException("register boom");
            }

            @Override
            public void close() {
                closeCount.incrementAndGet();
                throw new IllegalStateException("close boom");
            }
        };

        IllegalStateException thrown = assertThrows(
                IllegalStateException.class,
                () -> AgentRuntime.builder()
                        .model(ModelRef.mock("mock-model"))
                        .extension(failingOwned)
                        .autoRecovery(false)
                        .build());
        assertEquals("register boom", thrown.getMessage());
        assertEquals(1, closeCount.get());
        assertEquals(1, thrown.getSuppressed().length);
        assertEquals("close boom", thrown.getSuppressed()[0].getMessage());
    }

    /** Verifies partial resolution cancels only that item's timer and run cancel clears remaining timers. */
    @Test
    void partialResolutionAndSuspendedRunCancelClearScheduledTimers() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .store(store)
                .clock(clock)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(new SessionKey("t", "u", "s-hitl"));
            RunKey runKey = RunKey.of(session.key(), "run-hitl");
            ModelRef model = ModelRef.mock("mock-model");
            RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                    RunProfile.defaults("default", model), "1.0", "fp", session.key());
            ExecutionFence fence = new ExecutionFence("owner", 0L, T0.plusSeconds(300));
            StoredRun stored = new StoredRun(
                    runKey, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, 0L, fence,
                    null, null, snapshot, RunAccounting.ZERO, null, null, null, null, 0,
                    null, null, null, T0, T0, null, null);
            RunCheckpoint checkpoint = new RunCheckpoint(
                    runKey, 0L, ExecutionPhase.EXECUTE_TOOLS, 0, null, null, null,
                    snapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            store.start(new StartRunCommand(
                    session.key(), 0L, null, EntryBatch.of(List.of()), stored, checkpoint,
                    "op-hitl", "fp-hitl", fence, List.of()));

            SuspensionItem item1 = new SuspensionItem(
                    "item-1", 0, null,
                    new ApprovalRequest("tc-1", "tool_a", JsonObject.empty(), "approve 1"),
                    T0.plusSeconds(600), ItemState.PENDING, null, null, null, null);
            SuspensionItem item2 = new SuspensionItem(
                    "item-2", 1, null,
                    new ApprovalRequest("tc-2", "tool_b", JsonObject.empty(), "approve 2"),
                    T0.plusSeconds(600), ItemState.PENDING, null, null, null, null);
            SuspensionBatch batch = new SuspensionBatch(
                    "batch-1", runKey, 0L, SuspensionState.OPEN, List.of(item1, item2), T0, null);
            RunCheckpoint suspendedCheckpoint = new RunCheckpoint(
                    runKey, 1L, ExecutionPhase.EXECUTE_TOOLS, 0, null, null, "batch-1",
                    snapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            store.commit(new RunCommit.PrepareToolBatch(
                    runKey, 0L, null, fence, EntryBatch.of(List.of()), List.of(),
                    batch, RunState.SUSPENDED, ExecutionPhase.EXECUTE_TOOLS,
                    suspendedCheckpoint, List.of()));

            runtime.scheduleInInstanceSuspensionDeadlines(runKey, 0);
            assertTrue(runtime.hasScheduledDeadline(runKey, "item-1"));
            assertTrue(runtime.hasScheduledDeadline(runKey, "item-2"));

            session.submitSuspension(
                    "run-hitl",
                    "batch-1",
                    new SuspensionSubmission(
                            "item-1", 0L, "op-item-1", "alice", new ApprovalAnswer(true, "ok")));
            assertFalse(runtime.hasScheduledDeadline(runKey, "item-1"));
            assertTrue(runtime.hasScheduledDeadline(runKey, "item-2"));

            session.cancel(
                    "run-hitl",
                    new CancelRequest(runKey, "op-cancel-hitl", "alice", "abort wait"));
            assertFalse(runtime.hasScheduledDeadline(runKey, "item-2"));
        }
    }

    /** Verifies {@link AgentSession#cancel} sanitizes secret-bearing reasons before durable persistence. */
    @Test
    void sessionCancelSanitizesReasonBeforeDurablePersistence() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .store(store)
                .clock(clock)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(new SessionKey("t", "u", "s-sec"));
            RunKey runKey = RunKey.of(session.key(), "run-sec");
            ModelRef model = ModelRef.mock("mock-model");
            RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                    RunProfile.defaults("default", model), "1.0", "fp", session.key());
            ExecutionFence fence = new ExecutionFence("other-node", 0L, T0.plusSeconds(60));
            StoredRun stored = new StoredRun(
                    runKey, RunState.ACCEPTED, ExecutionPhase.PREPARE_TURN, 0L, fence,
                    null, null, snapshot, RunAccounting.ZERO, null, null, null, null, 0,
                    null, null, null, T0, T0, null, null);
            RunCheckpoint checkpoint = new RunCheckpoint(
                    runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null,
                    snapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            store.start(new StartRunCommand(
                    session.key(), 0L, null, EntryBatch.of(List.of()), stored, checkpoint,
                    "op-sec", "fp-sec", fence, List.of()));

            session.cancel(
                    "run-sec",
                    new CancelRequest(runKey, "c-sec", "actor", "stop sk-secret123456"));

            StoredRun updated = store.findRun(runKey).orElseThrow();
            assertFalse(updated.cancellation().reason().contains("sk-secret123456"));
            List<JournalEvent> events = store.readAfter(runKey, 0L, 100);
            assertFalse(events.isEmpty());
            for (JournalEvent event : events) {
                assertFalse(event.payload().toString().contains("sk-secret123456"));
            }
        }
    }

    /** Verifies {@link RunStateSummary} keeps multiple currencies separate and never sums them. */
    @Test
    void runStateSummaryPartitionsMultipleCurrenciesAndNeverSumsThemSilently() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        ModelRef model = ModelRef.mock("mock-model");
        RunProfile profile = RunProfile.defaults("default", model);
        SessionKey s1 = new SessionKey("t", "u", "s-usd");
        SessionKey s2 = new SessionKey("t", "u", "s-eur");
        store.create(s1, "usd", Map.of());
        store.create(s2, "eur", Map.of());
        RunProfileSnapshot snap = RunProfileSnapshot.fromProfile(profile, "1.0", "fp", s1);
        storeRun(store, s1, "r-usd", RunState.COMPLETED, snap, new MoneyAmount(new BigDecimal("1.50"), "USD"), T0);
        storeRun(store, s2, "r-eur", RunState.COMPLETED, snap, new MoneyAmount(new BigDecimal("2.25"), "EUR"), T0);

        RunStateSummary summary = store.summarizeRunStates();
        assertEquals(List.of("EUR", "USD"), List.copyOf(summary.estimatedCostByCurrency().keySet()));
        assertEquals(0, new BigDecimal("2.25").compareTo(summary.estimatedCostByCurrency().get("EUR")));
        assertEquals(0, new BigDecimal("1.50").compareTo(summary.estimatedCostByCurrency().get("USD")));
        assertNull(summary.totalEstimatedCost());

        RunStateSummary compat = new RunStateSummary(1, 2, 3, new BigDecimal("5.00"));
        assertEquals(Map.of("USD", new BigDecimal("5.00")), compat.estimatedCostByCurrency());
        assertEquals(0, new BigDecimal("5.00").compareTo(compat.totalEstimatedCost()));
        assertEquals(BigDecimal.ZERO, new RunStateSummary(0, 0, 0, (BigDecimal) null).totalEstimatedCost());
        assertThrows(
                IllegalArgumentException.class,
                () -> new RunStateSummary(0, 0, 0, Map.of(" ", BigDecimal.ONE)));
    }

    /**
     * Verifies two simultaneously active runtimes sharing one {@link EventDelivery} serialize
     * live sequence allocation and publication atomically with zero reordering.
     */
    @Test
    void overlappingRuntimesSharingEventDeliveryPublishMonotonicOrder() throws Exception {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore store = new InMemoryAgentStore(clock);
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        long epoch = 456L;
        SessionKey sessionKey = new SessionKey("t", "u", "s-overlap");
        RunKey runKey = RunKey.of(sessionKey, "run-overlap");
        ModelRef mockModel = ModelRef.mock("mock-model");
        int perRuntime = 50;
        int totalEvents = perRuntime * 2;
        List<Long> observedSequences = new CopyOnWriteArrayList<>();
        CountDownLatch receivedAll = new CountDownLatch(totalEvents);

        try (EventDelivery sharedDelivery = new EventDelivery(
                store,
                store,
                channel,
                new AgentEventWireCodec(new JacksonJsonCodec()),
                EventDeliveryOptions.defaults(),
                epoch);
                DeliverySubscription sub = sharedDelivery.open(
                        runKey,
                        DeliveryCursor.START,
                        new EventSink() {
                            @Override
                            public void send(WireFrame frame) {
                                if (frame.id() != null && !frame.id().isBlank()) {
                                    observedSequences.add(
                                            Long.parseLong(frame.id().split(":")[2]));
                                    receivedAll.countDown();
                                }
                            }

                            @Override
                            public void complete() {
                            }

                            @Override
                            public void fail(Throwable error) {
                            }
                        },
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(1));
                AgentRuntime runtimeA = AgentRuntime.builder()
                        .model(mockModel)
                        .store(store)
                        .eventDelivery(sharedDelivery)
                        .autoRecovery(false)
                        .build();
                AgentRuntime runtimeB = AgentRuntime.builder()
                        .model(mockModel)
                        .store(store)
                        .eventDelivery(sharedDelivery)
                        .autoRecovery(false)
                        .build();
                ExecutorService pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch start = new CountDownLatch(1);
            Future<?> fA = pool.submit(() -> {
                awaitQuietly(start);
                for (int i = 0; i < perRuntime; i++) {
                    runtimeA.publishLiveEnvelope(
                            runKey, null, new AgentEvent.TurnStarted(runKey, i, mockModel));
                }
            });
            Future<?> fB = pool.submit(() -> {
                awaitQuietly(start);
                for (int i = 0; i < perRuntime; i++) {
                    runtimeB.publishLiveEnvelope(
                            runKey, null, new AgentEvent.TurnStarted(runKey, i, mockModel));
                }
            });
            start.countDown();
            fA.get(5, TimeUnit.SECONDS);
            fB.get(5, TimeUnit.SECONDS);

            assertTrue(receivedAll.await(5, TimeUnit.SECONDS));
            assertEquals(totalEvents, observedSequences.size());
            for (int i = 0; i < totalEvents; i++) {
                assertEquals(i + 1L, observedSequences.get(i));
            }
        }
    }

    /**
     * Verifies standalone summary provider credential validation consults the concrete
     * provider's {@link ModelProvider#hasCredential(ModelRef)} ownership boundary.
     */
    @Test
    void validateUsesStandaloneSummaryProviderCredentialOwnership() {
        HttpTransport unusedTransport = new HttpTransport() {
            @Override
            public HttpResponseSpec execute(HttpRequestSpec request, CancellationToken cancellation) {
                throw new AssertionError("No HTTP call expected during validate()");
            }

            @Override
            public void streamSse(
                    HttpRequestSpec request, SseEventListener listener, CancellationToken cancellation) {
                throw new AssertionError("No HTTP call expected during validate()");
            }
        };
        ModelRef summaryModel = new ModelRef(
                "openai",
                "gpt-4.1-mini",
                "openai-completions",
                java.net.URI.create("https://api.openai.com/v1/chat/completions"),
                "summary-cred",
                CompatibilityProfile.conservative(),
                ModelCapabilities.conservative());
        ModelProvider providerWithKey =
                new OpenAiCompletionsProvider(
                        unusedTransport,
                        id -> "summary-cred".equals(id) ? Optional.of("sk-own") : Optional.empty(),
                        RetryPolicy.none());
        ModelProvider providerWithoutKey =
                new OpenAiCompletionsProvider(
                        unusedTransport,
                        id -> Optional.empty(),
                        RetryPolicy.none());

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .credentialResolver(id -> Optional.empty())
                .compaction(
                        ContextPolicy.defaults(),
                        new DefaultCompactionStrategy(
                                new DefaultTokenEstimator(),
                                new ModelSummaryGenerator(
                                        providerWithKey, summaryModel, ThinkingLevel.OFF)))
                .autoRecovery(false)
                .build()) {
            ValidationReport report = runtime.validate();
            assertFalse(report.issues().stream()
                    .anyMatch(issue -> "CREDENTIAL_MISSING".equals(issue.code())
                            && issue.field().startsWith("compaction.summaryModel")));
        }

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .credentialResolver(id -> "summary-cred".equals(id)
                        ? Optional.of("sk-runtime-only")
                        : Optional.empty())
                .compaction(
                        ContextPolicy.defaults(),
                        new DefaultCompactionStrategy(
                                new DefaultTokenEstimator(),
                                new ModelSummaryGenerator(
                                        providerWithoutKey, summaryModel, ThinkingLevel.OFF)))
                .autoRecovery(false)
                .build()) {
            ValidationReport report = runtime.validate();
            assertTrue(report.issues().stream()
                    .anyMatch(issue -> "CREDENTIAL_MISSING".equals(issue.code())
                            && issue.field().equals("compaction.summaryModel.credentialId")));
        }
    }

    /**
     * Verifies an {@link ResourceOwnership#OWNED} extension failing during catalog conflict
     * validation (before listener registration) is still closed exactly once.
     */
    @Test
    void ownedExtensionFailingDuringCatalogValidationIsClosedOnce() {
        ExtensionRegistry registry = new ExtensionRegistry();
        AgentExtension first = new AgentExtension() {
            @Override
            public String name() {
                return "ext-first";
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return new ExtensionSnapshot(
                        "ext-1",
                        1L,
                        List.of(),
                        List.of(new PromptSection("dup-section", 10, "first")),
                        List.of());
            }
        };
        AtomicInteger closeCount = new AtomicInteger();
        AgentExtension conflictingOwned = new AgentExtension() {
            @Override
            public String name() {
                return "ext-conflict";
            }

            @Override
            public ResourceOwnership ownership() {
                return ResourceOwnership.OWNED;
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return new ExtensionSnapshot(
                        "ext-2",
                        1L,
                        List.of(),
                        List.of(new PromptSection("dup-section", 10, "second")),
                        List.of());
            }

            @Override
            public void close() {
                closeCount.incrementAndGet();
            }
        };
        registry.register(first);
        JaException thrown = assertThrows(JaException.class, () -> registry.register(conflictingOwned));
        assertTrue(thrown.getMessage().contains("Duplicate prompt section"));
        assertEquals(1, closeCount.get());
        registry.closeOwned();
        assertEquals(1, closeCount.get());

        // Re-registering the exact same already-registered OWNED instance must NOT close it early.
        AtomicInteger sameInstanceCloseCount = new AtomicInteger();
        AgentExtension sameOwned = new AgentExtension() {
            @Override
            public String name() {
                return "ext-same";
            }

            @Override
            public ResourceOwnership ownership() {
                return ResourceOwnership.OWNED;
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return new ExtensionSnapshot("ext-same", 1L, List.of(), List.of(), List.of());
            }

            @Override
            public void close() {
                sameInstanceCloseCount.incrementAndGet();
            }
        };
        ExtensionRegistry secondRegistry = new ExtensionRegistry();
        secondRegistry.register(sameOwned);
        assertThrows(JaException.class, () -> secondRegistry.register(sameOwned));
        assertEquals(0, sameInstanceCloseCount.get());
        secondRegistry.closeOwned();
        assertEquals(1, sameInstanceCloseCount.get());
    }

    /**
     * Verifies post-arm revalidation removes stale HITL timers when a concurrent resolution or
     * cancellation commits between the initial {@code findOpen} read and timer insertion.
     */
    @Test
    void postArmRevalidationRemovesTimerWhenBatchClosesDuringRegistration() {
        Clock clock = Clock.fixed(T0, ZoneOffset.UTC);
        InMemoryAgentStore delegate = new InMemoryAgentStore(clock);
        SessionKey sessionKey = new SessionKey("t", "u", "s-race");
        RunKey runKey = RunKey.of(sessionKey, "run-race");
        AtomicInteger findOpenCalls = new AtomicInteger();
        AtomicReference<Runnable> cancelDuringRegistration = new AtomicReference<>();
        AgentStore racingStore = (AgentStore) Proxy.newProxyInstance(
                AgentStore.class.getClassLoader(),
                new Class<?>[] { AgentStore.class },
                (proxy, method, args) -> {
                    if ("findOpen".equals(method.getName()) && runKey.equals(args[0])) {
                        int call = findOpenCalls.incrementAndGet();
                        Object result = method.invoke(delegate, args);
                        if (call == 1) {
                            Runnable action = cancelDuringRegistration.get();
                            if (action != null) {
                                action.run();
                            }
                        }
                        return result;
                    }
                    return method.invoke(delegate, args);
                });

        try (AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("mock-model"))
                .store(racingStore)
                .clock(clock)
                .autoRecovery(false)
                .build()) {
            AgentSession session = runtime.openSession(sessionKey);
            ModelRef model = ModelRef.mock("mock-model");
            RunProfileSnapshot snapshot = RunProfileSnapshot.fromProfile(
                    RunProfile.defaults("default", model), "1.0", "fp", session.key());
            ExecutionFence fence = new ExecutionFence("owner", 0L, T0.plusSeconds(60));
            StoredRun stored = new StoredRun(
                    runKey, RunState.RUNNING, ExecutionPhase.EXECUTE_TOOLS, 0L, fence,
                    null, null, snapshot, RunAccounting.ZERO, null, null, null, null, 0,
                    null, null, null, T0, T0, null, null);
            RunCheckpoint checkpoint = new RunCheckpoint(
                    runKey, 0L, ExecutionPhase.EXECUTE_TOOLS, 0, null, null, null,
                    snapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            delegate.start(new StartRunCommand(
                    session.key(), 0L, null, EntryBatch.of(List.of()), stored, checkpoint,
                    "op-race", "fp-race", fence, List.of()));
            Instant deadline = T0.plusSeconds(60);
            SuspensionItem item1 = new SuspensionItem(
                    "item-race", 0, null,
                    new ApprovalRequest("tc-race", "tool_a", JsonObject.empty(), "approve race"),
                    deadline, ItemState.PENDING, null, null, null, null);
            SuspensionBatch batch = new SuspensionBatch(
                    "batch-race", runKey, 0L, SuspensionState.OPEN, List.of(item1), T0, null);
            RunCheckpoint suspendedCheckpoint = new RunCheckpoint(
                    runKey, 1L, ExecutionPhase.EXECUTE_TOOLS, 0, null, null, "batch-race",
                    snapshot, TurnSnapshot.initial(0), RunAccounting.ZERO,
                    OutputProgress.none(), PendingQueues.empty());
            delegate.commit(new RunCommit.PrepareToolBatch(
                    runKey, 0L, null, fence, EntryBatch.of(List.of()), List.of(),
                    batch, RunState.SUSPENDED, ExecutionPhase.EXECUTE_TOOLS,
                    suspendedCheckpoint, List.of()));

            cancelDuringRegistration.set(() -> session.cancel(
                    "run-race",
                    new CancelRequest(runKey, "op-cancel-race", "alice", "abort")));
            runtime.scheduleInInstanceSuspensionDeadlines(runKey, 0);
            assertFalse(runtime.hasScheduledDeadline(runKey, "item-race"));
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static StoredRun storeRun(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            String runId,
            RunState state,
            RunProfileSnapshot snapshot,
            BigDecimal cost,
            Instant completedAt) {
        return storeRun(
                store,
                sessionKey,
                runId,
                state,
                snapshot,
                cost == null ? null : new MoneyAmount(cost, "USD"),
                completedAt);
    }

    private static StoredRun storeRun(
            InMemoryAgentStore store,
            SessionKey sessionKey,
            String runId,
            RunState state,
            RunProfileSnapshot snapshot,
            MoneyAmount cost,
            Instant completedAt) {
        RunKey runKey = RunKey.of(sessionKey, runId);
        RunAccounting accounting = new RunAccounting(
                0,
                0,
                Usage.ZERO,
                Usage.ZERO,
                false,
                0,
                Duration.ZERO,
                cost);
        ExecutionFence fence = state.isTerminal()
                ? null
                : new ExecutionFence("owner", 0L, T0.plusSeconds(60));
        StoredRun run = new StoredRun(
                runKey, state, ExecutionPhase.PREPARE_TURN, 0L, fence,
                null, null, snapshot, accounting, null, null, null, null, 0,
                null, null, null, T0, T0, completedAt, null);
        RunCheckpoint checkpoint = new RunCheckpoint(
                runKey, 0L, ExecutionPhase.PREPARE_TURN, 0, null, null, null,
                snapshot, TurnSnapshot.initial(0), accounting,
                OutputProgress.none(), PendingQueues.empty());
        return store.start(new StartRunCommand(
                sessionKey, 0L, null, EntryBatch.of(List.of()), run, checkpoint,
                "op-" + runId, "fp-" + runId,
                new ExecutionFence("owner", 0L, T0.plusSeconds(60)), List.of())).run();
    }
}
