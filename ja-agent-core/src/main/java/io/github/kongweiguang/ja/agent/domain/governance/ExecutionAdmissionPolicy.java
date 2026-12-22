/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.governance;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import java.time.Duration;
import java.util.Objects;

/**
 * Concurrency admission limits and bounded wait timeout for runs and tool invocations.
 *
 * @author kongweiguang
 * @param maxGlobalConcurrentRuns maximum concurrent active runs across the runtime
 * @param maxTenantConcurrentRuns maximum concurrent active runs per tenant
 * @param maxConcurrentToolsPerRun maximum concurrent tool invocations within one run
 * @param maxGlobalConcurrentTools maximum concurrent tool invocations across the runtime
 * @param acquireTimeout maximum wait time to acquire an admission permit before failing fast
 */
public record ExecutionAdmissionPolicy(
        int maxGlobalConcurrentRuns,
        int maxTenantConcurrentRuns,
        int maxConcurrentToolsPerRun,
        int maxGlobalConcurrentTools,
        Duration acquireTimeout) {
    private static final ExecutionAdmissionPolicy DEFAULTS =
            new ExecutionAdmissionPolicy(64, 16, 4, 32, Duration.ofSeconds(10L));

    /** Validates that every concurrency cap and acquisition timeout is strictly positive. */
    public ExecutionAdmissionPolicy {
        requirePositive(maxGlobalConcurrentRuns, "maxGlobalConcurrentRuns");
        requirePositive(maxTenantConcurrentRuns, "maxTenantConcurrentRuns");
        requirePositive(maxConcurrentToolsPerRun, "maxConcurrentToolsPerRun");
        requirePositive(maxGlobalConcurrentTools, "maxGlobalConcurrentTools");
        Objects.requireNonNull(acquireTimeout, "acquireTimeout");
        if (acquireTimeout.isZero() || acquireTimeout.isNegative()) {
            throw JaException.invalidArgument("acquireTimeout must be positive");
        }
    }

    /** Returns conservative default admission limits suitable for a single runtime node. */
    public static ExecutionAdmissionPolicy defaults() {
        return DEFAULTS;
    }

    private static void requirePositive(int value, String fieldName) {
        if (value <= 0) {
            throw JaException.invalidArgument(fieldName + " must be positive");
        }
    }
}
