/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.agent.domain.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.session.RunExecutionStore;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Renewable execution-lease heartbeat backed by {@link ExecutionFence} and
 * {@link RunExecutionStore#renew(RunKey, ExecutionFence, Instant)}.
 *
 * <p>Uses a single daemon virtual-thread scheduler and flips {@link #isFenceLost()} permanently the
 * moment renewal is rejected by fencing or expires after repeated store failures, giving active
 * segments a deterministic abort signal without checked cleanup exceptions.
 *
 * @author kongweiguang
 */
public final class SegmentLease implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(SegmentLease.class);
    private static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(2L);
    private static final int MAX_DIAGNOSTIC_CHARS = 256;

    private final RunExecutionStore store;
    private final RunKey runKey;
    private final Duration leaseDuration;
    private final Duration renewInterval;
    private final Clock clock;
    private final Runnable onFenceLost;
    private final ScheduledExecutorService scheduler;
    private final AtomicReference<ExecutionFence> currentFence;
    private final AtomicBoolean fenceLost = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * Creates a lease heartbeat renewing every one-third of {@code leaseDuration} with no extra
     * fence-lost listener.
     */
    public SegmentLease(
            RunExecutionStore store,
            RunKey runKey,
            ExecutionFence initialFence,
            Duration leaseDuration,
            Clock clock) {
        this(store, runKey, initialFence, leaseDuration, defaultRenewInterval(leaseDuration), clock, null);
    }

    /**
     * Creates a lease heartbeat with explicit renewal cadence and optional fence-loss callback.
     *
     * @param store durable execution store enforcing owner and generation fencing
     * @param runKey tenant-scoped run owning this lease
     * @param initialFence fence granted by {@link RunExecutionStore#claim(RunKey, String, Instant, Instant)}
     * @param leaseDuration positive duration added on every successful renewal
     * @param renewInterval positive fixed delay between renewal attempts
     * @param clock authoritative clock used to compute renewal deadlines and expiry checks
     * @param onFenceLost optional callback fired once when fencing ownership is lost
     */
    public SegmentLease(
            RunExecutionStore store,
            RunKey runKey,
            ExecutionFence initialFence,
            Duration leaseDuration,
            Duration renewInterval,
            Clock clock,
            Runnable onFenceLost) {
        this.store = Objects.requireNonNull(store, "store");
        this.runKey = Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(initialFence, "initialFence");
        this.leaseDuration = requirePositive(leaseDuration, "leaseDuration");
        this.renewInterval = requirePositive(renewInterval, "renewInterval");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.onFenceLost = onFenceLost == null ? () -> {
            // Optional callback omitted.
        } : onFenceLost;
        this.currentFence = new AtomicReference<>(initialFence);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("ja-lease-" + runKey.runId() + "-", 0L).factory());
    }

    /** Starts and returns a new heartbeat lease immediately for convenient try-with-resources use. */
    public static SegmentLease startNew(
            RunExecutionStore store,
            RunKey runKey,
            ExecutionFence initialFence,
            Duration leaseDuration,
            Clock clock,
            Runnable onFenceLost) {
        SegmentLease lease = new SegmentLease(
                store,
                runKey,
                initialFence,
                leaseDuration,
                defaultRenewInterval(leaseDuration),
                clock,
                onFenceLost);
        lease.start();
        return lease;
    }

    /** Starts periodic lease renewal once; repeated or post-close calls are no-ops. */
    public void start() {
        if (closed.get() || fenceLost.get() || !started.compareAndSet(false, true)) {
            return;
        }
        long delayMillis = Math.max(1L, renewInterval.toMillis());
        try {
            scheduler.scheduleWithFixedDelay(
                    this::renewQuietly, delayMillis, delayMillis, TimeUnit.MILLISECONDS);
        } catch (RuntimeException error) {
            started.set(false);
            LOGGER.warn(
                    "Failed to start segment lease heartbeat for run {}: {}",
                    runKey.runId(),
                    safeMessage(error));
        }
    }

    /**
     * Attempts one immediate renewal against the store.
     *
     * @return {@code true} when the store accepted renewal and the fence remains owned
     */
    public boolean renewNow() {
        if (closed.get() || fenceLost.get()) {
            return false;
        }
        ExecutionFence fence = currentFence.get();
        Instant now = clock.instant();
        Instant newLeaseUntil = now.plus(leaseDuration);
        try {
            boolean renewed = store.renew(runKey, fence, newLeaseUntil);
            if (renewed) {
                ExecutionFence updated =
                        new ExecutionFence(fence.ownerId(), fence.generation(), newLeaseUntil);
                currentFence.compareAndSet(fence, updated);
                return true;
            }
            markFenceLost("Store rejected lease renewal for run " + runKey.runId());
            return false;
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Lease renewal error for run {}: {}",
                    runKey.runId(),
                    safeMessage(error));
            if (fence.isExpiredAt(clock.instant())) {
                markFenceLost("Lease expired during renewal failure for run " + runKey.runId());
            }
            return false;
        }
    }

    /** Returns whether fencing ownership has been lost or expired irreversibly. */
    public boolean isFenceLost() {
        return fenceLost.get();
    }

    /** Returns the latest confirmed {@link ExecutionFence} snapshot held by this lease. */
    public ExecutionFence currentFence() {
        return currentFence.get();
    }

    /** Returns the tenant-scoped run key guarded by this lease. */
    public RunKey runKey() {
        return runKey;
    }

    /** Stops the heartbeat scheduler idempotently with a finite shutdown deadline. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(
                    DEFAULT_SHUTDOWN_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException error) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** Executes one scheduled renewal without allowing exceptions to terminate future heartbeats. */
    private void renewQuietly() {
        if (closed.get() || fenceLost.get()) {
            return;
        }
        try {
            renewNow();
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Unexpected heartbeat error for run {}: {}",
                    runKey.runId(),
                    safeMessage(error));
        }
    }

    /** Transitions fence ownership to lost once and invokes the configured callback safely. */
    private void markFenceLost(String reason) {
        if (!fenceLost.compareAndSet(false, true)) {
            return;
        }
        LOGGER.warn("Execution fence lost: {}", reason);
        try {
            onFenceLost.run();
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Fence-lost callback failed for run {}: {}",
                    runKey.runId(),
                    safeMessage(error));
        }
    }

    /** Computes a default renewal interval equal to one-third of {@code leaseDuration}. */
    private static Duration defaultRenewInterval(Duration leaseDuration) {
        requirePositive(leaseDuration, "leaseDuration");
        long thirdMillis = Math.max(1L, leaseDuration.toMillis() / 3L);
        return Duration.ofMillis(thirdMillis);
    }

    /** Rejects null, zero, or negative durations. */
    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw JaException.invalidArgument(name + " must be positive");
        }
        return value;
    }

    /** Redacts diagnostic exception text before logging. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }
}
