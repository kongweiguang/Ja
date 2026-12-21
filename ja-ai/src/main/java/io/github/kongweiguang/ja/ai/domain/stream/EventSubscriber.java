/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.stream;

/**
 * Observer callback contract isolated per subscriber.
 *
 * @author kongweiguang
 * @param <E> event payload type
 */
public interface EventSubscriber<E> {
    /** Handles one sequenced event. */
    void onEvent(SequencedEvent<E> event);

    /** Handles stream or subscriber failure; the default intentionally ignores it. */
    default void onError(Throwable error) {
    }

    /** Handles normal stream completion; the default intentionally ignores it. */
    default void onComplete() {
    }
}
