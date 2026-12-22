/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.profile;

import java.util.Objects;

/**
 * Single local configuration or contract validation finding emitted by {@code validate()}.
 *
 * @author kongweiguang
 * @param severity issue severity level
 * @param code non-blank stable machine-readable diagnostic code
 * @param field optional dotted field or component path; blank normalizes to null
 * @param message non-blank human-readable explanation of the finding
 * @param suggestion optional remediation guidance; blank normalizes to null
 */
public record ValidationIssue(
        Severity severity, String code, String field, String message, String suggestion) {
    /** Validates required issue metadata and normalizes optional diagnostic fields. */
    public ValidationIssue {
        Objects.requireNonNull(severity, "severity");
        code = RunProfile.requireNonBlank(code, "code");
        field = RunProfile.normalizeOptional(field);
        message = RunProfile.requireNonBlank(message, "message");
        suggestion = RunProfile.normalizeOptional(suggestion);
    }

    /** Creates an informational validation issue. */
    public static ValidationIssue info(
            String code, String field, String message, String suggestion) {
        return new ValidationIssue(Severity.INFO, code, field, message, suggestion);
    }

    /** Creates a non-blocking warning validation issue. */
    public static ValidationIssue warning(
            String code, String field, String message, String suggestion) {
        return new ValidationIssue(Severity.WARNING, code, field, message, suggestion);
    }

    /** Creates a blocking error validation issue. */
    public static ValidationIssue error(
            String code, String field, String message, String suggestion) {
        return new ValidationIssue(Severity.ERROR, code, field, message, suggestion);
    }

    /**
     * Severity classification for validation findings.
     *
     * @author kongweiguang
     */
    public enum Severity {
        /** Informational notice with no operational impact. */
        INFO,
        /** Non-blocking configuration risk or suboptimal setting. */
        WARNING,
        /** Blocking contract violation preventing safe execution. */
        ERROR
    }
}
