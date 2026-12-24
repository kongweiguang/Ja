/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.web;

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
import org.noear.solon.web.sse.SseEmitter;
import org.noear.solon.web.sse.SseEvent;

/**
 * Thin Solon {@link SseEmitter} adapter backed by core {@link EventDelivery}.
 *
 * <p>All serialization, redaction, cursor parsing, journal replay, live deduplication, gap frames,
 * heartbeats, and virtual-thread draining are owned by {@link EventDelivery}. Disconnect, timeout,
 * error, and container shutdown close only the {@link DeliverySubscription} and never cancel the
 * underlying background run.
 *
 * @author kongweiguang
 */
public class AgentSseBridge implements AutoCloseable {
    /** Default keep-alive interval between SSE heartbeat frames. */
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15L);
    /** Default maximum SSE subscription lifetime matching {@code RuntimeSettings} defaults. */
    public static final Duration DEFAULT_MAX_TIMEOUT = Duration.ofMinutes(10L);

    private final EventDelivery delivery;
    private final Duration heartbeatInterval;
    private final Duration maxTimeout;
    private final Set<DeliverySubscription> subscriptions = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Creates a bridge using the shared delivery engine, default heartbeat, and default max timeout. */
    public AgentSseBridge(EventDelivery delivery) {
        this(delivery, DEFAULT_HEARTBEAT_INTERVAL, DEFAULT_MAX_TIMEOUT);
    }

    /** Creates a bridge with an explicit positive heartbeat interval. */
    public AgentSseBridge(EventDelivery delivery, Duration heartbeatInterval) {
        this(delivery, heartbeatInterval, DEFAULT_MAX_TIMEOUT);
    }

    /**
     * Creates a bridge enforcing both heartbeat cadence and an upper bound clamping every
     * caller-supplied subscription timeout.
     */
    public AgentSseBridge(EventDelivery delivery, Duration heartbeatInterval, Duration maxTimeout) {
        this.delivery = Objects.requireNonNull(delivery, "delivery");
        this.heartbeatInterval = requirePositive(heartbeatInterval, "heartbeatInterval");
        this.maxTimeout = requirePositive(maxTimeout, "maxTimeout");
    }

    /** Returns the core delivery engine backing every connection created by this bridge. */
    public EventDelivery delivery() {
        return delivery;
    }

    /** Returns the heartbeat interval passed to each opened delivery subscription. */
    public Duration heartbeatInterval() {
        return heartbeatInterval;
    }

    /** Returns the upper bound applied to every caller-requested stream timeout. */
    public Duration maxTimeout() {
        return maxTimeout;
    }

    /** Returns the live-channel stream epoch stamped by the underlying delivery engine. */
    public long streamEpoch() {
        return delivery.streamEpoch();
    }

    /** Bridges a run identified by {@code runKey} using a raw {@code Last-Event-ID} header. */
    public SseEmitter bridge(RunKey runKey, String lastEventId, Duration timeout) {
        return bridge(runKey, EventDelivery.parseCursor(lastEventId), timeout);
    }

    /** Bridges an active {@link AgentRun} using a raw {@code Last-Event-ID} header. */
    public SseEmitter bridge(AgentRun<?> run, String lastEventId, Duration timeout) {
        Objects.requireNonNull(run, "run");
        return bridge(run.runKey(), EventDelivery.parseCursor(lastEventId), timeout);
    }

    /**
     * Bridges a run identified by {@code runKey} from an explicit dual-channel {@link DeliveryCursor}.
     *
     * <p>The returned emitter owns only its subscription; client disconnect, timeout, or transport
     * error detaches the observer while leaving the run unaffected.
     */
    public SseEmitter bridge(RunKey runKey, DeliveryCursor cursor, Duration timeout) {
        Objects.requireNonNull(runKey, "runKey");
        requirePositive(timeout, "timeout");
        if (closed.get()) {
            throw new IllegalStateException("AgentSseBridge is closed");
        }
        Duration effectiveTimeout = clampTimeout(timeout);
        SseEmitter emitter = createEmitter(effectiveTimeout);
        SseEmitterEventSink sink = new SseEmitterEventSink(emitter, subscriptions);
        emitter.onCompletion(sink::detach);
        emitter.onTimeout(sink::detach);
        emitter.onError(error -> sink.detach());

        DeliverySubscription subscription = delivery.open(
                runKey,
                cursor != null ? cursor : DeliveryCursor.START,
                sink,
                effectiveTimeout,
                heartbeatInterval);
        sink.attach(subscription);
        if (closed.get()) {
            sink.detach();
            throw new IllegalStateException("AgentSseBridge is closed");
        }
        return emitter;
    }

    /** Clamps caller-requested SSE lifetimes down to {@link #maxTimeout}. */
    private Duration clampTimeout(Duration requested) {
        return requested.compareTo(maxTimeout) > 0 ? maxTimeout : requested;
    }

    /** Creates the Solon emitter; subclasses may substitute a recording emitter in tests. */
    protected SseEmitter createEmitter(Duration timeout) {
        return new SseEmitter(saturatedMillis(timeout));
    }

    /** Returns the number of currently tracked active delivery subscriptions. */
    int activeConnectionCount() {
        return subscriptions.size();
    }

    /** Detaches every active observer subscription without cancelling any background run. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (DeliverySubscription subscription : Set.copyOf(subscriptions)) {
            subscription.close();
        }
        subscriptions.clear();
    }

    /** Converts large durations without throwing arithmetic overflow. */
    private static long saturatedMillis(Duration value) {
        try {
            return value.toMillis();
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    /** Rejects null, zero, or negative durations. */
    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return value;
    }

    /** Adapts core {@link WireFrame} writes and terminal signals onto one Solon {@link SseEmitter}. */
    private static final class SseEmitterEventSink implements EventSink {
        private final SseEmitter emitter;
        private final Set<DeliverySubscription> registry;
        private final AtomicBoolean finished = new AtomicBoolean();
        private final AtomicReference<DeliverySubscription> subscriptionRef = new AtomicReference<>();

        /** Captures the emitter and owning bridge registry for leak-free detachment. */
        private SseEmitterEventSink(SseEmitter emitter, Set<DeliverySubscription> registry) {
            this.emitter = emitter;
            this.registry = registry;
        }

        /** Binds the subscription handle, closing it immediately if the emitter already detached. */
        private void attach(DeliverySubscription subscription) {
            registry.add(subscription);
            subscriptionRef.set(subscription);
            if (finished.get()) {
                detach();
            }
        }

        /** Detaches and closes only the observer subscription; never touches the underlying run. */
        private void detach() {
            finished.set(true);
            DeliverySubscription subscription = subscriptionRef.getAndSet(null);
            if (subscription != null) {
                registry.remove(subscription);
                subscription.close();
            }
        }

        /** Translates a single serialized wire frame into a Solon {@link SseEvent}. */
        @Override
        public void send(WireFrame frame) throws IOException {
            if (finished.get()) {
                return;
            }
            SseEvent event = new SseEvent()
                    .name(frame.event())
                    .data(frame.data());
            if (frame.id() != null && !frame.id().isBlank()) {
                event.id(frame.id());
            }
            if (frame.retryMs() > 0L) {
                event.retry(frame.retryMs());
            }
            try {
                emitter.send(event);
            } catch (IOException | RuntimeException error) {
                detach();
                throw error;
            }
        }

        /** Completes the emitter and removes its subscription exactly once. */
        @Override
        public void complete() {
            if (finished.compareAndSet(false, true)) {
                detach();
                emitter.complete();
            }
        }

        /** Reports transport failure and completes the emitter exactly once. */
        @Override
        public void fail(Throwable error) {
            if (finished.compareAndSet(false, true)) {
                detach();
                emitter.error(error);
                if (!emitter.isCompleted()) {
                    emitter.complete();
                }
            }
        }
    }
}
