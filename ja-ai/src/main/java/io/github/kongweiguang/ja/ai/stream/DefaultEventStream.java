/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.stream;

import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SlowSubscriberException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default bounded multi-observer stream using on-demand serial virtual-thread drains per subscription.
 *
 * <p>Producers never wait for subscriber capacity. A full queue isolates only that subscriber, while
 * callback failures are contained by the same boundary. Publication, retained history, and terminal
 * state share one monitor; result completion follows subscriber signalling so late subscribers
 * observe a consistent stream. Idle subscriptions retain no parked dispatch thread; each queued
 * delivery schedules one serial drain worker which exits as soon as its queue is empty.
 *
 * @author kongweiguang
 * @param <E> event type
 * @param <R> result type
 */
public final class DefaultEventStream<E, R> implements EventStream<E, R> {
    /** Default per-subscriber queue bound. */
    public static final int DEFAULT_SUBSCRIBER_CAPACITY = 256;
    /** Default replay history bound. */
    public static final int DEFAULT_HISTORY_CAPACITY = 256;

    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultEventStream.class);

    private final Object lock = new Object();
    private final int subscriberCapacity;
    private final int historyCapacity;
    private final Runnable cancellationAction;
    private final ArrayDeque<SequencedEvent<E>> history = new ArrayDeque<>();
    private final LinkedHashMap<Long, Subscription> subscribers = new LinkedHashMap<>();
    private final CompletableFuture<R> result = new CompletableFuture<>();

    private long nextSequence;
    private long nextSubscriberId;
    private boolean terminated;
    private boolean cancelStarted;
    private boolean terminalComplete;
    private Throwable terminalError;

    /** Creates a stream with default bounds and no external cancellation action. */
    public DefaultEventStream() {
        this(DEFAULT_SUBSCRIBER_CAPACITY, DEFAULT_HISTORY_CAPACITY, () -> {
            // No external production resource exists in the default constructor.
        });
    }

    /** Creates a stream with a custom subscriber queue bound. */
    public DefaultEventStream(int subscriberCapacity) {
        this(subscriberCapacity, DEFAULT_HISTORY_CAPACITY, () -> {
            // No external production resource exists in this constructor.
        });
    }

    /** Creates a stream with independent subscriber and history bounds. */
    public DefaultEventStream(int subscriberCapacity, int historyCapacity) {
        this(subscriberCapacity, historyCapacity, () -> {
            // No external production resource exists in this constructor.
        });
    }

    /**
     * Creates a stream whose cancellation also interrupts an owned production resource.
     *
     * @param subscriberCapacity maximum queued deliveries per subscriber
     * @param historyCapacity maximum retained events for replay
     * @param cancellationAction idempotent production cancellation callback
     */
    public DefaultEventStream(
            int subscriberCapacity, int historyCapacity, Runnable cancellationAction) {
        if (subscriberCapacity <= 0 || historyCapacity <= 0) {
            throw JaException.invalidArgument("Stream queue capacities must be positive");
        }
        this.subscriberCapacity = subscriberCapacity;
        this.historyCapacity = historyCapacity;
        this.cancellationAction = Objects.requireNonNull(cancellationAction, "cancellationAction");
    }

    /**
     * Publishes a non-terminal event without waiting for any subscriber.
     *
     * @return false when the stream was already terminated
     */
    public boolean emit(E event) {
        Objects.requireNonNull(event, "event");
        synchronized (lock) {
            if (terminated) {
                return false;
            }
            SequencedEvent<E> sequenced = appendHistory(event);
            for (Subscription subscription : new ArrayList<>(subscribers.values())) {
                offerOrIsolate(subscription, sequenced);
            }
            return true;
        }
    }

    /** Completes without an additional terminal event. */
    public boolean complete(R value) {
        return complete(null, value);
    }

    /**
     * Atomically publishes a terminal event and marks stream state before completing external
     * stages.
     *
     * <p>Result callbacks may run synchronously, so they execute after releasing the stream monitor
     * and after current subscribers have received their terminal signal.
     *
     * @return false when another terminal transition won the race
     */
    public boolean complete(E terminalEvent, R value) {
        synchronized (lock) {
            if (terminated) {
                return false;
            }
            SequencedEvent<E> sequenced = terminalEvent == null ? null : appendHistory(terminalEvent);
            terminated = true;
            terminalComplete = true;
            for (Subscription subscription : new ArrayList<>(subscribers.values())) {
                if (sequenced != null && !offerOrIsolate(subscription, sequenced)) {
                    continue;
                }
                subscription.signalTerminal(Terminal.COMPLETE, null);
            }
        }
        result.complete(value);
        return true;
    }

    /** Fails without an additional terminal event. */
    public boolean fail(Throwable error) {
        return fail(null, error);
    }

    /**
     * Atomically publishes a terminal error event and marks stream state before failing external
     * stages.
     *
     * <p>Result callbacks may run synchronously, so they execute after releasing the stream monitor
     * and after current subscribers have received their terminal signal.
     *
     * @return false when another terminal transition won the race
     */
    public boolean fail(E terminalEvent, Throwable error) {
        Objects.requireNonNull(error, "error");
        synchronized (lock) {
            if (terminated) {
                return false;
            }
            SequencedEvent<E> sequenced = terminalEvent == null ? null : appendHistory(terminalEvent);
            terminated = true;
            terminalComplete = false;
            terminalError = error;
            for (Subscription subscription : new ArrayList<>(subscribers.values())) {
                if (sequenced != null && !offerOrIsolate(subscription, sequenced)) {
                    continue;
                }
                subscription.signalTerminal(Terminal.ERROR, error);
            }
        }
        result.completeExceptionally(error);
        return true;
    }

    /**
     * Subscribes with retained-history replay followed by live delivery or one terminal notification.
     *
     * <p>The terminal signal is stored outside the bounded event queue so a late subscriber whose
     * queue fills exactly with retained history still receives its completion or error callback.
     *
     * @return idempotent unsubscribe handle
     */
    @Override
    public AutoCloseable subscribe(EventSubscriber<E> subscriber) {
        Objects.requireNonNull(subscriber, "subscriber");
        Subscription subscription;
        synchronized (lock) {
            long id = ++nextSubscriberId;
            subscription = new Subscription(id, subscriber, subscriberCapacity);
            subscribers.put(id, subscription);
            for (SequencedEvent<E> event : history) {
                if (!offerOrIsolate(subscription, event)) {
                    break;
                }
            }
            if (terminated && subscription.active) {
                Terminal terminal = terminalComplete ? Terminal.COMPLETE : Terminal.ERROR;
                subscription.signalTerminal(terminal, terminalError);
            }
        }
        return () -> unsubscribe(subscription);
    }

    /** Returns a stable snapshot of retained events after the supplied sequence. */
    @Override
    public List<SequencedEvent<E>> historySince(long afterSequence) {
        synchronized (lock) {
            return history.stream()
                    .filter(event -> event.sequence() > afterSequence)
                    .toList();
        }
    }

    /**
     * Returns a read-only stage completed by exactly one terminal transition, preventing callers
     * from completing or obtruding the stream's internal future outside its ownership boundary.
     */
    @Override
    public CompletionStage<R> result() {
        return result.minimalCompletionStage();
    }

    /** Cancels owned production once and fails the stream with CANCELLED. */
    @Override
    public void cancel(String reason) {
        synchronized (lock) {
            if (terminated || cancelStarted) {
                return;
            }
            cancelStarted = true;
        }
        JaException cause = JaException.cancelled(reason == null ? "Cancelled" : reason);
        try {
            cancellationAction.run();
        } catch (RuntimeException error) {
            cause.addSuppressed(error);
        }
        fail(cause);
    }

    /** Idempotently cancels the stream and interrupts every remaining dispatch loop. */
    @Override
    public void close() {
        cancel("Stream closed");
        List<Subscription> remaining;
        synchronized (lock) {
            remaining = new ArrayList<>(subscribers.values());
            subscribers.clear();
        }
        remaining.forEach(Subscription::close);
    }

    /** Returns the current live subscriber count for same-package concurrency verification. */
    int activeSubscriberCount() {
        synchronized (lock) {
            return subscribers.size();
        }
    }

    /** Returns the number of subscriptions with an active drain worker for concurrency verification. */
    int activeWorkerCount() {
        synchronized (lock) {
            int count = 0;
            for (Subscription subscription : subscribers.values()) {
                if (subscription.draining.get()) {
                    count++;
                }
            }
            return count;
        }
    }

    /** Appends one event under the stream monitor and evicts the oldest event at the history bound. */
    private SequencedEvent<E> appendHistory(E event) {
        SequencedEvent<E> sequenced = new SequencedEvent<>(++nextSequence, Instant.now(), event);
        if (history.size() == historyCapacity) {
            history.removeFirst();
        }
        history.addLast(sequenced);
        return sequenced;
    }

    /** Offers without blocking and isolates only the subscriber whose own bound was exhausted. */
    private boolean offerOrIsolate(Subscription subscription, SequencedEvent<E> event) {
        if (!subscription.active) {
            return false;
        }
        if (subscription.queue.offer(event)) {
            subscription.scheduleDrain();
            return true;
        }
        SlowSubscriberException error = new SlowSubscriberException(
                "Subscriber " + subscription.id + " exceeded queue capacity " + subscriberCapacity);
        synchronized (lock) {
            subscribers.remove(subscription.id);
        }
        subscription.isolate(error);
        return false;
    }

    /** Removes and interrupts one subscription without sending a terminal callback. */
    private void unsubscribe(Subscription subscription) {
        synchronized (lock) {
            subscribers.remove(subscription.id);
        }
        subscription.close();
    }

    /** Removes a subscription whose own callback failed. */
    private void removeFailedSubscription(Subscription subscription) {
        synchronized (lock) {
            subscribers.remove(subscription.id);
        }
    }

    /** Terminal delivery marker stored independently from the bounded event queue. */
    private enum Terminal {
        NONE,
        COMPLETE,
        ERROR
    }

    /** Per-subscriber queue, out-of-band terminal marker, and on-demand drain ownership. */
    private final class Subscription {
        private final long id;
        private final EventSubscriber<E> subscriber;
        private final ArrayBlockingQueue<SequencedEvent<E>> queue;
        private final AtomicBoolean terminalNotified = new AtomicBoolean();
        private final AtomicBoolean draining = new AtomicBoolean();
        private volatile boolean active = true;
        private volatile Terminal pendingTerminal = Terminal.NONE;
        private volatile Throwable pendingError;
        private volatile Thread worker;

        /** Creates an independent bounded queue for one observer. */
        private Subscription(long id, EventSubscriber<E> subscriber, int capacity) {
            this.id = id;
            this.subscriber = subscriber;
            this.queue = new ArrayBlockingQueue<>(capacity);
        }

        /**
         * Stores the terminal signal outside {@link #queue} so a full replay buffer never turns a
         * normal completion or error into a {@link SlowSubscriberException}.
         */
        private void signalTerminal(Terminal terminal, Throwable error) {
            if (!active) {
                return;
            }
            if (terminal == Terminal.ERROR) {
                pendingError = error;
            }
            pendingTerminal = terminal;
            scheduleDrain();
        }

        /**
         * Arms one serial drain worker when this subscription is active. The atomic owner flag
         * guarantees callbacks remain strictly serial while idle subscriptions keep no parked
         * threads.
         */
        private void scheduleDrain() {
            if (active && draining.compareAndSet(false, true)) {
                Thread.startVirtualThread(this::drain);
            }
        }

        /**
         * Drains queued deliveries in FIFO order until the queue is empty, the subscription closes,
         * or a terminal notification completes. Reading {@link #pendingTerminal} before polling
         * ensures any event offered prior to termination is observed before the terminal callback;
         * releasing ownership rechecks both queue and terminal state so no signal is stranded.
         */
        private void drain() {
            Thread current = Thread.currentThread();
            worker = current;
            boolean ownsDrain = true;
            try {
                while (active) {
                    Terminal terminal = pendingTerminal;
                    SequencedEvent<E> event = queue.poll();
                    if (event != null) {
                        try {
                            subscriber.onEvent(event);
                        } catch (Throwable error) {
                            removeFailedSubscription(this);
                            active = false;
                            queue.clear();
                            notifyError(error);
                            return;
                        }
                        continue;
                    }
                    if (terminal != Terminal.NONE) {
                        if (!active) {
                            return;
                        }
                        if (terminal == Terminal.COMPLETE) {
                            notifyComplete();
                        } else {
                            notifyError(pendingError);
                        }
                        active = false;
                        return;
                    }
                    if (worker == current) {
                        worker = null;
                    }
                    draining.set(false);
                    ownsDrain = false;
                    if (active
                            && (!queue.isEmpty() || pendingTerminal != Terminal.NONE)
                            && draining.compareAndSet(false, true)) {
                        ownsDrain = true;
                        worker = current;
                        continue;
                    }
                    return;
                }
            } finally {
                if (worker == current) {
                    worker = null;
                }
                if (ownsDrain) {
                    draining.set(false);
                }
                if (!active) {
                    queue.clear();
                    removeFailedSubscription(this);
                }
            }
        }

        /**
         * Isolates a slow subscriber and notifies on a separate virtual thread so even a blocked
         * user callback cannot delay the producer or prevent prompt error observation.
         */
        private void isolate(SlowSubscriberException error) {
            if (!active) {
                return;
            }
            active = false;
            queue.clear();
            Thread dispatchThread = worker;
            if (dispatchThread != null) {
                dispatchThread.interrupt();
            }
            Thread.startVirtualThread(() -> notifyError(error));
        }

        /** Stops dispatch and releases queued references without invoking user callbacks. */
        private void close() {
            active = false;
            queue.clear();
            Thread dispatchThread = worker;
            if (dispatchThread != null) {
                dispatchThread.interrupt();
            }
        }

        /** Delivers one error at most, containing failures thrown by the error callback itself. */
        private void notifyError(Throwable error) {
            if (!terminalNotified.compareAndSet(false, true)) {
                return;
            }
            try {
                subscriber.onError(error);
            } catch (Throwable callbackError) {
                LOGGER.warn("Subscriber error callback failed", callbackError);
            }
        }

        /** Delivers completion at most once and isolates callback failures. */
        private void notifyComplete() {
            if (!terminalNotified.compareAndSet(false, true)) {
                return;
            }
            try {
                subscriber.onComplete();
            } catch (Throwable callbackError) {
                LOGGER.warn("Subscriber completion callback failed", callbackError);
            }
        }
    }
}
