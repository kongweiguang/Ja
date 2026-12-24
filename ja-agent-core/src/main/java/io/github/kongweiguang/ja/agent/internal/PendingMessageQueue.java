/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.internal;

import io.github.kongweiguang.ja.agent.run.QueueDrainMode;

import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded thread-safe FIFO used as the common mechanism for strictly separate steering and
 * follow-up queues.
 *
 * <p>Both item count and UTF-8 / attachment payload bytes are validated against
 * {@link PendingQueuePolicy} on {@link #enqueue(UserMessage)} and {@link #restore(List)} so slow or
 * stuck runs cannot exhaust heap or discard existing queued items on overflow.
 *
 * @author kongweiguang
 */
public class PendingMessageQueue {
    private final PendingQueuePolicy policy;
    private final ArrayDeque<UserMessage> messages = new ArrayDeque<>();
    private final ArrayDeque<Long> messageSizes = new ArrayDeque<>();
    private long totalBytes;

    /** Creates a queue bounded by {@link PendingQueuePolicy#defaults()}. */
    public PendingMessageQueue() {
        this(PendingQueuePolicy.defaults());
    }

    /** Creates a queue enforcing the supplied item and byte bounds. */
    public PendingMessageQueue(PendingQueuePolicy policy) {
        this.policy = Objects.requireNonNull(policy, "policy");
    }

    /** Returns the memory bounds enforced by this queue. */
    public PendingQueuePolicy policy() {
        return policy;
    }

    /**
     * Appends one user message if item and cumulative byte limits allow it.
     *
     * @throws JaException with {@code EXECUTION_REJECTED} when adding the message would exceed
     *     {@link PendingQueuePolicy#maxItems()} or {@link PendingQueuePolicy#maxBytes()}
     */
    public synchronized void enqueue(UserMessage message) {
        Objects.requireNonNull(message, "message");
        long bytes = estimateMessageBytes(message);
        if (messages.size() >= policy.maxItems()) {
            throw JaException.executionRejected(
                    "Pending message queue reached maxItems limit (" + policy.maxItems() + ")");
        }
        if (bytes > policy.maxBytes() - totalBytes) {
            throw JaException.executionRejected(
                    "Pending message queue would exceed maxBytes limit (" + policy.maxBytes() + ")");
        }
        messages.addLast(message);
        messageSizes.addLast(bytes);
        totalBytes += bytes;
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
            long removedBytes = messageSizes.removeFirst();
            totalBytes = Math.max(0L, totalBytes - removedBytes);
        }
        if (messages.isEmpty()) {
            totalBytes = 0L;
        }
        return List.copyOf(drained);
    }

    /**
     * Returns up to the requested leading messages without removing them so queue capacity stays
     * reserved until durable persistence succeeds.
     */
    public synchronized List<UserMessage> peek(QueueDrainMode mode) {
        Objects.requireNonNull(mode, "mode");
        if (messages.isEmpty()) {
            return List.of();
        }
        if (mode == QueueDrainMode.ALL) {
            return List.copyOf(messages);
        }
        return List.of(messages.peekFirst());
    }

    /**
     * Removes up to {@code count} leading messages after durable persistence confirms consumption,
     * keeping byte accounting consistent.
     */
    public synchronized void consumeHead(int count) {
        if (count < 0) {
            throw JaException.invalidArgument("count cannot be negative");
        }
        int toRemove = Math.min(count, messages.size());
        for (int index = 0; index < toRemove; index++) {
            messages.removeFirst();
            long removedBytes = messageSizes.removeFirst();
            totalBytes = Math.max(0L, totalBytes - removedBytes);
        }
        if (messages.isEmpty()) {
            totalBytes = 0L;
        }
    }

    /** Returns an immutable snapshot of pending messages without draining the queue. */
    public synchronized List<UserMessage> snapshot() {
        return List.copyOf(messages);
    }

    /**
     * Validates that {@code messages} satisfies {@code policy} item and aggregate byte bounds
     * without mutating any queue state.
     *
     * <p>Sharing this check across live enqueue, checkpoint restoration, and turn-finalization
     * merges keeps every entry path subject to the same {@link PendingQueuePolicy} limits.
     *
     * @throws JaException with {@code EXECUTION_REJECTED} when {@code messages} exceeds
     *     {@link PendingQueuePolicy#maxItems()} or {@link PendingQueuePolicy#maxBytes()}
     */
    public static void validate(
            PendingQueuePolicy policy, List<UserMessage> messages, String queueName) {
        validateAndMeasure(policy, messages, queueName, null, null);
    }

    /**
     * Replaces the queue contents with the supplied messages in order.
     *
     * <p>All elements and aggregate bounds are validated before mutating existing state so a
     * malformed or oversized restore never loses pending messages.
     */
    public synchronized void restore(List<UserMessage> restored) {
        Objects.requireNonNull(restored, "restored");
        List<UserMessage> validated = new ArrayList<>(restored.size());
        List<Long> validatedSizes = new ArrayList<>(restored.size());
        long candidateBytes = validateAndMeasure(
                policy, restored, "Restored pending messages", validated, validatedSizes);
        messages.clear();
        messageSizes.clear();
        messages.addAll(validated);
        messageSizes.addAll(validatedSizes);
        totalBytes = candidateBytes;
    }

    /**
     * Validates item count, non-null entries, and saturating cumulative byte size against
     * {@code policy}, optionally populating snapshot lists for atomic restore.
     */
    private static long validateAndMeasure(
            PendingQueuePolicy policy,
            List<UserMessage> candidate,
            String queueName,
            List<UserMessage> validatedOut,
            List<Long> sizesOut) {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(candidate, "messages");
        String label = queueName == null || queueName.isBlank()
                ? "Pending message queue"
                : queueName;
        if (candidate.size() > policy.maxItems()) {
            throw JaException.executionRejected(
                    label + " (" + candidate.size()
                            + ") exceeds maxItems limit (" + policy.maxItems() + ")");
        }
        long candidateBytes = 0L;
        for (UserMessage message : candidate) {
            Objects.requireNonNull(message, "message");
            long bytes = estimateMessageBytes(message);
            if (bytes > policy.maxBytes() - candidateBytes) {
                throw JaException.executionRejected(
                        label + " exceeds maxBytes limit (" + policy.maxBytes() + ")");
            }
            if (validatedOut != null) {
                validatedOut.add(message);
            }
            if (sizesOut != null) {
                sizesOut.add(bytes);
            }
            candidateBytes += bytes;
        }
        return candidateBytes;
    }

    /** Removes every pending message and resets byte accounting. */
    public synchronized void clear() {
        messages.clear();
        messageSizes.clear();
        totalBytes = 0L;
    }

    /** Returns the current queue size. */
    public synchronized int size() {
        return messages.size();
    }

    /** Returns the cumulative estimated UTF-8 and attachment payload bytes currently queued. */
    public synchronized long totalBytes() {
        return totalBytes;
    }

    /** Returns whether no messages are pending. */
    public synchronized boolean isEmpty() {
        return messages.isEmpty();
    }

    /**
     * Estimates the byte footprint of one user message covering UTF-8 text blocks and attachment
     * metadata plus encoded payload length.
     */
    static long estimateMessageBytes(UserMessage message) {
        long total = 0L;
        for (ContentBlock block : message.content()) {
            long blockBytes = switch (block) {
                case TextContent text -> saturatingAdd(
                        utf8Bytes(text.text()), utf8Bytes(text.textSignature()));
                case ThinkingContent thinking -> saturatingAdd(
                        utf8Bytes(thinking.thinking()), utf8Bytes(thinking.thinkingSignature()));
                case ToolCall toolCall -> {
                    long sum = saturatingAdd(utf8Bytes(toolCall.id()), utf8Bytes(toolCall.name()));
                    sum = saturatingAdd(
                            sum,
                            toolCall.arguments() == null ? 0L : utf8Bytes(toolCall.arguments().toString()));
                    sum = saturatingAdd(sum, utf8Bytes(toolCall.argumentsError()));
                    yield saturatingAdd(sum, utf8Bytes(toolCall.thoughtSignature()));
                }
                case AttachmentContent attachment -> {
                    long sum = saturatingAdd(
                            utf8Bytes(attachment.modality().name()),
                            utf8Bytes(attachment.mimeType()));
                    if (attachment instanceof DocumentContent document) {
                        sum = saturatingAdd(sum, utf8Bytes(document.fileName()));
                    }
                    yield saturatingAdd(sum, utf8Bytes(attachment.base64Data()));
                }
            };
            total = saturatingAdd(total, blockBytes);
        }
        return total;
    }

    /** Counts UTF-8 encoded bytes for nullable strings without allocating intermediate byte arrays. */
    private static long utf8Bytes(String value) {
        if (value == null || value.isEmpty()) {
            return 0L;
        }
        long bytes = 0L;
        int length = value.length();
        for (int index = 0; index < length; index++) {
            char ch = value.charAt(index);
            if (ch < 0x80) {
                bytes += 1L;
            } else if (ch < 0x800) {
                bytes += 2L;
            } else if (Character.isHighSurrogate(ch)
                    && index + 1 < length
                    && Character.isLowSurrogate(value.charAt(index + 1))) {
                bytes += 4L;
                index++;
            } else {
                bytes += 3L;
            }
        }
        return bytes;
    }

    /** Adds non-negative counts without wrapping around {@link Long#MAX_VALUE}. */
    private static long saturatingAdd(long a, long b) {
        long sum = a + b;
        return sum < 0L ? Long.MAX_VALUE : sum;
    }
}
