/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.execution;

import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import java.util.Objects;

/**
 * Single authoritative, serializable recovery checkpoint persisted per run.
 *
 * <p>Only pure data values belong here. Executable objects, model providers, Java classes,
 * credentials, threads, and completion stages must never be stored in a checkpoint.
 *
 * @author kongweiguang
 * @param key tenant-scoped run identity
 * @param revision monotonic checkpoint revision for optimistic concurrency checks
 * @param phase active six-phase engine position
 * @param turnIndex zero-based active turn index
 * @param expectedTipEntryId session tree tip expected before advancing, or {@code null} on an empty tree
 * @param assistantEntryId persisted assistant entry for the active tool batch, or {@code null}
 * @param batchId active tool or suspension batch identifier, or {@code null}
 * @param profile frozen run profile snapshot captured at admission
 * @param turn active turn attempt metadata
 * @param accounting cumulative run budget and usage accounting
 * @param output structured-output contract reference and correction counter
 * @param queues separated steering and follow-up message queues
 */
public record RunCheckpoint(
        RunKey key,
        long revision,
        ExecutionPhase phase,
        int turnIndex,
        String expectedTipEntryId,
        String assistantEntryId,
        String batchId,
        RunProfileSnapshot profile,
        TurnSnapshot turn,
        RunAccounting accounting,
        OutputProgress output,
        PendingQueues queues) {
    /** Validates non-null core checkpoint fields and non-negative monotonic indices. */
    public RunCheckpoint {
        Objects.requireNonNull(key, "key");
        if (revision < 0L) {
            throw new IllegalArgumentException("revision must be >= 0");
        }
        Objects.requireNonNull(phase, "phase");
        if (turnIndex < 0) {
            throw new IllegalArgumentException("turnIndex must be >= 0");
        }
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(turn, "turn");
        Objects.requireNonNull(accounting, "accounting");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(queues, "queues");
    }
}
