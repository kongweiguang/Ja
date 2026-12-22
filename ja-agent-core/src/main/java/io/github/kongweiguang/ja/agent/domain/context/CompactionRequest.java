/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.context;

import java.util.Objects;

/**
 * Caller request describing why and how a compaction pass should execute.
 *
 * @author kongweiguang
 * @param trigger reason compaction was initiated
 * @param customInstructions optional summarization guidance, normalized to null when blank
 * @param operationKey optional idempotency or deduplication key, normalized to null when blank
 */
public record CompactionRequest(
        CompactionTrigger trigger, String customInstructions, String operationKey) {
    /** Validates the trigger and normalizes blank optional strings to null. */
    public CompactionRequest {
        Objects.requireNonNull(trigger, "trigger");
        customInstructions = normalizeOptional(customInstructions);
        operationKey = normalizeOptional(operationKey);
    }

    /** Creates a manual compaction request without custom instructions. */
    public static CompactionRequest manual() {
        return new CompactionRequest(CompactionTrigger.MANUAL, null, null);
    }

    /** Creates a manual compaction request with optional custom summarization instructions. */
    public static CompactionRequest manual(String customInstructions) {
        return new CompactionRequest(CompactionTrigger.MANUAL, customInstructions, null);
    }

    /** Creates an automatic threshold-triggered compaction request. */
    public static CompactionRequest threshold() {
        return new CompactionRequest(CompactionTrigger.THRESHOLD, null, null);
    }

    /** Creates a reactive overflow-recovery compaction request. */
    public static CompactionRequest overflow() {
        return new CompactionRequest(CompactionTrigger.OVERFLOW, null, null);
    }

    /** Treats blank optional text as absent so downstream checks only inspect null. */
    private static String normalizeOptional(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }
}
