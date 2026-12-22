/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Contract tests for {@link PromptCachePolicy} normalization, factories, and disabled semantics.
 *
 * @author kongweiguang
 */
class PromptCachePolicyTest {
    /** Verifies factory presets expose expected modes, flags, and normalized optional fields. */
    @Test
    void factoriesProduceExpectedPolicies() {
        PromptCachePolicy off = PromptCachePolicy.off();
        assertEquals(PromptCachePolicy.Mode.OFF, off.mode());
        assertNull(off.cacheKey());
        assertNull(off.retention());
        assertFalse(off.isEnabled());
        assertFalse(off.cacheSystemPrompt());
        assertFalse(off.cacheTools());
        assertFalse(off.cacheHistoryBreakpoint());

        PromptCachePolicy auto = PromptCachePolicy.auto("  tenant:session  ");
        assertEquals(PromptCachePolicy.Mode.AUTO, auto.mode());
        assertEquals("tenant:session", auto.cacheKey());
        assertNull(auto.retention());
        assertTrue(auto.isEnabled());
        assertTrue(auto.cacheSystemPrompt());
        assertTrue(auto.cacheTools());
        assertFalse(auto.cacheHistoryBreakpoint());

        PromptCachePolicy ephemeral = PromptCachePolicy.ephemeral("   ");
        assertEquals(PromptCachePolicy.Mode.EPHEMERAL, ephemeral.mode());
        assertNull(ephemeral.cacheKey());
        assertNull(ephemeral.retention());
        assertTrue(ephemeral.isEnabled());
        assertTrue(ephemeral.cacheSystemPrompt());
        assertTrue(ephemeral.cacheTools());
        assertTrue(ephemeral.cacheHistoryBreakpoint());

        PromptCachePolicy extended = PromptCachePolicy.extended("key-1", " 24h ");
        assertEquals(PromptCachePolicy.Mode.EXTENDED, extended.mode());
        assertEquals("key-1", extended.cacheKey());
        assertEquals("24h", extended.retention());
        assertTrue(extended.isEnabled());
        assertTrue(extended.cacheSystemPrompt());
        assertTrue(extended.cacheTools());
        assertTrue(extended.cacheHistoryBreakpoint());
    }

    /** Verifies mode is required and OFF always disables all cache breakpoint flags. */
    @Test
    void validatesModeAndNormalizesDisabledFlags() {
        assertThrows(
                NullPointerException.class,
                () -> new PromptCachePolicy(null, "key", "1h", true, true, true));

        PromptCachePolicy disabled = new PromptCachePolicy(
                PromptCachePolicy.Mode.OFF, " ", " ", true, true, true);
        assertNull(disabled.cacheKey());
        assertNull(disabled.retention());
        assertFalse(disabled.isEnabled());
        assertFalse(disabled.cacheSystemPrompt());
        assertFalse(disabled.cacheTools());
        assertFalse(disabled.cacheHistoryBreakpoint());
    }
}
