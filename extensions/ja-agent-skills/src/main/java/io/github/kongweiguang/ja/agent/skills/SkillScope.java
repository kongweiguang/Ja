/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills;

/**
 * Immutable tenant and namespace partition key isolating skill discovery, storage, and loading.
 *
 * <p>Leading and trailing whitespace is rejected rather than trimmed so PAD SPACE SQL collations
 * cannot alias distinct Java identities across composite primary keys and caches, matching the
 * invariant enforced by {@code SessionKey}.
 *
 * @author kongweiguang
 * @param tenantId non-blank, unpadded tenant identifier (at most {@value #MAX_SEGMENT_LENGTH} chars)
 * @param namespace non-blank, unpadded namespace within the tenant (at most {@value #MAX_SEGMENT_LENGTH} chars)
 */
public record SkillScope(String tenantId, String namespace) {
    /** Default tenant identifier used for single-tenant or unpartitioned setups. */
    public static final String DEFAULT_TENANT = "default";
    /** Default namespace identifier within a tenant. */
    public static final String DEFAULT_NAMESPACE = "default";
    /** Maximum allowed length for either scope segment, matching JDBC column definitions. */
    public static final int MAX_SEGMENT_LENGTH = 128;
    /** Default scope targeting tenant {@code "default"} and namespace {@code "default"}. */
    public static final SkillScope DEFAULT = new SkillScope(DEFAULT_TENANT, DEFAULT_NAMESPACE);

    /** Validates both scope segments at trust boundaries before map lookup or SQL binding. */
    public SkillScope {
        tenantId = requireSegment(tenantId, "tenantId");
        namespace = requireSegment(namespace, "namespace");
    }

    /** Creates a scope for the given tenant and namespace. */
    public static SkillScope of(String tenantId, String namespace) {
        return new SkillScope(tenantId, namespace);
    }

    /** Creates a scope for the given tenant using {@link #DEFAULT_NAMESPACE}. */
    public static SkillScope forTenant(String tenantId) {
        return new SkillScope(tenantId, DEFAULT_NAMESPACE);
    }

    /** Enforces non-blank, unpadded, length-bounded identifiers compatible with SQL keys. */
    private static String requireSegment(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new SkillValidationException("Skill scope " + field + " is required");
        }
        if (!value.equals(value.trim())) {
            throw new SkillValidationException(
                    "Skill scope " + field + " cannot have leading or trailing whitespace");
        }
        if (value.length() > MAX_SEGMENT_LENGTH) {
            throw new SkillValidationException(
                    "Skill scope " + field + " exceeds " + MAX_SEGMENT_LENGTH + " characters");
        }
        // Reject NUL bytes and unpaired UTF-16 surrogates so JDBC drivers and UTF-8 codecs cannot
        // truncate, substitute, or alias distinct Java scope identities.
        for (int index = 0; index < value.length(); index++) {
            char ch = value.charAt(index);
            if (ch == '\0') {
                throw new SkillValidationException(
                        "Skill scope " + field + " cannot contain NUL characters");
            }
            if (Character.isHighSurrogate(ch)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) {
                    throw new SkillValidationException(
                            "Skill scope " + field + " contains an unpaired UTF-16 high surrogate");
                }
                index++;
            } else if (Character.isLowSurrogate(ch)) {
                throw new SkillValidationException(
                        "Skill scope " + field + " contains an unpaired UTF-16 low surrogate");
            }
        }
        return value;
    }
}
