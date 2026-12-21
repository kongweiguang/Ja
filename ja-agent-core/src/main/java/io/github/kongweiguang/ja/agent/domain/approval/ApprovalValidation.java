/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;

/**
 * Shared approval-domain validation so every persisted record enforces the same identifier,
 * text-length, and millisecond timestamp boundaries.
 *
 * @author kongweiguang
 */
final class ApprovalValidation {
    /** Maximum length for persisted identity columns. */
    static final int MAX_ID_LENGTH = 128;
    /** Maximum length for tool call identifiers and tool names. */
    static final int MAX_TOOL_FIELD_LENGTH = 256;
    /** Maximum length for persisted human-readable reasons. */
    static final int MAX_REASON_LENGTH = 1024;

    /** Prevents instantiation of this stateless helper. */
    private ApprovalValidation() {
    }

    /** Validates a required identifier against the 128-character persistence boundary. */
    static String requireId(String value, String name) {
        return requireText(value, name, MAX_ID_LENGTH);
    }

    /** Validates a required tool identifier or name against the 256-character boundary. */
    static String requireToolField(String value, String name) {
        return requireText(value, name, MAX_TOOL_FIELD_LENGTH);
    }

    /** Validates a required non-blank reason string. */
    static String requireReason(String value, String name) {
        return requireText(value, name, MAX_REASON_LENGTH);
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

    /** Normalizes nullable or blank decision reasons to the canonical empty string. */
    static String normalizeReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return "";
        }
        if (reason.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("reason exceeds maximum length of " + MAX_REASON_LENGTH);
        }
        return reason;
    }

    /** Validates all three session partitions so persisted lookups always use bounded identities. */
    static SessionKey requireSessionKey(SessionKey sessionKey) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        requireId(sessionKey.tenantId(), "sessionKey.tenantId");
        requireId(sessionKey.userId(), "sessionKey.userId");
        requireId(sessionKey.sessionId(), "sessionKey.sessionId");
        return sessionKey;
    }

    /** Truncates an instant to the persisted millisecond precision after a null check. */
    static Instant toMillis(Instant value, String name) {
        return Objects.requireNonNull(value, name).truncatedTo(ChronoUnit.MILLIS);
    }

    /** Rejects negative counters and optimistic-lock versions. */
    static void requireNonNegative(long value, String name) {
        if (value < 0) {
            throw new IllegalArgumentException(name + " cannot be negative");
        }
    }
}
