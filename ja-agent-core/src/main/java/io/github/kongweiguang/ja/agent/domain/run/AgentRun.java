/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import java.util.concurrent.CompletionStage;

/**
 * Unified generic handle for one session execution and its ordered observation stream.
 *
 * @author kongweiguang
 * @param <T> decoded terminal output type
 */
public interface AgentRun<T> {
    /** Returns the tenant-scoped run identity. */
    RunKey runKey();

    /** Returns the owning tenant-scoped session key. */
    default SessionKey sessionKey() {
        return runKey().sessionKey();
    }

    /** Returns the owning session identity. */
    default String sessionId() {
        return runKey().sessionId();
    }

    /** Returns the unique run identity within the session. */
    default String runId() {
        return runKey().runId();
    }

    /** Returns the current explicit lifecycle state. */
    RunState state();

    /** Returns replayable lifecycle events and the terminal result stream. */
    EventStream<AgentEvent, AgentResult<T>> events();

    /** Returns the terminal result; failed and cancelled runs complete with their actual state. */
    default CompletionStage<AgentResult<T>> result() {
        return events().result();
    }

    /** Requests cooperative cancellation and safe closure of visible unexecuted tool calls. */
    void abort(String reason);
}
