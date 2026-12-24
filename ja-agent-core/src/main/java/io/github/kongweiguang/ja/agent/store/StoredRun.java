/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.session.SessionKey;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Durable run lifecycle record tracking phase, optimistic revision, fencing, profile, and accounting.
 *
 * <p>Replaces legacy ownership columns and redundant usage/duration projections with the single
 * {@link ExecutionFence}, {@link RunProfileSnapshot}, and {@link RunAccounting} contracts shared by
 * {@code RunEngine} and every {@link AgentStore} adapter.
 *
 * @author kongweiguang
 * @param key full tenant-scoped run identity
 * @param state current run lifecycle state
 * @param phase current durable execution phase
 * @param revision monotonically increasing compare-and-set revision
 * @param fence current lease owner and fencing generation, or {@code null} when unowned
 * @param firstEntryId first session entry created by this run, nullable if never appended
 * @param finalEntryId final assistant entry produced by this run, nullable until completed
 * @param profile frozen effective profile snapshot admitted for this run
 * @param accounting cumulative resource accounting snapshot
 * @param outputContractId optional structured-output contract identity
 * @param outputContractFingerprint optional structured-output contract fingerprint
 * @param parentSessionId optional parent session identity for a child run
 * @param parentRunId optional parent run identity for a child run
 * @param subrunDepth nested sub-run depth, non-negative
 * @param errorCode optional terminal error code
 * @param errorMessage optional terminal error message
 * @param terminalResultJson optional persisted terminal structured result JSON
 * @param createdAt creation timestamp truncated to milliseconds
 * @param updatedAt last update timestamp truncated to milliseconds
 * @param completedAt terminal completion timestamp truncated to milliseconds, nullable
 * @param cancellation optional durable cancellation intent requested without seizing ownership
 */
public record StoredRun(
        RunKey key,
        RunState state,
        ExecutionPhase phase,
        long revision,
        ExecutionFence fence,
        String firstEntryId,
        String finalEntryId,
        RunProfileSnapshot profile,
        RunAccounting accounting,
        String outputContractId,
        String outputContractFingerprint,
        String parentSessionId,
        String parentRunId,
        int subrunDepth,
        String errorCode,
        String errorMessage,
        JsonObject terminalResultJson,
        Instant createdAt,
        Instant updatedAt,
        Instant completedAt,
        CancellationIntent cancellation) {
    /** Creates a run record with no persisted cancellation intent. */
    public StoredRun(
            RunKey key,
            RunState state,
            ExecutionPhase phase,
            long revision,
            ExecutionFence fence,
            String firstEntryId,
            String finalEntryId,
            RunProfileSnapshot profile,
            RunAccounting accounting,
            String outputContractId,
            String outputContractFingerprint,
            String parentSessionId,
            String parentRunId,
            int subrunDepth,
            String errorCode,
            String errorMessage,
            JsonObject terminalResultJson,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt) {
        this(
                key,
                state,
                phase,
                revision,
                fence,
                firstEntryId,
                finalEntryId,
                profile,
                accounting,
                outputContractId,
                outputContractFingerprint,
                parentSessionId,
                parentRunId,
                subrunDepth,
                errorCode,
                errorMessage,
                terminalResultJson,
                createdAt,
                updatedAt,
                completedAt,
                null);
    }

    /** Validates invariants and normalizes persisted timestamps to millisecond precision. */
    public StoredRun {
        key = Objects.requireNonNull(key, "key");
        state = Objects.requireNonNull(state, "state");
        phase = Objects.requireNonNull(phase, "phase");
        if (revision < 0L) {
            throw new IllegalArgumentException("revision cannot be negative");
        }
        firstEntryId = optionalText(firstEntryId, "firstEntryId");
        finalEntryId = optionalText(finalEntryId, "finalEntryId");
        profile = Objects.requireNonNull(profile, "profile");
        accounting = Objects.requireNonNull(accounting, "accounting");
        outputContractId = optionalText(outputContractId, "outputContractId");
        outputContractFingerprint = optionalText(outputContractFingerprint, "outputContractFingerprint");
        if ((outputContractId == null) != (outputContractFingerprint == null)) {
            throw JaException.invalidArgument(
                    "outputContractId and outputContractFingerprint must either both be set or both be null");
        }
        parentSessionId = optionalText(parentSessionId, "parentSessionId");
        parentRunId = optionalText(parentRunId, "parentRunId");
        if (subrunDepth < 0) {
            throw new IllegalArgumentException("subrunDepth cannot be negative");
        }
        errorCode = optionalText(errorCode, "errorCode");
        createdAt = Objects.requireNonNull(createdAt, "createdAt").truncatedTo(ChronoUnit.MILLIS);
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt").truncatedTo(ChronoUnit.MILLIS);
        if (completedAt != null) {
            completedAt = completedAt.truncatedTo(ChronoUnit.MILLIS);
        }
    }

    /** Returns the owning tenant-scoped session identity. */
    public SessionKey sessionKey() {
        return key.sessionKey();
    }

    /** Returns the run identity within its owning session. */
    public String runId() {
        return key.runId();
    }

    /** Returns the owning session identifier string. */
    public String sessionId() {
        return key.sessionKey().sessionId();
    }

    /**
     * Returns {@code true} when a durable cancellation intent is recorded or the run state is
     * {@code CANCEL_REQUESTED}.
     */
    public boolean isCancelRequested() {
        return cancellation != null || state == RunState.CANCEL_REQUESTED;
    }

    /**
     * Returns the externally observable lifecycle state, surfacing
     * {@link RunState#CANCEL_REQUESTED} whenever a non-terminal run carries a durable cancellation
     * intent without mutating the underlying persisted state.
     *
     * @return effective lifecycle state
     */
    public RunState effectiveState() {
        return !state.isTerminal() && isCancelRequested() ? RunState.CANCEL_REQUESTED : state;
    }

    /** Allows null while rejecting blank optional identifiers. */
    private static String optionalText(String value, String name) {
        if (value == null) {
            return null;
        }
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
