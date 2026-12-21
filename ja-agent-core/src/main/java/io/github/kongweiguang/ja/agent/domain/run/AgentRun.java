/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.run;

import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import java.util.concurrent.CompletionStage;

/**
 * Public handle for one serial session execution and its ordered observation stream.
 *
 * @author kongweiguang
 */
public interface AgentRun {
    /** Returns the unique run identity. */
    String runId();

    /** Returns the owning session identity. */
    String sessionId();

    /** Returns the current explicit lifecycle state. */
    RunState state();

    /** Returns replayable lifecycle events and the terminal result stream. */
    EventStream<AgentEvent, AgentResult> events();

    /** Returns the terminal result; failed and cancelled runs complete with their actual state. */
    default CompletionStage<AgentResult> result() {
        return events().result();
    }

    /** Requests cooperative cancellation and closure of every visible but unexecuted tool call. */
    void abort(String reason);
}
