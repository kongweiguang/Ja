/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.RunEventJournal;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Unit tests covering {@link EventDelivery} authoritative replay termination, exact cursor-based
 * deduplication, {@link JournalCatchUpCoordinator} coalescing, cross-node journal catch-up, and
 * {@code maxSubscriptionLifetime} clamping.
 *
 * @author kongweiguang
 */
class EventDeliveryTest {
    private static final JsonCodec JSON_CODEC = new JacksonJsonCodec();
    private static final RunKey RUN_KEY = RunKey.of(new SessionKey("t", "u", "s-1"), "run-1");

    /** Historical {@code run.suspended} replays through {@code run.resumed} to {@code run.completed}. */
    @Test
    void replaysPastHistoricalSuspendedToCompleted() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.COMPLETED);
        journal.append(RUN_KEY, "run.started");
        journal.append(RUN_KEY, "run.suspended");
        journal.append(RUN_KEY, "run.resumed");
        journal.append(RUN_KEY, "run.completed");

        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        EventDeliveryOptions options = new EventDeliveryOptions(
                32, 2, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(30));
        RecordingSink sink = new RecordingSink();

        try (EventDelivery delivery = new EventDelivery(
                journal, stubRunStore(journal), channel, codec, options, 10L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        sink,
                        Duration.ofSeconds(10),
                        Duration.ofSeconds(5))) {
            assertTrue(sink.awaitComplete(Duration.ofSeconds(5)));
        }

        assertEquals(
                List.of("run.started", "run.suspended", "run.resumed", "run.completed"),
                sink.eventTypes());
        for (WireFrame frame : sink.frames) {
            assertEquals("REPLAY", jsonString(frame.data(), "deliveryMode"));
        }
    }

    /** A run still in {@code SUSPENDED} at {@code highWatermark} closes cleanly after emitting it. */
    @Test
    void stopsAtSuspendedWhenAuthoritativelyStillSuspendedAtWatermark() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.SUSPENDED);
        journal.append(RUN_KEY, "run.started");
        journal.append(RUN_KEY, "run.suspended");

        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        RecordingSink sink = new RecordingSink();

        try (EventDelivery delivery = new EventDelivery(
                journal,
                stubRunStore(journal),
                channel,
                codec,
                EventDeliveryOptions.defaults(),
                10L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        sink,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5))) {
            assertTrue(sink.awaitComplete(Duration.ofSeconds(5)));
        }

        assertEquals(List.of("run.started", "run.suspended"), sink.eventTypes());
        assertEquals("REPLAY", jsonString(sink.frames.get(1).data(), "deliveryMode"));
    }

    /** Historical {@code tool.outcome_unknown} replays through resolution to {@code run.completed}. */
    @Test
    void replaysPastHistoricalOutcomeUnknownToCompleted() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.COMPLETED);
        journal.append(RUN_KEY, "run.started");
        journal.append(RUN_KEY, "tool.outcome_unknown");
        journal.append(RUN_KEY, "tool.outcome_resolved");
        journal.append(RUN_KEY, "run.completed");

        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        RecordingSink sink = new RecordingSink();

        try (EventDelivery delivery = new EventDelivery(
                journal,
                stubRunStore(journal),
                channel,
                codec,
                EventDeliveryOptions.defaults(),
                10L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        sink,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5))) {
            assertTrue(sink.awaitComplete(Duration.ofSeconds(5)));
        }

        assertEquals(
                List.of("run.started", "tool.outcome_unknown", "tool.outcome_resolved", "run.completed"),
                sink.eventTypes());
    }

    /** A run still in {@code OUTCOME_UNKNOWN} at {@code highWatermark} closes cleanly after emitting it. */
    @Test
    void stopsAtOutcomeUnknownWhenAuthoritativelyStillUnknownAtWatermark() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.OUTCOME_UNKNOWN);
        journal.append(RUN_KEY, "run.started");
        journal.append(RUN_KEY, "tool.outcome_unknown");

        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        RecordingSink sink = new RecordingSink();

        try (EventDelivery delivery = new EventDelivery(
                journal,
                stubRunStore(journal),
                channel,
                codec,
                EventDeliveryOptions.defaults(),
                10L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        sink,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5))) {
            assertTrue(sink.awaitComplete(Duration.ofSeconds(5)));
        }

        assertEquals(List.of("run.started", "tool.outcome_unknown"), sink.eventTypes());
    }

    /** Exact {@code journalCursor} deduplication drops duplicate live milestones while keeping deltas. */
    @Test
    void exactJournalCursorDeduplicationSuppressesDuplicateLiveMilestones() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.RUNNING);
        journal.append(RUN_KEY, "run.started"); // cursor 1
        journal.append(RUN_KEY, "turn.started"); // cursor 2

        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        EventDeliveryOptions options = new EventDeliveryOptions(
                32, 100, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(30));
        RecordingSink sink = new RecordingSink();

        try (EventDelivery delivery = new EventDelivery(
                journal, stubRunStore(journal), channel, codec, options, 77L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        sink,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5))) {
            // Wait until replay finishes initial 2 milestones.
            awaitUntil(() -> sink.frames.size() >= 2);

            // Publish duplicate persisted milestones with cursors <= 2 (must be suppressed).
            channel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, 77L, 1L, 1L, new AgentEvent.RunStarted(RUN_KEY, "default")));
            channel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, 77L, 2L, 2L,
                    new AgentEvent.TurnStarted(RUN_KEY, 0, ModelRef.mock("m"))));

            // Ephemeral delta (null journalCursor) must still pass through with deliveryMode=LIVE.
            AssistantMessage partial = new AssistantMessage(
                    List.of(TextContent.of("hi")),
                    ModelApi.MOCK,
                    "mock",
                    "m",
                    null,
                    Usage.ZERO,
                    StopReason.STOP,
                    null,
                    Instant.now(),
                    Duration.ZERO);
            channel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, 77L, 3L, null,
                    new AgentEvent.MessageDelta(
                            RUN_KEY, "att-1", new AssistantMessageEvent.TextDelta(0, "hi", partial))));

            // New persisted milestone (cursor 3) must pass through once, duplicate cursor 3 suppressed.
            AgentEvent.RunResumed resumed = new AgentEvent.RunResumed(RUN_KEY, "next", 1);
            channel.publish(RUN_KEY, new LiveRunEvent(RUN_KEY, 77L, 4L, 3L, resumed));
            channel.publish(RUN_KEY, new LiveRunEvent(RUN_KEY, 77L, 5L, 3L, resumed));

            // Stale live RunSuspended while authoritative state is RUNNING must NOT close stream.
            channel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, 77L, 6L, 4L, new AgentEvent.RunSuspended(RUN_KEY, "b1", 1)));

            // Authoritative completion on cursor 5 closes the stream.
            journal.setState(RUN_KEY, RunState.COMPLETED);
            journal.append(RUN_KEY, "run.resumed"); // cursor 3
            journal.append(RUN_KEY, "run.suspended"); // cursor 4
            journal.append(RUN_KEY, "run.completed"); // cursor 5
            channel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, 77L, 7L, 5L,
                    new AgentEvent.RunFailed(
                            RUN_KEY,
                            io.github.kongweiguang.ja.ai.error.JaException.internalError("boom", null),
                            RunState.FAILED)));

            assertTrue(sink.awaitComplete(Duration.ofSeconds(5)));
        }

        assertEquals(
                List.of(
                        "run.started",
                        "turn.started",
                        "message.delta",
                        "run.resumed",
                        "run.suspended",
                        "run.failed"),
                sink.eventTypes());
        assertEquals("REPLAY", jsonString(sink.frames.get(0).data(), "deliveryMode"));
        assertEquals("REPLAY", jsonString(sink.frames.get(1).data(), "deliveryMode"));
        assertEquals("LIVE", jsonString(sink.frames.get(2).data(), "deliveryMode"));
        assertEquals("LIVE", jsonString(sink.frames.get(3).data(), "deliveryMode"));
        assertEquals("LIVE", jsonString(sink.frames.get(4).data(), "deliveryMode"));
        assertEquals("LIVE", jsonString(sink.frames.get(5).data(), "deliveryMode"));
        assertFalse(sink.eventTypes().contains("stream.gap"));
    }

    /** {@link JournalCatchUpCoordinator} coalesces polls per {@link RunKey} and prunes empty buckets. */
    @Test
    void coordinatorCoalescesHighWatermarkPollsAcrossSubscribers() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.RUNNING);
        journal.append(RUN_KEY, "run.started");

        int subscriberCount = 25;
        List<AutoCloseable> handles = new ArrayList<>();
        AtomicInteger notifications = new AtomicInteger();

        try (JournalCatchUpCoordinator coordinator =
                new JournalCatchUpCoordinator(journal, Duration.ofHours(1))) {
            for (int i = 0; i < subscriberCount; i++) {
                handles.add(coordinator.register(RUN_KEY, watermark -> notifications.incrementAndGet()));
            }
            assertEquals(1, coordinator.activeRunCount());
            assertEquals(subscriberCount, coordinator.listenerCount(RUN_KEY));

            int before = journal.watermarkQueries.get();
            coordinator.pollOnce();
            assertEquals(1, journal.watermarkQueries.get() - before);
            assertEquals(subscriberCount, notifications.get());

            // Unchanged watermark produces no redundant callback fan-out.
            coordinator.pollOnce();
            assertEquals(2, journal.watermarkQueries.get() - before);
            assertEquals(subscriberCount, notifications.get());

            // Advancing watermark triggers one DB check and notifies all attached listeners.
            journal.append(RUN_KEY, "turn.started");
            coordinator.pollOnce();
            assertEquals(3, journal.watermarkQueries.get() - before);
            assertEquals(subscriberCount * 2, notifications.get());

            for (AutoCloseable handle : handles) {
                handle.close();
            }
            assertEquals(0, coordinator.activeRunCount());
            assertEquals(0, coordinator.listenerCount(RUN_KEY));
        }
    }

    /** Cross-node milestones appended solely to the journal wake and complete waiting subscribers. */
    @Test
    void crossNodeJournalCatchUpDeliversAndCompletesWaitingSubscriber() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.RUNNING);
        journal.append(RUN_KEY, "run.started");

        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        EventDeliveryOptions options = new EventDeliveryOptions(
                32, 100, Duration.ofMillis(40), Duration.ofSeconds(5), Duration.ofSeconds(10));
        RecordingSink sink = new RecordingSink();

        try (EventDelivery delivery = new EventDelivery(
                journal, stubRunStore(journal), channel, codec, options, 1L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        sink,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5))) {
            awaitUntil(() -> sink.eventTypes().equals(List.of("run.started")));

            // Simulate another JVM committing milestones without local liveChannel publish.
            journal.setState(RUN_KEY, RunState.COMPLETED);
            journal.append(RUN_KEY, "run.completed");

            assertTrue(sink.awaitComplete(Duration.ofSeconds(5)));
        }

        assertEquals(List.of("run.started", "run.completed"), sink.eventTypes());
    }

    /** {@code EventDeliveryOptions#maxSubscriptionLifetime()} clamps longer requested timeouts. */
    @Test
    void maxSubscriptionLifetimeClampsLongerCallerTimeout() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.RUNNING);
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        EventDeliveryOptions options = new EventDeliveryOptions(
                16, 10, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMillis(120));
        RecordingSink sink = new RecordingSink();

        long startNanos = System.nanoTime();
        try (EventDelivery delivery = new EventDelivery(
                journal, stubRunStore(journal), channel, codec, options, 1L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        sink,
                        Duration.ofMinutes(10),
                        Duration.ofSeconds(5))) {
            assertTrue(sink.awaitComplete(Duration.ofSeconds(3)));
        }
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startNanos);
        assertTrue(elapsed.compareTo(Duration.ofSeconds(2)) < 0, "Expected clamped lifetime, got " + elapsed);
    }

    /** Reads a top-level string field from a serialized wire JSON payload. */
    private static String jsonString(String json, String field) {
        JsonObject object = (JsonObject) JSON_CODEC.parse(json);
        return ((JsonString) object.get(field)).value();
    }

    /** Bounded spin helper avoiding flaky fixed sleeps. */
    private static void awaitUntil(java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("Timed out waiting for condition");
    }

    /** Creates a minimal {@link RunExecutionStore} proxy serving authoritative {@link RunStatus}. */
    private static RunExecutionStore stubRunStore(FakeJournal journal) {
        return (RunExecutionStore) Proxy.newProxyInstance(
                RunExecutionStore.class.getClassLoader(),
                new Class<?>[] {RunExecutionStore.class},
                (proxy, method, args) -> {
                    if ("findRunStatuses".equals(method.getName())) {
                        @SuppressWarnings("unchecked")
                        Collection<RunKey> keys = (Collection<RunKey>) args[0];
                        return journal.findStatuses(keys);
                    }
                    if ("findRun".equals(method.getName())) {
                        return Optional.empty();
                    }
                    throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                });
    }

    /** In-memory {@link RunEventJournal} double counting {@code highWatermark} invocations. */
    private static final class FakeJournal implements RunEventJournal {
        private final CopyOnWriteArrayList<JournalEvent> events = new CopyOnWriteArrayList<>();
        private final AtomicReference<RunState> state;
        private final AtomicInteger watermarkQueries = new AtomicInteger();

        private FakeJournal(RunState initialState) {
            this.state = new AtomicReference<>(initialState);
        }

        private void append(RunKey runKey, String eventType) {
            long cursor = events.size() + 1L;
            events.add(new JournalEvent(
                    runKey, cursor, eventType, null, JsonObject.empty(), Instant.now()));
        }

        private void setState(RunKey runKey, RunState nextState) {
            state.set(nextState);
        }

        private Map<RunKey, RunStatus> findStatuses(Collection<RunKey> keys) {
            Instant now = Instant.now();
            return keys.stream().collect(java.util.stream.Collectors.toMap(
                    key -> key,
                    key -> new RunStatus(
                            key,
                            state.get(),
                            events.size(),
                            null,
                            null,
                            now,
                            state.get().isTerminal() ? now : null)));
        }

        @Override
        public List<JournalEvent> readAfter(RunKey runKey, long afterCursor, int limit) {
            List<JournalEvent> page = new ArrayList<>();
            for (JournalEvent event : events) {
                if (event.run().equals(runKey) && event.cursor() > afterCursor) {
                    page.add(event);
                    if (page.size() >= limit) {
                        break;
                    }
                }
            }
            return page;
        }

        @Override
        public long highWatermark(RunKey runKey) {
            watermarkQueries.incrementAndGet();
            long max = 0L;
            for (JournalEvent event : events) {
                if (event.run().equals(runKey) && event.cursor() > max) {
                    max = event.cursor();
                }
            }
            return max;
        }

        @Override
        public Optional<StoredRun> snapshot(RunKey runKey) {
            return Optional.empty();
        }
    }

    /** Thread-safe recording {@link EventSink} capturing frames and completion signals. */
    private static final class RecordingSink implements EventSink {
        private final CopyOnWriteArrayList<WireFrame> frames = new CopyOnWriteArrayList<>();
        private final CountDownLatch completed = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        @Override
        public void send(WireFrame frame) {
            frames.add(frame);
        }

        @Override
        public void complete() {
            completed.countDown();
        }

        @Override
        public void fail(Throwable error) {
            failure.set(error);
            completed.countDown();
        }

        private boolean awaitComplete(Duration timeout) throws InterruptedException {
            boolean ok = completed.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (failure.get() != null) {
                throw new AssertionError("Sink failed unexpectedly", failure.get());
            }
            return ok;
        }

        private List<String> eventTypes() {
            return frames.stream().map(WireFrame::event).toList();
        }
    }
}
