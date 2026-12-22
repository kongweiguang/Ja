/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

/**
 * Immutable handle for one spawned child run exposing its identity, completion stage, and cancel hook.
 *
 * @author kongweiguang
 * @param childRunKey dedicated tenant-scoped run identity for the child run
 * @param result asynchronous terminal result of the child run
 * @param abortAction cooperative cancellation callback targeting only this child run
 * @param <T> decoded terminal output type
 */
public record ChildRunHandle<T>(
        RunKey childRunKey,
        CompletionStage<ChildRunResult<T>> result,
        Runnable abortAction) {
    /** Rejects missing identity, result stage, or cancellation hook. */
    public ChildRunHandle {
        Objects.requireNonNull(childRunKey, "childRunKey");
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(abortAction, "abortAction");
    }

    /** Requests cooperative cancellation of this child run only. */
    public void abort() {
        abortAction.run();
    }
}
