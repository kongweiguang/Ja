/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;

/**
 * Deterministic {@link ModelRouter} that preserves primary-first order, deduplicates candidates,
 * and enforces an optional upper bound for failover attempts.
 *
 * @author kongweiguang
 */
public final class FallbackModelRouter implements ModelRouter {
    private static final FallbackModelRouter DEFAULT = new FallbackModelRouter(Integer.MAX_VALUE);

    private final int maxCandidates;

    /** Creates an unbounded deduplicating fallback router. */
    public FallbackModelRouter() {
        this(Integer.MAX_VALUE);
    }

    /** Creates a router capped at {@code maxCandidates} total routes including the primary. */
    public FallbackModelRouter(int maxCandidates) {
        if (maxCandidates <= 0) {
            throw JaException.invalidArgument("maxCandidates must be positive");
        }
        this.maxCandidates = maxCandidates;
    }

    /** Returns the shared unbounded deduplicating router. */
    public static FallbackModelRouter defaults() {
        return DEFAULT;
    }

    /** Returns a bounded router capped at {@code maxCandidates} routes including the primary. */
    public static FallbackModelRouter bounded(int maxCandidates) {
        return new FallbackModelRouter(maxCandidates);
    }

    /**
     * Returns deduplicated ordered candidates starting with {@code primary}, truncated to the
     * configured maximum candidate count.
     */
    @Override
    public List<ModelRef> selectCandidates(ModelRef primary, List<ModelRef> fallbacks) {
        Objects.requireNonNull(primary, "primary");
        LinkedHashSet<ModelRef> ordered = new LinkedHashSet<>();
        ordered.add(primary);
        if (fallbacks != null && ordered.size() < maxCandidates) {
            for (ModelRef candidate : fallbacks) {
                ordered.add(Objects.requireNonNull(candidate, "fallback candidate"));
                if (ordered.size() >= maxCandidates) {
                    break;
                }
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * Determines whether a failed attempt may failover to the next candidate model.
     *
     * <p>Failover is strictly forbidden once any visible output has been emitted so callers never
     * splice partial responses from two different models. Cancellation, validation, authorization,
     * budget, and payload errors never trigger automatic failover.
     */
    public static boolean canFailover(Throwable error, boolean visibleOutputEmitted) {
        if (visibleOutputEmitted || !(error instanceof JaException jaError)) {
            return false;
        }
        return switch (jaError.errorCode()) {
            case RATE_LIMITED, NETWORK_TIMEOUT, PROVIDER_NOT_FOUND -> true;
            case PROVIDER_ERROR -> jaError.retryable() || isServerError(jaError.httpStatus());
            case CANCELLED,
                    INVALID_ARGUMENT,
                    DIAGNOSTIC_INVALID,
                    UNAUTHORIZED,
                    EXECUTION_REJECTED,
                    CLIENT_ERROR,
                    SUSPENSION_CONFLICT,
                    SUSPENSION_EXPIRED,
                    BUDGET_EXCEEDED,
                    CONTEXT_BUDGET_EXCEEDED,
                    LOOP_DETECTED,
                    TOOL_TIMEOUT,
                    INTERNAL_ERROR,
                    SLOW_SUBSCRIBER,
                    RUN_OUTCOME_UNKNOWN,
                    OUTPUT_VALIDATION_FAILED,
                    PROTOCOL_ERROR,
                    UNSUPPORTED_MEDIA,
                    INVALID_ATTACHMENT,
                    ATTACHMENT_TOO_LARGE,
                    REQUEST_TOO_LARGE,
                    UNSUPPORTED_RESPONSE_FORMAT,
                    CONTEXT_LENGTH_EXCEEDED -> false;
            default -> false;
        };
    }

    /** Returns whether an upstream HTTP status represents a transient 5xx server failure. */
    private static boolean isServerError(Integer status) {
        return status != null && status >= 500 && status <= 599;
    }
}
