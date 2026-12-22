/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import io.github.kongweiguang.ja.agent.tool.ToolResult;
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
import java.io.IOException;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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

    /** A run still in {@code OUTCOME_UNKNOWN} at {@code highWatermark} closes on {@code run.outcome_unknown}. */
    @Test
    void stopsAtOutcomeUnknownWhenAuthoritativelyStillUnknownAtWatermark() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.OUTCOME_UNKNOWN);
        journal.append(RUN_KEY, "run.started");
        journal.append(RUN_KEY, "tool.outcome_unknown");
        journal.append(RUN_KEY, "run.outcome_unknown");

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
                List.of("run.started", "tool.outcome_unknown", "run.outcome_unknown"),
                sink.eventTypes());
    }

    /**
     * P1-D: per-tool {@code tool.outcome_unknown} is non-blocking audit evidence on both replay
     * and live paths; only authoritative {@code run.outcome_unknown} terminates the stream.
     */
    @Test
    void toolOutcomeUnknownDoesNotTerminateStreamWhileSiblingContinues() throws Exception {
        // 1. Replay path: tool.outcome_unknown even with authoritative OUTCOME_UNKNOWN continues
        // through sibling tool.execution_end until run.outcome_unknown closes the stream.
        FakeJournal replayJournal = new FakeJournal(RunState.OUTCOME_UNKNOWN);
        replayJournal.append(RUN_KEY, "run.started");
        replayJournal.append(RUN_KEY, "tool.outcome_unknown");
        replayJournal.append(RUN_KEY, "tool.execution_end");
        replayJournal.append(RUN_KEY, "run.outcome_unknown");

        InMemoryLiveEventChannel replayChannel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        RecordingSink replaySink = new RecordingSink();
        try (EventDelivery delivery = new EventDelivery(
                replayJournal,
                stubRunStore(replayJournal),
                replayChannel,
                codec,
                EventDeliveryOptions.defaults(),
                11L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        replaySink,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5))) {
            assertTrue(replaySink.awaitComplete(Duration.ofSeconds(5)));
        }
        assertEquals(
                List.of(
                        "run.started",
                        "tool.outcome_unknown",
                        "tool.execution_end",
                        "run.outcome_unknown"),
                replaySink.eventTypes());

        // 2. Live path: tool.outcome_unknown never closes the stream even when authoritative state
        // already flipped to OUTCOME_UNKNOWN; sibling tool.execution_end still arrives before
        // run.outcome_unknown cleanly ends the stream.
        FakeJournal liveJournal = new FakeJournal(RunState.RUNNING);
        liveJournal.append(RUN_KEY, "run.started"); // cursor 1
        InMemoryLiveEventChannel liveChannel = new InMemoryLiveEventChannel();
        EventDeliveryOptions options = new EventDeliveryOptions(
                32, 100, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(10));
        RecordingSink liveSink = new RecordingSink();

        try (EventDelivery delivery = new EventDelivery(
                liveJournal, stubRunStore(liveJournal), liveChannel, codec, options, 22L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        liveSink,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5))) {
            awaitUntil(() -> liveSink.frames.size() >= 1);

            liveJournal.setState(RUN_KEY, RunState.OUTCOME_UNKNOWN);
            liveJournal.append(RUN_KEY, "tool.outcome_unknown"); // cursor 2
            liveChannel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, 22L, 1L, 2L,
                    new AgentEvent.ToolOutcomeUnknown(
                            RUN_KEY, "b1", 0, "c1", "write_db", "exec-1", "timeout")));

            liveJournal.append(RUN_KEY, "tool.execution_end"); // cursor 3
            liveChannel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, 22L, 2L, 3L,
                    new AgentEvent.ToolExecutionEnd(
                            RUN_KEY, "c2", "read_info", "exec-2", ToolResult.text("sibling-ok"))));

            awaitUntil(() -> liveSink.eventTypes().contains("tool.execution_end"));
            assertFalse(
                    liveSink.completed.getCount() == 0L,
                    "tool.outcome_unknown must not close the live stream before run.outcome_unknown");

            liveJournal.append(RUN_KEY, "run.outcome_unknown"); // cursor 4
            liveChannel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, 22L, 3L, 4L,
                    new AgentEvent.RunOutcomeUnknown(RUN_KEY, "b1", List.of("c1"))));

            assertTrue(liveSink.awaitComplete(Duration.ofSeconds(5)));
        }

        assertEquals(
                List.of(
                        "run.started",
                        "tool.outcome_unknown",
                        "tool.execution_end",
                        "run.outcome_unknown"),
                liveSink.eventTypes());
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

    /** A durable {@code run.cancelled} milestone closes the replay stream as terminal. */
    @Test
    void runCancelledJournalMilestoneClosesStreamAsTerminal() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.CANCELLED);
        journal.append(RUN_KEY, "run.started");
        journal.append(RUN_KEY, "run.cancelled");
        journal.append(RUN_KEY, "turn.started");

        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        RecordingSink sink = new RecordingSink();

        try (EventDelivery delivery = new EventDelivery(
                journal, stubRunStore(journal), channel, codec, EventDeliveryOptions.defaults());
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        sink,
                        Duration.ofSeconds(5),
                        Duration.ofSeconds(5))) {
            assertTrue(delivery.streamEpoch() > 0L);
            assertTrue(sink.awaitComplete(Duration.ofSeconds(5)));
            assertEquals(0, delivery.activeSubscriptionCount());
        }

        assertEquals(List.of("run.started", "run.cancelled"), sink.eventTypes());
        assertEquals("REPLAY", jsonString(sink.frames.get(1).data(), "deliveryMode"));
    }

    /** Continuous non-empty live traffic still terminates once {@code maxSubscriptionLifetime} expires. */
    @Test
    void continuousLiveTrafficStillExpiresAtMaxSubscriptionLifetime() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.RUNNING);
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        long epoch = 42L;
        EventDeliveryOptions options = new EventDeliveryOptions(
                32, 10, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMillis(120));
        AtomicLong sequence = new AtomicLong();
        AtomicBoolean stopPublishing = new AtomicBoolean(false);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicInteger deltasSent = new AtomicInteger();

        AssistantMessage partial = new AssistantMessage(
                List.of(TextContent.of("x")),
                ModelApi.MOCK,
                "mock",
                "m",
                null,
                Usage.ZERO,
                StopReason.STOP,
                null,
                Instant.now(),
                Duration.ZERO);
        EventSink selfFeedingSink = new EventSink() {
            @Override
            public void send(WireFrame frame) {
                if ("message.delta".equals(frame.event())) {
                    deltasSent.incrementAndGet();
                    if (!stopPublishing.get()) {
                        long seq = sequence.incrementAndGet();
                        channel.publish(RUN_KEY, new LiveRunEvent(
                                RUN_KEY, epoch, seq, null,
                                new AgentEvent.MessageDelta(
                                        RUN_KEY, "att-1", new AssistantMessageEvent.TextDelta(0, "x", partial))));
                    }
                }
            }

            @Override
            public void complete() {
                stopPublishing.set(true);
                completed.countDown();
            }

            @Override
            public void fail(Throwable error) {
                stopPublishing.set(true);
                failure.set(error);
                completed.countDown();
            }
        };

        long startNanos = System.nanoTime();
        try (EventDelivery delivery = new EventDelivery(
                journal, stubRunStore(journal), channel, codec, options, epoch);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        selfFeedingSink,
                        Duration.ofMinutes(5),
                        Duration.ofSeconds(5))) {
            // Seed the first live delta so send() keeps the queue continuously non-empty.
            long seq = sequence.incrementAndGet();
            channel.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, epoch, seq, null,
                    new AgentEvent.MessageDelta(
                            RUN_KEY, "att-1", new AssistantMessageEvent.TextDelta(0, "x", partial))));
            assertTrue(completed.await(3, TimeUnit.SECONDS));
            assertEquals(0, delivery.activeSubscriptionCount());
        } finally {
            stopPublishing.set(true);
        }

        Duration elapsed = Duration.ofNanos(System.nanoTime() - startNanos);
        assertNull(failure.get());
        assertTrue(deltasSent.get() > 0, "Expected at least one live delta before expiry");
        assertTrue(elapsed.compareTo(Duration.ofSeconds(2)) < 0, "Expected bounded expiry, got " + elapsed);
    }

    /** Replay stops cleanly between pages once {@code maxSubscriptionLifetime} expires. */
    @Test
    void replayStopsBetweenPagesWhenMaxSubscriptionLifetimeExpires() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.RUNNING);
        for (int i = 0; i < 40; i++) {
            journal.append(RUN_KEY, "turn.started");
        }
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        EventDeliveryOptions options = new EventDeliveryOptions(
                16, 1, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofMillis(80));
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger framesSent = new AtomicInteger();
        EventSink slowSink = new EventSink() {
            @Override
            public void send(WireFrame frame) throws IOException {
                framesSent.incrementAndGet();
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted", e);
                }
            }

            @Override
            public void complete() {
                completed.countDown();
            }

            @Override
            public void fail(Throwable error) {
                completed.countDown();
            }
        };

        try (EventDelivery delivery = new EventDelivery(
                journal, stubRunStore(journal), channel, codec, options, 1L);
                DeliverySubscription ignored = delivery.open(
                        RUN_KEY,
                        DeliveryCursor.START,
                        slowSink,
                        Duration.ofMinutes(5),
                        Duration.ofSeconds(5))) {
            assertTrue(completed.await(3, TimeUnit.SECONDS));
            assertEquals(0, delivery.activeSubscriptionCount());
        }

        assertTrue(framesSent.get() > 0 && framesSent.get() < 40,
                "Expected replay to stop before draining all pages, got " + framesSent.get());
    }

    /** {@link EventDelivery#activeSubscriptionCount()} tracks open, close, terminal, and error exits. */
    @Test
    void activeSubscriptionCountTracksCloseTerminalAndError() throws Exception {
        FakeJournal journal = new FakeJournal(RunState.RUNNING);
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        EventDeliveryOptions options = new EventDeliveryOptions(
                16, 10, Duration.ofSeconds(5), Duration.ofSeconds(5), Duration.ofSeconds(10));

        try (EventDelivery delivery = new EventDelivery(
                journal, stubRunStore(journal), channel, codec, options, 1L)) {
            assertEquals(0, delivery.activeSubscriptionCount());

            // 1. Explicit close (including idempotent second close).
            RecordingSink closeSink = new RecordingSink();
            DeliverySubscription sub = delivery.open(
                    RUN_KEY, DeliveryCursor.START, closeSink, Duration.ofSeconds(10), Duration.ofSeconds(5));
            assertEquals(1, delivery.activeSubscriptionCount());
            sub.close();
            assertEquals(0, delivery.activeSubscriptionCount());
            sub.close();
            assertEquals(0, delivery.activeSubscriptionCount());

            // 2. Terminal milestone completion.
            journal.setState(RUN_KEY, RunState.COMPLETED);
            journal.append(RUN_KEY, "run.completed");
            RecordingSink terminalSink = new RecordingSink();
            try (DeliverySubscription ignored = delivery.open(
                    RUN_KEY,
                    DeliveryCursor.START,
                    terminalSink,
                    Duration.ofSeconds(10),
                    Duration.ofSeconds(5))) {
                assertTrue(terminalSink.awaitComplete(Duration.ofSeconds(5)));
                assertEquals(0, delivery.activeSubscriptionCount());
            }

            // 3. Transport error during frame send.
            CountDownLatch failed = new CountDownLatch(1);
            AtomicReference<Throwable> captured = new AtomicReference<>();
            EventSink failingSink = new EventSink() {
                @Override
                public void send(WireFrame frame) throws IOException {
                    throw new IOException("broken pipe");
                }

                @Override
                public void complete() {
                    failed.countDown();
                }

                @Override
                public void fail(Throwable error) {
                    captured.set(error);
                    failed.countDown();
                }
            };
            try (DeliverySubscription ignored = delivery.open(
                    RUN_KEY,
                    DeliveryCursor.START,
                    failingSink,
                    Duration.ofSeconds(10),
                    Duration.ofSeconds(5))) {
                assertTrue(failed.await(5, TimeUnit.SECONDS));
                assertEquals(0, delivery.activeSubscriptionCount());
            }
            assertTrue(captured.get() instanceof IOException);
        }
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
