/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.internal;

import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.util.List;
import java.util.Optional;

/**
 * Inner-loop queue whose messages are injected after the current tool turn, never as outer follow-ups.
 *
 * @author kongweiguang
 */
public final class SteeringQueue {
    private final PendingMessageQueue delegate;

    /** Creates a steering queue using {@link PendingQueuePolicy#defaults()}. */
    public SteeringQueue() {
        this(PendingQueuePolicy.defaults());
    }

    /** Creates a steering queue bounded by the supplied policy. */
    public SteeringQueue(PendingQueuePolicy policy) {
        this.delegate = new PendingMessageQueue(policy);
    }

    /** Appends one steering message. */
    public void enqueue(UserMessage message) {
        delegate.enqueue(message);
    }

    /** Appends one text steering message. */
    public void enqueue(String text) {
        delegate.enqueue(text);
    }

    /** Returns the oldest steering message without removing it. */
    public Optional<UserMessage> peek() {
        return delegate.peek();
    }

    /** Drains steering messages using the configured inner-loop mode. */
    public List<UserMessage> drain(QueueDrainMode mode) {
        return delegate.drain(mode);
    }

    /** Clears pending steering messages. */
    public void clear() {
        delegate.clear();
    }

    /** Returns the pending steering count. */
    public int size() {
        return delegate.size();
    }

    /** Returns the cumulative estimated bytes currently queued. */
    public long totalBytes() {
        return delegate.totalBytes();
    }

    /** Returns whether no steering message is pending. */
    public boolean isEmpty() {
        return delegate.isEmpty();
    }
}
