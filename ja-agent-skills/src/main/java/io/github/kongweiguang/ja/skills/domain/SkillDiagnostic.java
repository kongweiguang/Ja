/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.domain;

import java.util.Set;

/**
 * Non-fatal skill discovery or composition problem with enough context for operators to repair it.
 *
 * @author kongweiguang
 * @param sourceId owning source identity
 * @param location resource or source location
 * @param level either {@code WARN} or {@code ERROR}
 * @param message human-readable problem detail
 */
public record SkillDiagnostic(String sourceId, String location, String level, String message) {
    private static final Set<String> LEVELS = Set.of("WARN", "ERROR");

    /** Validates that every diagnostic is actionable and has a supported severity. */
    public SkillDiagnostic {
        sourceId = requireText(sourceId, "sourceId");
        location = requireText(location, "location");
        level = requireText(level, "level");
        message = requireText(message, "message");
        if (!LEVELS.contains(level)) {
            throw new SkillValidationException("Skill diagnostic level must be WARN or ERROR: " + level);
        }
    }

    /** Creates a warning diagnostic. */
    public static SkillDiagnostic warn(String sourceId, String location, String message) {
        return new SkillDiagnostic(sourceId, location, "WARN", message);
    }

    /** Creates an error diagnostic. */
    public static SkillDiagnostic error(String sourceId, String location, String message) {
        return new SkillDiagnostic(sourceId, location, "ERROR", message);
    }

    /** Returns required non-blank diagnostic metadata or throws the module validation exception. */
    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new SkillValidationException("Skill diagnostic " + field + " is required");
        }
        return value;
    }
}
