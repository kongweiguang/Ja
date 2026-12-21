/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.domain;

/**
 * Reports an I/O or source-specific failure while loading an otherwise discovered skill.
 *
 * @author kongweiguang
 */
public final class SkillSourceException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Creates a source failure with an actionable message. */
    public SkillSourceException(String message) {
        super(message);
    }

    /** Creates a source failure and preserves the underlying cause for logging. */
    public SkillSourceException(String message, Throwable cause) {
        super(message, cause);
    }
}
