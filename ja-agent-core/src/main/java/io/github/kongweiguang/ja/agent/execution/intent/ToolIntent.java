/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.intent;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import java.time.Instant;
import java.util.Objects;

/**
 * Durable ledger entry recording a tool call's frozen preflight snapshot, execution identity, and
 * confirmed or pending outcome.
 *
 * <p>Persisting every tool call before execution guarantees that crash recovery can distinguish
 * never-started calls, replay-safe in-flight calls, confirmed outcomes, and ambiguous side
 * effects without relying on separate approval-only tables.
 *
 * @author kongweiguang
 * @param run owning run key
 * @param batchId tool batch identifier within the run
 * @param callIndex zero-based call index preserving assistant tool-call order
 * @param toolCallId provider-assigned tool call identifier
 * @param toolName resolved tool name
 * @param arguments immutable validated argument snapshot
 * @param toolFingerprint hash/fingerprint of the tool schema and policy frozen at preflight
 * @param replayPolicy replay safety policy captured when the intent was prepared
 * @param executionKey stable business idempotency key generated when the intent is first stored
 * @param state current lifecycle state
 * @param attempt zero-based or monotonic attempt counter for this intent
 * @param generation fencing generation of the owner that last updated this intent
 * @param result confirmed tool result, or {@code null} while unresolved
 * @param resolutionActor optional actor who manually resolved an unknown outcome
 * @param resolutionReason optional rationale recorded during manual resolution
 * @param updatedAt last state update timestamp
 * @param origin authoritative tool origin captured at preflight to detect source drift on resume
 * @param projectedResult bounded safe projected tool result for model/wire replay, or {@code null}
 *     when identical to {@code result}
 */
public record ToolIntent(
        RunKey run,
        String batchId,
        int callIndex,
        String toolCallId,
        String toolName,
        JsonObject arguments,
        String toolFingerprint,
        ReplayPolicy replayPolicy,
        String executionKey,
        ToolIntentState state,
        int attempt,
        long generation,
        ToolResult result,
        String resolutionActor,
        String resolutionReason,
        Instant updatedAt,
        ToolOrigin origin,
        ToolResult projectedResult) {

    /** Validates required invariants so corrupted intents cannot enter or leave the ledger. */
    public ToolIntent {
        Objects.requireNonNull(run, "run");
        requireNonBlank(batchId, "batchId");
        requireNonNegative(callIndex, "callIndex");
        requireNonBlank(toolCallId, "toolCallId");
        requireNonBlank(toolName, "toolName");
        Objects.requireNonNull(arguments, "arguments");
        requireNonBlank(toolFingerprint, "toolFingerprint");
        Objects.requireNonNull(replayPolicy, "replayPolicy");
        requireNonBlank(executionKey, "executionKey");
        Objects.requireNonNull(state, "state");
        requireNonNegative(attempt, "attempt");
        if (generation < 0L) {
            throw new IllegalArgumentException("generation cannot be negative");
        }
        Objects.requireNonNull(updatedAt, "updatedAt");
        Objects.requireNonNull(origin, "origin");
    }

    /**
     * Backward-compatible constructor defaulting {@code projectedResult} to {@code null} so existing
     * callers treat {@link #result()} as both the durable receipt and projected output.
     */
    public ToolIntent(
            RunKey run,
            String batchId,
            int callIndex,
            String toolCallId,
            String toolName,
            JsonObject arguments,
            String toolFingerprint,
            ReplayPolicy replayPolicy,
            String executionKey,
            ToolIntentState state,
            int attempt,
            long generation,
            ToolResult result,
            String resolutionActor,
            String resolutionReason,
            Instant updatedAt,
            ToolOrigin origin) {
        this(
                run,
                batchId,
                callIndex,
                toolCallId,
                toolName,
                arguments,
                toolFingerprint,
                replayPolicy,
                executionKey,
                state,
                attempt,
                generation,
                result,
                resolutionActor,
                resolutionReason,
                updatedAt,
                origin,
                null);
    }

    /**
     * Backward-compatible constructor defaulting {@code origin} to {@link ToolOrigin#local()} and
     * {@code projectedResult} to {@code null} until callers pass explicit preflight or storage
     * values.
     */
    public ToolIntent(
            RunKey run,
            String batchId,
            int callIndex,
            String toolCallId,
            String toolName,
            JsonObject arguments,
            String toolFingerprint,
            ReplayPolicy replayPolicy,
            String executionKey,
            ToolIntentState state,
            int attempt,
            long generation,
            ToolResult result,
            String resolutionActor,
            String resolutionReason,
            Instant updatedAt) {
        this(
                run,
                batchId,
                callIndex,
                toolCallId,
                toolName,
                arguments,
                toolFingerprint,
                replayPolicy,
                executionKey,
                state,
                attempt,
                generation,
                result,
                resolutionActor,
                resolutionReason,
                updatedAt,
                ToolOrigin.local(),
                null);
    }

    /**
     * Returns the bounded safe projected result for model/wire replay when stored separately from
     * the durable business receipt, falling back to {@link #result()} for legacy entries.
     */
    public ToolResult effectiveProjectedResult() {
        return projectedResult != null ? projectedResult : result;
    }

    /** Returns the stable composite identifier for this intent within its run. */
    public String intentId() {
        return batchId + ":" + callIndex;
    }

    /**
     * Checks whether an in-flight intent may be replayed automatically under the original
     * {@code executionKey}.
     *
     * <p>All four recovery guards must hold simultaneously: the recorded policy is {@code SAFE},
     * the current registered tool policy is still {@code SAFE}, the tool fingerprint has not
     * drifted, and caller authorization remains valid. Any failure must transition the intent to
     * {@link ToolIntentState#OUTCOME_UNKNOWN} instead of risking duplicate side effects.
     */
    public boolean canSafeReplay(
            ReplayPolicy currentPolicy, String currentFingerprint, boolean authorized) {
        return state == ToolIntentState.RUNNING
                && replayPolicy == ReplayPolicy.SAFE
                && currentPolicy == ReplayPolicy.SAFE
                && toolFingerprint.equals(currentFingerprint)
                && authorized;
    }

    /** Rejects null or blank string fields consistently across record invariants. */
    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }

    /** Rejects negative ordinal or counter values. */
    private static int requireNonNegative(int value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " cannot be negative");
        }
        return value;
    }
}
