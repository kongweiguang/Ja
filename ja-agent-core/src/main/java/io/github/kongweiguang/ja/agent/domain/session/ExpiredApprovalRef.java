/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import java.util.Objects;

/**
 * Tenant-scoped reference to one due pending approval discovered by runtime expiry scanning.
 *
 * @author kongweiguang
 * @param sessionKey owning tenant-scoped session identity
 * @param batchId owning approval batch identity
 * @param approvalId expired approval request identity
 */
public record ExpiredApprovalRef(SessionKey sessionKey, String batchId, String approvalId) {
    /** Rejects incomplete session, batch, or approval identities. */
    public ExpiredApprovalRef {
        sessionKey = Objects.requireNonNull(sessionKey, "sessionKey");
        batchId = requireText(batchId, "batchId");
        approvalId = requireText(approvalId, "approvalId");
    }

    /** Rejects missing or blank identity text. */
    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
