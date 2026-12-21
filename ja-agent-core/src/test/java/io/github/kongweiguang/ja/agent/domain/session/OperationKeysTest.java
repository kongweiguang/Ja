/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import org.junit.jupiter.api.Test;

/**
 * Verifies the ASCII-safe operation-key policy and PostgreSQL-compatible NUL rejection.
 *
 * @author kongweiguang
 */
class OperationKeysTest {
    /** Verifies the completion prefix is ASCII-only and leaves room inside the 256-char column. */
    @Test
    void completedPrefixIsAsciiSafeAndBounded() {
        assertEquals("__ja_completed__:", OperationKeys.COMPLETED_PREFIX);
        assertEquals(17, OperationKeys.COMPLETED_PREFIX.length());
        assertEquals(
                256 - OperationKeys.COMPLETED_PREFIX.length(),
                OperationKeys.MAX_OPERATION_KEY_LENGTH);
        assertTrue(OperationKeys.COMPLETED_PREFIX.chars().allMatch(character -> character < 128));
        assertTrue(OperationKeys.COMPLETED_PREFIX.indexOf('\u0000') < 0);

        String completed = OperationKeys.completedKey("operation-1");
        assertEquals("__ja_completed__:operation-1", completed);
        assertEquals(completed, OperationKeys.requireStoredOperationKey(completed));
        assertEquals("operation-1", OperationKeys.requireStoredOperationKey("operation-1"));
    }

    /** Rejects NUL characters anywhere in public, stored, or completion-derived keys and run ids. */
    @Test
    void rejectsEmbeddedNulCharactersEverywhere() {
        for (String key : new String[] {"\u0000", "before\u0000after", "trailing\u0000"}) {
            assertInvalid(() -> OperationKeys.requireValidOperationKey(key));
            assertInvalid(() -> OperationKeys.requireStoredOperationKey(key));
            assertInvalid(() -> OperationKeys.completedKey(key));
        }
        assertInvalid(() -> OperationKeys.requireStoredOperationKey(
                OperationKeys.COMPLETED_PREFIX + "operation\u0000"));
        for (String runId : new String[] {"\u0000", "run\u0000id", "trailing\u0000"}) {
            assertInvalid(() -> OperationKeys.requireValidRunId(runId));
        }
    }

    /** Enforces reserved-prefix, blank, null, and maximum-length boundaries for both identities. */
    @Test
    void enforcesReservedPrefixAndLengthBounds() {
        assertInvalid(() -> OperationKeys.requireValidOperationKey(null));
        assertInvalid(() -> OperationKeys.requireValidOperationKey(""));
        assertInvalid(() -> OperationKeys.requireValidOperationKey("   "));
        assertInvalid(() -> OperationKeys.requireValidOperationKey(OperationKeys.COMPLETED_PREFIX));
        assertInvalid(() -> OperationKeys.requireValidOperationKey(OperationKeys.COMPLETED_PREFIX + "op"));
        assertInvalid(() -> OperationKeys.requireStoredOperationKey(OperationKeys.COMPLETED_PREFIX));

        String maxOperationKey = "k".repeat(OperationKeys.MAX_OPERATION_KEY_LENGTH);
        assertEquals(maxOperationKey, OperationKeys.requireValidOperationKey(maxOperationKey));
        assertInvalid(() -> OperationKeys.requireValidOperationKey(maxOperationKey + "k"));
        String maxStoredKey = OperationKeys.completedKey(maxOperationKey);
        assertEquals(256, maxStoredKey.length());
        assertEquals(maxStoredKey, OperationKeys.requireStoredOperationKey(maxStoredKey));
        assertInvalid(() -> OperationKeys.requireStoredOperationKey(maxStoredKey + "k"));

        assertInvalid(() -> OperationKeys.requireValidRunId(null));
        assertInvalid(() -> OperationKeys.requireValidRunId(""));
        assertInvalid(() -> OperationKeys.requireValidRunId("   "));
        String maxRunId = "r".repeat(OperationKeys.MAX_RUN_ID_LENGTH);
        assertEquals(maxRunId, OperationKeys.requireValidRunId(maxRunId));
        assertInvalid(() -> OperationKeys.requireValidRunId(maxRunId + "r"));
    }

    /** Regression #2: PAD SPACE identity equivalence is impossible at domain boundaries. */
    @Test
    void rejectsLeadingAndTrailingWhitespaceIdentities() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new SessionKey("TenantA ", "user-a", "session-a"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SessionKey(" tenant-a", "user-a", "session-a"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SessionKey("tenant-a", "user-a ", "session-a"));
        assertThrows(
                IllegalArgumentException.class,
                () -> new SessionKey("tenant-a", "user-a", "session-a "));
        assertInvalid(() -> OperationKeys.requireValidOperationKey("operation-1 "));
        assertInvalid(() -> OperationKeys.requireValidOperationKey(" operation-1"));
        assertInvalid(() -> OperationKeys.requireValidRunId("run-1 "));
    }

    /** Asserts one validation failure reports the invalid-argument error code. */
    private static void assertInvalid(org.junit.jupiter.api.function.Executable executable) {
        JaException error = assertThrows(JaException.class, executable);
        assertEquals(JaErrorCode.INVALID_ARGUMENT, error.errorCode());
    }
}
