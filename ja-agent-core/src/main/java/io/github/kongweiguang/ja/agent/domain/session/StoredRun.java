/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Durable run lifecycle record used for exact recovery of a specific run instead of inferring
 * terminal results from the session's current active path.
 *
 * @author kongweiguang
 * @param sessionKey owning tenant-scoped session identity
 * @param runId unique run identity within the session
 * @param state current run lifecycle state
 * @param version optimistic-lock version of the run record
 * @param firstEntryId first session entry created by this run, nullable if execution never appended
 * @param finalEntryId final assistant entry produced by this run, nullable until completed
 * @param turns completed model turns, non-negative
 * @param totalUsage accumulated token usage
 * @param activeDuration accumulated active execution duration, non-negative
 * @param outputContractId optional structured-output contract identity
 * @param outputContractFingerprint optional structured-output contract fingerprint
 * @param parentSessionId optional parent session identity for a child run
 * @param parentRunId optional parent run identity for a child run
 * @param depth nested sub-run depth, non-negative
 * @param errorCode optional terminal error code
 * @param errorMessage optional terminal error message
 * @param createdAt creation time truncated to milliseconds
 * @param updatedAt last update time truncated to milliseconds
 * @param completedAt terminal completion time truncated to milliseconds, nullable while running
 */
public record StoredRun(
        SessionKey sessionKey,
        String runId,
        RunState state,
        long version,
        String firstEntryId,
        String finalEntryId,
        int turns,
        Usage totalUsage,
        Duration activeDuration,
        String outputContractId,
        String outputContractFingerprint,
        String parentSessionId,
        String parentRunId,
        int depth,
        String errorCode,
        String errorMessage,
        Instant createdAt,
        Instant updatedAt,
        Instant completedAt) {
    /** Validates persistence boundaries, required fields, and millisecond timestamp precision. */
    public StoredRun {
        sessionKey = Objects.requireNonNull(sessionKey, "sessionKey");
        runId = requireText(runId, "runId");
        state = Objects.requireNonNull(state, "state");
        if (version < 0) {
            throw new IllegalArgumentException("version cannot be negative");
        }
        firstEntryId = optionalText(firstEntryId, "firstEntryId");
        finalEntryId = optionalText(finalEntryId, "finalEntryId");
        if (turns < 0) {
            throw new IllegalArgumentException("turns cannot be negative");
        }
        totalUsage = Objects.requireNonNull(totalUsage, "totalUsage");
        activeDuration = Objects.requireNonNull(activeDuration, "activeDuration");
        if (activeDuration.isNegative()) {
            throw new IllegalArgumentException("activeDuration cannot be negative");
        }
        outputContractId = optionalText(outputContractId, "outputContractId");
        outputContractFingerprint = optionalText(outputContractFingerprint, "outputContractFingerprint");
        parentSessionId = optionalText(parentSessionId, "parentSessionId");
        parentRunId = optionalText(parentRunId, "parentRunId");
        if (depth < 0) {
            throw new IllegalArgumentException("depth cannot be negative");
        }
        errorCode = optionalText(errorCode, "errorCode");
        createdAt = Objects.requireNonNull(createdAt, "createdAt").truncatedTo(ChronoUnit.MILLIS);
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt").truncatedTo(ChronoUnit.MILLIS);
        if (completedAt != null) {
            completedAt = completedAt.truncatedTo(ChronoUnit.MILLIS);
        }
    }

    /** Requires a non-null, non-blank string field. */
    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }

    /** Allows null while rejecting blank optional identifiers. */
    private static String optionalText(String value, String name) {
        if (value == null) {
            return null;
        }
        return requireText(value, name);
    }
}
