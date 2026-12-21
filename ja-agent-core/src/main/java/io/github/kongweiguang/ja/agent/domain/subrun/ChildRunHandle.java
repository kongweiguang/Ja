/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.subrun;

import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.util.concurrent.CompletionStage;

/**
 * Public handle for one spawned child run and its independently observable lifecycle.
 *
 * @author kongweiguang
 */
public interface ChildRunHandle {
    /** Returns the dedicated child session identity. */
    SessionKey sessionKey();

    /** Returns the live child run handle for event observation and cancellation. */
    AgentRun run();

    /** Returns the asynchronous terminal child result. */
    CompletionStage<ChildRunResult> result();

    /** Requests cooperative cancellation of this child run only. */
    void abort(String reason);
}
