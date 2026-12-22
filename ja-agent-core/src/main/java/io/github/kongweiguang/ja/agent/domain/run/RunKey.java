/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.util.Objects;

/**
 * Tenant-scoped identity for one run within a session.
 *
 * <p>Leading and trailing whitespace in {@code runId} is rejected rather than trimmed so PAD SPACE
 * SQL collations cannot treat distinct Java run identities as equal across keys and unique indexes.
 *
 * @author kongweiguang
 * @param sessionKey owning tenant-, user-, and session-scoped key
 * @param runId unique run identity within the session
 */
public record RunKey(SessionKey sessionKey, String runId) {
    /** Rejects missing session keys and blank or whitespace-padded run identifiers. */
    public RunKey {
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(runId, "runId");
        if (runId.isBlank()) {
            throw new IllegalArgumentException("runId cannot be blank");
        }
        if (!runId.equals(runId.trim())) {
            throw new IllegalArgumentException("runId cannot have leading or trailing whitespace");
        }
    }

    /** Creates a run key for the given session and run identifier. */
    public static RunKey of(SessionKey sessionKey, String runId) {
        return new RunKey(sessionKey, runId);
    }

    /** Returns the owning session identifier. */
    public String sessionId() {
        return sessionKey.sessionId();
    }

    /** Returns the owning tenant partition identifier. */
    public String tenantId() {
        return sessionKey.tenantId();
    }

    /** Returns the owning user partition identifier. */
    public String userId() {
        return sessionKey.userId();
    }
}
