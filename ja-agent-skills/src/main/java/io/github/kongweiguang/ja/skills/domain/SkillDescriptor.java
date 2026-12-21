/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.skills.domain;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable skill directory entry; only this metadata is suitable for automatic model prompt injection.
 *
 * @author kongweiguang
 * @param name ASCII lowercase kebab-case skill identity
 * @param description concise model-facing usage guidance
 * @param sourceId owning skill source identity
 * @param tags immutable classification tags
 * @param disableModelInvocation whether automatic model directory visibility is disabled
 * @param location source-specific resource location
 */
public record SkillDescriptor(
        String name,
        String description,
        String sourceId,
        List<String> tags,
        boolean disableModelInvocation,
        String location) {
    public static final int MAX_NAME_LENGTH = 64;
    public static final int MAX_DESCRIPTION_LENGTH = 1024;
    private static final Pattern NAME_PATTERN = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");

    /** Validates the public skill contract and takes an immutable tag snapshot. */
    public SkillDescriptor {
        name = requireValidName(name);
        description = requireText(description, "description");
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            throw new SkillValidationException(
                    "Skill description exceeds " + MAX_DESCRIPTION_LENGTH + " characters");
        }
        sourceId = requireText(sourceId, "sourceId");
        location = requireText(location, "location");
        tags = List.copyOf(Objects.requireNonNull(tags, "tags"));
    }

    /**
     * Validates a skill name at trust boundaries before using it in a map or resource path.
     *
     * @return the validated name
     */
    public static String requireValidName(String name) {
        if (name == null
                || name.isEmpty()
                || name.length() > MAX_NAME_LENGTH
                || !NAME_PATTERN.matcher(name).matches()) {
            throw new SkillValidationException(
                    "Skill name must be at most " + MAX_NAME_LENGTH
                            + " characters of ASCII lowercase kebab-case: " + name);
        }
        return name;
    }

    /** Returns required non-blank metadata or throws the module validation exception. */
    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new SkillValidationException("Skill " + field + " is required");
        }
        return value;
    }
}
