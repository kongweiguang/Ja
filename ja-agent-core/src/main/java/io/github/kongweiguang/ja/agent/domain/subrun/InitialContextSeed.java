/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

/**
 * Immutable snapshot of the parent context frozen when a child run is created.
 *
 * <p>The seed captures projected parent history at one instant so later branching, compaction, or
 * deletion in the source session cannot alter the child's inherited context. Tenant and user
 * ownership are validated separately against the target session before any store write.
 *
 * @author kongweiguang
 * @param sourceSessionKey source session identity including tenant and user partitions
 * @param parentRunId parent run which spawned the child
 * @param sourceSessionVersion source session version when the seed was captured
 * @param sourceTipEntryId source session tip entry at capture time, if known
 * @param messages immutable copied messages forming the inherited history
 * @param backgroundSummary optional summary of parent background context
 * @param depth child depth in the delegation tree, starting at one for direct children
 * @param capturedAt capture instant truncated to millisecond precision
 */
public record InitialContextSeed(
        SessionKey sourceSessionKey,
        String parentRunId,
        long sourceSessionVersion,
        String sourceTipEntryId,
        List<Message> messages,
        String backgroundSummary,
        int depth,
        Instant capturedAt) {
    /** Validates ownership-independent invariants and freezes message history and timestamp. */
    public InitialContextSeed {
        Objects.requireNonNull(sourceSessionKey, "sourceSessionKey");
        if (parentRunId == null || parentRunId.isBlank()) {
            throw JaException.invalidArgument("parentRunId cannot be blank");
        }
        if (sourceSessionVersion < 0) {
            throw JaException.invalidArgument("sourceSessionVersion cannot be negative");
        }
        Objects.requireNonNull(messages, "messages");
        messages = List.copyOf(messages);
        if (depth < 1) {
            throw JaException.invalidArgument("depth must be at least 1");
        }
        Objects.requireNonNull(capturedAt, "capturedAt");
        capturedAt = capturedAt.truncatedTo(ChronoUnit.MILLIS);
    }

    /**
     * Ensures a child session belongs to the same tenant and user but never reuses the source
     * session identity.
     *
     * @param childKey candidate target session identity
     */
    public void validateTargetSession(SessionKey childKey) {
        if (childKey == null) {
            throw JaException.invalidArgument("childSessionKey cannot be null");
        }
        if (!sourceSessionKey.tenantId().equals(childKey.tenantId())
                || !sourceSessionKey.userId().equals(childKey.userId())) {
            throw JaException.invalidArgument(
                    "Child session must share the source tenant and user partitions");
        }
        if (sourceSessionKey.sessionId().equals(childKey.sessionId())) {
            throw JaException.invalidArgument(
                    "Child session must use a different sessionId from its source session");
        }
    }
}
