/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.stream;

/**
 * Synchronous, lossless internal callback for ordered assistant stream events.
 *
 * <p>Unlike {@link EventStream} subscribers, which are bounded and isolate slow observers, this
 * sink carries events required by the core runtime and must not drop deltas on fast streams.
 * Implementations should remain fast and non-blocking because they run on the producer thread.
 *
 * @author kongweiguang
 */
@FunctionalInterface
public interface ModelEventSink {
    /** Shared no-op sink used when no internal consumer is attached. */
    ModelEventSink NOOP = event -> {};

    /** Receives one ordered model event synchronously on the producer thread. */
    void accept(AssistantMessageEvent event);

    /** Returns the shared no-op sink. */
    static ModelEventSink noop() {
        return NOOP;
    }
}
