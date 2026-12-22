/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import java.util.Objects;

/**
 * Composite keyset cursor for {@link RunExecutionStore#findRecoverable}.
 *
 * <p>Including tenant, user, and session identifiers after {@code runId} prevents cross-tenant
 * pagination skips when distinct partitions reuse the same local run identifier.
 *
 * @author kongweiguang
 * @param runId primary ordering key matching {@code StoredRun.runId()}
 * @param tenantId owning tenant partition identifier
 * @param userId owning user partition identifier
 * @param sessionId owning session identifier
 */
public record RecoveryCursor(
        String runId,
        String tenantId,
        String userId,
        String sessionId) implements Comparable<RecoveryCursor> {

    /** Rejects null or blank keyset components so SQL and in-memory comparisons stay total. */
    public RecoveryCursor {
        runId = requireNonBlank(runId, "runId");
        tenantId = requireNonBlank(tenantId, "tenantId");
        userId = requireNonBlank(userId, "userId");
        sessionId = requireNonBlank(sessionId, "sessionId");
    }

    /** Creates a cursor positioned strictly at the supplied durable run record. */
    public static RecoveryCursor of(StoredRun run) {
        Objects.requireNonNull(run, "run");
        return new RecoveryCursor(
                run.runId(),
                run.sessionKey().tenantId(),
                run.sessionKey().userId(),
                run.sessionKey().sessionId());
    }

    /**
     * Compares cursors deterministically in exact {@code (runId, tenantId, userId, sessionId)}
     * order using {@link String#compareTo(String)}.
     */
    @Override
    public int compareTo(RecoveryCursor other) {
        Objects.requireNonNull(other, "other");
        int cmp = this.runId.compareTo(other.runId);
        if (cmp != 0) {
            return cmp;
        }
        cmp = this.tenantId.compareTo(other.tenantId);
        if (cmp != 0) {
            return cmp;
        }
        cmp = this.userId.compareTo(other.userId);
        if (cmp != 0) {
            return cmp;
        }
        return this.sessionId.compareTo(other.sessionId);
    }

    /** Rejects null or blank string fields consistently across cursor components. */
    private static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " cannot be blank");
        }
        return value;
    }
}
