/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.suspension;

import java.util.List;
import java.util.Objects;

/**
 * System-supplied result answering a {@link ChildWaitRequest}; external callers are forbidden from
 * submitting this answer type.
 *
 * @author kongweiguang
 * @param outcomes immutable list of observed child run outcomes
 * @param timedOut whether the wait ended because its deadline elapsed before all required children finished
 */
public record ChildWaitResult(
        List<ChildOutcomeSummary> outcomes,
        boolean timedOut) implements SuspensionAnswer {
    /** Makes an immutable defensive copy of {@code outcomes} and rejects null elements. */
    public ChildWaitResult {
        Objects.requireNonNull(outcomes, "outcomes");
        outcomes = List.copyOf(outcomes);
    }

    /** Returns {@link SuspensionKind#CHILD_WAIT}. */
    @Override
    public SuspensionKind kind() {
        return SuspensionKind.CHILD_WAIT;
    }
}
