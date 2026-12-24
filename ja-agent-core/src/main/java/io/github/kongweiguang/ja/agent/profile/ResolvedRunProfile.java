/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.profile;

import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalConstraints;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import java.util.Objects;

/**
 * The immutable policy view bound to one admitted or recovered run.
 *
 * <p>The definition remains the historically pinned profile while the snapshot remains the
 * caller's frozen narrowing. Approval policy is deliberately recomputed from the runtime base
 * whenever active authorization is refreshed: tightening an already tightened policy would
 * otherwise create a new revision on every turn and make stable approvals look stale.
 *
 * @author kongweiguang
 * @param definition historically pinned profile definition used for prompt and policy inheritance
 * @param snapshot frozen effective profile and caller overrides
 * @param effectiveApprovalPolicy runtime policy narrowed by ceiling, snapshot, and active constraints
 * @param effectiveContextPolicy snapshot context policy, or the runtime default for legacy snapshots
 * @param effectiveMaxTurns strictest non-null turn ceiling
 */
public record ResolvedRunProfile(
        RunProfile definition,
        RunProfileSnapshot snapshot,
        ApprovalPolicy effectiveApprovalPolicy,
        ContextPolicy effectiveContextPolicy,
        int effectiveMaxTurns) {
    /** Validates the bound policy view without retaining any live resolver or provider. */
    public ResolvedRunProfile {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(effectiveApprovalPolicy, "effectiveApprovalPolicy");
        Objects.requireNonNull(effectiveContextPolicy, "effectiveContextPolicy");
        if (effectiveMaxTurns <= 0) {
            throw new IllegalArgumentException("effectiveMaxTurns must be positive");
        }
    }

    /**
     * Resolves the effective policy for admission or a live authorization refresh.
     *
     * <p>The order is significant and intentional: runtime, ceiling, frozen snapshot, then the
     * currently active profile. The last layer is omitted at admission and included on recovery
     * so newly tightened active constraints invalidate stale approval fingerprints immediately.
     */
    public static ResolvedRunProfile from(
            RunProfile definition,
            RunProfileSnapshot snapshot,
            ApprovalPolicy runtimeApprovalPolicy,
            ContextPolicy runtimeContextPolicy,
            int runtimeMaxTurns,
            ProfileCeiling ceiling) {
        return from(
                definition,
                snapshot,
                runtimeApprovalPolicy,
                runtimeContextPolicy,
                runtimeMaxTurns,
                ceiling,
                (RunProfile) null);
    }

    /**
     * Resolves the effective policy with current active-profile approval constraints applied.
     *
     * <p>Active prompt, context, and model choices do not replace the pinned definition or
     * snapshot; only authorization and approval tightening are live inputs.
     */
    public static ResolvedRunProfile from(
            RunProfile definition,
            RunProfileSnapshot snapshot,
            ApprovalPolicy runtimeApprovalPolicy,
            ContextPolicy runtimeContextPolicy,
            int runtimeMaxTurns,
            ProfileCeiling ceiling,
            RunProfile activeProfile) {
        Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(runtimeApprovalPolicy, "runtimeApprovalPolicy");
        Objects.requireNonNull(runtimeContextPolicy, "runtimeContextPolicy");
        ProfileCeiling effectiveCeiling =
                ceiling == null ? ProfileCeiling.unrestricted() : ceiling;
        ApprovalConstraints activeConstraints = activeProfile == null
                ? ApprovalConstraints.none()
                : activeProfile.approvalConstraints();
        ApprovalPolicy effectiveApproval = runtimeApprovalPolicy
                .tighten(effectiveCeiling.approvalConstraints())
                .tighten(snapshot.approvalConstraints())
                .tighten(activeConstraints);
        ContextPolicy effectiveContext = snapshot.contextPolicy() != null
                ? snapshot.contextPolicy()
                : runtimeContextPolicy;
        int effectiveMaxTurns = minNullable(
                runtimeMaxTurns,
                effectiveCeiling.maxTurns(),
                snapshot.maxTurns());
        return new ResolvedRunProfile(
                definition,
                snapshot,
                effectiveApproval,
                effectiveContext,
                effectiveMaxTurns);
    }

    /**
     * Resolves a legacy direct-engine snapshot when no profile resolver was configured.
     *
     * <p>Production sessions always supply the real pinned definition. This adapter exists only
     * for backward-compatible direct {@code RunEngine} tests and embedders; it cannot restore
     * prompt text which was never persisted in the snapshot.
     */
    public static ResolvedRunProfile fromSnapshot(
            RunProfileSnapshot snapshot,
            ApprovalPolicy runtimeApprovalPolicy,
            ContextPolicy runtimeContextPolicy,
            int runtimeMaxTurns,
            ProfileCeiling ceiling) {
        Objects.requireNonNull(snapshot, "snapshot");
        RunProfile definition = RunProfile.builder(snapshot.profileId(), snapshot.defaultModel())
                .candidateModels(snapshot.candidateModels())
                .defaultBudget(snapshot.budget())
                .toolExecutionPolicy(snapshot.toolExecutionPolicy())
                .loopGuardPolicy(snapshot.loopGuardPolicy())
                .cachePolicy(snapshot.cachePolicy())
                .thinkingLevel(snapshot.thinkingLevel())
                .subRunPolicy(snapshot.subRunPolicy())
                .defaultOutputContractId(snapshot.outputContractId())
                .version(snapshot.version())
                .toolScope(snapshot.toolScope())
                .mcpServerScope(snapshot.mcpServerScope())
                .contextPolicy(snapshot.contextPolicy())
                .approvalConstraints(snapshot.approvalConstraints())
                .maxTurns(snapshot.maxTurns())
                .build();
        return from(
                definition,
                snapshot,
                runtimeApprovalPolicy,
                runtimeContextPolicy,
                runtimeMaxTurns,
                ceiling);
    }

    /** Returns the strictest positive turn cap, ignoring null layers. */
    private static int minNullable(Integer first, Integer second, Integer third) {
        int result = first == null ? Integer.MAX_VALUE : first;
        if (second != null) {
            result = Math.min(result, second);
        }
        if (third != null) {
            result = Math.min(result, third);
        }
        if (result <= 0) {
            throw new IllegalArgumentException("effectiveMaxTurns must be positive");
        }
        return result;
    }
}
