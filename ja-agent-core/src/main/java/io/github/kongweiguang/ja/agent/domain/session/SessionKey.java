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

    /** Normalizes optional partition values and rejects a missing session identity. */
    public SessionKey {
        tenantId = tenantId == null || tenantId.isBlank() ? DEFAULT_TENANT : tenantId;
        userId = userId == null || userId.isBlank() ? DEFAULT_USER : userId;
        Objects.requireNonNull(sessionId, "sessionId");
        if (sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId cannot be blank");
        }
    }

    /** Creates a session key in the default tenant and user partitions. */
    public static SessionKey of(String sessionId) {
        return new SessionKey(DEFAULT_TENANT, DEFAULT_USER, sessionId);
    }
}
