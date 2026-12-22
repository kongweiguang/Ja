/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import java.util.Objects;

/**
 * Explicit outcome of a compaction attempt distinguishing committed boundaries from no-ops.
 *
 * @author kongweiguang
 */
public sealed interface CompactionResult permits CompactionResult.Applied, CompactionResult.Skipped {
    /** Explains why a compaction attempt did not append a new session boundary. */
    enum SkipReason {
        /** Automatic compaction or overflow recovery is disabled by policy. */
        DISABLED,
        /** Effective usage remained below the policy trigger threshold. */
        BELOW_THRESHOLD,
        /** Active history has no removable entries before the current boundary. */
        NOTHING_TO_COMPACT,
        /** No safe turn or tool-pair boundary exists to cut without breaking replay validity. */
        NO_SAFE_BOUNDARY,
        /** The requested operation or boundary was already compacted. */
        ALREADY_COMPACTED,
        /** Summarizing the candidate range would not reduce context token count. */
        NO_TOKEN_GAIN
    }

    /** Compaction appended a durable boundary entry to the session tree. */
    record Applied(String entryId, CompactionPayload payload, CompactionTrigger trigger)
            implements CompactionResult {
        /** Validates committed boundary identity and payload metadata. */
        public Applied {
            Objects.requireNonNull(entryId, "entryId");
            if (entryId.isBlank()) {
                throw new IllegalArgumentException("entryId cannot be blank");
            }
            Objects.requireNonNull(payload, "payload");
            Objects.requireNonNull(trigger, "trigger");
        }
    }

    /** Compaction made no durable change and reports the reason alongside measured usage. */
    record Skipped(SkipReason reason, ContextUsage usage) implements CompactionResult {
        /** Validates skip reason and observed context usage. */
        public Skipped {
            Objects.requireNonNull(reason, "reason");
            Objects.requireNonNull(usage, "usage");
        }
    }
}
