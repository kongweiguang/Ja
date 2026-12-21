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
 * Every connection has its own bounded outbound queue and dedicated virtual-thread writer, while the
 * shared scheduler only performs non-blocking queue offers and lifecycle callbacks. A slow or blocked
 * client therefore cannot stall heartbeat, timeout, or cleanup for any other connection.
 *
 * @author kongweiguang
 */
@ConditionalOnClass(SseEmitter.class)
public class AgentSseBridge implements AutoCloseable {
    private static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    private static final int SEND_QUEUE_CAPACITY = 128;
    private static final AtomicLong CONNECTION_IDS = new AtomicLong();

    private final ObjectMapper defaultObjectMapper;
    private final Duration heartbeatInterval;
    private final ScheduledExecutorService scheduler;
    private final Set<Bridge> bridges = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean ownerClosed = new AtomicBoolean();
    private final AtomicInteger createdWriterThreads = new AtomicInteger();
    private final AtomicInteger finishedWriterThreads = new AtomicInteger();
    private final AtomicInteger createdReplayThreads = new AtomicInteger();
    private final AtomicInteger finishedReplayThreads = new AtomicInteger();

    /** Creates a bridge with a clean mapper and a fifteen-second heartbeat. */
    public AgentSseBridge() {
        this(new ObjectMapper(), DEFAULT_HEARTBEAT_INTERVAL);
    }

    /** Creates a bridge using the application's mapper for convenience overloads. */
    public AgentSseBridge(ObjectMapper defaultObjectMapper) {
        this(defaultObjectMapper, DEFAULT_HEARTBEAT_INTERVAL);
    }

    /** Creates a bridge with a custom heartbeat interval, useful for proxies and focused tests. */
    public AgentSseBridge(Duration heartbeatInterval) {
        this(new ObjectMapper(), heartbeatInterval);
    }

    /** Creates a bridge with explicit mapper and heartbeat settings. */
    public AgentSseBridge(ObjectMapper defaultObjectMapper, Duration heartbeatInterval) {
        this.defaultObjectMapper = Objects.requireNonNull(defaultObjectMapper, "defaultObjectMapper");
        this.heartbeatInterval = requirePositive(heartbeatInterval, "heartbeatInterval");
        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "ja-sse-bridge-scheduler");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Bridges a run using this bridge's default mapper without closing on suspension. */
    public SseEmitter bridge(AgentRun run, long afterSequence, Duration timeout) {
        return bridge(run, afterSequence, timeout, defaultObjectMapper, false);
    }

    /** Bridges a run with the default mapper and an explicit suspension completion policy. */
    public SseEmitter bridge(
            AgentRun run, long afterSequence, Duration timeout, boolean completeOnSuspend) {
        return bridge(run, afterSequence, timeout, defaultObjectMapper, completeOnSuspend);
    }

    /** Bridges a run using an explicit mapper without closing on suspension. */
    public SseEmitter bridge(
            AgentRun run, long afterSequence, Duration timeout, ObjectMapper objectMapper) {
        return bridge(run, afterSequence, timeout, objectMapper, false);
    }

    /**
     * Creates an SSE response, replays events after {@code afterSequence}, and then follows live events.
     *
     * <p>The subscription replays retained history itself; the sequence high-water mark removes the
     * resulting duplicates while the connection ingest monitor closes the history/subscribe race. All
     * writes happen on the connection's own virtual thread so one blocked client never blocks another.
     * When {@code completeOnSuspend} is enabled, a delivered {@code run_suspended} event is followed
     * by an orderly response completion, releasing the HTTP connection while the suspended run keeps
     * its durable identity so a later request can reconnect from the suspension sequence.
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

    /** Creates the emitter; subclasses can supply a recording emitter for transport-level tests. */
    protected SseEmitter createEmitter(Duration timeout) {
        return new SseEmitter(saturatedMillis(timeout));
    }

    /** Returns the number of live connections still registered with this bridge. */
    int activeConnectionCount() {
        return bridges.size();
    }

    /** Returns how many writer virtual threads have not finished yet, for lifecycle tests. */
    int activeWriterThreadCount() {
        return createdWriterThreads.get() - finishedWriterThreads.get();
    }

