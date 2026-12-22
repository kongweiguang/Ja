/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.error;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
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

    /** Verifies URL userinfo credentials are redacted without corrupting ordinary email addresses. */
    @Test
    void redactsUrlCredentialsWithoutTouchingEmailAddresses() {
        assertEquals("https://[redacted]@example.test/v1",
                SensitiveDataSanitizer.sanitize("https://alice:password@example.test/v1"));
        assertEquals("http://[redacted]@proxy:8080",
                SensitiveDataSanitizer.sanitize("http://user:pass@proxy:8080"));
        assertEquals("http://[redacted]@proxy.local:8080",
                SensitiveDataSanitizer.sanitize("http://token@proxy.local:8080"));
        assertEquals("dev@example.com", SensitiveDataSanitizer.sanitize("dev@example.com"));
        assertEquals("contact user@example.com at https://example.test/a@b",
                SensitiveDataSanitizer.sanitize(
                        "contact user@example.com at https://example.test/a@b"));
    }

    /** Verifies one shared predicate covers header, query, and JSON credential key names. */
    @Test
    void recognizesSensitiveKeyNamesAndRedactsTheirAssignments() {
        assertTrue(SensitiveDataSanitizer.isSensitiveKeyName("x-api-key"));
        assertTrue(SensitiveDataSanitizer.isSensitiveKeyName("api-key"));
        assertTrue(SensitiveDataSanitizer.isSensitiveKeyName("Authorization"));
        assertTrue(SensitiveDataSanitizer.isSensitiveKeyName("token"));
        assertTrue(SensitiveDataSanitizer.isSensitiveKeyName("secret"));
        assertTrue(SensitiveDataSanitizer.isSensitiveKeyName("password"));
        assertFalse(SensitiveDataSanitizer.isSensitiveKeyName("max_tokens"));
        assertFalse(SensitiveDataSanitizer.isSensitiveKeyName("total_tokens"));
        assertFalse(SensitiveDataSanitizer.isSensitiveKeyName("dev"));
        assertFalse(SensitiveDataSanitizer.isSensitiveKeyName(null));

        String text = "x-api-key: header-key; api-key=query-key; "
                + "{\"x-api-key\":\"json-x-key\",\"api-key\":\"json-api-key\","
                + "\"authorization\":\"Bearer json-bearer\",\"token\":\"json-token\","
                + "\"secret\":\"json-secret\",\"password\":\"json-password\"}";

        String sanitized = SensitiveDataSanitizer.sanitize(text);

        for (String secret : List.of("header-key", "query-key", "json-x-key", "json-api-key",
                "json-bearer", "json-token", "json-secret", "json-password")) {
            assertFalse(sanitized.contains(secret), secret);
        }
        assertTrue(sanitized.contains("x-api-key: [redacted]"));
        assertTrue(sanitized.contains("api-key=[redacted]"));
        assertEquals(sanitized, SensitiveDataSanitizer.sanitize(sanitized));

        String nested = "{\"payload\":{\"x-api-key\":\"nested-secret\",\"max_tokens\":12}}";
        String sanitizedNested = SensitiveDataSanitizer.sanitize(nested);
        assertFalse(sanitizedNested.contains("nested-secret"));
        assertTrue(sanitizedNested.contains("\"x-api-key\":\"[redacted]\""));
        assertTrue(sanitizedNested.contains("\"max_tokens\":12"));
    }

    /** Verifies an unmatched quote before a JSON payload never hides a following sensitive key. */
    @Test
    void redactsJsonSecretAfterUnmatchedQuote() {
        String text = "size=5\" payload={\"password\":\"example-secret\"}";

        String sanitized = SensitiveDataSanitizer.sanitize(text);

        assertFalse(sanitized.contains("example-secret"));
        assertTrue(sanitized.contains("\"password\":\"[redacted]\""));
        assertEquals(sanitized, SensitiveDataSanitizer.sanitize(sanitized));
    }

    /** Verifies 16 KB+ quoted JSON values scan linearly without StackOverflowError and still redact later keys. */
    @Test
    void redactsJsonSecretAfterLargeQuotedValueWithoutStackOverflow() {
        String text = "{\"summary\":\"" + "a".repeat(16_384) + "\",\"apiKey\":\"sk-secret-123\"}";

        String sanitized = SensitiveDataSanitizer.sanitize(text);

        assertFalse(sanitized.contains("sk-secret-123"));
        assertTrue(sanitized.contains("\"apiKey\":\"[redacted]\""));
    }
}
