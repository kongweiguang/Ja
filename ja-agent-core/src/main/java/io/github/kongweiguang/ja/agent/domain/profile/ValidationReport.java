/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.profile;

import java.util.List;

/**
 * Immutable collection of local validation findings produced without invoking remote models.
 *
 * @author kongweiguang
 * @param issues immutable list of discovered validation issues
 */
public record ValidationReport(List<ValidationIssue> issues) {
    private static final ValidationReport EMPTY = new ValidationReport(List.of());

    /** Copies validation issues into an immutable list, treating null as empty. */
    public ValidationReport {
        issues = issues == null ? List.of() : List.copyOf(issues);
    }

    /** Returns an empty valid report with no issues. */
    public static ValidationReport empty() {
        return EMPTY;
    }

    /** Returns whether the report contains no {@link ValidationIssue.Severity#ERROR} findings. */
    public boolean isValid() {
        return issues.stream().noneMatch(issue -> issue.severity() == ValidationIssue.Severity.ERROR);
    }

    /** Returns all blocking error findings in encounter order. */
    public List<ValidationIssue> errors() {
        return issues.stream()
                .filter(issue -> issue.severity() == ValidationIssue.Severity.ERROR)
                .toList();
    }

    /** Returns all non-blocking warning findings in encounter order. */
    public List<ValidationIssue> warnings() {
        return issues.stream()
                .filter(issue -> issue.severity() == ValidationIssue.Severity.WARNING)
                .toList();
    }
}
