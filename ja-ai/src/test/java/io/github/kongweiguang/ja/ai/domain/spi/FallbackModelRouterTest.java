/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.spi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link FallbackModelRouter} ordering, deduplication, bounds, and failover
 * eligibility rules.
 *
 * @author kongweiguang
 */
class FallbackModelRouterTest {
    /** Verifies primary-first ordering, deduplication, and bounded candidate truncation. */
    @Test
    void selectsDeduplicatedOrderedCandidates() {
        ModelRef primary = ModelRef.openAi("gpt-primary");
        ModelRef secondary = ModelRef.anthropic("claude-secondary");
        ModelRef tertiary = ModelRef.gemini("gemini-tertiary");

        List<ModelRef> unbounded = FallbackModelRouter.defaults()
                .selectCandidates(primary, List.of(secondary, primary, tertiary, secondary));
        assertEquals(List.of(primary, secondary, tertiary), unbounded);

        List<ModelRef> bounded = FallbackModelRouter.bounded(2)
                .selectCandidates(primary, List.of(secondary, tertiary));
        assertEquals(List.of(primary, secondary), bounded);

        assertEquals(List.of(primary), FallbackModelRouter.defaults().selectCandidates(primary, null));
        assertEquals(
                JaErrorCode.INVALID_ARGUMENT,
                assertThrows(JaException.class, () -> FallbackModelRouter.bounded(0)).errorCode());
        assertThrows(
                NullPointerException.class,
                () -> FallbackModelRouter.defaults().selectCandidates(null, List.of()));
    }

    /** Verifies failover is strictly blocked after visible output and for non-transient errors. */
    @Test
    void enforcesVisibleOutputAndErrorEligibility() {
        JaException rateLimited = JaException.rateLimited("limited", 429, Duration.ofSeconds(1));
        JaException timeout = JaException.networkTimeout("timed out", null);
        JaException missingProvider = JaException.providerNotFound("google-gemini");
        JaException retryableProvider = JaException.providerError("transient", true, 502, null);
        JaException serverError = JaException.providerError("server error", false, 503, null);
        JaException clientProvider = JaException.providerError("bad payload", false, 400, null);

        assertTrue(FallbackModelRouter.canFailover(rateLimited, false));
        assertTrue(FallbackModelRouter.canFailover(timeout, false));
        assertTrue(FallbackModelRouter.canFailover(missingProvider, false));
        assertTrue(FallbackModelRouter.canFailover(retryableProvider, false));
        assertTrue(FallbackModelRouter.canFailover(serverError, false));

        assertFalse(FallbackModelRouter.canFailover(rateLimited, true));
        assertFalse(FallbackModelRouter.canFailover(timeout, true));
        assertFalse(FallbackModelRouter.canFailover(serverError, true));

        assertFalse(FallbackModelRouter.canFailover(clientProvider, false));
        assertFalse(FallbackModelRouter.canFailover(JaException.cancelled("stop"), false));
        assertFalse(FallbackModelRouter.canFailover(JaException.invalidArgument("bad"), false));
        assertFalse(FallbackModelRouter.canFailover(JaException.unauthorized("denied"), false));
        assertFalse(FallbackModelRouter.canFailover(JaException.budgetExceeded("over"), false));
        assertFalse(FallbackModelRouter.canFailover(JaException.protocolError("bad json"), false));
        assertFalse(FallbackModelRouter.canFailover(new IllegalStateException("unknown"), false));
        assertFalse(FallbackModelRouter.canFailover(null, false));
    }
}
