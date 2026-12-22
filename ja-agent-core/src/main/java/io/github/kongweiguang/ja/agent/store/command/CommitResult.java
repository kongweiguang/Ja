/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.command;

import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.StoredRun;

import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.util.List;
import java.util.Objects;

/**
 * Atomic outcome returned by {@link RunExecutionStore#start(StartRunCommand)},
 * {@link RunExecutionStore#commit(RunCommit)}, and {@link RunExecutionStore#admitChildRun(ChildRunAdmission)}.
 *
 * @author kongweiguang
 * @param session session header after commit (or current header on idempotent replay)
 * @param run durable run record after commit
 * @param checkpoint latest durable checkpoint, or {@code null} when cleared at termination
 * @param journalHighWatermark highest persisted journal cursor for the run after commit
 * @param appendedEvents journal events durably appended by this commit; always empty on replay
 * @param idempotentReplay {@code true} when an already-bound operation key satisfied the call
 */
public record CommitResult(
        SessionSnapshot session,
        StoredRun run,
        RunCheckpoint checkpoint,
        long journalHighWatermark,
        List<JournalEvent> appendedEvents,
        boolean idempotentReplay) {
    /** Creates a commit result without appended journal events. */
    public CommitResult(
            SessionSnapshot session,
            StoredRun run,
            RunCheckpoint checkpoint,
            long journalHighWatermark,
            boolean idempotentReplay) {
        this(session, run, checkpoint, journalHighWatermark, List.of(), idempotentReplay);
    }

    /** Validates required header/run state, watermark bounds, and replay-event coherence. */
    public CommitResult {
        session = Objects.requireNonNull(session, "session");
        run = Objects.requireNonNull(run, "run");
        if (journalHighWatermark < 0L) {
            throw new IllegalArgumentException("journalHighWatermark cannot be negative");
        }
        appendedEvents = appendedEvents == null ? List.of() : List.copyOf(appendedEvents);
        if (idempotentReplay && !appendedEvents.isEmpty()) {
            throw JaException.invalidArgument(
                    "Idempotent replay CommitResult cannot contain appendedEvents");
        }
    }
}
