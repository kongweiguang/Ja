/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.execution;

import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import java.util.Objects;

/**
 * Separated steering and follow-up message queues persisted with a run checkpoint.
 *
 * <p>Keeping both queues distinct enforces the two-level loop boundary: steering messages interrupt
 * between tool batches, while follow-up messages drain only after a natural turn completion.
 *
 * @author kongweiguang
 * @param steering immutable snapshot of queued steering messages
 * @param followUp immutable snapshot of queued follow-up messages
 */
public record PendingQueues(List<UserMessage> steering, List<UserMessage> followUp) {
    /** Enforces non-null queue containers and captures defensive immutable copies. */
    public PendingQueues {
        Objects.requireNonNull(steering, "steering");
        Objects.requireNonNull(followUp, "followUp");
        steering = List.copyOf(steering);
        followUp = List.copyOf(followUp);
    }

    /**
     * Returns an empty pair of steering and follow-up queues.
     *
     * @return immutable empty queues
     */
    public static PendingQueues empty() {
        return new PendingQueues(List.of(), List.of());
    }
}
