/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import java.util.Objects;

/**
 * Snapshot of accounted context token usage relative to the active {@link ContextPolicy}.
 *
 * @author kongweiguang
 * @param systemTokens tokens consumed by system instructions
 * @param toolSchemaTokens tokens consumed by declared tool schemas
 * @param responseSchemaTokens tokens consumed by structured output schema constraints
 * @param conversationTokens tokens consumed by user, assistant, and summary messages
 * @param toolObservationTokens tokens consumed by tool-result observations
 * @param attachmentTokens estimated tokens consumed by retained attachments
 * @param estimatedInputTokens raw local estimate across all prompt components
 * @param effectiveInputTokens estimate used for compaction decisions after calibration/anchoring
 * @param inputLimitTokens effective input limit from policy
 * @param triggerTokens automatic compaction trigger threshold from policy
 * @param targetTokens post-compaction target budget from policy
 * @param contextWindowTokens total model context window from policy
 * @param outputReserveTokens tokens reserved for assistant output from policy
 * @param source provenance of {@code effectiveInputTokens}
 * @param latestCompactionEntryId id of the active compaction boundary entry, or null if none
 * @param compactionCount number of compaction entries observed on the active path
 */
public record ContextUsage(
        long systemTokens,
        long toolSchemaTokens,
        long responseSchemaTokens,
        long conversationTokens,
        long toolObservationTokens,
        long attachmentTokens,
        long estimatedInputTokens,
        long effectiveInputTokens,
        long inputLimitTokens,
        long triggerTokens,
        long targetTokens,
        long contextWindowTokens,
        long outputReserveTokens,
        EstimateSource source,
        String latestCompactionEntryId,
        long compactionCount) {
    /** Validates non-negative accounting counters and required estimate provenance. */
    public ContextUsage {
        requireNonNegative(systemTokens, "systemTokens");
        requireNonNegative(toolSchemaTokens, "toolSchemaTokens");
        requireNonNegative(responseSchemaTokens, "responseSchemaTokens");
        requireNonNegative(conversationTokens, "conversationTokens");
        requireNonNegative(toolObservationTokens, "toolObservationTokens");
        requireNonNegative(attachmentTokens, "attachmentTokens");
        requireNonNegative(estimatedInputTokens, "estimatedInputTokens");
        requireNonNegative(effectiveInputTokens, "effectiveInputTokens");
        requireNonNegative(inputLimitTokens, "inputLimitTokens");
        requireNonNegative(triggerTokens, "triggerTokens");
        requireNonNegative(targetTokens, "targetTokens");
        requireNonNegative(contextWindowTokens, "contextWindowTokens");
        requireNonNegative(outputReserveTokens, "outputReserveTokens");
        Objects.requireNonNull(source, "source");
        requireNonNegative(compactionCount, "compactionCount");
    }

    /** Returns an empty heuristic usage snapshot populated with the policy's limits. */
    public static ContextUsage empty(ContextPolicy policy) {
        Objects.requireNonNull(policy, "policy");
        return new ContextUsage(
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                0L,
                policy.inputLimitTokens(),
                policy.triggerTokens(),
                policy.targetTokens(),
                policy.budget().contextWindowTokens(),
                policy.budget().outputReserveTokens(),
                EstimateSource.HEURISTIC,
                null,
                0L);
    }

    /** Returns the ratio of effective input tokens to the policy input limit. */
    public double utilizationRatio() {
        return inputLimitTokens <= 0L ? 0.0 : (double) effectiveInputTokens / inputLimitTokens;
    }

    /** Returns whether effective input usage has reached or exceeded the compaction trigger. */
    public boolean exceedsTrigger() {
        return effectiveInputTokens >= triggerTokens;
    }

    /** Rejects negative token counters that would distort utilization or telemetry. */
    private static void requireNonNegative(long value, String name) {
        if (value < 0L) {
            throw new IllegalArgumentException(name + " cannot be negative");
        }
    }
}
