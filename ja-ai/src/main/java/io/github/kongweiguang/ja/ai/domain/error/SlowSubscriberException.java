/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.error;

/**
 * Signals isolation of one subscriber whose bounded queue cannot accept more events.
 *
 * @author kongweiguang
 */
public class SlowSubscriberException extends JaException {
    /**
     * Creates the isolation signal without involving the main stream failure.
     *
     * @param message diagnostic containing the subscriber and queue bound
     */
    public SlowSubscriberException(String message) {
        super(JaErrorCode.SLOW_SUBSCRIBER, false, null, null, message, null);
    }

    /**
     * Creates the isolation signal with an underlying dispatch failure.
     *
     * @param message diagnostic containing the subscriber and queue bound
     * @param cause dispatch failure
     */
    public SlowSubscriberException(String message, Throwable cause) {
        super(JaErrorCode.SLOW_SUBSCRIBER, false, null, null, message, cause);
    }
}
