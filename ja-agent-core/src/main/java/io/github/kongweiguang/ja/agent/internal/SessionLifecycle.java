/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.internal;

import io.github.kongweiguang.ja.agent.session.SessionBusyException;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates mutually exclusive session operations using scoped {@link AutoCloseable} permits.
 *
 * <p>Replacing ad-hoc boolean flags (such as {@code manualCompacting}) with RAII-style
 * {@link SessionPermit} tokens guarantees that any exception raised during initialization,
 * active-path reads, summarization, or dispatch releases the session slot immediately.
 *
 * @author kongweiguang
 */
public final class SessionLifecycle {
    /** Mutually exclusive operations that temporarily own a session's write slot. */
    public enum Operation {
        /** An active agent run segment is executing against the session. */
        RUN,
        /** Manual context compaction is reading and summarizing session history. */
        COMPACT
    }

    /**
     * Scoped ownership token whose {@link #close()} idempotently releases the session slot and
     * records activity even if the caller throws immediately after acquisition.
     *
     * @author kongweiguang
     */
    public interface SessionPermit extends AutoCloseable {
        /** Returns the exclusive operation guarded by this permit. */
        Operation operation();

        /** Returns the fresh cooperative cancellation token scoped to this operation. */
        CancellationToken cancellation();

        /** Idempotently releases the acquired slot and refreshes {@code lastActivityAt}. */
        @Override
        void close();
    }

    private final Object lock = new Object();
    private final String sessionId;
    private final Clock clock;

    private Operation activeOperation;
    private CancellationTokenSource activeCancellation;
    private boolean closing;
    private boolean closed;
    private Instant lastActivityAt;

    /**
     * Creates a lifecycle coordinator initialized in the idle state.
     *
     * @param sessionId owning session identifier used in busy and closed diagnostics
     * @param clock authoritative clock tracking activity timestamps
     */
    public SessionLifecycle(String sessionId, Clock clock) {
        if (sessionId == null || sessionId.isBlank()) {
            throw JaException.invalidArgument("sessionId cannot be blank");
        }
        this.sessionId = sessionId;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.lastActivityAt = clock.instant();
    }

    /**
     * Atomically acquires exclusive ownership for {@code operation} with a fresh cancellation token.
     *
     * @param operation desired exclusive session operation
     * @return permit that must be closed in a {@code try}-with-resources block or ownership transfer
     * @throws JaException when the session is already closing or closed
     * @throws SessionBusyException when another {@link Operation} currently holds the slot
     */
    public SessionPermit acquire(Operation operation) {
        Objects.requireNonNull(operation, "operation");
        Instant now = clock.instant();
        synchronized (lock) {
            if (closing || closed) {
                throw JaException.invalidArgument("Session is closed: " + sessionId);
            }
            if (activeOperation != null) {
                throw new SessionBusyException(sessionId);
            }
            CancellationTokenSource cancellationSource = new CancellationTokenSource();
            activeOperation = operation;
            activeCancellation = cancellationSource;
            lastActivityAt = now;
            return new OwnedPermit(operation, cancellationSource);
        }
    }

    /**
     * Returns whether no operation currently owns the slot and the session is neither closing nor
     * closed.
     */
    public boolean isIdle() {
        synchronized (lock) {
            return activeOperation == null && !closing && !closed;
        }
    }

    /**
     * Atomically transitions from idle-and-open to closing so cache eviction cannot race with a
     * concurrent {@link #acquire(Operation)} call.
     */
    public boolean tryBeginCloseIfIdle() {
        Instant now = clock.instant();
        synchronized (lock) {
            if (activeOperation != null || closing || closed) {
                return false;
            }
            closing = true;
            lastActivityAt = now;
            lock.notifyAll();
            return true;
        }
    }

    /** Returns the timestamp of the most recent acquire, release, or close transition. */
    public Instant lastActivityAt() {
        synchronized (lock) {
            return lastActivityAt;
        }
    }

    /** Returns the currently active operation, if one owns the slot. */
    public Optional<Operation> activeOperation() {
        synchronized (lock) {
            return Optional.ofNullable(activeOperation);
        }
    }

    /**
     * Cancels the currently active operation token outside the monitor so cancellation listeners
     * cannot deadlock against permit release.
     *
     * @param reason diagnostic cancellation reason
     */
    public void cancelActive(String reason) {
        CancellationTokenSource current;
        synchronized (lock) {
            current = activeCancellation;
        }
        if (current != null) {
            current.cancel(reason);
        }
    }

    /**
     * Blocks until no operation owns the slot, the session begins closing, or {@code timeout}
     * elapses.
     *
     * @param timeout maximum wait duration; non-negative
     * @return {@code true} when idle or closed before the deadline, {@code false} on timeout
     */
    public boolean awaitIdle(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw JaException.invalidArgument("timeout cannot be negative");
        }
        long timeoutNanos;
        try {
            timeoutNanos = timeout.toNanos();
        } catch (ArithmeticException error) {
            timeoutNanos = Long.MAX_VALUE;
        }
        long deadlineNanos = System.nanoTime() + timeoutNanos;
        synchronized (lock) {
            while (activeOperation != null && !closed) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    return false;
                }
                long millis = remainingNanos / 1_000_000L;
                int nanos = (int) (remainingNanos % 1_000_000L);
                try {
                    lock.wait(millis, nanos);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Marks the session as closing so subsequent {@link #acquire(Operation)} calls fail fast while
     * allowing an in-flight permit holder to unwind cleanly.
     */
    public void beginClose() {
        synchronized (lock) {
            if (!closed) {
                closing = true;
            }
            lock.notifyAll();
        }
    }

    /**
     * Atomically transitions from open to closing, returning {@code true} only for the caller that
     * initiated closure.
     */
    public boolean tryBeginClose() {
        synchronized (lock) {
            if (closed || closing) {
                return false;
            }
            closing = true;
            lock.notifyAll();
            return true;
        }
    }

    /** Returns the current clock instant without interrupting lifecycle cleanup on clock failures. */
    private Instant safeNow() {
        try {
            return clock.instant();
        } catch (RuntimeException ignored) {
            return lastActivityAt != null ? lastActivityAt : Instant.EPOCH;
        }
    }

    /** Finalizes closure, clearing any remaining slot state and waking waiters. */
    public void markClosed() {
        synchronized (lock) {
            closed = true;
            closing = false;
            activeOperation = null;
            activeCancellation = null;
            lastActivityAt = safeNow();
            lock.notifyAll();
        }
    }

    /** Returns whether {@link #beginClose()} is currently in progress. */
    public boolean isClosing() {
        synchronized (lock) {
            return closing;
        }
    }

    /** Returns whether {@link #markClosed()} has completed. */
    public boolean isClosed() {
        synchronized (lock) {
            return closed;
        }
    }

    /** Releases the guarded operation at most once and guards against stale token clearing. */
    private final class OwnedPermit implements SessionPermit {
        private final Operation operation;
        private final CancellationTokenSource cancellationSource;
        private final AtomicBoolean released = new AtomicBoolean();

        private OwnedPermit(Operation operation, CancellationTokenSource cancellationSource) {
            this.operation = operation;
            this.cancellationSource = cancellationSource;
        }

        @Override
        public Operation operation() {
            return operation;
        }

        @Override
        public CancellationToken cancellation() {
            return cancellationSource;
        }

        @Override
        public void close() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            synchronized (lock) {
                if (activeCancellation == cancellationSource) {
                    activeOperation = null;
                    activeCancellation = null;
                }
                lastActivityAt = safeNow();
                lock.notifyAll();
            }
        }
    }
}
