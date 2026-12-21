/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.ai.domain.error.SlowSubscriberException;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Bridges one background {@link AgentRun} to a reconnectable Spring MVC SSE response.
 *
 * <p>A disconnected response owns only its subscription and scheduled callbacks. It never aborts or
 * cancels the underlying run, so a later request can replay retained history using Last-Event-ID.
 * Each connection has a bounded outbound queue and schedules an on-demand drain virtual thread only
 * while frames are waiting; an idle or suspended connection therefore parks no writer thread. The
 * shared scheduler only performs non-blocking queue offers and lifecycle callbacks, so a slow or
 * blocked client cannot stall heartbeat, timeout, or cleanup for any other connection.
 *
 * <p>Reconnect cursors are epoch-aware. A client cursor may be a legacy sequence number or an
 * {@code <epoch>:<sequence>} Last-Event-ID, optionally combined with the
 * {@code X-Ja-Stream-Epoch} header. An epoch mismatch resets replay to sequence zero for the new
 * stream, while an evicted same-epoch history gap emits an explicit {@code stream_gap} frame before
 * the retained events.
 *
 * @author kongweiguang
 */
@ConditionalOnClass(SseEmitter.class)
public class AgentSseBridge implements AutoCloseable {
    private static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    private static final int SEND_QUEUE_CAPACITY = 128;
    private static final AtomicLong CONNECTION_IDS = new AtomicLong();
    /** Default policy: finish the response right after delivering a suspension event. */
    public static final boolean DEFAULT_COMPLETE_ON_SUSPEND = true;

    private final ObjectMapper defaultObjectMapper;
    private final Duration heartbeatInterval;
    private final String streamEpoch;
    private final ScheduledExecutorService scheduler;
    private final Set<Bridge> bridges = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean ownerClosed = new AtomicBoolean();
    private final AtomicInteger createdWriterThreads = new AtomicInteger();
    private final AtomicInteger finishedWriterThreads = new AtomicInteger();
    private final AtomicInteger createdReplayThreads = new AtomicInteger();
    private final AtomicInteger finishedReplayThreads = new AtomicInteger();

    /**
     * Parsed SSE reconnect cursor containing an optional epoch and a non-negative sequence.
     *
     * @param streamEpoch previous stream epoch, or {@code null} for legacy sequence-only cursors
     * @param afterSequence last sequence already received by the client, or zero for a new stream
     * @author kongweiguang
     */
    public record StreamCursor(String streamEpoch, long afterSequence) {
        /** Normalizes blank epochs to {@code null} and negative sequences to zero. */
        public StreamCursor {
            streamEpoch = streamEpoch == null || streamEpoch.isBlank() ? null : streamEpoch;
            afterSequence = Math.max(0L, afterSequence);
        }
    }

    /** Creates a bridge with a clean mapper, a fifteen-second heartbeat, and a fresh stream epoch. */
    public AgentSseBridge() {
        this(new ObjectMapper(), DEFAULT_HEARTBEAT_INTERVAL, freshEpoch());
    }

    /** Creates a bridge using the application's mapper for convenience overloads. */
    public AgentSseBridge(ObjectMapper defaultObjectMapper) {
        this(defaultObjectMapper, DEFAULT_HEARTBEAT_INTERVAL, freshEpoch());
    }

    /** Creates a bridge with a custom heartbeat interval, useful for proxies and focused tests. */
    public AgentSseBridge(Duration heartbeatInterval) {
        this(new ObjectMapper(), heartbeatInterval, freshEpoch());
    }

    /** Creates a bridge with an explicit stream epoch and a fifteen-second heartbeat. */
    public AgentSseBridge(String streamEpoch) {
        this(new ObjectMapper(), DEFAULT_HEARTBEAT_INTERVAL, streamEpoch);
    }

    /** Creates a bridge with an explicit heartbeat interval and stream epoch. */
    public AgentSseBridge(Duration heartbeatInterval, String streamEpoch) {
        this(new ObjectMapper(), heartbeatInterval, streamEpoch);
    }

    /** Creates a bridge with explicit mapper and heartbeat settings and a fresh stream epoch. */
    public AgentSseBridge(ObjectMapper defaultObjectMapper, Duration heartbeatInterval) {
        this(defaultObjectMapper, heartbeatInterval, freshEpoch());
    }

