/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunResult;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.util.Optional;

/**
 * Application service which creates isolated child runs from a parent session and run.
 *
 * @author kongweiguang
 */
public interface SubRunExecutor {
    /**
     * Validates policy limits, freezes parent context, creates a dedicated child session, and starts
     * the child run without waiting for its completion.
     *
     * @param parentSession owning parent session facade
     * @param parentRunId live, suspended, or persisted parent run identity
     * @param request child task, optional background summary, and context inheritance choice
     * @return handle for observing and cancelling the child run
     */
    ChildRunHandle spawn(AgentSession parentSession, String parentRunId, ChildRunRequest request);

    /**
     * Looks up a child result strictly within the parent session and parent run partition.
     *
     * @param parentKey full tenant-scoped parent session identity
     * @param parentRunId parent run identity which must own the child run
     * @param childSessionId child session identity within the same tenant and user
     * @param childRunId child run identity
     * @return current child result when owned by the parent run, otherwise empty
     */
    default Optional<ChildRunResult> findChildResult(
            SessionKey parentKey, String parentRunId, String childSessionId, String childRunId) {
        return Optional.empty();
    }

    /**
     * Looks up a child result while validating the explicit child session key partition.
     *
     * @param parentKey full tenant-scoped parent session identity
     * @param parentRunId parent run identity which must own the child run
     * @param childKey full tenant-scoped child session identity
     * @param childRunId child run identity
     * @return current child result when owned by the parent run, otherwise empty
     */
    default Optional<ChildRunResult> findChildResult(
            SessionKey parentKey, String parentRunId, SessionKey childKey, String childRunId) {
        if (parentKey == null
                || childKey == null
                || !parentKey.tenantId().equals(childKey.tenantId())
                || !parentKey.userId().equals(childKey.userId())) {
            return Optional.empty();
        }
        return findChildResult(parentKey, parentRunId, childKey.sessionId(), childRunId);
    }
}
