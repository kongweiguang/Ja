/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.stream;

import io.github.kongweiguang.ja.ai.domain.error.JaException;

/**
 * Thread-safe cooperative cancellation port shared by providers and transports.
 *
 * @author kongweiguang
 */
public interface CancellationToken {
    /** Shared token which never cancels. */
    CancellationToken NONE = new CancellationToken() {
        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public String reason() {
            return null;
        }

        @Override
        public void throwIfCancelled() {
            // Deliberately no-op: this singleton represents an uncancelled scope.
        }

        @Override
        public AutoCloseable onCancel(Runnable callback) {
            return () -> {
                // No registration is retained by the never-cancelled token.
            };
        }
    };

    /** Returns the shared never-cancelled token. */
    static CancellationToken none() {
        return NONE;
    }

    /** Returns whether cancellation has been requested. */
    boolean isCancelled();

    /** Returns the cancellation reason, or {@code null} while active. */
    String reason();

    /** Throws {@link JaException} with code CANCELLED when cancellation was requested. */
    default void throwIfCancelled() {
        if (isCancelled()) {
            String reason = reason();
            throw JaException.cancelled(reason == null ? "Cancelled" : reason);
        }
    }

    /**
     * Registers a callback, invoking it immediately when already cancelled.
     *
     * @return handle which removes the registration and prevents retention
     */
    AutoCloseable onCancel(Runnable callback);
}
