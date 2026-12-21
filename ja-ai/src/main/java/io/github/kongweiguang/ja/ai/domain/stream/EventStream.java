/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.stream;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Multi-subscriber event stream with replay history, a terminal result, and cooperative cancellation.
 *
 * @author kongweiguang
 * @param <E> event type
 * @param <R> final result type
 */
public interface EventStream<E, R> extends AutoCloseable {
    /**
     * Subscribes and replays retained history before live events, preventing fast producers from causing loss.
     *
     * @return subscription removal handle
     */
    AutoCloseable subscribe(EventSubscriber<E> subscriber);

    /** Subscribes a simple event consumer with default terminal callbacks. */
    default AutoCloseable onEvent(Consumer<SequencedEvent<E>> consumer) {
        Objects.requireNonNull(consumer, "consumer");
        return subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<E> event) {
                consumer.accept(event);
            }
        });
    }

    /** Returns retained events whose sequence is strictly greater than {@code afterSequence}. */
    List<SequencedEvent<E>> historySince(long afterSequence);

    /** Returns the single terminal result, completed exceptionally on failure or cancellation. */
    CompletionStage<R> result();

    /** Cancels production and terminates observers; repeated calls have no additional effect. */
    void cancel(String reason);

    /** Cancels and releases all subscriber resources. */
    @Override
    void close();
}
