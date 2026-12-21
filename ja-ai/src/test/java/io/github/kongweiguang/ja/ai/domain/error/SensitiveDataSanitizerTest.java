/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Verifies shared credential redaction covers authorization headers, API keys, JSON fields, and truncation.
 *
 * @author kongweiguang
 */
class SensitiveDataSanitizerTest {
    /** Verifies all common credential shapes are redacted without retaining their values. */
    @Test
    void redactsCommonCredentialPatterns() {
        String text = "Authorization: Bearer super-secret-token; key sk-live-abcdef123456; "
                + "api_key=plain-key-987; token=sk-live-inline-key; {\"apiKey\":\"json-key\",\"authorization\":\"Bearer abc\","
                + "\"token\":\"tok-value\",\"secret\":\"sec-value\",\"password\":\"pw-value\"}";

        String sanitized = SensitiveDataSanitizer.sanitize(text);

        assertFalse(sanitized.contains("super-secret-token"));
        assertFalse(sanitized.contains("sk-live-abcdef123456"));
        assertFalse(sanitized.contains("plain-key-987"));
        assertFalse(sanitized.contains("sk-live-inline-key"));
        assertFalse(sanitized.contains("json-key"));
        assertTrue(sanitized.contains("token=[redacted]"));
        assertFalse(sanitized.contains("tok-value"));
        assertFalse(sanitized.contains("sec-value"));
        assertFalse(sanitized.contains("pw-value"));
        assertTrue(sanitized.contains("[redacted]"));
        assertTrue(sanitized.contains("\"apiKey\":\"[redacted]\""));
        assertTrue(sanitized.contains("\"password\":\"[redacted]\""));
        assertEquals(sanitized, SensitiveDataSanitizer.sanitize(sanitized));
    }

    /** Verifies diagnostics redact before truncation and never return more than the requested bound. */
    @Test
    void sanitizeDiagnosticRedactsThenTruncates() {
        String secret = "sk-live-abcdef123456";
        String text = "prefix " + secret + " " + "x".repeat(500);

        String diagnostic = SensitiveDataSanitizer.sanitizeDiagnostic(text, 256);

        assertTrue(diagnostic.length() <= 256);
        assertFalse(diagnostic.contains(secret));
        assertTrue(diagnostic.contains("[redacted]"));
        assertEquals("HTTP 401", SensitiveDataSanitizer.sanitizeDiagnostic("HTTP 401", 256));
        assertEquals(5, SensitiveDataSanitizer.sanitizeDiagnostic("{\"token\":\"value\"}", 5).length());
        assertNull(SensitiveDataSanitizer.sanitize(null));
        assertNull(SensitiveDataSanitizer.sanitizeDiagnostic(null, 10));
    }

    /** Verifies unrelated diagnostic content remains intact for debugging. */
    @Test
    void preservesNonSensitiveDiagnosticContent() {
        String text = "HTTP 400: invalid model parameter max_tokens=64 total_tokens=12";

        assertEquals(text, SensitiveDataSanitizer.sanitize(text));
    }
}
