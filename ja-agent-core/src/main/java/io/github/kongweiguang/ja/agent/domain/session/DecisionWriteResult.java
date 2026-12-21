/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import java.util.Objects;

/**
 * Result of recording one approval decision atomically.
 *
 * @author kongweiguang
 * @param batch updated safe approval-batch view
 * @param duplicate whether the same decision had already been recorded for the approval
 * @param ready whether the batch is now in {@code READY} state and may be claimed for execution
 */
public record DecisionWriteResult(ApprovalBatchView batch, boolean duplicate, boolean ready) {
    /** Rejects a missing batch view. */
    public DecisionWriteResult {
        batch = Objects.requireNonNull(batch, "batch");
    }
}
