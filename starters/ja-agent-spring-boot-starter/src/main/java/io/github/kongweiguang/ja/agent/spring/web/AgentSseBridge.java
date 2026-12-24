/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.web;

import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.delivery.DeliverySubscription;
import io.github.kongweiguang.ja.agent.delivery.EventSink;
import io.github.kongweiguang.ja.agent.delivery.WireFrame;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunKey;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Thin Spring MVC {@link SseEmitter} adapter over the shared core {@link EventDelivery} engine.
 *
 * <p>All serialization, redaction, dual-cursor parsing, journal replay, live deduplication, gap
 * signaling, heartbeats, and virtual-thread draining live strictly in {@code ja-agent-core}. Client
 * disconnects, timeouts, errors, and bridge shutdown close only the {@link DeliverySubscription}
 * and never cancel the underlying background run.
 *
 * @author kongweiguang
 */
@ConditionalOnClass(SseEmitter.class)
public class AgentSseBridge implements AutoCloseable {
    /** Default keep-alive heartbeat interval matching {@code RuntimeSettings} defaults. */
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15L);
    /** Default maximum SSE subscription lifetime matching {@code RuntimeSettings} defaults. */
    public static final Duration DEFAULT_MAX_TIMEOUT = Duration.ofMinutes(10L);

    private final EventDelivery eventDelivery;
    private final Duration heartbeatInterval;
    private final Duration maxTimeout;
    private final Set<SseSinkAdapter> activeSinks = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Creates a bridge using the shared delivery engine and default heartbeat and max timeout. */
    public AgentSseBridge(EventDelivery eventDelivery) {
        this(eventDelivery, DEFAULT_HEARTBEAT_INTERVAL, DEFAULT_MAX_TIMEOUT);
    }

    /** Creates a bridge using the shared delivery engine and an explicit heartbeat interval. */
    public AgentSseBridge(EventDelivery eventDelivery, Duration heartbeatInterval) {
        this(eventDelivery, heartbeatInterval, DEFAULT_MAX_TIMEOUT);
    }

    /**
     * Creates a bridge enforcing both heartbeat cadence and an upper bound clamping every
     * caller-supplied subscription timeout.
     */
    public AgentSseBridge(
            EventDelivery eventDelivery, Duration heartbeatInterval, Duration maxTimeout) {
        this.eventDelivery = Objects.requireNonNull(eventDelivery, "eventDelivery");
        this.heartbeatInterval = requirePositive(heartbeatInterval, "heartbeatInterval");
        this.maxTimeout = requirePositive(maxTimeout, "maxTimeout");
    }

    /** Returns the core delivery engine backing every connection created by this bridge. */
    public EventDelivery delivery() {
        return eventDelivery;
    }

    /** Returns the configured heartbeat interval passed to every subscription. */
    public Duration heartbeatInterval() {
        return heartbeatInterval;
    }

    /** Returns the upper bound applied to every caller-requested stream timeout. */
    public Duration maxTimeout() {
        return maxTimeout;
    }

    /** Returns the live-channel stream epoch stamped by the underlying delivery engine. */
    public long streamEpoch() {
        return eventDelivery.streamEpoch();
    }

    /**
     * Bridges a run identified by {@code runKey}, parsing {@code Last-Event-ID} via
     * {@link EventDelivery#parseCursor(String)}.
     */
    public SseEmitter bridge(RunKey runKey, String lastEventId, Duration timeout) {
        return bridge(runKey, EventDelivery.parseCursor(lastEventId), timeout);
    }

    /**
     * Bridges an {@link AgentRun}, parsing {@code Last-Event-ID} via
     * {@link EventDelivery#parseCursor(String)}.
     */
    public SseEmitter bridge(AgentRun<?> run, String lastEventId, Duration timeout) {
        Objects.requireNonNull(run, "run");
        return bridge(run.runKey(), EventDelivery.parseCursor(lastEventId), timeout);
    }

    /**
     * Opens an isolated {@link EventDelivery} subscription backed by a Spring MVC
     * {@link SseEmitter}.
     *
     * <p>Disconnect, timeout, and error callbacks are registered before opening delivery so a race
     * with an immediate container disconnect still closes the subscription cleanly without touching
     * the run.
     */
    public SseEmitter bridge(RunKey runKey, DeliveryCursor cursor, Duration timeout) {
        Objects.requireNonNull(runKey, "runKey");
        requirePositive(timeout, "timeout");
        if (closed.get()) {
            throw new IllegalStateException("AgentSseBridge is closed");
        }

        Duration effectiveTimeout = clampTimeout(timeout);
        SseEmitter emitter = createEmitter(effectiveTimeout);
        DeliveryCursor effectiveCursor = cursor == null ? DeliveryCursor.START : cursor;
        SseSinkAdapter sink = new SseSinkAdapter(emitter);
        activeSinks.add(sink);
        if (closed.get()) {
            sink.detach();
            throw new IllegalStateException("AgentSseBridge is closed");
        }
        emitter.onCompletion(sink::detach);
        emitter.onTimeout(() -> {
            sink.detach();
            emitter.complete();
        });
        emitter.onError(error -> sink.detach());

        try {
            DeliverySubscription subscription = eventDelivery.open(
                    runKey, effectiveCursor, sink, effectiveTimeout, heartbeatInterval);
            sink.attach(subscription);
        } catch (RuntimeException | Error error) {
            sink.detach();
            throw error;
        }
        return emitter;
    }

    /** Clamps caller-requested SSE lifetimes down to {@link #maxTimeout}. */
    private Duration clampTimeout(Duration requested) {
        return requested.compareTo(maxTimeout) > 0 ? maxTimeout : requested;
    }

    /** Creates the underlying emitter; subclasses may substitute a recording emitter in tests. */
    protected SseEmitter createEmitter(Duration timeout) {
        return new SseEmitter(saturatedMillis(timeout));
    }

    /** Returns the number of active transport subscriptions currently tracked by this bridge. */
    int activeConnectionCount() {
        return activeSinks.size();
    }

    /** Detaches every active subscription cleanly without cancelling any background run. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        activeSinks.forEach(SseSinkAdapter::detach);
        activeSinks.clear();
    }

    /** Rejects null, zero, or negative durations before delegating to {@link EventDelivery}. */
    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /** Converts very large durations without overflowing {@code SseEmitter}'s millisecond timeout. */
    private static long saturatedMillis(Duration value) {
        try {
            return value.toMillis();
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    /** Adapts one sequential {@link EventDelivery} subscription onto one {@link SseEmitter}. */
    private final class SseSinkAdapter implements EventSink {
        private final SseEmitter emitter;
        private final AtomicBoolean detached = new AtomicBoolean();
        private final AtomicReference<DeliverySubscription> subscription = new AtomicReference<>();

        private SseSinkAdapter(SseEmitter emitter) {
            this.emitter = emitter;
        }

        /** Binds the created subscription, immediately closing it if disconnect won the race. */
        private void attach(DeliverySubscription created) {
            if (!subscription.compareAndSet(null, created) || detached.get() || closed.get()) {
                created.close();
                detach();
            }
        }

        /** Maps one pre-encoded {@link WireFrame} directly onto Spring's SSE builder. */
        @Override
        public void send(WireFrame frame) throws IOException {
            if (detached.get()) {
                return;
            }
            SseEmitter.SseEventBuilder builder = SseEmitter.event()
                    .name(frame.event())
                    .data(frame.data(), MediaType.APPLICATION_JSON);
            if (frame.id() != null && !frame.id().isBlank()) {
                builder.id(frame.id());
            }
            if (frame.retryMs() > 0L) {
                builder.reconnectTime(frame.retryMs());
            }
            try {
                emitter.send(builder);
            } catch (IllegalStateException error) {
                detach();
                throw new IOException("SSE emitter is already completed", error);
            }
        }

        /** Completes the emitter at most once and releases only the local subscription. */
        @Override
        public void complete() {
            if (detach()) {
                emitter.complete();
            }
        }

        /** Terminates the emitter with the failure at most once and releases only the local subscription. */
        @Override
        public void fail(Throwable error) {
            if (detach()) {
                emitter.completeWithError(error);
            }
        }

        /** Idempotently unsubscribes from {@link EventDelivery} without cancelling the run. */
        private boolean detach() {
            if (!detached.compareAndSet(false, true)) {
                return false;
            }
            activeSinks.remove(this);
            DeliverySubscription active = subscription.getAndSet(null);
            if (active != null) {
                active.close();
            }
            return true;
        }
    }
}
