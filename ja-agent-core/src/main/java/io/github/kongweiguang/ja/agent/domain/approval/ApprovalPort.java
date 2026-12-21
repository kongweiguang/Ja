/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.approval;

import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import java.time.Instant;
import java.util.Optional;

/**
 * Explicit session-facing approval port; implementations persist every decision atomically and only
 * resume execution after all requests in the frozen batch have terminal decisions.
 *
 * @author kongweiguang
 */
public interface ApprovalPort {
    /** Returns the safe view of the current session's suspended approval batch, if any. */
    Optional<ApprovalBatchView> pendingApprovals();

    /** Records one human decision and resumes the run only when the complete batch is ready. */
    AgentRun resume(ApprovalSubmission submission, String decidedBy);

    /** Resumes a persisted batch that was already ready before a process restart. */
    AgentRun resume(String runId);

    /** Expires due approvals from trusted runtime scheduling and resumes or closes the batch. */
    Optional<AgentRun> expireApprovals(Instant now);
}
