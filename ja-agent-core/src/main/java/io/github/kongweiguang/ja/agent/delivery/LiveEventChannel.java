/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import io.github.kongweiguang.ja.agent.store.RunEventJournal;

import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;

/**
 * Pluggable transient fan-out SPI for live token deltas and streaming run events.
 *
 * <p>Decoupled from durable {@link RunEventJournal} storage so hosts can swap the default in-memory
 * implementation for a broker without persisting per-token deltas to JDBC.
 *
 * @author kongweiguang
 */
public interface LiveEventChannel {
    /** Publishes one sequenced live event to active subscribers for {@code runKey}. */
    void publish(RunKey runKey, SequencedEvent<AgentEvent> event);

    /**
     * Subscribes to live events for {@code runKey}.
     *
     * @return closeable registration handle whose {@code close()} detaches only this subscriber
     */
    AutoCloseable subscribe(RunKey runKey, EventSubscriber<SequencedEvent<AgentEvent>> subscriber);
}
