/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.RunEventJournal;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * Framework-neutral dual-cursor streaming delivery engine shared by Spring Boot and Solon starters.
 *
 * <p>Executes the subscribe-before-replay protocol:
 * <ol>
 *   <li>Subscribes to {@link LiveEventChannel} and registers with the shared per-run
 *       {@link JournalCatchUpCoordinator} before replaying durable history so neither local live
 *       events nor cross-node journal commits can be missed during catch-up.</li>
 *   <li>Replays durable milestones in bounded pages tagged with {@link DeliveryMode#REPLAY}. Wait
 *       milestones ({@code run.suspended}, {@code run.outcome_unknown}) close the stream only when
 *       replay has caught up to the journal high watermark and the authoritative run state is still
 *       matching that waiting state.</li>
 *   <li>Deduplicates persisted live milestones in O(1) memory strictly by monotonic
 *       {@code journalCursor}, emitting explicit {@code stream.gap} frames on buffer overflow,
 *       epoch change, or sequence discontinuity.</li>
 *   <li>Drains live frames sequentially to {@link EventSink} with heartbeats, bounded maximum
 *       subscription lifetime, and coalesced cross-node journal catch-up.</li>
 * </ol>
 *
 * <p>Closing the returned {@link DeliverySubscription} only detaches this observer and interrupts
 * its writer virtual thread; it never cancels or mutates the underlying run.
 *
 * <p>This instance is the single authoritative owner of {@link #streamEpoch()} for every stream it
 * opens. Embedding applications that share one {@code EventDelivery} across runtime generations
 * should pass {@link #streamEpoch()} into {@code AgentRuntime.Builder.streamEpoch(long)} so HTTP
 * headers, replayed journal milestones, and live frames agree on one epoch.
 *
 * @author kongweiguang
 */
public final class EventDelivery implements AutoCloseable {
    /** Default bounded capacity for each subscriber's live event buffer. */
    public static final int DEFAULT_SUBSCRIBER_BUFFER_SIZE =
            EventDeliveryOptions.DEFAULT_SUBSCRIBER_BUFFER_SIZE;
    /** Default page size used when replaying milestones from {@link RunEventJournal}. */
    public static final int DEFAULT_REPLAY_PAGE_SIZE =
            EventDeliveryOptions.DEFAULT_REPLAY_PAGE_SIZE;

    private static final Set<String> TERMINAL_EVENT_TYPES = Set.of(
            "run.completed",
            "run.failed",
            "run.cancelled");

    private static final int MAX_TRACKED_LIVE_SEQUENCES = 4096;
    private static final int LIVE_PUBLISH_STRIPES = 64;

    private final RunEventJournal journal;
    private final RunExecutionStore runStore;
    private final LiveEventChannel liveChannel;
    private final AgentEventWireCodec codec;
    private final EventDeliveryOptions options;
    private final long streamEpoch;
    private final JournalCatchUpCoordinator catchUpCoordinator;
    private final AtomicInteger activeSubscriptions = new AtomicInteger();
    private final Object liveSequenceLock = new Object();
    private final Object[] livePublishStripes = createLockStripes(LIVE_PUBLISH_STRIPES);
    private long evictedSequenceHighWater;
    private final LinkedHashMap<RunKey, AtomicLong> liveSequencesByRunKey =
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<RunKey, AtomicLong> eldest) {
                    if (size() > MAX_TRACKED_LIVE_SEQUENCES) {
                        long evicted = eldest.getValue().get();
                        if (evicted > evictedSequenceHighWater) {
                            evictedSequenceHighWater = evicted;
                        }
                        return true;
                    }
                    return false;
                }
            };

    /**
     * Creates a delivery engine using {@link EventDeliveryOptions#defaults()} and a positive
     * wall-clock epoch so restarts naturally trigger epoch-mismatch reconciliation.
     */
    public EventDelivery(
            RunEventJournal journal,
            LiveEventChannel liveChannel,
            AgentEventWireCodec codec) {
        this(
                journal,
                journal instanceof RunExecutionStore store ? store : null,
                liveChannel,
                codec,
                EventDeliveryOptions.defaults(),
                Math.max(1L, System.currentTimeMillis()));
    }

    /**
     * Creates a delivery engine with explicit buffer capacity and stream epoch, inheriting
     * remaining defaults from {@link EventDeliveryOptions#defaults()}.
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
        this(
                journal,
                journal instanceof RunExecutionStore store ? store : null,
                liveChannel,
                codec,
                new EventDeliveryOptions(
                        subscriberBufferSize,
                        EventDeliveryOptions.DEFAULT_REPLAY_PAGE_SIZE,
                        EventDeliveryOptions.DEFAULT_JOURNAL_POLL_INTERVAL,
                        EventDeliveryOptions.DEFAULT_HEARTBEAT_INTERVAL,
                        EventDeliveryOptions.DEFAULT_MAX_SUBSCRIPTION_LIFETIME),
                streamEpoch);
    }

    /**
     * Creates a delivery engine owning a newly generated positive wall-clock stream epoch, with
     * explicit authoritative state lookup and delivery limits.
     *
     * <p>Embedding applications sharing this instance across runtime generations should pass
     * {@link #streamEpoch()} into {@code AgentRuntime.Builder.streamEpoch(long)} so HTTP headers,
     * replayed milestones, and live events share one authoritative epoch.
     *
     * @param journal durable milestone replay store
     * @param runStore optional authoritative execution store for lightweight status checks; when
     *     {@code null}, status checks fall back to {@link RunEventJournal#snapshot(RunKey)}
     * @param liveChannel transient live event broadcast channel
     * @param codec shared redacted wire encoder
     * @param options validated delivery buffer, polling, heartbeat, and max-lifetime limits
     */
    public EventDelivery(
            RunEventJournal journal,
            RunExecutionStore runStore,
            LiveEventChannel liveChannel,
            AgentEventWireCodec codec,
            EventDeliveryOptions options) {
        this(
                journal,
                runStore,
                liveChannel,
                codec,
                options,
                Math.max(1L, System.currentTimeMillis()));
    }

    /**
     * Creates a delivery engine with full control over authoritative state lookup, delivery limits,
     * and stream epoch.
     *
     * @param journal durable milestone replay store
     * @param runStore optional authoritative execution store for lightweight status checks; when
     *     {@code null}, status checks fall back to {@link RunEventJournal#snapshot(RunKey)}
     * @param liveChannel transient live event broadcast channel
     * @param codec shared redacted wire encoder
     * @param options validated delivery buffer, polling, heartbeat, and max-lifetime limits
     * @param streamEpoch non-negative epoch identifier for this live channel instance
     */
    public EventDelivery(
            RunEventJournal journal,
            RunExecutionStore runStore,
            LiveEventChannel liveChannel,
            AgentEventWireCodec codec,
            EventDeliveryOptions options,
            long streamEpoch) {
        this.journal = Objects.requireNonNull(journal, "journal");
        this.runStore = runStore;
        this.liveChannel = Objects.requireNonNull(liveChannel, "liveChannel");
        this.codec = Objects.requireNonNull(codec, "codec");
        this.options = Objects.requireNonNull(options, "options");
        if (streamEpoch < 0L) {
            throw JaException.invalidArgument("streamEpoch cannot be negative");
        }
        this.streamEpoch = streamEpoch;
        this.catchUpCoordinator =
                new JournalCatchUpCoordinator(journal, options.journalPollInterval());
    }

    /**
     * Parses a {@code Last-Event-ID} header accepting either the full dual cursor
     * {@code journalCursor:streamEpoch:liveSequence} or a plain non-negative journal sequence
     * (mapped to {@code new DeliveryCursor(journalCursor, 0L, 0L)}).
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
        String trimmed = lastEventId.strip();
        if (trimmed.indexOf(':') < 0) {
            try {
                long journalCursor = Long.parseLong(trimmed);
                if (journalCursor < 0L) {
                    return DeliveryCursor.START;
                }
                return new DeliveryCursor(journalCursor, 0L, 0L);
            } catch (NumberFormatException ignored) {
                return DeliveryCursor.START;
            }
        }
        String[] parts = trimmed.split(":", -1);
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

    /**
     * Returns the authoritative stream epoch owned by this delivery instance.
     *
     * <p>Replayed journal frames always carry this epoch. Embedding applications that share one
     * {@code EventDelivery} across runtime generations should pass this value into
     * {@code AgentRuntime.Builder.streamEpoch(long)} so HTTP response headers, replay frames, and
     * live frames stay aligned on one epoch.
     */
    public long streamEpoch() {
        return streamEpoch;
    }

    /** Returns the durable milestone journal backing replay and catch-up. */
    public RunEventJournal journal() {
        return journal;
    }

    /** Returns the optional authoritative execution store used for status checks. */
    public RunExecutionStore runStore() {
        return runStore;
    }

    /** Returns the transient live event channel backing real-time delivery. */
    public LiveEventChannel liveEventChannel() {
        return liveChannel;
    }

    /**
     * Returns the next strictly monotonic live sequence for {@code runKey} across every runtime
     * generation sharing this delivery instance, preserving the evicted high-water mark so
     * hot-swapped runtimes never reset sequences behind reconnecting cursors.
     */
    public long nextLiveSequence(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        synchronized (liveSequenceLock) {
            AtomicLong counter = liveSequencesByRunKey.get(runKey);
            if (counter == null) {
                counter = new AtomicLong(evictedSequenceHighWater);
                liveSequencesByRunKey.put(runKey, counter);
            }
            return counter.incrementAndGet();
        }
    }

    /**
     * Releases the per-run live sequence counter while advancing the high-water mark so future
     * events on the same epoch stay strictly greater than any previously emitted sequence.
     */
    public void releaseLiveSequence(RunKey runKey) {
        if (runKey == null) {
            return;
        }
        synchronized (liveSequenceLock) {
            AtomicLong removed = liveSequencesByRunKey.remove(runKey);
            if (removed != null) {
                long seq = removed.get();
                if (seq > evictedSequenceHighWater) {
                    evictedSequenceHighWater = seq;
                }
            }
        }
    }

    /**
     * Allocates the next monotonic live sequence and publishes {@code event} atomically under a
     * delivery-owned per-run stripe so overlapping runtime generations sharing this delivery
     * instance never reorder live frames on the same stream epoch.
     */
    public long publishLive(RunKey runKey, Long journalCursor, AgentEvent event) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(event, "event");
        synchronized (livePublishStripe(runKey)) {
            long sequence = nextLiveSequence(runKey);
            LiveRunEvent envelope =
                    new LiveRunEvent(runKey, streamEpoch, sequence, journalCursor, event);
            liveChannel.publish(runKey, envelope);
            return sequence;
        }
    }

    /** Allocates a fixed array of per-run lock stripes to serialize live publication. */
    private static Object[] createLockStripes(int count) {
        Object[] stripes = new Object[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    /** Maps a run key deterministically onto one delivery-owned live-publish lock stripe. */
    private Object livePublishStripe(RunKey runKey) {
        return livePublishStripes[(runKey.hashCode() & 0x7fffffff) % livePublishStripes.length];
    }

    /** Returns the number of currently active streaming subscriptions managed by this instance. */
    public int activeSubscriptionCount() {
        return activeSubscriptions.get();
    }

    /** Returns the validated options governing buffers, polling, heartbeats, and max lifetime. */
    public EventDeliveryOptions options() {
        return options;
    }

    /**
     * Opens one isolated dual-cursor delivery stream for {@code runKey}.
     *
     * <p>Subscription to {@link LiveEventChannel} and {@link JournalCatchUpCoordinator} completes
     * synchronously before this method returns, while replay and sequential {@link EventSink}
     * writes execute on a dedicated virtual thread. The caller-requested {@code timeout} is clamped
     * to {@link EventDeliveryOptions#maxSubscriptionLifetime()}.
     *
     * @param runKey tenant-scoped run to observe
     * @param cursor caller's reconnect cursor, or {@code null} for {@link DeliveryCursor#START}
     * @param sink transport sink receiving strictly sequential wire frames
     * @param timeout positive requested maximum stream lifetime (clamped to options max lifetime)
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

        Duration maxLifetime = options.maxSubscriptionLifetime();
        Duration effectiveTimeout = timeout.compareTo(maxLifetime) > 0 ? maxLifetime : timeout;
        ActiveDelivery delivery = new ActiveDelivery(
                runKey, effectiveCursor, sink, effectiveTimeout, heartbeatInterval);
        delivery.start();
        return delivery;
    }

    /** Shuts down the shared {@link JournalCatchUpCoordinator} scheduler cleanly. */
    @Override
    public void close() {
        synchronized (liveSequenceLock) {
            for (AtomicLong counter : liveSequencesByRunKey.values()) {
                long seq = counter.get();
                if (seq > evictedSequenceHighWater) {
                    evictedSequenceHighWater = seq;
                }
            }
            liveSequencesByRunKey.clear();
        }
        catchUpCoordinator.close();
    }

    /**
     * Returns the wait state corresponding to a non-terminal parked journal or live event type.
     *
     * <p>Only run-level {@code run.outcome_unknown} closes the stream; per-tool
     * {@code tool.outcome_unknown} is non-blocking audit evidence because sibling tools in the
     * same batch may still be executing.
     */
    private static RunState waitStateForEventType(String eventType) {
        return switch (eventType) {
            case "run.suspended" -> RunState.SUSPENDED;
            case "run.outcome_unknown" -> RunState.OUTCOME_UNKNOWN;
            default -> null;
        };
    }

    /** Rejects null, zero, or negative durations. */
    private static void requirePositiveDuration(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw JaException.invalidArgument(name + " must be positive");
        }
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
        private final ArrayBlockingQueue<LiveRunEvent> queue;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicBoolean counted = new AtomicBoolean(false);
        private final Object releaseLock = new Object();
        private final AtomicBoolean gapPending = new AtomicBoolean(false);
        private final AtomicBoolean liveClosed = new AtomicBoolean(false);
        private final AtomicLong pendingCatchUpWatermark = new AtomicLong(-1L);
        private final AtomicReference<String> gapReason = new AtomicReference<>("live_buffer_overflow");
        private final AtomicReference<AutoCloseable> liveHandle = new AtomicReference<>();
        private final AtomicReference<AutoCloseable> catchUpHandle = new AtomicReference<>();
        private volatile Thread writerThread;

        private long deadlineNanos;
        private long currentJournalCursor;
        private long lastLiveSequence;
        private boolean sequenceGapChecked;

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
            this.queue = new ArrayBlockingQueue<>(options.subscriberBufferSize());
            this.currentJournalCursor = initialCursor.journalCursor();
            this.lastLiveSequence =
                    initialCursor.streamEpoch() == streamEpoch ? initialCursor.liveSequence() : 0L;
        }

        /** Subscribes to live and catch-up channels first, then launches the serial virtual writer. */
        private void start() {
            AutoCloseable subHandle = liveChannel.subscribe(runKey, new LiveBufferSubscriber());
            liveHandle.set(subHandle);
            AutoCloseable pollHandle;
            try {
                pollHandle = catchUpCoordinator.register(runKey, this::onJournalWatermark);
                catchUpHandle.set(pollHandle);
            } catch (RuntimeException error) {
                liveHandle.compareAndSet(subHandle, null);
                closeQuietly(subHandle);
                throw error;
            }
            if (closed.get()) {
                releaseResources();
                return;
            }
            // Account for the subscription before the virtual thread starts so its finally block
            // can never race ahead of the increment.
            if (counted.compareAndSet(false, true)) {
                activeSubscriptions.incrementAndGet();
            }
            boolean started = false;
            try {
                writerThread = Thread.startVirtualThread(this::runLoop);
                started = true;
            } finally {
                if (!started) {
                    releaseResources();
                }
            }
        }

        /** Detaches only this subscriber and interrupts its writer thread without touching the run. */
        @Override
        public void close() {
            closed.set(true);
            releaseResources();
            Thread thread = writerThread;
            if (thread != null) {
                thread.interrupt();
            }
        }

        /** Records a coalesced journal watermark advancement and wakes the writer thread. */
        private void onJournalWatermark(long watermark) {
            if (!active.get() || closed.get()) {
                return;
            }
            pendingCatchUpWatermark.accumulateAndGet(watermark, Math::max);
            signalWakeup();
        }

        /** Runs replay, O(1) cursor-based live deduplication, and sequential frame emission. */
        private void runLoop() {
            deadlineNanos = System.nanoTime() + toNanosSaturating(timeout);
            long heartbeatNanos = toNanosSaturating(heartbeatInterval);
            long nextHeartbeatNanos = System.nanoTime() + heartbeatNanos;
            boolean epochMismatch = initialCursor.streamEpoch() != 0L
                    && initialCursor.streamEpoch() != streamEpoch
                    && initialCursor.liveSequence() > 0L;

            try {
                long highWatermark = journal.highWatermark(runKey);
                if (currentJournalCursor > highWatermark) {
                    sendFrame(codec.gapFrame(
                            runKey, initialCursor.journalCursor(), highWatermark, "cursor_ahead_of_journal"));
                    currentJournalCursor = highWatermark;
                } else if (currentJournalCursor < highWatermark) {
                    if (replayPages(highWatermark)) {
                        completeIfActive();
                        return;
                    }
                }

                if (!isRunning()) {
                    return;
                }
                if (isDeadlineExpired()) {
                    completeIfActive();
                    return;
                }

                if (epochMismatch) {
                    sendFrame(codec.gapFrame(
                            runKey, initialCursor.journalCursor(), highWatermark, "stream_epoch_changed"));
                }

                // Drain events buffered during replay and dedupe persisted copies in O(1) memory.
                List<LiveRunEvent> buffered = new ArrayList<>();
                queue.drainTo(buffered);
                for (LiveRunEvent liveEvent : buffered) {
                    if (!isRunning()) {
                        return;
                    }
                    if (isDeadlineExpired()) {
                        completeIfActive();
                        return;
                    }
                    if (processLiveEvent(liveEvent)) {
                        completeIfActive();
                        return;
                    }
                }

                flushPendingGapIfAny();
                if (catchUpIfAdvanced()) {
                    completeIfActive();
                    return;
                }
                if (queue.isEmpty() && isAlreadySettled() && !hasTrailingJournalEvents()) {
                    completeIfActive();
                    return;
                }

                while (isRunning()) {
                    // Enforce maxSubscriptionLifetime before dequeuing live traffic so continuous
                    // producers cannot postpone stream expiry indefinitely.
                    if (isDeadlineExpired()) {
                        completeIfActive();
                        return;
                    }
                    flushPendingGapIfAny();
                    if (catchUpIfAdvanced()) {
                        completeIfActive();
                        return;
                    }
                    if (isDeadlineExpired()) {
                        completeIfActive();
                        return;
                    }

                    LiveRunEvent next = queue.poll();
                    if (next != null) {
                        if (processLiveEvent(next)) {
                            completeIfActive();
                            return;
                        }
                        continue;
                    }

                    if (liveClosed.get() && queue.isEmpty()) {
                        long latestWatermark = safeHighWatermark(currentJournalCursor);
                        if (latestWatermark > currentJournalCursor && replayPages(latestWatermark)) {
                            completeIfActive();
                            return;
                        }
                        completeIfActive();
                        return;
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
                        if (isAlreadySettled() && !hasTrailingJournalEvents()) {
                            completeIfActive();
                            return;
                        }
                        nextHeartbeatNanos = System.nanoTime() + heartbeatNanos;
                        continue;
                    }

                    long waitNanos = Math.min(remainingTimeout, remainingHeartbeat);
                    LockSupport.parkNanos(waitNanos);
                    if (Thread.interrupted()) {
                        return;
                    }
                }
            } catch (IOException | RuntimeException error) {
                if (active.get() && !closed.get()) {
                    failSafely(error);
                }
            } finally {
                releaseResources();
            }
        }

        /**
         * Replays durable milestones strictly after {@code currentJournalCursor} up to
         * {@code initialTargetWatermark}, stopping on wait events only when caught up and matching
         * authoritative run state.
         */
        private boolean replayPages(long initialTargetWatermark) throws IOException {
            int pageSize = options.replayPageSize();
            long targetWatermark = initialTargetWatermark;
            while (isRunning() && currentJournalCursor < targetWatermark) {
                if (isDeadlineExpired()) {
                    return true;
                }
                List<JournalEvent> page = journal.readAfter(runKey, currentJournalCursor, pageSize);
                if (page.isEmpty()) {
                    break;
                }
                for (JournalEvent event : page) {
                    if (!isRunning()) {
                        return false;
                    }
                    sendFrame(codec.journalFrame(event, streamEpoch, DeliveryMode.REPLAY));
                    currentJournalCursor = Math.max(currentJournalCursor, event.cursor());
                    String eventType = event.eventType();
                    if (TERMINAL_EVENT_TYPES.contains(eventType)) {
                        return true;
                    }
                    RunState waitState = waitStateForEventType(eventType);
                    if (waitState != null && event.cursor() >= targetWatermark) {
                        long latestWatermark = safeHighWatermark(targetWatermark);
                        if (latestWatermark > event.cursor()) {
                            targetWatermark = latestWatermark;
                        } else if (isAuthoritativelyInState(waitState)) {
                            return true;
                        }
                    }
                }
                if (page.size() < pageSize && currentJournalCursor >= targetWatermark) {
                    break;
                }
            }
            return false;
        }

        /**
         * Fills any durable journal rows strictly between {@code currentJournalCursor} and an
         * ahead-of-cursor live event so clients never silently skip persisted milestones.
         */
        private boolean replayMissingBefore(long exclusiveUpperBound) throws IOException {
            int pageSize = options.replayPageSize();
            while (isRunning() && currentJournalCursor + 1L < exclusiveUpperBound) {
                if (isDeadlineExpired()) {
                    return true;
                }
                List<JournalEvent> page = journal.readAfter(runKey, currentJournalCursor, pageSize);
                if (page.isEmpty()) {
                    break;
                }
                boolean reachedBound = false;
                for (JournalEvent event : page) {
                    if (!isRunning()) {
                        return false;
                    }
                    if (event.cursor() >= exclusiveUpperBound) {
                        reachedBound = true;
                        break;
                    }
                    sendFrame(codec.journalFrame(event, streamEpoch, DeliveryMode.REPLAY));
                    currentJournalCursor = Math.max(currentJournalCursor, event.cursor());
                    if (TERMINAL_EVENT_TYPES.contains(event.eventType())) {
                        return true;
                    }
                }
                if (reachedBound || page.size() < pageSize) {
                    break;
                }
            }
            return false;
        }

        /** Pulls any durable milestones reported by {@link JournalCatchUpCoordinator}. */
        private boolean catchUpIfAdvanced() throws IOException {
            long signaled = pendingCatchUpWatermark.get();
            if (signaled <= currentJournalCursor) {
                return false;
            }
            long targetWatermark = Math.max(signaled, safeHighWatermark(signaled));
            return replayPages(targetWatermark);
        }

        /** Processes one live event with exact cursor dedupe, gap checks, and authoritative closing. */
        private boolean processLiveEvent(LiveRunEvent liveEvent) throws IOException {
            if (shouldSkipLiveSequence(liveEvent)) {
                return false;
            }
            Long liveJournalCursor = liveEvent.journalCursor();
            if (liveJournalCursor != null && liveJournalCursor <= currentJournalCursor) {
                advanceLiveSequence(liveEvent);
                return false;
            }
            if (!sequenceGapChecked && liveEvent.streamEpoch() == streamEpoch && liveEvent.liveSequence() > 0L) {
                sequenceGapChecked = true;
                if (hasLiveSequenceGap(liveEvent)) {
                    sendFrame(codec.gapFrame(
                            runKey,
                            currentJournalCursor,
                            safeHighWatermark(currentJournalCursor),
                            "live_sequence_gap"));
                }
            }
            if (liveJournalCursor != null && liveJournalCursor > currentJournalCursor + 1L) {
                if (replayMissingBefore(liveJournalCursor)) {
                    return true;
                }
            }
            long frameJournalCursor = liveJournalCursor != null ? liveJournalCursor : currentJournalCursor;
            WireFrame frame = codec.eventFrame(
                    liveEvent.event(),
                    frameJournalCursor,
                    liveEvent.streamEpoch(),
                    liveEvent.liveSequence(),
                    DeliveryMode.LIVE);
            sendFrame(frame);
            if (liveJournalCursor != null) {
                currentJournalCursor = Math.max(currentJournalCursor, liveJournalCursor);
            }
            advanceLiveSequence(liveEvent);
            return shouldTerminateOnLiveEvent(liveEvent.event(), frameJournalCursor);
        }

        /** Checks whether a live event was already seen by this client in the same stream epoch. */
        private boolean shouldSkipLiveSequence(LiveRunEvent liveEvent) {
            return initialCursor.streamEpoch() == streamEpoch
                    && liveEvent.streamEpoch() == streamEpoch
                    && initialCursor.liveSequence() > 0L
                    && liveEvent.liveSequence() > 0L
                    && liveEvent.liveSequence() <= initialCursor.liveSequence();
        }

        /** Detects a gap when the first continued live event skips past {@code lastLiveSequence + 1}. */
        private boolean hasLiveSequenceGap(LiveRunEvent liveEvent) {
            return initialCursor.streamEpoch() == streamEpoch
                    && liveEvent.streamEpoch() == streamEpoch
                    && initialCursor.liveSequence() > 0L
                    && liveEvent.liveSequence() > lastLiveSequence + 1L;
        }

        /** Advances the highest observed live sequence within this instance's stream epoch. */
        private void advanceLiveSequence(LiveRunEvent liveEvent) {
            if (liveEvent.streamEpoch() == streamEpoch && liveEvent.liveSequence() > 0L) {
                lastLiveSequence = Math.max(lastLiveSequence, liveEvent.liveSequence());
            }
        }

        /** Returns whether a live event closes the stream against authoritative state. */
        private boolean shouldTerminateOnLiveEvent(AgentEvent event, long frameJournalCursor) {
            String eventType = AgentEvent.eventType(event);
            if (TERMINAL_EVENT_TYPES.contains(eventType)) {
                return true;
            }
            RunState waitState = waitStateForEventType(eventType);
            if (waitState == null) {
                return false;
            }
            if (safeHighWatermark(frameJournalCursor) > frameJournalCursor) {
                return false;
            }
            Optional<RunState> state = findAuthoritativeState();
            return state.isEmpty() || state.get() == waitState;
        }

        /** Returns {@code true} only when the authoritative store confirms {@code expected}. */
        private boolean isAuthoritativelyInState(RunState expected) {
            Optional<RunState> state = findAuthoritativeState();
            return state.isPresent() && state.get() == expected;
        }

        /** Queries lightweight authoritative run status, falling back to journal snapshot if needed. */
        private Optional<RunState> findAuthoritativeState() {
            if (runStore != null) {
                Map<RunKey, RunStatus> statuses = runStore.findRunStatuses(List.of(runKey));
                RunStatus status = statuses != null ? statuses.get(runKey) : null;
                if (status != null) {
                    return Optional.of(status.state());
                }
                return runStore.findRun(runKey).map(StoredRun::state);
            }
            return journal.snapshot(runKey).map(StoredRun::state);
        }

        /** Queries authoritative state to finish immediately when the run is already settled. */
        private boolean isAlreadySettled() {
            Optional<RunState> state = findAuthoritativeState();
            return state.isPresent() && isTerminalOrWaitingState(state.get());
        }

        /** Checks whether durable milestones exist strictly beyond {@code currentJournalCursor}. */
        private boolean hasTrailingJournalEvents() {
            return safeHighWatermark(currentJournalCursor) > currentJournalCursor;
        }

        /** Emits a pending {@code stream.gap} notification when signaled by the live subscriber. */
        private void flushPendingGapIfAny() throws IOException {
            if (gapPending.compareAndSet(true, false)) {
                sendFrame(codec.gapFrame(
                        runKey,
                        currentJournalCursor,
                        safeHighWatermark(currentJournalCursor),
                        gapReason.get()));
            }
        }

        /** Reads the latest journal watermark safely while checking catch-up or building gap frames. */
        private long safeHighWatermark(long fallback) {
            try {
                return journal.highWatermark(runKey);
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }

        /** Wakes the writer thread without blocking producers or acquiring monitors. */
        private void signalWakeup() {
            Thread thread = writerThread;
            if (thread != null) {
                LockSupport.unpark(thread);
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

        /** Returns whether the subscription lifetime deadline has been reached. */
        private boolean isDeadlineExpired() {
            return deadlineNanos - System.nanoTime() <= 0L;
        }

        /** Detaches handles, clears queued events, and decrements the active counter at most once. */
        private void releaseResources() {
            synchronized (releaseLock) {
                active.set(false);
                closeQuietly(catchUpHandle.getAndSet(null));
                closeQuietly(liveHandle.getAndSet(null));
                queue.clear();
                if (counted.compareAndSet(true, false)) {
                    activeSubscriptions.decrementAndGet();
                }
            }
        }

        /** Marks the delivery inactive, releases subscription resources, and completes the sink once. */
        private void completeIfActive() {
            if (active.compareAndSet(true, false)) {
                releaseResources();
                sink.complete();
            }
        }

        /** Marks the delivery inactive, releases subscription resources, and reports failure once. */
        private void failSafely(Throwable error) {
            if (active.compareAndSet(true, false)) {
                releaseResources();
                try {
                    sink.fail(error);
                } catch (RuntimeException ignored) {
                    // Closing a failed sink must not mask cleanup in finally.
                }
            }
        }

        /** Closes a live-channel or coordinator handle safely during cleanup or disconnect. */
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
        private final class LiveBufferSubscriber implements EventSubscriber<LiveRunEvent> {
            @Override
            public void onEvent(SequencedEvent<LiveRunEvent> envelope) {
                if (!active.get() || closed.get()) {
                    return;
                }
                if (!queue.offer(envelope.event())) {
                    gapReason.set("live_buffer_overflow");
                    gapPending.set(true);
                }
                signalWakeup();
            }

            @Override
            public void onError(Throwable error) {
                if (!active.get() || closed.get()) {
                    return;
                }
                gapReason.set("live_channel_error");
                gapPending.set(true);
                signalWakeup();
            }

            @Override
            public void onComplete() {
                liveClosed.set(true);
                signalWakeup();
            }
        }
    }
}
