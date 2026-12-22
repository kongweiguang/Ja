/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.command;

import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.OperationKeys;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.StoredRun;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import java.util.List;
import java.util.Objects;

/**
 * Atomic command initiating a new run, appending its initial entry batch, checkpoint, operation
 * idempotency binding, ownership fence, and initial milestone journal events.
 *
 * @author kongweiguang
 * @param sessionKey full tenant-scoped session identity
 * @param expectedSessionVersion optimistic-lock session header version
 * @param expectedTipEntryId optimistic-lock active tip entry id, or {@code null} for an empty tree
 * @param initialBatch initial entries and attachment payloads committed with run start
 * @param run initial durable run record belonging to {@code sessionKey}
 * @param checkpoint initial durable checkpoint belonging to {@code run}
 * @param operationKey validated idempotency key bound to the run
 * @param requestFingerprint fingerprint detecting conflicting reuse of {@code operationKey}
 * @param fence execution fence granted to the starting owner
 * @param events milestone journal drafts appended atomically with start
 */
public record StartRunCommand(
        SessionKey sessionKey,
        long expectedSessionVersion,
        String expectedTipEntryId,
        EntryBatch initialBatch,
        StoredRun run,
        RunCheckpoint checkpoint,
        String operationKey,
        String requestFingerprint,
        ExecutionFence fence,
        List<JournalEventDraft> events) {
    /** Validates identities, optimistic locks, idempotency fields, and defensive copies. */
    public StartRunCommand {
        sessionKey = Objects.requireNonNull(sessionKey, "sessionKey");
        if (expectedSessionVersion < 0L) {
            throw new IllegalArgumentException("expectedSessionVersion cannot be negative");
        }
        if (expectedTipEntryId != null && expectedTipEntryId.isBlank()) {
            throw new IllegalArgumentException("expectedTipEntryId cannot be blank");
        }
        initialBatch = Objects.requireNonNull(initialBatch, "initialBatch");
        run = Objects.requireNonNull(run, "run");
        checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
        operationKey = OperationKeys.requireValidOperationKey(operationKey);
        if (requestFingerprint == null || requestFingerprint.isBlank()) {
            throw new IllegalArgumentException("requestFingerprint cannot be blank");
        }
        fence = Objects.requireNonNull(fence, "fence");
        events = List.copyOf(Objects.requireNonNull(events, "events"));
        if (!sessionKey.equals(run.sessionKey())) {
            throw new IllegalArgumentException("Run session key must match command sessionKey");
        }
        if (!run.key().equals(checkpoint.key())) {
            throw new IllegalArgumentException("Checkpoint run key must match command run key");
        }
        if (run.fence() != null && !fence.equals(run.fence())) {
            throw new IllegalArgumentException("Run fence must match command fence when present");
        }
    }
}