    /** Creates a bridge with explicit mapper, heartbeat settings, and stream epoch metadata. */
    public AgentSseBridge(
            ObjectMapper defaultObjectMapper, Duration heartbeatInterval, String streamEpoch) {
        this.defaultObjectMapper = Objects.requireNonNull(defaultObjectMapper, "defaultObjectMapper");
        this.heartbeatInterval = requirePositive(heartbeatInterval, "heartbeatInterval");
        this.streamEpoch = requireEpoch(streamEpoch);
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ja-sse-bridge-scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Returns the stream epoch attached to every serialized frame emitted by this bridge. */
    public String streamEpoch() {
        return streamEpoch;
    }

    /** Generates a fresh process-local epoch used to distinguish reconnect cursors across restarts. */
    private static String freshEpoch() {
        return UUID.randomUUID().toString();
    }

    /** Validates a non-blank explicit stream epoch before publishing it in SSE payloads. */
    private static String requireEpoch(String value) {
        Objects.requireNonNull(value, "streamEpoch");
        if (value.isBlank()) {
            throw new IllegalArgumentException("streamEpoch cannot be blank");
        }
        return value;
    }

    /**
     * Parses a Last-Event-ID and optional {@code X-Ja-Stream-Epoch} header into a reconnect cursor.
     *
     * <p>Both {@code <epoch>:<sequence>} and legacy {@code <sequence>} ids are accepted. A non-blank
     * explicit epoch header takes precedence over an epoch embedded in the Last-Event-ID value.
     * Malformed ids fail closed to sequence zero so a client replays rather than silently skipping
     * history.
     */
    public static StreamCursor parseLastEventId(String lastEventId, String streamEpochHeader) {
        String headerEpoch = streamEpochHeader == null ? null : streamEpochHeader.trim();
        String epochFromId = null;
        long sequence = 0L;
        String raw = lastEventId == null ? "" : lastEventId.trim();
        if (!raw.isEmpty()) {
            int separator = raw.lastIndexOf(':');
            if (separator >= 0) {
                String epochPart = raw.substring(0, separator).trim();
                Long parsed = parseSequence(raw.substring(separator + 1).trim());
                if (!epochPart.isEmpty() && parsed != null) {
                    epochFromId = epochPart;
                    sequence = parsed;
                } else {
                    Long legacy = parseSequence(raw);
                    sequence = legacy == null ? 0L : legacy;
                }
            } else {
                Long parsed = parseSequence(raw);
                sequence = parsed == null ? 0L : parsed;
            }
        }
        String epoch = headerEpoch == null || headerEpoch.isEmpty() ? epochFromId : headerEpoch;
        return new StreamCursor(epoch, sequence);
    }

    /** Parses a Last-Event-ID without a separate epoch header. */
    public static StreamCursor parseLastEventId(String lastEventId) {
        return parseLastEventId(lastEventId, null);
    }

    /** Parses a non-negative sequence, returning {@code null} for malformed or negative input. */
    private static Long parseSequence(String value) {
        try {
            long parsed = Long.parseLong(value);
            return parsed >= 0L ? parsed : null;
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    /**
     * Bridges a run using the default mapper and default suspension completion policy.
     *
     * <p>Suspension completes the HTTP response by default so no long-lived suspended connection
     * keeps any writer resource; callers that intentionally follow a resumed run over one response
     * can pass {@code completeOnSuspend=false} to the explicit overload.
     */
    public SseEmitter bridge(AgentRun run, long afterSequence, Duration timeout) {
        return bridge(
                run,
                afterSequence,
                null,
                timeout,
                defaultObjectMapper,
                DEFAULT_COMPLETE_ON_SUSPEND);
    }

    /** Bridges a run with the default mapper and an explicit suspension completion policy. */
    public SseEmitter bridge(
            AgentRun run, long afterSequence, Duration timeout, boolean completeOnSuspend) {
        return bridge(
                run,
                afterSequence,
                null,
                timeout,
                defaultObjectMapper,
                completeOnSuspend);
    }

    /** Bridges a run using an explicit mapper and the default suspension completion policy. */
    public SseEmitter bridge(
            AgentRun run, long afterSequence, Duration timeout, ObjectMapper objectMapper) {
        return bridge(
                run,
                afterSequence,
                null,
                timeout,
                objectMapper,
                DEFAULT_COMPLETE_ON_SUSPEND);
    }

    /**
     * Creates an SSE response, replays events after {@code afterSequence}, and then follows live events.
     *
     * <p>The subscription replays retained history itself; the sequence high-water mark removes the
     * resulting duplicates while the connection ingest monitor closes the history/subscribe race. All
     * writes happen on an on-demand drain virtual thread that exits immediately when the outbound
     * queue empties, so one blocked client never blocks another and idle connections retain no parked
     * writer. When {@code completeOnSuspend} is enabled, a delivered {@code run_suspended} event is
     * followed by an orderly response completion, releasing the HTTP connection while the suspended
     * run keeps its durable identity so a later request can reconnect from the suspension sequence.
     *
     * @param run background run to observe, never owned or cancelled by this connection
     * @param afterSequence last sequence received by the client, or zero for a new subscription
     * @param timeout maximum response lifetime; zero requests an immediate timeout
     * @param objectMapper mapper used for the flat event DTO
     * @param completeOnSuspend whether to complete this response after emitting {@code run_suspended}
     * @return the Spring MVC emitter to return from a controller
     */
    public SseEmitter bridge(
            AgentRun run,
            long afterSequence,
            Duration timeout,
            ObjectMapper objectMapper,
            boolean completeOnSuspend) {
        return bridge(run, afterSequence, null, timeout, objectMapper, completeOnSuspend);
    }

    /** Bridges a run with an explicit previous stream epoch for epoch-aware replay filtering. */
    public SseEmitter bridge(
            AgentRun run, long afterSequence, String afterEpoch, Duration timeout) {
        return bridge(
                run,
                afterSequence,
                afterEpoch,
                timeout,
                defaultObjectMapper,
                DEFAULT_COMPLETE_ON_SUSPEND);
    }

    /** Bridges a run with an explicit previous epoch and suspension completion policy. */
    public SseEmitter bridge(
            AgentRun run,
            long afterSequence,
            String afterEpoch,
            Duration timeout,
            boolean completeOnSuspend) {
        return bridge(
                run,
                afterSequence,
                afterEpoch,
                timeout,
                defaultObjectMapper,
                completeOnSuspend);
    }

    /** Bridges a run with an explicit previous epoch and mapper. */
    public SseEmitter bridge(
            AgentRun run,
            long afterSequence,
            String afterEpoch,
            Duration timeout,
            ObjectMapper objectMapper) {
        return bridge(
                run,
                afterSequence,
                afterEpoch,
                timeout,
                objectMapper,
                DEFAULT_COMPLETE_ON_SUSPEND);
    }

    /** Alternate argument order for callers that place the epoch before the sequence. */
    public SseEmitter bridge(
            AgentRun run, String afterEpoch, long afterSequence, Duration timeout) {
        return bridge(run, afterSequence, afterEpoch, timeout);
    }

    /**
     * Creates an epoch-aware SSE response for one background run.
     *
     * <p>When {@code afterEpoch} is non-null and differs from this bridge's current stream epoch,
     * the supplied sequence belongs to an older stream and is ignored: replay resets to sequence
     * zero and the first replayed frame carries explicit stream-reset metadata. For matching or
     * legacy cursors, evicted history is reported through a {@code stream_gap} frame before
     * retained events are replayed.
     */
    public SseEmitter bridge(
            AgentRun run,
            long afterSequence,
            String afterEpoch,
            Duration timeout,
            ObjectMapper objectMapper,
            boolean completeOnSuspend) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(objectMapper, "objectMapper");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative");
        }
        if (ownerClosed.get()) {
            throw new IllegalStateException("AgentSseBridge is closed");
        }

        SseEmitter emitter = createEmitter(timeout);
        Bridge bridge = new Bridge(
                run,
                emitter,
                Math.max(0L, afterSequence),
                afterEpoch,
                timeout,
                new AgentEventSerializer(objectMapper),
                completeOnSuspend);
        bridges.add(bridge);
        if (ownerClosed.get()) {
            bridge.closeFromOwner();
            throw new IllegalStateException("AgentSseBridge is closed");
        }
        emitter.onCompletion(bridge::clientDisconnected);
        emitter.onTimeout(bridge::timeout);
        emitter.onError(bridge::clientError);
        bridge.start();
        return emitter;
    }

    /** Bridges a run using a raw Last-Event-ID value with the default mapper and suspension policy. */
    public SseEmitter bridge(AgentRun run, String lastEventId, Duration timeout) {
        return bridgeFromLastEventId(
                run,
                lastEventId,
                null,
                timeout,
                defaultObjectMapper,
                DEFAULT_COMPLETE_ON_SUSPEND);
    }

    /** Bridges a run using Last-Event-ID plus an optional X-Ja-Stream-Epoch header. */
    public SseEmitter bridge(
            AgentRun run, String lastEventId, String streamEpochHeader, Duration timeout) {
        return bridgeFromLastEventId(
                run,
                lastEventId,
                streamEpochHeader,
                timeout,
                defaultObjectMapper,
                DEFAULT_COMPLETE_ON_SUSPEND);
    }

    /** Bridges a run using Last-Event-ID, epoch header, and an explicit mapper. */
    public SseEmitter bridge(
            AgentRun run,
            String lastEventId,
            String streamEpochHeader,
            Duration timeout,
            ObjectMapper objectMapper) {
        return bridgeFromLastEventId(
                run,
                lastEventId,
                streamEpochHeader,
                timeout,
                objectMapper,
                DEFAULT_COMPLETE_ON_SUSPEND);
    }

    /** Bridges a run using Last-Event-ID, epoch header, mapper, and suspension policy. */
    public SseEmitter bridge(
            AgentRun run,
            String lastEventId,
            String streamEpochHeader,
            Duration timeout,
            ObjectMapper objectMapper,
            boolean completeOnSuspend) {
        return bridgeFromLastEventId(
                run,
                lastEventId,
                streamEpochHeader,
                timeout,
                objectMapper,
                completeOnSuspend);
    }

    /** Parses the raw reconnect headers and delegates to the epoch-aware bridge overload. */
    private SseEmitter bridgeFromLastEventId(
            AgentRun run,
            String lastEventId,
            String streamEpochHeader,
            Duration timeout,
            ObjectMapper objectMapper,
            boolean completeOnSuspend) {
        StreamCursor cursor = parseLastEventId(lastEventId, streamEpochHeader);
        return bridge(
                run,
                cursor.afterSequence(),
                cursor.streamEpoch(),
                timeout,
                objectMapper,
                completeOnSuspend);
    }

    /** Creates the emitter; subclasses can supply a recording emitter for transport-level tests. */
    protected SseEmitter createEmitter(Duration timeout) {
        return new SseEmitter(saturatedMillis(timeout));
    }

    /** Returns the number of live connections still registered with this bridge. */
    int activeConnectionCount() {
        return bridges.size();
    }

    /** Returns how many drain virtual threads have not finished yet, for lifecycle tests. */
    int activeWriterThreadCount() {
        return createdWriterThreads.get() - finishedWriterThreads.get();
    }

    /** Returns how many drain virtual threads were created so tests can assert on-demand draining. */
    int createdWriterThreadCount() {
        return createdWriterThreads.get();
    }

    /** Returns how many drain virtual threads have finished so tests can assert cleanup. */
    int finishedWriterThreadCount() {
        return finishedWriterThreads.get();
    }

    /** Returns how many replay virtual threads have finished so tests can assert cleanup. */
    int finishedReplayThreadCount() {
        return finishedReplayThreads.get();
    }

    /** Returns how many replay virtual threads have not finished yet, for lifecycle tests. */
    int activeReplayThreadCount() {
        return createdReplayThreads.get() - finishedReplayThreads.get();
    }

    /**
     * Stops every connection-owned resource without cancelling any background run.
     *
     * <p>The scheduler and all subscriptions are released; active emitters are completed so servlet
     * containers do not retain abandoned asynchronous requests.
     */
    @Override
    public void close() {
        if (!ownerClosed.compareAndSet(false, true)) {
            return;
        }
        bridges.forEach(Bridge::closeFromOwner);
        bridges.clear();
        scheduler.shutdownNow();
    }

    /** Starts a named daemon-like virtual thread owned by one connection. */
    private static Thread startVirtualThread(String name, Runnable task) {
        return Thread.ofVirtual().name(name).start(task);
    }

    /**
     * Starts a tracked virtual thread so lifecycle tests can prove every created worker exits.
     *
     * <p>The created counter is incremented before starting and rolled back if startup fails; the
     * finished counter runs in a finally block so a closed connection can never hide a live worker.
     */
    private static Thread startTrackedVirtualThread(
            String name,
            AtomicInteger created,
            AtomicInteger finished,
            Runnable task) {
        created.incrementAndGet();
        try {
            return startVirtualThread(name, () -> {
                try {
                    task.run();
                } finally {
                    finished.incrementAndGet();
                }
            });
        } catch (RuntimeException | Error error) {
            finished.incrementAndGet();
            throw error;
        }
    }

    /** Converts very large durations without allowing arithmetic overflow to escape a connection. */
    private static long saturatedMillis(Duration value) {
        try {
            return value.toMillis();
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    /** Validates a positive heartbeat duration before it reaches the scheduler. */
    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /** Outbound frames serialized on demand by one connection's drain worker. */
    private sealed interface OutboundFrame
            permits EventFrame, StreamGapFrame, HeartbeatFrame, CompleteFrame {
    }

    /** One sequenced event waiting for the connection drain worker. */
    private record EventFrame(SequencedEvent<AgentEvent> event) implements OutboundFrame {
    }

    /** Explicit same-epoch history-gap notice emitted before retained replay events. */
    private record StreamGapFrame(
            long requestedAfterSequence,
            long earliestAvailableSequence,
            String streamEpoch,
            String reason) implements OutboundFrame {
    }

    /** Marker requesting an SSE keep-alive comment without changing the event sequence. */
    private enum HeartbeatFrame implements OutboundFrame {
        INSTANCE
    }

    /** Marker requesting normal completion only after all earlier frames were written. */
    private enum CompleteFrame implements OutboundFrame {
        INSTANCE
    }

    /**
     * One connection's subscription, sequence high-water mark, bounded outbound queue, and resources.
     *
     * @author kongweiguang
     */
    private final class Bridge {
        private final long connectionId;
        private final AgentRun run;
        private final SseEmitter emitter;
        private final long requestedAfterSequence;
        private final String requestedAfterEpoch;
        private final boolean epochReset;
        private final Duration timeout;
        private final AgentEventSerializer serializer;
        private final boolean completeOnSuspend;
        private final Object ingestLock = new Object();
        private final Object lifecycleLock = new Object();
        private final BlockingQueue<OutboundFrame> outbound = new ArrayBlockingQueue<>(SEND_QUEUE_CAPACITY);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean draining = new AtomicBoolean();
        private final AtomicReference<Thread> drainThread = new AtomicReference<>();
        private final AtomicReference<AutoCloseable> subscription = new AtomicReference<>();

        private volatile ScheduledFuture<?> heartbeatFuture;
        private volatile ScheduledFuture<?> timeoutFuture;
        private volatile Thread replayThread;
        private volatile boolean terminalEvent;
        private long lastSequence;
        private boolean streamResetNoticePending;

        /** Captures only connection state; the run remains independently owned by its session. */
        private Bridge(
                AgentRun run,
                SseEmitter emitter,
                long afterSequence,
                String afterEpoch,
                Duration timeout,
                AgentEventSerializer serializer,
                boolean completeOnSuspend) {
            connectionId = CONNECTION_IDS.incrementAndGet();
            this.run = run;
            this.emitter = emitter;
            this.requestedAfterSequence = afterSequence;
            this.requestedAfterEpoch =
                    afterEpoch == null || afterEpoch.isBlank() ? null : afterEpoch;
            this.epochReset = requestedAfterEpoch != null
                    && !requestedAfterEpoch.equals(streamEpoch);
            this.timeout = timeout;
            this.serializer = serializer;
            this.completeOnSuspend = completeOnSuspend;
            this.lastSequence = epochReset ? 0L : requestedAfterSequence;
            this.streamResetNoticePending = epochReset;
        }

        /**
         * Starts lightweight timers and asynchronous replay for this connection.
         *
         * <p>No persistent writer is started here. Drain workers are created on demand when a frame
         * is queued and exit as soon as the queue empties, so idle and suspended connections keep
         * zero parked writer threads.
         */
        private void start() {
            AutoCloseable danglingSubscription = null;
            Throwable startFailure = null;
            synchronized (lifecycleLock) {
                if (closed.get()) {
                    return;
                }
                try {
                    scheduleLocked();
                    replayThread = startTrackedVirtualThread(
                            "ja-sse-replay-" + connectionId,
                            createdReplayThreads,
                            finishedReplayThreads,
                            this::startSubscription);
                } catch (RuntimeException | Error error) {
                    closed.set(true);
                    danglingSubscription = releaseResourcesLocked();
                    startFailure = error;
                }
            }
            if (startFailure != null) {
                closeSubscription(danglingSubscription);
                completeEmitterWithError(startFailure);
            }
        }

        /** Installs heartbeat and lifetime callbacks while the lifecycle lock excludes cleanup races. */
        private void scheduleLocked() {
            long heartbeatMillis = Math.max(1L, saturatedMillis(heartbeatInterval));
            heartbeatFuture = scheduler.scheduleWithFixedDelay(
                    this::heartbeat, heartbeatMillis, heartbeatMillis, TimeUnit.MILLISECONDS);
            timeoutFuture = scheduler.schedule(
                    this::timeout, Math.max(0L, saturatedMillis(timeout)), TimeUnit.MILLISECONDS);
        }

        /**
         * Replays a stable history snapshot and subscribes while holding the connection ingest lock.
         *
         * <p>Epoch mismatch is evaluated before sequence filtering so an old cursor sequence can
         * never suppress events of a restarted stream. A same-epoch cursor older than the earliest
         * retained event queues an explicit gap notice ahead of the retained replay events.
         */
        private void startSubscription() {
            try {
                synchronized (ingestLock) {
                    if (closed.get()) {
                        return;
                    }
                    List<SequencedEvent<AgentEvent>> retained = run.events().historySince(0L)
                            .stream()
                            .sorted(Comparator.comparingLong(SequencedEvent::sequence))
                            .toList();
                    if (!epochReset
                            && requestedAfterSequence > 0L
                            && !retained.isEmpty()) {
                        long earliestAvailable = retained.getFirst().sequence();
                        if (requestedAfterSequence < earliestAvailable - 1L) {
                            if (!enqueueReplayGapLocked(
                                    requestedAfterSequence,
                                    earliestAvailable,
                                    "history_evicted")) {
                                return;
                            }
                        }
                    }
                    long effectiveAfterSequence = epochReset ? 0L : requestedAfterSequence;
                    for (SequencedEvent<AgentEvent> event : retained) {
                        if (event.sequence() <= effectiveAfterSequence) {
                            continue;
                        }
                        if (!enqueueReplayEventLocked(event)) {
                            return;
                        }
                    }
                    if (closed.get()) {
                        return;
                    }
                    AutoCloseable newSubscription = run.events().subscribe(new EventSubscriber<>() {
                        @Override
                        public void onEvent(SequencedEvent<AgentEvent> event) {
                            Bridge.this.onEvent(event);
                        }

                        @Override
                        public void onError(Throwable error) {
                            Bridge.this.onStreamError(error);
                        }

                        @Override
                        public void onComplete() {
                            requestStreamCompletion();
                        }
                    });
                    subscription.set(newSubscription);
                    if (closed.get() && subscription.compareAndSet(newSubscription, null)) {
                        closeSubscription(newSubscription);
                    }
                }
            } catch (Exception error) {
                fail(error);
            }
        }

        /** Queues an explicit history-gap frame ahead of retained replay events. */
        private boolean enqueueReplayGapLocked(
                long requested, long earliestAvailable, String reason) {
            OutboundFrame frame = new StreamGapFrame(
                    requested, earliestAvailable, streamEpoch, reason);
            while (!closed.get()) {
                try {
                    if (outbound.offer(frame, 100L, TimeUnit.MILLISECONDS)) {
                        scheduleDrain();
                        return true;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }

        /** Applies backpressure only to the replay thread while preserving deduplication and ordering. */
        private boolean enqueueReplayEventLocked(SequencedEvent<AgentEvent> event) {
            if (isTerminal(event.event())) {
                terminalEvent = true;
            }
            if (closed.get() || event.sequence() <= lastSequence) {
                return !closed.get();
            }
            OutboundFrame frame = new EventFrame(event);
            while (!closed.get()) {
                try {
                    if (outbound.offer(frame, 100L, TimeUnit.MILLISECONDS)) {
                        lastSequence = event.sequence();
                        if (shouldCompleteOnSuspend(event.event())) {
                            return enqueueReplayCompletionLocked();
                        }
                        scheduleDrain();
                        return true;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }

        /** Queues orderly completion behind an already offered suspension frame during replay. */
        private boolean enqueueReplayCompletionLocked() {
            while (!closed.get()) {
                try {
                    if (outbound.offer(CompleteFrame.INSTANCE, 100L, TimeUnit.MILLISECONDS)) {
                        scheduleDrain();
                        return false;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }

        /** Enqueues one live event without ever blocking the run's publisher thread. */
        private void onEvent(SequencedEvent<AgentEvent> event) {
            boolean slowConsumer = false;
            boolean needsDrain = false;
            synchronized (ingestLock) {
                if (closed.get()) {
                    return;
                }
                if (isTerminal(event.event())) {
                    terminalEvent = true;
                }
                if (event.sequence() <= lastSequence) {
                    return;
                }
                if (outbound.offer(new EventFrame(event))) {
                    lastSequence = event.sequence();
                    if (shouldCompleteOnSuspend(event.event())) {
                        if (outbound.offer(CompleteFrame.INSTANCE)) {
                            needsDrain = true;
                        } else {
                            slowConsumer = true;
                        }
                    } else {
                        needsDrain = true;
                    }
                } else {
                    slowConsumer = true;
                }
            }
            if (slowConsumer) {
                closeForSlowConsumer();
            } else if (needsDrain) {
                scheduleDrain();
            }
        }

        /** Returns whether this connection should end right after delivering a suspension event. */
        private boolean shouldCompleteOnSuspend(AgentEvent event) {
            return completeOnSuspend && event instanceof AgentEvent.RunSuspended;
        }

        /** Requests completion behind already queued frames so terminal events are still flushed. */
        private void requestStreamCompletion() {
            if (closed.get()) {
                return;
            }
            if (outbound.offer(CompleteFrame.INSTANCE)) {
                scheduleDrain();
            } else {
                closeForSlowConsumer();
            }
        }

        /**
         * Schedules one non-blocking drain worker when this connection has queued frames.
         *
         * <p>The atomic draining flag guarantees at most one writer per connection and exits as soon
         * as the queue empties, so no dedicated thread remains blocked in {@code take()}. Creation is
         * serialized with close under the lifecycle lock to avoid starting a worker after cleanup.
         */
        private void scheduleDrain() {
            if (closed.get()) {
                return;
            }
            Throwable startFailure = null;
            synchronized (lifecycleLock) {
                if (closed.get() || !draining.compareAndSet(false, true)) {
                    return;
                }
                try {
                    startTrackedVirtualThread(
                            "ja-sse-writer-" + connectionId,
                            createdWriterThreads,
                            finishedWriterThreads,
                            this::drainLoop);
                } catch (RuntimeException | Error error) {
                    draining.set(false);
                    startFailure = error;
                }
            }
            if (startFailure != null) {
                fail(startFailure);
            }
        }

        /**
         * Drains queued frames until the queue is empty, the connection closes, or completion wins.
         *
         * <p>The drain worker never waits on an empty queue. It releases ownership and exits
         * immediately so suspended or idle connections retain zero blocked writer threads; a final
         * queue recheck closes the lost-wakeup window against a concurrent enqueue.
         */
        private void drainLoop() {
            Thread current = Thread.currentThread();
            drainThread.set(current);
            boolean ownsDrain = true;
            try {
                if (closed.get()) {
                    return;
                }
                while (!closed.get() && !current.isInterrupted()) {
                    OutboundFrame frame = outbound.poll();
                    if (frame == null) {
                        drainThread.compareAndSet(current, null);
                        draining.set(false);
                        ownsDrain = false;
                        if (!closed.get()
                                && !outbound.isEmpty()
                                && draining.compareAndSet(false, true)) {
                            drainThread.set(current);
                            ownsDrain = true;
                            continue;
                        }
                        return;
                    }
                    if (closed.get()) {
                        return;
                    }
                    if (frame instanceof EventFrame eventFrame) {
                        sendEvent(eventFrame.event());
                    } else if (frame instanceof StreamGapFrame gapFrame) {
                        sendStreamGap(gapFrame);
                    } else if (frame == HeartbeatFrame.INSTANCE) {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                    } else if (frame == CompleteFrame.INSTANCE) {
                        finishNormally();
                        return;
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Throwable error) {
                fail(error);
            } finally {
                drainThread.compareAndSet(current, null);
                if (ownsDrain) {
                    draining.set(false);
                }
            }
        }

        /** Serializes and sends one event with the bridge stream epoch after all prior frames. */
        private void sendEvent(SequencedEvent<AgentEvent> event) throws Exception {
            String json;
            if (streamResetNoticePending) {
                json = serializer.serializeStreamReset(
                        event, streamEpoch, requestedAfterEpoch, requestedAfterSequence);
                streamResetNoticePending = false;
            } else {
                json = serializer.serialize(event, streamEpoch);
            }
            emitter.send(SseEmitter.event()
                    .id(Long.toString(event.sequence()))
                    .name(AgentEventSerializer.eventName(event.event()))
                    .data(json, MediaType.APPLICATION_JSON));
        }

        /** Sends an explicit history-gap notice without advancing the client's event sequence. */
        private void sendStreamGap(StreamGapFrame gap) throws Exception {
            String json = serializer.serializeStreamGap(
                    gap.requestedAfterSequence(),
                    gap.earliestAvailableSequence(),
                    gap.streamEpoch(),
                    gap.reason());
            emitter.send(SseEmitter.event()
                    .name("stream_gap")
                    .data(json, MediaType.APPLICATION_JSON));
        }

        /** Completes the response after a terminal stream notification, retaining run failure as data. */
        private void onStreamError(Throwable error) {
            if (terminalEvent) {
                requestStreamCompletion();
            } else {
                fail(error);
            }
        }

        /** Non-blocking scheduler callback offering only a heartbeat frame to this connection queue. */
        private void heartbeat() {
            if (closed.get()) {
                return;
            }
            if (outbound.offer(HeartbeatFrame.INSTANCE)) {
                scheduleDrain();
            } else {
                closeForSlowConsumer();
            }
        }

        /** Handles either container or scheduler timeout as a connection-only lifecycle event. */
        private void timeout() {
            if (closeConnection()) {
                completeEmitter();
            }
        }

        /** Handles a container completion callback without completing the emitter a second time. */
        private void clientDisconnected() {
            closeConnection();
        }

        /** Handles a container error callback without recursively completing the failed response. */
        private void clientError(Throwable error) {
            clientDisconnected();
        }

        /** Finishes normally on the drain worker only after all queued frames have been written. */
        private void finishNormally() {
            if (closeConnection()) {
                completeEmitter();
            }
        }

        /** Releases only this connection and reports a transport/serialization failure to its client. */
        private void fail(Throwable error) {
            if (closeConnection()) {
                completeEmitterWithError(error);
            }
        }

        /** Isolates one connection whose bounded send queue can no longer accept frames. */
        private void closeForSlowConsumer() {
            if (closeConnection()) {
                completeEmitterWithError(new SlowSubscriberException(
                        "SSE connection " + connectionId + " exceeded send queue capacity "
                                + SEND_QUEUE_CAPACITY));
            }
        }

        /** Closes this connection when the owning bridge shuts down. */
        private void closeFromOwner() {
            clientDisconnected();
            completeEmitter();
        }

        /**
         * Closes this connection once and releases every owned resource.
         *
         * <p>The subscription handle is detached under the lifecycle lock but closed outside it, so
         * an unsubscribe cannot deadlock against an ingest callback that is opening or closing the
         * connection at the same time.
         */
        private boolean closeConnection() {
            AutoCloseable current;
            synchronized (lifecycleLock) {
                if (!closed.compareAndSet(false, true)) {
                    return false;
                }
                current = releaseResourcesLocked();
            }
            closeSubscription(current);
            return true;
        }

        /**
         * Cancels scheduled work, interrupts any active workers, and unregisters the connection.
         *
         * <p>Callers must hold {@link #lifecycleLock}. The outbound queue is cleared without a
         * blocking sentinel because drain workers poll on demand and never park on the queue.
         */
        private AutoCloseable releaseResourcesLocked() {
            ScheduledFuture<?> heartbeat = heartbeatFuture;
            heartbeatFuture = null;
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            ScheduledFuture<?> timeoutTask = timeoutFuture;
            timeoutFuture = null;
            if (timeoutTask != null) {
                timeoutTask.cancel(false);
            }
            Thread writer = drainThread.getAndSet(null);
            if (writer != null && writer != Thread.currentThread()) {
                writer.interrupt();
            }
            Thread replay = replayThread;
            replayThread = null;
            outbound.clear();
            if (replay != null) {
                replay.interrupt();
            }
            bridges.remove(this);
            return subscription.getAndSet(null);
        }

        /** Closes a subscription handle while containing cleanup failures from a disconnected client. */
        private void closeSubscription(AutoCloseable current) {
            if (current == null) {
                return;
            }
            try {
                current.close();
            } catch (Exception ignored) {
                // The connection is already gone; there is no run resource to cancel here.
            }
        }

        /** Completes the emitter while containing container races during disconnect. */
        private void completeEmitter() {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // Container completion and client disconnect may race; both leave the run untouched.
            }
        }

        /** Completes exceptionally while containing container races during disconnect. */
        private void completeEmitterWithError(Throwable error) {
            try {
                emitter.completeWithError(error);
            } catch (RuntimeException ignored) {
                // The servlet container may already have completed the disconnected response.
            }
        }

        /** Returns whether an event is a terminal run event for orderly SSE completion. */
        private static boolean isTerminal(AgentEvent event) {
            return event instanceof AgentEvent.RunCompleted || event instanceof AgentEvent.RunFailed;
        }
    }
}
