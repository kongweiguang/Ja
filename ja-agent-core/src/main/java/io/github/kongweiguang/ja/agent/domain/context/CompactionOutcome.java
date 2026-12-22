/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.util.Objects;

/**
 * Unified outcome of a compaction attempt covering applied, skipped, failed, and cancelled states.
 *
 * <p>Always carries consumed {@code summaryUsage} and elapsed {@code duration} so skipped attempts
 * (such as {@link SkipReason#NO_TOKEN_GAIN}) never drop spent tokens or leak open observations.
 *
 * @author kongweiguang
 * @param status terminal status of the compaction attempt
 * @param payload compaction boundary payload, required when {@code status == CompactionStatus.APPLIED}
 * @param summaryUsage provider token usage consumed during summarization, defaulting to {@link Usage#ZERO}
 * @param duration elapsed duration of the attempt, defaulting to {@link Duration#ZERO}
 * @param reason optional human-readable reason for skipped, failed, or cancelled outcomes
 */
public record CompactionOutcome(
        CompactionStatus status,
        CompactionPayload payload,
        Usage summaryUsage,
        Duration duration,
        String reason) {
    /** Canonical machine-readable reasons why a compaction attempt was skipped. */
    public enum SkipReason {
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

    /** Validates status, non-negative duration, applied payload presence, and normalizes defaults. */
    public CompactionOutcome {
        Objects.requireNonNull(status, "status");
        summaryUsage = summaryUsage == null ? Usage.ZERO : summaryUsage;
        duration = duration == null ? Duration.ZERO : duration;
        if (duration.isNegative()) {
            throw new IllegalArgumentException("duration cannot be negative");
        }
        if (status == CompactionStatus.APPLIED && payload == null) {
            throw new IllegalArgumentException("payload is required when status is APPLIED");
        }
        if (reason != null) {
            String trimmed = reason.strip();
            reason = trimmed.isEmpty() ? null : trimmed;
        }
    }

    /** Creates an applied compaction outcome carrying its boundary, summary usage, and duration. */
    public static CompactionOutcome applied(
            CompactionPayload payload, Usage summaryUsage, Duration duration) {
        return new CompactionOutcome(
                CompactionStatus.APPLIED,
                Objects.requireNonNull(payload, "payload"),
                summaryUsage,
                duration,
                null);
    }

    /** Creates a skipped outcome preserving any summary usage already incurred. */
    public static CompactionOutcome skipped(String reason, Usage summaryUsage, Duration duration) {
        return new CompactionOutcome(CompactionStatus.SKIPPED, null, summaryUsage, duration, reason);
    }

    /** Creates a skipped outcome from a canonical {@link SkipReason}. */
    public static CompactionOutcome skipped(
            SkipReason reason, Usage summaryUsage, Duration duration) {
        return skipped(Objects.requireNonNull(reason, "reason").name(), summaryUsage, duration);
    }

    /** Creates a skipped outcome with zero summary usage and zero duration. */
    public static CompactionOutcome skipped(String reason) {
        return skipped(reason, Usage.ZERO, Duration.ZERO);
    }

    /** Creates a failed outcome preserving any summary usage already incurred. */
    public static CompactionOutcome failed(String reason, Usage summaryUsage, Duration duration) {
        return new CompactionOutcome(CompactionStatus.FAILED, null, summaryUsage, duration, reason);
    }

    /** Creates a cancelled outcome preserving any summary usage already incurred. */
    public static CompactionOutcome cancelled(String reason, Usage summaryUsage, Duration duration) {
        return new CompactionOutcome(CompactionStatus.CANCELLED, null, summaryUsage, duration, reason);
    }

    /** Returns whether this outcome produced a compaction boundary ready to commit. */
    public boolean isApplied() {
        return status == CompactionStatus.APPLIED;
    }
}
