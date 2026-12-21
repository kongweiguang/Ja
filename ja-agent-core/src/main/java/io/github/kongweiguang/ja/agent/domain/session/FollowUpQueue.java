/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import java.util.Optional;

/**
 * Outer-loop queue polled only after the inner loop reaches a natural stopping point.
 *
 * @author kongweiguang
 */
public final class FollowUpQueue {
    private final PendingMessageQueue delegate = new PendingMessageQueue();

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

    /** Returns whether no follow-up is pending. */
    public boolean isEmpty() {
        return delegate.isEmpty();
    }
}
