/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * System-managed wait payload suspending a parent run until child runs complete or a deadline
 * elapses; external callers must never forge the matching {@link ChildWaitResult}.
 *
 * @author kongweiguang
 * @param childRuns immutable non-empty list of awaited child run keys
 * @param requireAll whether all child runs must finish rather than waking on the first terminal child
 * @param waitUntil optional deadline after which the wait resolves with {@code timedOut = true}
 */
public record ChildWaitRequest(
        List<RunKey> childRuns,
        boolean requireAll,
        Instant waitUntil) implements SuspensionRequest {
    /** Copies {@code childRuns} defensively and rejects an empty or null-containing list. */
    public ChildWaitRequest {
        Objects.requireNonNull(childRuns, "childRuns");
        childRuns = List.copyOf(childRuns);
        if (childRuns.isEmpty()) {
            throw new IllegalArgumentException("childRuns cannot be empty");
        }
    }

    /** Returns {@link SuspensionKind#CHILD_WAIT}. */
    @Override
    public SuspensionKind kind() {
        return SuspensionKind.CHILD_WAIT;
    }
}
