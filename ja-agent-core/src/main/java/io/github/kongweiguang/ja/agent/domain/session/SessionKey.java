/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import java.util.Objects;

/**
 * Tenant-scoped session identity; blank tenant and user values normalize to the default partition.
 *
 * @author kongweiguang
 * @param tenantId tenant partition
 * @param userId user partition
 * @param sessionId globally unique session identity
 */
public record SessionKey(String tenantId, String userId, String sessionId) {
    /** Default tenant partition. */
    public static final String DEFAULT_TENANT = "default";
    /** Default user partition. */
    public static final String DEFAULT_USER = "default";

    /**
     * Normalizes optional partition values and rejects missing, padded, or whitespace-decorated identities.
     *
     * <p>Leading/trailing whitespace is rejected rather than trimmed so PAD SPACE SQL collations
     * cannot treat distinct Java identities such as {@code "TenantA"} and {@code "TenantA "} as
     * equal across primary keys, unique indexes, foreign keys, and operation bindings.
     */
    public SessionKey {
        tenantId = tenantId == null || tenantId.isBlank() ? DEFAULT_TENANT : requireUnpadded(tenantId, "tenantId");
        userId = userId == null || userId.isBlank() ? DEFAULT_USER : requireUnpadded(userId, "userId");
        Objects.requireNonNull(sessionId, "sessionId");
        if (sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId cannot be blank");
        }
        sessionId = requireUnpadded(sessionId, "sessionId");
    }

    /** Rejects leading or trailing whitespace at identity boundaries to block PAD SPACE equivalence. */
    private static String requireUnpadded(String value, String name) {
        if (!value.equals(value.trim())) {
            throw new IllegalArgumentException(name + " cannot have leading or trailing whitespace");
        }
        return value;
    }

    /** Creates a session key in the default tenant and user partitions. */
    public static SessionKey of(String sessionId) {
        return new SessionKey(DEFAULT_TENANT, DEFAULT_USER, sessionId);
    }
}
