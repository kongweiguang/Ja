/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.stream;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mutable cancellation source with idempotent notification and linked-child lifetime management.
 *
 * @author kongweiguang
 */
public final class CancellationTokenSource implements CancellationToken, AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(CancellationTokenSource.class);

    private final Object lock = new Object();
    private final Map<Long, Runnable> callbacks = new LinkedHashMap<>();
    private long nextCallbackId;
    private volatile boolean cancelled;
    private volatile String reason;
    private AutoCloseable parentRegistration;

    /** Returns whether this source has entered its terminal cancelled state. */
    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    /** Returns the first cancellation reason; later calls cannot replace it. */
    @Override
    public String reason() {
        return reason;
    }

    /**
     * Cancels once and runs callbacks outside the monitor so user code cannot block other callers.
     *
     * @return true only for the call which performed the transition
     */
    public boolean cancel(String cancellationReason) {
        ArrayList<Runnable> listeners;
        AutoCloseable parent;
        synchronized (lock) {
            if (cancelled) {
                return false;
            }
            cancelled = true;
            reason = cancellationReason == null || cancellationReason.isBlank()
                    ? "Cancelled"
                    : cancellationReason;
            listeners = new ArrayList<>(callbacks.values());
            callbacks.clear();
            parent = parentRegistration;
            parentRegistration = null;
        }
        closeRegistration(parent);
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException error) {
                LOGGER.warn("Cancellation callback failed", error);
            }
        }
        return true;
    }

    /** Cancels with a default reason. */
    public boolean cancel() {
        return cancel("Cancelled");
    }

    /**
     * Registers a callback exactly once, or runs it immediately if this source is already cancelled.
     *
     * @return idempotent removal handle
     */
    @Override
    public AutoCloseable onCancel(Runnable callback) {
        Objects.requireNonNull(callback, "callback");
        long id;
        synchronized (lock) {
            if (cancelled) {
                id = -1;
            } else {
                id = ++nextCallbackId;
                callbacks.put(id, callback);
            }
        }
        if (id < 0) {
            callback.run();
            return () -> {
                // Immediate callbacks need no retained registration.
            };
        }
        return () -> {
            synchronized (lock) {
                callbacks.remove(id);
            }
        };
    }

    /**
     * Creates a child cancelled by this source; closing the child removes the parent callback.
     *
     * @return independent child source
     */
    public CancellationTokenSource createLinkedChild() {
        CancellationTokenSource child = new CancellationTokenSource();
        AutoCloseable registration = onCancel(
                () -> child.cancel("Parent cancelled: " + reason()));
        boolean closeImmediately;
        synchronized (child.lock) {
            child.parentRegistration = registration;
            closeImmediately = child.cancelled;
        }
        if (closeImmediately) {
            closeRegistration(registration);
        }
        return child;
    }

    /** Cancels this scope and releases its parent and callback registrations. */
    @Override
    public void close() {
        cancel("Cancellation source closed");
    }

    /** Closes a registration without allowing cleanup failure to mask cancellation. */
    private static void closeRegistration(AutoCloseable registration) {
        if (registration == null) {
            return;
        }
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to remove cancellation callback", error);
        }
    }
}
