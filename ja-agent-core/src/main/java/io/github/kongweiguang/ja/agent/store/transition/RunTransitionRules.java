/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.transition;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Shared pure transition invariants reused by Memory, JSONL, and JDBC {@code AgentStore}
 * implementations so optimistic-lock, tip, checkpoint, and tool-intent validation never drift.
 *
 * @author kongweiguang
 */
public final class RunTransitionRules {
    private static final Comparator<ToolIntent> INTENT_ORDER =
            Comparator.comparing(ToolIntent::batchId).thenComparingInt(ToolIntent::callIndex);

    /** Prevents instantiation of this stateless rule holder. */
    private RunTransitionRules() {
    }

    /** Verifies the session header matches the caller's expected optimistic-lock version. */
    public static void verifyVersion(SessionSnapshot session, long expectedVersion) {
        Objects.requireNonNull(session, "session");
        if (expectedVersion != session.version()) {
            throw new SessionConflictException(
                    session.sessionId(), expectedVersion, session.version());
        }
    }

    /** Verifies the session's active tip entry matches the caller's expected tip. */
    public static void verifyTip(SessionSnapshot session, String expectedTipEntryId) {
        Objects.requireNonNull(session, "session");
        if (!Objects.equals(expectedTipEntryId, session.tipEntryId())) {
            throw new SessionConflictException(
                    session.sessionId(),
                    "Session tip conflict: expected '" + expectedTipEntryId
                            + "' but actual is '" + session.tipEntryId() + "'");
        }
    }

    /** Verifies a committed checkpoint belongs to the exact run identified by {@code runKey}. */
    public static void verifyCheckpointRun(RunCheckpoint checkpoint, RunKey runKey) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        Objects.requireNonNull(runKey, "runKey");
        if (!runKey.equals(checkpoint.key())) {
            throw JaException.invalidArgument("Checkpoint runKey must match commit runKey");
        }
    }

    /**
     * Validates that every intent belongs to {@code runKey} with unique {@code intentId} and
     * {@code executionKey}, returning a deterministically ordered immutable copy.
     */
    public static List<ToolIntent> validateIntentsForRun(RunKey runKey, List<ToolIntent> raw) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(raw, "intents");
        List<ToolIntent> sorted = new ArrayList<>(raw.size());
        Set<String> seenPositions = new HashSet<>();
        Set<String> seenKeys = new HashSet<>();
        for (ToolIntent intent : raw) {
            Objects.requireNonNull(intent, "intent");
            if (!runKey.equals(intent.run())) {
                throw JaException.invalidArgument("ToolIntent runKey must match commit runKey");
            }
            if (!seenPositions.add(intent.intentId())) {
                throw JaException.invalidArgument("Duplicate ToolIntent position: " + intent.intentId());
            }
            if (!seenKeys.add(intent.executionKey())) {
                throw JaException.invalidArgument(
                        "Duplicate ToolIntent executionKey in commit: " + intent.executionKey());
            }
            sorted.add(intent);
        }
        sorted.sort(INTENT_ORDER);
        return List.copyOf(sorted);
    }
}
