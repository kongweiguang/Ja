/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Small thread-safe FIFO used as the common mechanism for strictly separate steering and follow-up queues.
 *
 * @author kongweiguang
 */
public class PendingMessageQueue {
    private final ArrayDeque<UserMessage> messages = new ArrayDeque<>();

    /** Appends one user message. */
    public synchronized void enqueue(UserMessage message) {
        messages.addLast(Objects.requireNonNull(message, "message"));
    }

    /** Appends one text user message. */
    public void enqueue(String text) {
        enqueue(UserMessage.text(text));
    }

    /** Returns the oldest message without removing it. */
    public synchronized Optional<UserMessage> peek() {
        return Optional.ofNullable(messages.peekFirst());
    }

    /** Drains according to the configured batching policy. */
    public synchronized List<UserMessage> drain(QueueDrainMode mode) {
        Objects.requireNonNull(mode, "mode");
        int count = mode == QueueDrainMode.ALL ? messages.size() : Math.min(1, messages.size());
        List<UserMessage> drained = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            drained.add(messages.removeFirst());
        }
        return List.copyOf(drained);
    }

    /** Removes every pending message. */
    public synchronized void clear() {
        messages.clear();
    }

    /** Returns the current queue size. */
    public synchronized int size() {
        return messages.size();
    }

    /** Returns whether no messages are pending. */
    public synchronized boolean isEmpty() {
        return messages.isEmpty();
    }
}
