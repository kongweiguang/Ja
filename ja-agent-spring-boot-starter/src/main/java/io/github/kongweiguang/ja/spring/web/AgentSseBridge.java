/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Bridges one background {@link AgentRun} to a reconnectable Spring MVC SSE response.
 *
 * <p>A disconnected response owns only its subscription and scheduled callbacks. It never aborts or
 * cancels the underlying run, so a later request can replay retained history using Last-Event-ID.
 * Events and heartbeat frames are serialized through one per-connection lock.
 *
 * @author kongweiguang
 */
@ConditionalOnClass(SseEmitter.class)
public class AgentSseBridge implements AutoCloseable {
    private static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);

    private final ObjectMapper defaultObjectMapper;
    private final Duration heartbeatInterval;
    private final ScheduledExecutorService scheduler;
    private final Set<Bridge> bridges = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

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
            Thread thread = new Thread(runnable, "ja-sse-bridge-heartbeat");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Bridges a run using this bridge's default mapper. */
    public SseEmitter bridge(AgentRun run, long afterSequence, Duration timeout) {
        return bridge(run, afterSequence, timeout, defaultObjectMapper);
    }

    /**
     * Creates an SSE response, replays events after {@code afterSequence}, and then follows live events.
     *
     * <p>The subscription replays retained history itself; the sequence high-water mark removes the
     * resulting duplicates while the connection lock closes the history/subscribe race.
     *
     * @param run background run to observe, never owned or cancelled by this connection
     * @param afterSequence last sequence received by the client, or zero for a new subscription
     * @param timeout maximum response lifetime; zero requests an immediate timeout
     * @param objectMapper mapper used for the flat event DTO
     * @return the Spring MVC emitter to return from a controller
     */
    public SseEmitter bridge(
            AgentRun run, long afterSequence, Duration timeout, ObjectMapper objectMapper) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(timeout, "timeout");
        Objects.requireNonNull(objectMapper, "objectMapper");
        if (timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must not be negative");
        }
        if (closed.get()) {
            throw new IllegalStateException("AgentSseBridge is closed");
        }

        SseEmitter emitter = createEmitter(timeout);
        Bridge bridge = new Bridge(
                run, emitter, Math.max(0L, afterSequence), timeout, new AgentEventSerializer(objectMapper));
        bridges.add(bridge);
        if (closed.get()) {
            bridge.closeFromOwner();
            throw new IllegalStateException("AgentSseBridge is closed");
        }
        emitter.onCompletion(bridge::clientDisconnected);
        emitter.onTimeout(bridge::timeout);
        emitter.onError(bridge::clientError);
        bridge.schedule();
        try {
            Thread.startVirtualThread(bridge::start);
        } catch (RuntimeException error) {
            bridge.fail(error);
        }
        return emitter;
    }

    /** Creates the emitter; subclasses can supply a recording emitter for transport-level tests. */
    protected SseEmitter createEmitter(Duration timeout) {
        return new SseEmitter(saturatedMillis(timeout));
    }

    /**
     * Stops every connection-owned resource without cancelling any background run.
     *
     * <p>The scheduler and all subscriptions are released; active emitters are completed so servlet
     * containers do not retain abandoned asynchronous requests.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        bridges.forEach(Bridge::closeFromOwner);
        bridges.clear();
        scheduler.shutdownNow();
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

    /**
     * One connection's subscription, sequence high-water mark, and scheduled resources.
     *
     * @author kongweiguang
     */
    private final class Bridge {
        private final AgentRun run;
        private final SseEmitter emitter;
        private final long afterSequence;
        private final Duration timeout;
        private final AgentEventSerializer serializer;
        private final Object lock = new Object();
        private final AtomicBoolean done = new AtomicBoolean();

        private volatile AutoCloseable subscription;
        private volatile ScheduledFuture<?> heartbeatFuture;
        private volatile ScheduledFuture<?> timeoutFuture;
        private volatile boolean terminalEvent;
        private long lastSequence;

        /** Captures only connection state; the run remains independently owned by its session. */
        private Bridge(
                AgentRun run,
                SseEmitter emitter,
                long afterSequence,
                Duration timeout,
                AgentEventSerializer serializer) {
            this.run = run;
            this.emitter = emitter;
            this.afterSequence = afterSequence;
            this.timeout = timeout;
            this.serializer = serializer;
            lastSequence = afterSequence;
        }

        /** Starts heartbeat and lifetime callbacks before the asynchronous replay begins. */
        private void schedule() {
            if (done.get()) {
                return;
            }
            try {
                long heartbeatMillis = Math.max(1L, saturatedMillis(heartbeatInterval));
                heartbeatFuture = scheduler.scheduleWithFixedDelay(
                        this::heartbeat, heartbeatMillis, heartbeatMillis, TimeUnit.MILLISECONDS);
                if (done.get()) {
                    cleanupResources();
                    return;
                }
                timeoutFuture = scheduler.schedule(
                        this::timeout, Math.max(0L, saturatedMillis(timeout)), TimeUnit.MILLISECONDS);
                if (done.get()) {
                    // A container callback may have won while the futures were being installed.
                    cleanupResources();
                }
            } catch (RuntimeException error) {
                fail(error);
            }
        }

        /** Replays a stable history snapshot and subscribes while holding the connection lock. */
        private void start() {
            try {
                synchronized (lock) {
                    if (done.get()) {
                        return;
                    }
                    List<SequencedEvent<AgentEvent>> history = run.events().historySince(afterSequence)
                            .stream()
                            .sorted(Comparator.comparingLong(SequencedEvent::sequence))
                            .toList();
                    for (SequencedEvent<AgentEvent> event : history) {
                        sendLocked(event);
                    }
                    if (done.get()) {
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
                            completeNormally();
                        }
                    });
                    subscription = newSubscription;
                    if (done.get()) {
                        closeSubscription(newSubscription);
                    }
                }
            } catch (Exception error) {
                fail(error);
            }
        }

        /** Serializes and sends one event if its sequence is newer than the high-water mark. */
        private void sendLocked(SequencedEvent<AgentEvent> event) throws Exception {
            if (isTerminal(event.event())) {
                terminalEvent = true;
            }
            if (done.get() || event.sequence() <= lastSequence) {
                return;
            }
            String json = serializer.serialize(event);
            emitter.send(SseEmitter.event()
                    .id(Long.toString(event.sequence()))
                    .name(AgentEventSerializer.eventName(event.event()))
                    .data(json, MediaType.APPLICATION_JSON));
            lastSequence = event.sequence();
        }

        /** Handles one live callback without allowing a client failure to escape into the run. */
        private void onEvent(SequencedEvent<AgentEvent> event) {
            try {
                synchronized (lock) {
                    sendLocked(event);
                }
            } catch (Exception error) {
                fail(error);
            }
        }

        /** Completes the response after a terminal stream notification, retaining run failure as data. */
        private void onStreamError(Throwable error) {
            if (terminalEvent) {
                completeNormally();
            } else {
                fail(error);
            }
        }

        /** Sends a comment frame which does not alter the event sequence high-water mark. */
        private void heartbeat() {
            try {
                synchronized (lock) {
                    if (!done.get()) {
                        emitter.send(SseEmitter.event().comment("keep-alive"));
                    }
                }
            } catch (Exception error) {
                fail(error);
            }
        }

        /** Handles either container or scheduler timeout as a connection-only lifecycle event. */
        private void timeout() {
            if (done.compareAndSet(false, true)) {
                cleanupResources();
                completeEmitter();
            }
        }

        /** Handles a container completion callback without completing the emitter a second time. */
        private void clientDisconnected() {
            if (done.compareAndSet(false, true)) {
                cleanupResources();
            }
        }

        /** Handles a container error callback without recursively completing the failed response. */
        private void clientError(Throwable error) {
            clientDisconnected();
        }

        /** Completes normally after the run's terminal notification. */
        private void completeNormally() {
            if (done.compareAndSet(false, true)) {
                cleanupResources();
                completeEmitter();
            }
        }

        /** Releases only this connection and reports a transport/serialization failure to its client. */
        private void fail(Throwable error) {
            if (done.compareAndSet(false, true)) {
                cleanupResources();
                completeEmitterWithError(error);
            }
        }

        /** Closes this connection when the owning bridge shuts down. */
        private void closeFromOwner() {
            clientDisconnected();
            completeEmitter();
        }

        /** Cancels scheduled work and closes only the subscription handle, never the run stream. */
        private void cleanupResources() {
            ScheduledFuture<?> heartbeat = heartbeatFuture;
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            ScheduledFuture<?> timeout = timeoutFuture;
            if (timeout != null) {
                timeout.cancel(false);
            }
            AutoCloseable current = subscription;
            subscription = null;
            if (current != null) {
                closeSubscription(current);
            }
            bridges.remove(this);
        }

        /** Closes a subscription handle while containing cleanup failures from a disconnected client. */
        private void closeSubscription(AutoCloseable current) {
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
