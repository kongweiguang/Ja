/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.delivery;

import io.github.kongweiguang.ja.agent.domain.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.domain.delivery.DeliverySubscription;
import io.github.kongweiguang.ja.agent.domain.delivery.EventSink;
import io.github.kongweiguang.ja.agent.domain.delivery.WireFrame;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.JournalEvent;
import io.github.kongweiguang.ja.agent.domain.session.LiveEventChannel;
import io.github.kongweiguang.ja.agent.domain.session.RunEventJournal;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.infrastructure.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Framework-neutral dual-cursor streaming delivery engine shared by Spring Boot and Solon starters.
 *
 * <p>Executes the subscribe-before-replay protocol:
 * <ol>
 *   <li>Subscribes to {@link LiveEventChannel} backed by an isolated bounded queue so no event
 *       published during journal replay can be lost and slow clients never block producers.</li>
 *   <li>Reads {@link RunEventJournal#highWatermark(RunKey)} and replays durable milestones in
 *       bounded pages on the connection's dedicated virtual thread.</li>
 *   <li>Deduplicates buffered live milestones already covered by journal replay and emits explicit
 *       {@code stream.gap} frames when buffer overflow, epoch change, or cursor discontinuity
 *       prevents seamless continuation.</li>
 *   <li>Drains live frames sequentially to {@link EventSink} with heartbeats, bounded lifetime,
 *       and clean completion on terminal or suspended events.</li>
 * </ol>
 *
 * <p>Closing the returned {@link DeliverySubscription} only unsubscribes and interrupts the writer
 * virtual thread; it never cancels or mutates the underlying run.
 *
 * @author kongweiguang
 */
public final class EventDelivery {
    /** Default bounded capacity for each subscriber's live event buffer. */
    public static final int DEFAULT_SUBSCRIBER_BUFFER_SIZE = 256;
    /** Default page size used when replaying milestones from {@link RunEventJournal}. */
    public static final int DEFAULT_REPLAY_PAGE_SIZE = 100;

    private static final Set<String> TERMINAL_EVENT_TYPES = Set.of(
            "run.completed",
            "run.failed",
            "run.suspended",
            "tool.outcome_unknown");

    private final RunEventJournal journal;
    private final LiveEventChannel liveChannel;
    private final AgentEventWireCodec codec;
    private final int subscriberBufferSize;
    private final long streamEpoch;
    private final int replayPageSize;

    /**
     * Creates a delivery engine using {@link #DEFAULT_SUBSCRIBER_BUFFER_SIZE} and a positive
     * wall-clock epoch so restarts naturally trigger epoch-mismatch reconciliation.
     */
    public EventDelivery(
            RunEventJournal journal,
            LiveEventChannel liveChannel,
            AgentEventWireCodec codec) {
        this(
                journal,
                liveChannel,
                codec,
                DEFAULT_SUBSCRIBER_BUFFER_SIZE,
                Math.max(1L, System.currentTimeMillis()));
    }

    /**
     * Creates a delivery engine with explicit buffer capacity and stream epoch.
     *
     * @param journal durable milestone replay store
     * @param liveChannel transient live event broadcast channel
     * @param codec shared redacted wire encoder
     * @param subscriberBufferSize positive per-connection bounded live buffer capacity
     * @param streamEpoch non-negative epoch identifier for this live channel instance
     */
    public EventDelivery(
            RunEventJournal journal,
            LiveEventChannel liveChannel,
            AgentEventWireCodec codec,
            int subscriberBufferSize,
            long streamEpoch) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.liveChannel = Objects.requireNonNull(liveChannel, "liveChannel");
        this.codec = Objects.requireNonNull(codec, "codec");
        if (subscriberBufferSize <= 0) {
            throw JaException.invalidArgument("subscriberBufferSize must be positive");
        }
        if (streamEpoch < 0L) {
            throw JaException.invalidArgument("streamEpoch cannot be negative");
        }
        this.subscriberBufferSize = subscriberBufferSize;
        this.streamEpoch = streamEpoch;
        this.replayPageSize = DEFAULT_REPLAY_PAGE_SIZE;
    }

    /**
     * Parses a {@code Last-Event-ID} header of the form {@code journalCursor:streamEpoch:liveSequence}.
     *
     * <p>Malformed, blank, or negative headers degrade safely to {@link DeliveryCursor#START} so a
     * corrupted client header never breaks reconnection.
     *
     * @param lastEventId raw header value, possibly {@code null}
     * @return parsed non-negative cursor or {@link DeliveryCursor#START}
     */
    public static DeliveryCursor parseCursor(String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return DeliveryCursor.START;
        }
        String[] parts = lastEventId.strip().split(":", -1);
        if (parts.length != 3) {
            return DeliveryCursor.START;
        }
        try {
            long journalCursor = Long.parseLong(parts[0]);
            long epoch = Long.parseLong(parts[1]);
            long liveSequence = Long.parseLong(parts[2]);
            if (journalCursor < 0L || epoch < 0L || liveSequence < 0L) {
                return DeliveryCursor.START;
            }
            return new DeliveryCursor(journalCursor, epoch, liveSequence);
        } catch (NumberFormatException ignored) {
            return DeliveryCursor.START;
        }
    }

    /** Returns the epoch identifier stamped onto frames produced by this delivery instance. */
    public long streamEpoch() {
        return streamEpoch;
    }

    /**
     * Opens one isolated dual-cursor delivery stream for {@code runKey}.
     *
     * <p>Subscription to {@link LiveEventChannel} completes synchronously before this method
     * returns, while journal replay and sequential {@link EventSink} writes execute on one
     * dedicated virtual thread so HTTP request threads are never blocked.
     *
     * @param runKey tenant-scoped run to observe
     * @param cursor caller's reconnect cursor, or {@code null} for {@link DeliveryCursor#START}
     * @param sink transport sink receiving strictly sequential wire frames
     * @param timeout positive maximum stream lifetime
     * @param heartbeatInterval positive interval between keep-alive heartbeat frames
     * @return idempotent subscription handle closing only this observer
     */
    public DeliverySubscription open(
            RunKey runKey,
            DeliveryCursor cursor,
            EventSink sink,
            Duration timeout,
            Duration heartbeatInterval) {
        Objects.requireNonNull(runKey, "runKey");
        DeliveryCursor effectiveCursor = cursor != null ? cursor : DeliveryCursor.START;
        Objects.requireNonNull(sink, "sink");
        requirePositiveDuration(timeout, "timeout");
        requirePositiveDuration(heartbeatInterval, "heartbeatInterval");

        ActiveDelivery delivery = new ActiveDelivery(
                runKey, effectiveCursor, sink, timeout, heartbeatInterval);
        delivery.start();
        return delivery;
    }

    /** Rejects null, zero, or negative durations. */
    private static void requirePositiveDuration(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw JaException.invalidArgument(name + " must be positive");
        }
    }

    /** Returns whether the given live event closes an active delivery stream. */
    private static boolean isTerminalEvent(AgentEvent event) {
        return TERMINAL_EVENT_TYPES.contains(AgentEvent.eventType(event));
    }

    /** Returns whether the given durable journal event type closes an active delivery stream. */
    private static boolean isTerminalJournalEvent(String eventType) {
        return TERMINAL_EVENT_TYPES.contains(eventType);
    }

    /** Returns whether a persisted run state requires no further live streaming. */
    private static boolean isTerminalOrWaitingState(RunState state) {
        return state.isTerminal() || state.isBlocked();
    }

    /** Safely converts a positive duration to nanoseconds without overflowing {@code long}. */
    private static long toNanosSaturating(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    /** Per-connection delivery state isolated onto one dedicated virtual writer thread. */
    private final class ActiveDelivery implements DeliverySubscription {
        private final RunKey runKey;
        private final DeliveryCursor initialCursor;
        private final EventSink sink;
        private final Duration timeout;
        private final Duration heartbeatInterval;
        private final ArrayBlockingQueue<SequencedEvent<AgentEvent>> queue;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean gapPending = new AtomicBoolean(false);
        private final AtomicBoolean liveClosed = new AtomicBoolean(false);
        private final AtomicReference<String> gapReason = new AtomicReference<>("live_buffer_overflow");
        private final AtomicReference<AutoCloseable> liveHandle = new AtomicReference<>();
        private volatile Thread writerThread;

        private ActiveDelivery(
                RunKey runKey,
                DeliveryCursor initialCursor,
                EventSink sink,
                Duration timeout,
                Duration heartbeatInterval) {
            this.runKey = runKey;
            this.initialCursor = initialCursor;
            this.sink = sink;
            this.timeout = timeout;
            this.heartbeatInterval = heartbeatInterval;
            this.queue = new ArrayBlockingQueue<>(subscriberBufferSize);
        }

        /** Subscribes to live events first, then launches the serial virtual writer thread. */
        private void start() {
            AutoCloseable handle = liveChannel.subscribe(runKey, new LiveBufferSubscriber());
            liveHandle.set(handle);
            if (closed.get()) {
                closeQuietly(handle);
                return;
            }
            writerThread = Thread.startVirtualThread(this::runLoop);
        }

        /** Detaches only this subscriber and interrupts its writer thread without touching the run. */
        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            active.set(false);
            closeQuietly(liveHandle.getAndSet(null));
            Thread thread = writerThread;
            if (thread != null) {
                thread.interrupt();
            }
        }

        /** Runs replay, buffered live deduplication, and sequential live frame emission. */
        private void runLoop() {
            long deadlineNanos = System.nanoTime() + toNanosSaturating(timeout);
            long heartbeatNanos = toNanosSaturating(heartbeatInterval);
            long nextHeartbeatNanos = System.nanoTime() + heartbeatNanos;

            long currentJournalCursor = initialCursor.journalCursor();
            long lastLiveSequence =
                    initialCursor.streamEpoch() == streamEpoch ? initialCursor.liveSequence() : 0L;
            boolean epochMismatch = initialCursor.streamEpoch() != 0L
                    && initialCursor.streamEpoch() != streamEpoch
                    && initialCursor.liveSequence() > 0L;
            boolean sequenceGapChecked = false;
            List<JournalEvent> unmatchedReplayed = new ArrayList<>();

            try {
                long highWatermark = journal.highWatermark(runKey);
                if (currentJournalCursor > highWatermark) {
                    sendFrame(codec.gapFrame(
                            runKey, initialCursor.journalCursor(), highWatermark, "cursor_ahead_of_journal"));
                    currentJournalCursor = highWatermark;
                } else if (currentJournalCursor < highWatermark) {
                    boolean terminatedByReplay = replayPages(
                            currentJournalCursor, highWatermark, unmatchedReplayed);
                    if (terminatedByReplay) {
                        completeIfActive();
                        return;
                    }
                    if (!unmatchedReplayed.isEmpty()) {
                        currentJournalCursor =
                                unmatchedReplayed.get(unmatchedReplayed.size() - 1).cursor();
                    }
                }

                if (!isRunning()) {
                    return;
                }

                if (epochMismatch) {
                    sendFrame(codec.gapFrame(
                            runKey, initialCursor.journalCursor(), highWatermark, "stream_epoch_changed"));
                }

                // Drain events buffered during replay to dedupe milestones already replayed.
                List<SequencedEvent<AgentEvent>> buffered = new ArrayList<>();
                queue.drainTo(buffered);
                for (SequencedEvent<AgentEvent> liveEvent : buffered) {
                    if (!isRunning()) {
                        return;
                    }
                    if (shouldSkipLiveSequence(liveEvent)) {
                        continue;
                    }
                    if (!sequenceGapChecked) {
                        sequenceGapChecked = true;
                        if (hasLiveSequenceGap(liveEvent, lastLiveSequence)) {
                            sendFrame(codec.gapFrame(
                                    runKey,
                                    currentJournalCursor,
                                    safeHighWatermark(),
                                    "live_sequence_gap"));
                        }
                    }
                    if (consumeReplayedMatch(unmatchedReplayed, liveEvent)) {
                        lastLiveSequence = Math.max(lastLiveSequence, liveEvent.sequence());
                        continue;
                    }
                    if (emitLiveAndCheckTerminal(liveEvent, currentJournalCursor)) {
                        completeIfActive();
                        return;
                    }
                    lastLiveSequence = Math.max(lastLiveSequence, liveEvent.sequence());
                }

                if (gapPending.compareAndSet(true, false)) {
                    sendFrame(codec.gapFrame(
                            runKey,
                            currentJournalCursor,
                            safeHighWatermark(),
                            gapReason.get()));
                }

                if (queue.isEmpty() && isAlreadySettled()) {
                    completeIfActive();
                    return;
                }

                while (isRunning()) {
                    if (gapPending.compareAndSet(true, false)) {
                        sendFrame(codec.gapFrame(
                                runKey,
                                currentJournalCursor,
                                safeHighWatermark(),
                                gapReason.get()));
                    }

                    long now = System.nanoTime();
                    long remainingTimeout = deadlineNanos - now;
                    if (remainingTimeout <= 0L) {
                        completeIfActive();
                        return;
                    }
                    long remainingHeartbeat = nextHeartbeatNanos - now;
                    if (remainingHeartbeat <= 0L) {
                        sendFrame(codec.heartbeatFrame());
                        nextHeartbeatNanos = System.nanoTime() + heartbeatNanos;
                        continue;
                    }

                    long waitNanos = Math.min(remainingTimeout, remainingHeartbeat);
                    SequencedEvent<AgentEvent> next = queue.poll(waitNanos, TimeUnit.NANOSECONDS);
                    if (next == null) {
                        if (liveClosed.get() && queue.isEmpty()) {
                            completeIfActive();
                            return;
                        }
                        continue;
                    }
                    if (shouldSkipLiveSequence(next)) {
                        continue;
                    }
                    if (!sequenceGapChecked) {
                        sequenceGapChecked = true;
                        if (hasLiveSequenceGap(next, lastLiveSequence)) {
                            sendFrame(codec.gapFrame(
                                    runKey,
                                    currentJournalCursor,
                                    safeHighWatermark(),
                                    "live_sequence_gap"));
                        }
                    }
                    if (emitLiveAndCheckTerminal(next, currentJournalCursor)) {
                        completeIfActive();
                        return;
                    }
                    lastLiveSequence = Math.max(lastLiveSequence, next.sequence());
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException error) {
                if (active.get() && !closed.get()) {
                    failSafely(error);
                }
            } finally {
                active.set(false);
                closeQuietly(liveHandle.getAndSet(null));
                queue.clear();
            }
        }

        /** Replays durable milestone pages strictly after {@code afterCursor} up to {@code highWatermark}. */
        private boolean replayPages(
                long afterCursor, long highWatermark, List<JournalEvent> replayed)
                throws IOException {
            long cursor = afterCursor;
            while (isRunning() && cursor < highWatermark) {
                List<JournalEvent> page = journal.readAfter(runKey, cursor, replayPageSize);
                if (page.isEmpty()) {
                    break;
                }
                for (JournalEvent event : page) {
                    if (!isRunning()) {
                        return false;
                    }
                    sendFrame(codec.journalFrame(event, streamEpoch));
                    replayed.add(event);
                    cursor = event.cursor();
                    if (isTerminalJournalEvent(event.eventType())) {
                        return true;
                    }
                }
                if (page.size() < replayPageSize) {
                    break;
                }
            }
            return false;
        }

        /** Checks whether a live event was already seen by this client in the same stream epoch. */
        private boolean shouldSkipLiveSequence(SequencedEvent<AgentEvent> liveEvent) {
            return initialCursor.streamEpoch() == streamEpoch
                    && initialCursor.liveSequence() > 0L
                    && liveEvent.sequence() <= initialCursor.liveSequence();
        }

        /** Detects a gap when the first continued live event skips past {@code lastLiveSequence + 1}. */
        private boolean hasLiveSequenceGap(
                SequencedEvent<AgentEvent> liveEvent, long lastLiveSequence) {
            return initialCursor.streamEpoch() == streamEpoch
                    && initialCursor.liveSequence() > 0L
                    && liveEvent.sequence() > lastLiveSequence + 1L;
        }

        /**
         * Removes and returns {@code true} when a buffered live milestone matches an already
         * replayed journal entry, ensuring each replayed milestone suppresses at most one live copy.
         *
         * <p>Matching compares {@code eventType} and any correlation fields present in both the
         * journal payload and live event rather than wall-clock timestamps, because durable stores
         * commit {@code createdAt} before the runtime publishes the corresponding live event.
         */
        private boolean consumeReplayedMatch(
                List<JournalEvent> unmatchedReplayed, SequencedEvent<AgentEvent> liveEvent) {
            if (unmatchedReplayed.isEmpty() || !liveEvent.event().isMilestone()) {
                return false;
            }
            String liveType = AgentEvent.eventType(liveEvent.event());
            for (int i = 0; i < unmatchedReplayed.size(); i++) {
                JournalEvent candidate = unmatchedReplayed.get(i);
                if (candidate.eventType().equals(liveType)
                        && matchesCorrelationFields(candidate.payload(), liveEvent.event())) {
                    unmatchedReplayed.remove(i);
                    return true;
                }
            }
            return false;
        }

        /** Verifies shared correlation fields when present in the journal payload. */
        private boolean matchesCorrelationFields(JsonObject payload, AgentEvent event) {
            if (payload == null) {
                return true;
            }
            return switch (event) {
                case AgentEvent.TurnStarted e ->
                        matchesInt(payload, "turnIndex", e.turnIndex());
                case AgentEvent.ModelCallStarted e ->
                        matchesString(payload, "attemptId", e.attemptId())
                                && matchesInt(payload, "turnIndex", e.turnIndex());
                case AgentEvent.ModelCallEnded e ->
                        matchesString(payload, "attemptId", e.attemptId())
                                && matchesInt(payload, "turnIndex", e.turnIndex());
                case AgentEvent.MessageStart e ->
                        matchesString(payload, "attemptId", e.attemptId());
                case AgentEvent.MessageEnd e ->
                        matchesString(payload, "attemptId", e.attemptId());
                case AgentEvent.DraftReset e ->
                        matchesString(payload, "newAttemptId", e.newAttemptId());
                case AgentEvent.ToolExecutionStart e ->
                        matchesString(payload, "executionKey", e.executionKey())
                                && matchesString(payload, "toolCallId", e.toolCallId());
                case AgentEvent.ToolExecutionEnd e ->
                        matchesString(payload, "executionKey", e.executionKey())
                                && matchesString(payload, "toolCallId", e.toolCallId());
                case AgentEvent.ToolOutcomeUnknown e ->
                        matchesString(payload, "executionKey", e.executionKey())
                                && matchesString(payload, "batchId", e.batchId());
                case AgentEvent.ToolOutcomeResolved e ->
                        matchesString(payload, "batchId", e.batchId())
                                && matchesInt(payload, "callIndex", e.callIndex());
                case AgentEvent.SuspensionOpened e ->
                        matchesString(payload, "batchId", e.batch().batchId());
                case AgentEvent.SuspensionItemResolved e ->
                        matchesString(payload, "batchId", e.batchId())
                                && matchesLong(payload, "batchRevision", e.batchRevision());
                case AgentEvent.RunSuspended e ->
                        matchesString(payload, "batchId", e.batchId())
                                && matchesInt(payload, "turnIndex", e.turnIndex());
                case AgentEvent.RunResumed e ->
                        matchesInt(payload, "turnIndex", e.turnIndex());
                case AgentEvent.LoopGuardTriggered e ->
                        matchesInt(payload, "turnIndex", e.turnIndex());
                case AgentEvent.OutputCorrectionRequested e ->
                        matchesInt(payload, "turnIndex", e.turnIndex())
                                && matchesInt(payload, "attempt", e.attempt());
                case AgentEvent.TurnEnd e ->
                        matchesInt(payload, "turnIndex", e.turnIndex());
                default -> true;
            };
        }

        /** Checks an optional string field in a journal payload against an expected value. */
        private static boolean matchesString(JsonObject payload, String key, String expected) {
            JsonValue value = payload.get(key);
            if (!(value instanceof JsonString jsonString)) {
                return true;
            }
            return expected.equals(jsonString.value());
        }

        /** Checks an optional integer field in a journal payload against an expected value. */
        private static boolean matchesInt(JsonObject payload, String key, int expected) {
            JsonValue value = payload.get(key);
            if (!(value instanceof JsonNumber jsonNumber)) {
                return true;
            }
            try {
                return jsonNumber.value().intValueExact() == expected;
            } catch (ArithmeticException ignored) {
                return false;
            }
        }

        /** Checks an optional long field in a journal payload against an expected value. */
        private static boolean matchesLong(JsonObject payload, String key, long expected) {
            JsonValue value = payload.get(key);
            if (!(value instanceof JsonNumber jsonNumber)) {
                return true;
            }
            try {
                return jsonNumber.value().longValueExact() == expected;
            } catch (ArithmeticException ignored) {
                return false;
            }
        }

        /** Sends one live event frame and returns whether it terminates the delivery stream. */
        private boolean emitLiveAndCheckTerminal(
                SequencedEvent<AgentEvent> liveEvent, long journalCursor) throws IOException {
            WireFrame frame = codec.eventFrame(
                    liveEvent.event(), journalCursor, streamEpoch, liveEvent.sequence());
            sendFrame(frame);
            return isTerminalEvent(liveEvent.event());
        }

        /** Queries the authoritative snapshot to finish immediately when the run is already settled. */
        private boolean isAlreadySettled() {
            Optional<StoredRun> snapshot = journal.snapshot(runKey);
            return snapshot.isPresent() && isTerminalOrWaitingState(snapshot.get().state());
        }

        /** Reads the latest journal watermark safely while constructing gap frames. */
        private long safeHighWatermark() {
            try {
                return journal.highWatermark(runKey);
            } catch (RuntimeException ignored) {
                return initialCursor.journalCursor();
            }
        }

        /** Writes one frame only while this subscription remains active. */
        private void sendFrame(WireFrame frame) throws IOException {
            if (isRunning()) {
                sink.send(frame);
            }
        }

        /** Returns whether this writer loop should continue emitting frames. */
        private boolean isRunning() {
            return active.get() && !closed.get() && !Thread.currentThread().isInterrupted();
        }

        /** Marks the delivery inactive and completes the sink exactly once. */
        private void completeIfActive() {
            if (active.compareAndSet(true, false)) {
                sink.complete();
            }
        }

        /** Marks the delivery inactive and reports a transport or unexpected failure once. */
        private void failSafely(Throwable error) {
            if (active.compareAndSet(true, false)) {
                try {
                    sink.fail(error);
                } catch (RuntimeException ignored) {
                    // Closing a failed sink must not mask cleanup in finally.
                }
            }
        }

        /** Closes a live-channel handle safely during cleanup or disconnect. */
        private static void closeQuietly(AutoCloseable handle) {
            if (handle == null) {
                return;
            }
            try {
                handle.close();
            } catch (Exception ignored) {
                // Unsubscribe failures must never propagate to the caller or cancel the run.
            }
        }

        /** Non-blocking live subscriber isolating overflow and errors inside this connection only. */
        private final class LiveBufferSubscriber
                implements EventSubscriber<SequencedEvent<AgentEvent>> {
            @Override
            public void onEvent(SequencedEvent<SequencedEvent<AgentEvent>> envelope) {
                if (!active.get() || closed.get()) {
                    return;
                }
                SequencedEvent<AgentEvent> liveEvent = envelope.event();
                if (!queue.offer(liveEvent)) {
                    gapReason.set("live_buffer_overflow");
                    gapPending.set(true);
                }
            }

            @Override
            public void onError(Throwable error) {
                if (!active.get() || closed.get()) {
                    return;
                }
                gapReason.set("live_channel_error");
                gapPending.set(true);
            }

            @Override
            public void onComplete() {
                liveClosed.set(true);
            }
        }
    }
}
