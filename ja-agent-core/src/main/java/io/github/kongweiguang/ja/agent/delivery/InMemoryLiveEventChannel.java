/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Default in-process {@link LiveEventChannel} backed by per-run copy-on-write subscriber lists.
 *
 * <p>Dispatch is strictly best-effort and non-blocking from the publisher's perspective: any
 * subscriber throwing a runtime exception is deactivated, removed, and isolated without affecting
 * sibling subscribers or the executing run. Empty run buckets are pruned automatically when the
 * last subscriber detaches so completed runs retain zero in-memory channel state.
 *
 * @author kongweiguang
 */
public final class InMemoryLiveEventChannel implements LiveEventChannel {
    private final ConcurrentHashMap<RunKey, RunBucket> buckets = new ConcurrentHashMap<>();

    /**
     * Publishes one live run event to every active subscriber registered for {@code runKey}.
     *
     * <p>Subscribers are expected to buffer asynchronously and return promptly; a failing
     * subscriber is evicted immediately and notified via {@link EventSubscriber#onError(Throwable)}
     * on a best-effort basis.
     */
    @Override
    public void publish(RunKey runKey, LiveRunEvent event) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(event, "event");
        RunBucket bucket = buckets.get(runKey);
        if (bucket == null || bucket.subscribers.isEmpty()) {
            return;
        }
        SequencedEvent<LiveRunEvent> envelope =
                new SequencedEvent<>(bucket.nextEnvelopeSequence(), Instant.now(), event);
        for (SubscriberEntry entry : bucket.subscribers) {
            if (!entry.isActive()) {
                continue;
            }
            try {
                entry.subscriber().onEvent(envelope);
            } catch (RuntimeException failure) {
                if (removeEntry(runKey, entry)) {
                    notifyErrorSafely(entry.subscriber(), failure);
                }
            }
        }
    }

    /**
     * Registers a subscriber for {@code runKey} and returns an idempotent detach handle.
     *
     * <p>Uses {@link ConcurrentHashMap#compute} so concurrent registration can never attach an
     * entry to a list that is simultaneously being pruned by the last unsubscribe.
     */
    @Override
    public AutoCloseable subscribe(RunKey runKey, EventSubscriber<LiveRunEvent> subscriber) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(subscriber, "subscriber");
        SubscriberEntry entry = new SubscriberEntry(subscriber);
        buckets.compute(runKey, (key, existing) -> {
            RunBucket bucket = existing != null ? existing : new RunBucket();
            bucket.subscribers.add(entry);
            return bucket;
        });
        return () -> removeEntry(runKey, entry);
    }

    /** Returns the number of active subscribers currently registered for {@code runKey}. */
    public int subscriberCount(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        RunBucket bucket = buckets.get(runKey);
        return bucket == null ? 0 : bucket.subscribers.size();
    }

    /** Returns the number of distinct runs currently holding at least one live subscriber. */
    public int activeRunCount() {
        return buckets.size();
    }

    /** Deactivates and removes one entry idempotently, pruning the map bucket when empty. */
    private boolean removeEntry(RunKey runKey, SubscriberEntry entry) {
        if (!entry.deactivate()) {
            return false;
        }
        buckets.computeIfPresent(runKey, (key, bucket) -> {
            bucket.subscribers.remove(entry);
            return bucket.subscribers.isEmpty() ? null : bucket;
        });
        return true;
    }

    /** Delivers an eviction failure without allowing a faulty error callback to disrupt publish. */
    private static void notifyErrorSafely(
            EventSubscriber<LiveRunEvent> subscriber, RuntimeException failure) {
        try {
            subscriber.onError(failure);
        } catch (RuntimeException ignored) {
            // Faulty error callbacks must not affect sibling subscribers or the publisher.
        }
    }

    /** Per-run subscriber list paired with a strictly positive monotonic envelope sequence. */
    private static final class RunBucket {
        private final CopyOnWriteArrayList<SubscriberEntry> subscribers = new CopyOnWriteArrayList<>();
        private final AtomicLong envelopeSequence = new AtomicLong();

        private long nextEnvelopeSequence() {
            return envelopeSequence.incrementAndGet();
        }
    }

    /** Tracks one subscriber together with its one-shot active flag for idempotent removal. */
    private static final class SubscriberEntry {
        private final EventSubscriber<LiveRunEvent> subscriber;
        private final AtomicBoolean active = new AtomicBoolean(true);

        /** Creates an active registration wrapper for one subscriber callback. */
        private SubscriberEntry(EventSubscriber<LiveRunEvent> subscriber) {
            this.subscriber = subscriber;
        }

        /** Returns the underlying subscriber callback. */
        private EventSubscriber<LiveRunEvent> subscriber() {
            return subscriber;
        }

        /** Returns whether this registration is still eligible to receive events. */
        private boolean isActive() {
            return active.get();
        }

        /** Transitions the entry from active to inactive exactly once. */
        private boolean deactivate() {
            return active.compareAndSet(true, false);
        }
    }
}
