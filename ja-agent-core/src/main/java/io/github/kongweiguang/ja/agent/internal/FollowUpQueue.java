/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.internal;

import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.util.List;
import java.util.Optional;

/**
 * Outer-loop queue polled only after the inner loop reaches a natural stopping point.
 *
 * @author kongweiguang
 */
public final class FollowUpQueue {
    private final PendingMessageQueue delegate;

    /** Creates a follow-up queue using {@link PendingQueuePolicy#defaults()}. */
    public FollowUpQueue() {
        this(PendingQueuePolicy.defaults());
    }

    /** Creates a follow-up queue bounded by the supplied policy. */
    public FollowUpQueue(PendingQueuePolicy policy) {
        this.delegate = new PendingMessageQueue(policy);
    }

    /** Appends one follow-up message. */
    public void enqueue(UserMessage message) {
        delegate.enqueue(message);
    }

    /** Appends one text follow-up message. */
    public void enqueue(String text) {
        delegate.enqueue(text);
    }

    /** Returns the oldest follow-up without removing it. */
    public Optional<UserMessage> peek() {
        return delegate.peek();
    }

    /** Drains follow-ups using the configured outer-loop mode. */
    public List<UserMessage> drain(QueueDrainMode mode) {
        return delegate.drain(mode);
    }

    /** Clears pending follow-up messages. */
    public void clear() {
        delegate.clear();
    }

    /** Returns the pending follow-up count. */
    public int size() {
        return delegate.size();
    }

    /** Returns the cumulative estimated bytes currently queued. */
    public long totalBytes() {
        return delegate.totalBytes();
    }

    /** Returns whether no follow-up is pending. */
    public boolean isEmpty() {
        return delegate.isEmpty();
    }
}
