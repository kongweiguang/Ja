/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.domain;

import java.util.Objects;

/**
 * Complete skill document loaded only when explicitly requested.
 *
 * @author kongweiguang
 * @param descriptor directory metadata for the document
 * @param body Markdown body without YAML frontmatter
 */
public record SkillDocument(SkillDescriptor descriptor, String body) {
    public static final int MAX_BODY_LENGTH = 1_000_000;

    /** Rejects missing content and bounds retained or model-facing document size. */
    public SkillDocument {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(body, "body");
        if (body.length() > MAX_BODY_LENGTH) {
            throw new SkillValidationException(
                    "Skill body exceeds " + MAX_BODY_LENGTH + " characters");
        }
    }
}
