/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import java.util.Optional;

/**
 * Inner-loop queue whose messages are injected after the current tool turn, never as outer follow-ups.
 *
 * @author kongweiguang
 */
public final class SteeringQueue {
    private final PendingMessageQueue delegate = new PendingMessageQueue();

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

    /** Returns whether no steering message is pending. */
    public boolean isEmpty() {
        return delegate.isEmpty();
    }
}
