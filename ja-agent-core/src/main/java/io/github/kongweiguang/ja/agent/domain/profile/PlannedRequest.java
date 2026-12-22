/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.profile;

import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.governance.BudgetReservation;
import io.github.kongweiguang.ja.agent.domain.middleware.ContextContribution;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Fully validated, metered, and fingerprinted request ready for model dispatch.
 *
 * <p>Captures the exact executable tool set, context usage estimate, optional budget reservation,
 * and dynamic contributions collected once for the turn so compaction replans reuse consistent
 * inputs without re-invoking contributors.
 *
 * @author kongweiguang
 * @param request assembled provider-neutral completion request
 * @param capabilities validated capabilities of the selected model endpoint
 * @param executableTools immutable set of tools executable if requested by the model response
 * @param estimatedUsage metered context usage snapshot backing compaction and accounting
 * @param requestFingerprint non-blank deterministic fingerprint of the effective request projection
 * @param budgetReservation atomic budget reservation for this dispatch, or {@code null} in dry-run planning
 * @param contributions immutable list of dynamic context contributions applied to this request
 */
public record PlannedRequest(
        CompletionRequest request,
        ModelCapabilities capabilities,
        Set<String> executableTools,
        ContextUsage estimatedUsage,
        String requestFingerprint,
        BudgetReservation budgetReservation,
        List<ContextContribution> contributions) {
    /** Validates required dispatch metadata and makes immutable defensive copies of collections. */
    public PlannedRequest {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(capabilities, "capabilities");
        executableTools = RunProfile.copyNonBlankSet(executableTools, "executableTools");
        Objects.requireNonNull(estimatedUsage, "estimatedUsage");
        requestFingerprint = RunProfile.requireNonBlank(requestFingerprint, "requestFingerprint");
        contributions = contributions == null ? List.of() : List.copyOf(contributions);
    }
}
