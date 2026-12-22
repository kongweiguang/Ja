/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import java.util.Objects;

/**
 * Shared suspension-domain validation so every persisted record enforces consistent identifier,
 * tool-field, and bounded human-readable text constraints.
 *
 * @author kongweiguang
 */
final class SuspensionValidation {
    /** Maximum length for persisted identity columns such as batch, item, actor, and operation keys. */
    static final int MAX_ID_LENGTH = 128;
    /** Maximum length for tool call identifiers, tool names, and input titles. */
    static final int MAX_TOOL_FIELD_LENGTH = 256;
    /** Maximum length for human-readable reasons. */
    static final int MAX_REASON_LENGTH = 1024;
    /** Maximum length for user-input descriptions. */
    static final int MAX_DESCRIPTION_LENGTH = 4096;

    /** Prevents instantiation of this stateless helper. */
    private SuspensionValidation() {
    }

    /** Validates a required identifier against the 128-character persistence boundary. */
    static String requireId(String value, String name) {
        return requireText(value, name, MAX_ID_LENGTH);
    }

    /** Validates a required tool identifier, tool name, or short title against the 256-character boundary. */
    static String requireToolField(String value, String name) {
        return requireText(value, name, MAX_TOOL_FIELD_LENGTH);
    }

    /** Validates a required non-blank string with an explicit maximum length. */
    static String requireText(String value, String name, int maxLength) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(name + " exceeds maximum length of " + maxLength);
        }
        return value;
    }

    /** Normalizes nullable or blank reasons to the canonical empty string while enforcing length bounds. */
    static String normalizeReason(String reason) {
        return normalizeOptionalText(reason, "reason", MAX_REASON_LENGTH);
    }

    /** Normalizes nullable or blank optional text to empty string while enforcing the maximum length. */
    static String normalizeOptionalText(String value, String name, int maxLength) {
        if (value == null || value.isBlank()) {
            return "";
        }
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(name + " exceeds maximum length of " + maxLength);
        }
        return value;
    }

    /** Rejects negative counters, ordinals, and optimistic-lock revisions. */
    static void requireNonNegative(long value, String name) {
        if (value < 0L) {
            throw new IllegalArgumentException(name + " cannot be negative");
        }
    }
}