    /** Returns how many writer virtual threads were created so tests can assert zero creation. */
    int createdWriterThreadCount() {
        return createdWriterThreads.get();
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

    /** Outbound frames serialized by one connection's dedicated writer loop. */
    private sealed interface OutboundFrame
            permits EventFrame, HeartbeatFrame, CompleteFrame, CloseFrame {
    }

    /** One sequenced event waiting for the connection writer. */
    private record EventFrame(SequencedEvent<AgentEvent> event) implements OutboundFrame {
    }

    /** Marker requesting an SSE keep-alive comment without changing the event sequence. */
    private enum HeartbeatFrame implements OutboundFrame {
        INSTANCE
    }

    /** Marker requesting normal completion only after all earlier frames were written. */
    private enum CompleteFrame implements OutboundFrame {
        INSTANCE
    }

    /** Marker waking a blocked writer after its connection closes, even if the queue was empty. */
    private enum CloseFrame implements OutboundFrame {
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
        private final long afterSequence;
        private final Duration timeout;
        private final AgentEventSerializer serializer;
        private final boolean completeOnSuspend;
        private final Object ingestLock = new Object();
        private final Object lifecycleLock = new Object();
        private final BlockingQueue<OutboundFrame> outbound = new ArrayBlockingQueue<>(SEND_QUEUE_CAPACITY);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicReference<AutoCloseable> subscription = new AtomicReference<>();

        private volatile ScheduledFuture<?> heartbeatFuture;
        private volatile ScheduledFuture<?> timeoutFuture;
        private volatile Thread writerThread;
        private volatile Thread replayThread;
        private volatile boolean terminalEvent;
        private long lastSequence;

        /** Captures only connection state; the run remains independently owned by its session. */
        private Bridge(
                AgentRun run,
                SseEmitter emitter,
                long afterSequence,
                Duration timeout,
                AgentEventSerializer serializer,
                boolean completeOnSuspend) {
            connectionId = CONNECTION_IDS.incrementAndGet();
            this.run = run;
            this.emitter = emitter;
            this.afterSequence = afterSequence;
            this.timeout = timeout;
            this.serializer = serializer;
            this.completeOnSuspend = completeOnSuspend;
            lastSequence = afterSequence;
        }

        /**
         * Starts this connection's writer, lightweight timers, and asynchronous replay thread.
         *
         * <p>All creation happens under the same lifecycle lock used by {@link #closeConnection()},
         * so a close either wins first and prevents every worker from being created, or waits until
         * the references are published and then cancels, interrupts, and wakes them deterministically.
         */
        private void start() {
            AutoCloseable danglingSubscription = null;
            Throwable startFailure = null;
            synchronized (lifecycleLock) {
                if (closed.get()) {
                    return;
                }
                try {
                    writerThread = startTrackedVirtualThread(
                            "ja-sse-writer-" + connectionId,
                            createdWriterThreads,
                            finishedWriterThreads,
                            this::writeLoop);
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

        /** Replays a stable history snapshot and subscribes while holding the connection ingest lock. */
        private void startSubscription() {
            try {
                synchronized (ingestLock) {
                    if (closed.get()) {
                        return;
                    }
                    List<SequencedEvent<AgentEvent>> history = run.events().historySince(afterSequence)
                            .stream()
                            .sorted(Comparator.comparingLong(SequencedEvent::sequence))
                            .toList();
                    for (SequencedEvent<AgentEvent> event : history) {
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
            boolean completeAfterEvent = false;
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
                    completeAfterEvent = shouldCompleteOnSuspend(event.event());
                } else {
                    slowConsumer = true;
                }
            }
            if (slowConsumer) {
                closeForSlowConsumer();
            } else if (completeAfterEvent) {
                requestStreamCompletion();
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
            if (!outbound.offer(CompleteFrame.INSTANCE)) {
                closeForSlowConsumer();
            }
        }

        /** Serializes every frame on this connection's single writer virtual thread. */
        private void writeLoop() {
            try {
                while (!closed.get() && !Thread.currentThread().isInterrupted()) {
                    OutboundFrame frame = outbound.take();
                    if (closed.get() || frame == CloseFrame.INSTANCE) {
                        return;
                    }
                    if (frame instanceof EventFrame eventFrame) {
                        sendEvent(eventFrame.event());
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
            }
        }

        /** Serializes and sends one event on the connection writer after all prior frames. */
        private void sendEvent(SequencedEvent<AgentEvent> event) throws Exception {
            String json = serializer.serialize(event);
            emitter.send(SseEmitter.event()
                    .id(Long.toString(event.sequence()))
                    .name(AgentEventSerializer.eventName(event.event()))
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
            if (!outbound.offer(HeartbeatFrame.INSTANCE)) {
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

        /** Finishes normally on the writer only after all queued frames have been written. */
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
         * Cancels scheduled work, interrupts and wakes both workers, and unregisters the connection.
         *
         * <p>Callers must hold {@link #lifecycleLock}. A close sentinel is inserted after clearing
         * the queue so a writer blocked in {@code take()} always wakes even when no frames remain.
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
            Thread writer = writerThread;
            writerThread = null;
            Thread replay = replayThread;
            replayThread = null;
            outbound.clear();
            outbound.offer(CloseFrame.INSTANCE);
            if (writer != null) {
                writer.interrupt();
            }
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
