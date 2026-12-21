/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.domain;

/**
 * Identifies invalid skill metadata, names, Markdown, or frontmatter at a trust boundary.
 *
 * @author kongweiguang
 */
public final class SkillValidationException extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    /** Creates a validation failure with a safe actionable message. */
    public SkillValidationException(String message) {
        super(message);
    }

    /** Creates a validation failure while preserving the parsing cause. */
    public SkillValidationException(String message, Throwable cause) {
        super(message, cause);
    }
}
