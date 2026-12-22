/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.delivery.LiveRunEvent;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.RunEventJournal;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;
import org.noear.solon.web.sse.SseEmitter;
import org.noear.solon.web.sse.SseEvent;

/**
 * Verifies the thin Solon {@link AgentSseBridge} {@code EventSink} adapter delegating wire format,
 * redaction, cursor parsing, journal replay, gap frames, heartbeats, and lifecycle separation to
 * core {@link EventDelivery} ({@code SP04–SP07}).
 *
 * @author kongweiguang
 */
class AgentSseBridgeTest {
    private static final Instant NOW = Instant.parse("2026-06-01T08:00:00Z");
    private static final RunKey RUN_KEY = RunKey.of(SessionKey.of("s1"), "r1");
    private static final long EPOCH = 42L;

    /** Replays journal milestones and follows live events with dual-cursor IDs ({@code SP04, SP05}). */
    @Test
    void replaysJournalAndFollowsLiveEvents() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        journal.append("run.started", JsonObject.builder().put("profileId", "default").build());
        journal.append("turn.started", JsonObject.builder().put("turnIndex", 0).build());
        InMemoryLiveEventChannel live = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, live, codec(), 64, EPOCH);

        try (RecordingBridge bridge = new RecordingBridge(delivery, Duration.ofSeconds(10L))) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    RUN_KEY, "1:" + EPOCH + ":0", Duration.ofSeconds(5L));

            assertThat(emitter.awaitEventCount(1, 5L)).isTrue();
            AgentResult<String> result = completedResult();
            live.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, EPOCH, 1L, null, new AgentEvent.RunCompleted(RUN_KEY, result)));

            assertThat(emitter.awaitCompleted(5L)).isTrue();
            assertThat(emitter.events)
                    .extracting(SseEvent::toString)
                    .anyMatch(s -> s.contains("event:turn.started") && s.contains("id:2:" + EPOCH + ":0"))
                    .anyMatch(s -> s.contains("event:run.completed") && s.contains("id:2:" + EPOCH + ":1"));
            assertThat(bridge.activeConnectionCount()).isZero();
        }
    }

    /** Delegates {@code bridge(AgentRun<?>, String, Duration)} directly through {@code runKey()} ({@code SP04}). */
    @Test
    void bridgesAgentRunOverloadAndNeverAbortsOnDisconnect() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel live = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, live, codec(), 64, EPOCH);
        FakeRun run = new FakeRun(RUN_KEY);

        try (RecordingBridge bridge = new RecordingBridge(delivery, Duration.ofSeconds(10L))) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    run, null, Duration.ofSeconds(5L));
            emitter.complete();

            assertThat(run.aborted).isFalse();
            assertThat(bridge.activeConnectionCount()).isZero();
            assertThat(live.subscriberCount(RUN_KEY)).isZero();
        }
    }

    /** Emits explicit {@code stream.gap} frames on epoch mismatch and cursor-ahead-of-journal ({@code SP05}). */
    @Test
    void emitsStreamGapOnEpochChangeAndAheadCursor() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        journal.append("run.started", JsonObject.empty());
        InMemoryLiveEventChannel live = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, live, codec(), 64, EPOCH);

        try (RecordingBridge bridge = new RecordingBridge(delivery, Duration.ofSeconds(10L))) {
            RecordingEmitter epochMismatch = (RecordingEmitter) bridge.bridge(
                    RUN_KEY, new DeliveryCursor(1L, 99L, 5L), Duration.ofSeconds(5L));
            assertThat(epochMismatch.awaitEventCount(1, 5L)).isTrue();
            assertThat(epochMismatch.events.getFirst().toString())
                    .contains("event:stream.gap")
                    .contains("stream_epoch_changed");
            epochMismatch.complete();

            RecordingEmitter aheadCursor = (RecordingEmitter) bridge.bridge(
                    RUN_KEY, new DeliveryCursor(10L, EPOCH, 0L), Duration.ofSeconds(5L));
            assertThat(aheadCursor.awaitEventCount(1, 5L)).isTrue();
            assertThat(aheadCursor.events.getFirst().toString())
                    .contains("event:stream.gap")
                    .contains("cursor_ahead_of_journal");
            aheadCursor.complete();
        }
    }

    /** Emits periodic {@code heartbeat} frames on idle streams ({@code SP05}). */
    @Test
    void emitsHeartbeatFramesOnIdleStream() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel live = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, live, codec(), 64, EPOCH);

        try (RecordingBridge bridge = new RecordingBridge(delivery, Duration.ofMillis(40L))) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    RUN_KEY, DeliveryCursor.START, Duration.ofSeconds(5L));
            assertThat(emitter.awaitEventCount(1, 5L)).isTrue();
            assertThat(emitter.events.getFirst().toString()).contains("event:heartbeat");
            emitter.complete();
        }
    }

    /** Slow consumers overflow their isolated live buffer and receive {@code stream.gap} ({@code SP05}). */
    @Test
    void slowConsumerOverflowEmitsStreamGap() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel live = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, live, codec(), 2, EPOCH);
        CountDownLatch sendEntered = new CountDownLatch(1);
        CountDownLatch releaseSend = new CountDownLatch(1);

        try (BlockingBridge bridge = new BlockingBridge(delivery, sendEntered, releaseSend)) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    RUN_KEY, DeliveryCursor.START, Duration.ofSeconds(5L));
            live.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, EPOCH, 1L, null, new AgentEvent.RunStarted(RUN_KEY, "default")));
            assertThat(sendEntered.await(5L, TimeUnit.SECONDS)).isTrue();

            for (long seq = 2L; seq <= 20L; seq++) {
                live.publish(RUN_KEY, new LiveRunEvent(
                        RUN_KEY, EPOCH, seq, null, new AgentEvent.RunStarted(RUN_KEY, "default")));
            }
            releaseSend.countDown();
            assertThat(emitter.awaitEventMatching(
                    s -> s.contains("event:stream.gap") && s.contains("live_buffer_overflow"),
                    5L)).isTrue();
            emitter.complete();
        }
    }

    /** Redacts secrets recursively across tool arguments, results, and errors via core codec ({@code SP04}). */
    @Test
    void redactsSecretsThroughCoreWireCodec() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel live = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, live, codec(), 64, EPOCH);

        try (RecordingBridge bridge = new RecordingBridge(delivery, Duration.ofSeconds(10L))) {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    RUN_KEY, DeliveryCursor.START, Duration.ofSeconds(5L));

            JsonObject args = JsonObject.builder()
                    .put("orderId", "ORD-1")
                    .put("apiKey", "sk-top-secret-123")
                    .build();
            live.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY,
                    EPOCH,
                    1L,
                    null,
                    new AgentEvent.ToolExecutionStart(RUN_KEY, "c1", "refund", "exec-1", 0, args)));

            JsonObject details = JsonObject.builder()
                    .put("authorizationHeader", "Bearer sk-detail-secret")
                    .build();
            live.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY,
                    EPOCH,
                    2L,
                    null,
                    new AgentEvent.ToolExecutionEnd(
                            RUN_KEY,
                            "c1",
                            "refund",
                            "exec-1",
                            ToolResult.of(List.of(TextContent.of("ok")), details, false))));

            JaException failure = JaException.of(
                    JaErrorCode.OUTPUT_VALIDATION_FAILED,
                    false,
                    null,
                    null,
                    "Authorization: Bearer sk-fail-secret",
                    null);
            live.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, EPOCH, 3L, null, new AgentEvent.RunFailed(RUN_KEY, failure, RunState.FAILED)));

            assertThat(emitter.awaitCompleted(5L)).isTrue();
            String combined = String.join("\n", emitter.events.stream().map(SseEvent::toString).toList());
            assertThat(combined)
                    .contains("ORD-1")
                    .contains("[redacted]")
                    .doesNotContain("sk-top-secret-123")
                    .doesNotContain("sk-detail-secret")
                    .doesNotContain("sk-fail-secret");
        }
    }

    /** Completes the emitter on {@code run.suspended} and rejects calls after bridge close ({@code SP06, SP07}). */
    @Test
    void completesOnSuspensionAndRejectsAfterClose() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel live = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, live, codec(), 64, EPOCH);

        RecordingBridge bridge = new RecordingBridge(delivery, Duration.ofSeconds(10L));
        try {
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    RUN_KEY, DeliveryCursor.START, Duration.ofSeconds(5L));
            live.publish(RUN_KEY, new LiveRunEvent(
                    RUN_KEY, EPOCH, 1L, null, new AgentEvent.RunSuspended(RUN_KEY, "batch-1", 0)));

            assertThat(emitter.awaitCompleted(5L)).isTrue();
            assertThat(emitter.events.getFirst().toString()).contains("event:run.suspended");
        } finally {
            bridge.close();
        }
        assertThatThrownBy(() -> bridge.bridge(RUN_KEY, DeliveryCursor.START, Duration.ofSeconds(1L)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("closed");
    }

    /** Clamps caller-requested SSE timeouts down to the bridge's configured {@code maxTimeout}. */
    @Test
    void clampsCallerTimeoutToConfiguredMaxTimeout() {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel live = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(journal, live, codec(), 64, EPOCH);

        try (RecordingBridge bridge = new RecordingBridge(
                delivery, Duration.ofSeconds(15L), Duration.ofSeconds(3L))) {
            assertThat(bridge.maxTimeout()).isEqualTo(Duration.ofSeconds(3L));
            RecordingEmitter emitter = (RecordingEmitter) bridge.bridge(
                    RUN_KEY, DeliveryCursor.START, Duration.ofMinutes(30L));
            assertThat(bridge.lastRequestedTimeout).isEqualTo(Duration.ofSeconds(3L));
            emitter.complete();
        }
    }

    /** Delegates malformed or blank {@code Last-Event-ID} values to {@link DeliveryCursor#START} ({@code SP05}). */
    @Test
    void parsesDualChannelCursorsSafely() {
        assertThat(EventDelivery.parseCursor("12:42:7")).isEqualTo(new DeliveryCursor(12L, 42L, 7L));
        assertThat(EventDelivery.parseCursor(null)).isEqualTo(DeliveryCursor.START);
        assertThat(EventDelivery.parseCursor("")).isEqualTo(DeliveryCursor.START);
        assertThat(EventDelivery.parseCursor("bad-cursor")).isEqualTo(DeliveryCursor.START);
        assertThat(EventDelivery.parseCursor("-1:42:0")).isEqualTo(DeliveryCursor.START);
    }

    private static AgentEventWireCodec codec() {
        return new AgentEventWireCodec(new JacksonJsonCodec());
    }

    private static AgentResult<String> completedResult() {
        return new AgentResult<>(
                RUN_KEY,
                RunState.COMPLETED,
                null,
                "done",
                Usage.ZERO,
                RunAccounting.ZERO,
                1,
                Duration.ZERO,
                null,
                null);
    }

    private static final class RecordingJournal implements RunEventJournal {
        private final List<JournalEvent> events = new CopyOnWriteArrayList<>();

        void append(String eventType, JsonObject payload) {
            events.add(new JournalEvent(RUN_KEY, events.size() + 1L, eventType, null, payload, NOW));
        }

        @Override
        public List<JournalEvent> readAfter(RunKey runKey, long afterCursor, int limit) {
            return events.stream()
                    .filter(event -> event.run().equals(runKey) && event.cursor() > afterCursor)
                    .limit(limit)
                    .toList();
        }

        @Override
        public long highWatermark(RunKey runKey) {
            return events.stream()
                    .filter(event -> event.run().equals(runKey))
                    .mapToLong(JournalEvent::cursor)
                    .max()
                    .orElse(0L);
        }

        @Override
        public Optional<StoredRun> snapshot(RunKey runKey) {
            return Optional.empty();
        }
    }

    private static final class RecordingBridge extends AgentSseBridge {
        volatile Duration lastRequestedTimeout;

        RecordingBridge(EventDelivery delivery, Duration heartbeatInterval) {
            super(delivery, heartbeatInterval);
        }

        RecordingBridge(EventDelivery delivery, Duration heartbeatInterval, Duration maxTimeout) {
            super(delivery, heartbeatInterval, maxTimeout);
        }

        @Override
        protected SseEmitter createEmitter(Duration timeout) {
            lastRequestedTimeout = timeout;
            return new RecordingEmitter(timeout.toMillis());
        }
    }

    private static final class BlockingBridge extends AgentSseBridge {
        private final CountDownLatch sendEntered;
        private final CountDownLatch releaseSend;

        BlockingBridge(
                EventDelivery delivery,
                CountDownLatch sendEntered,
                CountDownLatch releaseSend) {
            super(delivery, Duration.ofSeconds(10L));
            this.sendEntered = sendEntered;
            this.releaseSend = releaseSend;
        }

        @Override
        protected SseEmitter createEmitter(Duration timeout) {
            return new RecordingEmitter(timeout.toMillis()) {
                private volatile boolean blockedOnce;

                @Override
                public void send(SseEvent event) {
                    if (!blockedOnce) {
                        blockedOnce = true;
                        sendEntered.countDown();
                        try {
                            releaseSend.await(5L, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    super.send(event);
                }
            };
        }
    }

    private static class RecordingEmitter extends SseEmitter {
        final List<SseEvent> events = new CopyOnWriteArrayList<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        private final CountDownLatch completedLatch = new CountDownLatch(1);

        RecordingEmitter(long timeout) {
            super(timeout);
        }

        @Override
        public void send(SseEvent event) {
            events.add(event);
        }

        @Override
        public void error(Throwable cause) {
            error.compareAndSet(null, cause);
            if (onError != null) {
                onError.accept(cause);
            }
        }

        @Override
        public void complete() {
            super.complete();
            if (onCompletion != null) {
                onCompletion.run();
            }
            completedLatch.countDown();
        }

        boolean awaitCompleted(long seconds) throws InterruptedException {
            return completedLatch.await(seconds, TimeUnit.SECONDS);
        }

        boolean awaitEventCount(int expected, long seconds) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (System.nanoTime() < deadline) {
                if (events.size() >= expected) {
                    return true;
                }
                Thread.sleep(10L);
            }
            return events.size() >= expected;
        }

        boolean awaitEventMatching(Predicate<String> predicate, long seconds)
                throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
            while (System.nanoTime() < deadline) {
                if (events.stream().map(SseEvent::toString).anyMatch(predicate)) {
                    return true;
                }
                Thread.sleep(10L);
            }
            return events.stream().map(SseEvent::toString).anyMatch(predicate);
        }
    }

    private static final class FakeRun implements AgentRun<String> {
        private final RunKey runKey;
        volatile boolean aborted;

        FakeRun(RunKey runKey) {
            this.runKey = runKey;
        }

        @Override
        public RunKey runKey() {
            return runKey;
        }

        @Override
        public RunState state() {
            return RunState.RUNNING;
        }

        @Override
        public EventStream<AgentEvent, AgentResult<String>> events() {
            throw new UnsupportedOperationException("events() must not be called by thin bridge");
        }

        @Override
        public void abort(String reason) {
            aborted = true;
        }
    }
}
