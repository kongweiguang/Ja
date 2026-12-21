/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Immutable continuation checkpoint required to resume a suspended run without issuing another
 * model request or replaying already-executed side effects.
 *
 * @author kongweiguang
 * @param runId owning run identity
 * @param operationKey optional idempotent session operation key
 * @param firstEntryId first history entry identity created by the run, nullable only if absent
 * @param turnIndex zero-based current turn index
 * @param totalUsage accumulated usage before suspension
 * @param activeDuration accumulated execution time before suspension
 * @param routeFingerprint safe fingerprint of the resolved model route
 * @param thinkingLevel effective reasoning level
 * @param outputContractId optional structured output contract identity
 * @param outputContractFingerprint optional structured output contract fingerprint
 * @param correctionAttempts number of structured output correction attempts already used
 * @param subRunDepth nested sub-run depth of the suspended run
 * @param pendingSteering immutable steering queue snapshot
 * @param pendingFollowUps immutable follow-up queue snapshot
 * @param effectiveStrategy resolved structured-output strategy mode, nullable when not structured
 * @param nativeFallbackUsed whether the single AUTO native-to-tool fallback was already consumed
 */
public record RunContinuation(
        String runId,
        String operationKey,
        String firstEntryId,
        int turnIndex,
        Usage totalUsage,
        Duration activeDuration,
        String routeFingerprint,
        ThinkingLevel thinkingLevel,
        String outputContractId,
        String outputContractFingerprint,
        int correctionAttempts,
        int subRunDepth,
        List<UserMessage> pendingSteering,
        List<UserMessage> pendingFollowUps,
        OutputStrategyMode effectiveStrategy,
        boolean nativeFallbackUsed) {
    /** Validates required checkpoint fields and defensively copies both pending user queues. */
    public RunContinuation {
        runId = ApprovalValidation.requireId(runId, "runId");
        if (turnIndex < 0) {
            throw new IllegalArgumentException("turnIndex cannot be negative");
        }
        totalUsage = Objects.requireNonNull(totalUsage, "totalUsage");
        activeDuration = Objects.requireNonNull(activeDuration, "activeDuration");
        if (activeDuration.isNegative()) {
            throw new IllegalArgumentException("activeDuration cannot be negative");
        }
        routeFingerprint = Objects.requireNonNull(routeFingerprint, "routeFingerprint");
        thinkingLevel = Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        if (correctionAttempts < 0) {
            throw new IllegalArgumentException("correctionAttempts cannot be negative");
        }
        if (subRunDepth < 0) {
            throw new IllegalArgumentException("subRunDepth cannot be negative");
        }
        pendingSteering = List.copyOf(Objects.requireNonNull(pendingSteering, "pendingSteering"));
        pendingFollowUps = List.copyOf(Objects.requireNonNull(pendingFollowUps, "pendingFollowUps"));
    }

    /**
     * Advances exactly one model turn while preserving every accounting and queue field.
     *
     * <p>Used only for the atomic post-tool checkpoint: tool results belong to the current turn,
     * and recovery must continue at the following model turn without replaying those tools.
     */
    public RunContinuation nextPostToolTurn() {
        return new RunContinuation(
                runId,
                operationKey,
                firstEntryId,
                Math.addExact(turnIndex, 1),
                totalUsage,
                activeDuration,
                routeFingerprint,
                thinkingLevel,
                outputContractId,
                outputContractFingerprint,
                correctionAttempts,
                subRunDepth,
                pendingSteering,
                pendingFollowUps,
                effectiveStrategy,
                nativeFallbackUsed);
    }

    /**
     * Backward-compatible 14-arg constructor delegating with no effective strategy and no native
     * fallback consumed, preserving source compatibility for existing callers and persisted records.
     */
    public RunContinuation(
            String runId,
            String operationKey,
            String firstEntryId,
            int turnIndex,
            Usage totalUsage,
            Duration activeDuration,
            String routeFingerprint,
            ThinkingLevel thinkingLevel,
            String outputContractId,
            String outputContractFingerprint,
            int correctionAttempts,
            int subRunDepth,
            List<UserMessage> pendingSteering,
            List<UserMessage> pendingFollowUps) {
        this(
                runId,
                operationKey,
                firstEntryId,
                turnIndex,
                totalUsage,
                activeDuration,
                routeFingerprint,
                thinkingLevel,
                outputContractId,
                outputContractFingerprint,
                correctionAttempts,
                subRunDepth,
                pendingSteering,
                pendingFollowUps,
                null,
                false);
    }
}
