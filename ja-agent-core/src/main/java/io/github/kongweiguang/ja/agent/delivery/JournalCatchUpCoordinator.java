/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.store.RunEventJournal;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

/**
 * Coalesces periodic durable journal polling by {@link RunKey} across active delivery subscribers.
 *
 * <p>Without coalescing, N concurrent SSE connections watching the same run would trigger N
 * independent {@link RunEventJournal#highWatermark(RunKey)} queries per poll interval. This
 * coordinator uses one shared daemon virtual-thread scheduler ({@code ja-journal-catchup-}) to
 * check each active run once per interval and fan out watermark advancements to attached callbacks.
 * Empty run buckets are pruned automatically when the last subscriber detaches.
 *
 * @author kongweiguang
 */
public final class JournalCatchUpCoordinator implements AutoCloseable {
    private static final String THREAD_PREFIX = "ja-journal-catchup-";

    private final RunEventJournal journal;
    private final Duration pollInterval;
    private final ConcurrentHashMap<RunKey, RunBucket> buckets = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object schedulerLock = new Object();
    private volatile ScheduledExecutorService scheduler;
    private ScheduledFuture<?> pollTask;

    /**
     * Creates a coordinator polling {@code journal} at {@code pollInterval} per active run.
     *
     * @param journal durable milestone journal to inspect for cross-node advancements
     * @param pollInterval positive delay between completed poll passes
     */
    public JournalCatchUpCoordinator(RunEventJournal journal, Duration pollInterval) {
        this.journal = Objects.requireNonNull(journal, "journal");
        Objects.requireNonNull(pollInterval, "pollInterval");
        if (pollInterval.isZero() || pollInterval.isNegative()) {
            throw JaException.invalidArgument("pollInterval must be positive");
        }
        this.pollInterval = pollInterval;
    }

    /**
     * Registers a lightweight watermark listener for {@code runKey}.
     *
     * <p>The listener receives the latest observed {@link RunEventJournal#highWatermark(RunKey)}
     * whenever the run's watermark advances beyond the bucket's previously observed value. Detaching
     * the returned handle is idempotent and removes the {@code runKey} bucket once empty.
     *
     * @param runKey tenant-scoped run to watch
     * @param listener non-null callback invoked with the newly observed watermark
     * @return idempotent closeable handle detaching only this listener
     */
    public AutoCloseable register(RunKey runKey, LongConsumer listener) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(listener, "listener");
        if (closed.get()) {
            return () -> {
            };
        }
        ListenerEntry entry = new ListenerEntry(listener);
        buckets.compute(runKey, (key, existing) -> {
            RunBucket bucket = existing != null ? existing : new RunBucket();
            bucket.listeners.add(entry);
            return bucket;
        });
        if (closed.get()) {
            removeEntry(runKey, entry);
            return () -> {
            };
        }
        ensureSchedulerStarted();
        return () -> removeEntry(runKey, entry);
    }

    /**
     * Executes one coalesced poll pass across all currently watched runs.
     *
     * <p>Each {@link RunKey} triggers at most one {@link RunEventJournal#highWatermark(RunKey)}
     * lookup regardless of how many listeners are attached. Failures on individual runs or
     * callbacks are isolated so other watched runs keep progressing.
     */
    public void pollOnce() {
        if (closed.get() || buckets.isEmpty()) {
            return;
        }
        for (Map.Entry<RunKey, RunBucket> mapEntry : buckets.entrySet()) {
            if (closed.get()) {
                return;
            }
            RunKey runKey = mapEntry.getKey();
            RunBucket bucket = mapEntry.getValue();
            if (bucket.listeners.isEmpty()) {
                continue;
            }
            long watermark;
            try {
                watermark = journal.highWatermark(runKey);
            } catch (RuntimeException ignored) {
                continue;
            }
            if (!bucket.advanceWatermark(watermark)) {
                continue;
            }
            for (ListenerEntry listener : bucket.listeners) {
                if (!listener.isActive()) {
                    continue;
                }
                try {
                    listener.callback().accept(watermark);
                } catch (RuntimeException ignored) {
                    // Faulty callbacks must never disrupt sibling listeners or stop future polls.
                }
            }
        }
    }

    /** Returns the number of distinct runs currently holding at least one catch-up listener. */
    public int activeRunCount() {
        return buckets.size();
    }

    /** Returns the number of active catch-up listeners currently registered for {@code runKey}. */
    public int listenerCount(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        RunBucket bucket = buckets.get(runKey);
        return bucket == null ? 0 : bucket.listeners.size();
    }

    /** Stops the shared scheduler and drops all registered listeners idempotently. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        buckets.clear();
        ScheduledFuture<?> future;
        ScheduledExecutorService executor;
        synchronized (schedulerLock) {
            future = pollTask;
            pollTask = null;
            executor = scheduler;
            scheduler = null;
        }
        if (future != null) {
            future.cancel(false);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    /** Lazily starts the single daemon virtual-thread scheduler on first listener registration. */
    private void ensureSchedulerStarted() {
        if (scheduler != null) {
            return;
        }
        synchronized (schedulerLock) {
            if (closed.get() || scheduler != null) {
                return;
            }
            ThreadFactory factory = Thread.ofVirtual().name(THREAD_PREFIX, 0).factory();
            ScheduledExecutorService created = Executors.newSingleThreadScheduledExecutor(factory);
            long delayNanos = toNanosSaturating(pollInterval);
            ScheduledFuture<?> task = created.scheduleWithFixedDelay(
                    this::pollOnce, delayNanos, delayNanos, TimeUnit.NANOSECONDS);
            pollTask = task;
            scheduler = created;
        }
    }

    /** Removes one listener idempotently and prunes its {@link RunKey} bucket when empty. */
    private void removeEntry(RunKey runKey, ListenerEntry entry) {
        if (!entry.deactivate()) {
            return;
        }
        buckets.computeIfPresent(runKey, (key, bucket) -> {
            bucket.listeners.remove(entry);
            return bucket.listeners.isEmpty() ? null : bucket;
        });
    }

    /** Safely converts a positive duration to nanoseconds without overflowing {@code long}. */
    private static long toNanosSaturating(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException ignored) {
            return Long.MAX_VALUE;
        }
    }

    /** Per-run listener bucket retaining the last watermark observed by the coordinator. */
    private static final class RunBucket {
        private final CopyOnWriteArrayList<ListenerEntry> listeners = new CopyOnWriteArrayList<>();
        private volatile long lastWatermark = -1L;

        /** Records {@code watermark} and returns {@code true} only when it strictly advances. */
        private synchronized boolean advanceWatermark(long watermark) {
            if (watermark <= lastWatermark) {
                return false;
            }
            lastWatermark = watermark;
            return true;
        }
    }

    /** Tracks one listener registration together with its one-shot active flag. */
    private static final class ListenerEntry {
        private final LongConsumer callback;
        private final AtomicBoolean active = new AtomicBoolean(true);

        private ListenerEntry(LongConsumer callback) {
            this.callback = callback;
        }

        private LongConsumer callback() {
            return callback;
        }

        private boolean isActive() {
            return active.get();
        }

        private boolean deactivate() {
            return active.compareAndSet(true, false);
        }
    }
}
