/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.session;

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
        tenantId = tenantId == null || tenantId.isBlank() ? DEFAULT_TENANT : requireValidIdentity(tenantId, "tenantId");
        userId = userId == null || userId.isBlank() ? DEFAULT_USER : requireValidIdentity(userId, "userId");
        Objects.requireNonNull(sessionId, "sessionId");
        if (sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId cannot be blank");
        }
        sessionId = requireValidIdentity(sessionId, "sessionId");
    }

    /**
     * Rejects leading/trailing whitespace (PAD SPACE SQL equivalence), NUL bytes, and unpaired
     * UTF-16 surrogates that corrupt UTF-8 persistence or cause cross-backend key divergence.
     */
    private static String requireValidIdentity(String value, String name) {
        if (!value.equals(value.trim())) {
            throw new IllegalArgumentException(name + " cannot have leading or trailing whitespace");
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch == '\0') {
                throw new IllegalArgumentException(name + " cannot contain NUL characters");
            }
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException(name + " cannot contain unpaired UTF-16 surrogates");
                }
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                throw new IllegalArgumentException(name + " cannot contain unpaired UTF-16 surrogates");
            }
        }
        return value;
    }

    /** Creates a session key in the default tenant and user partitions. */
    public static SessionKey of(String sessionId) {
        return new SessionKey(DEFAULT_TENANT, DEFAULT_USER, sessionId);
    }
}
