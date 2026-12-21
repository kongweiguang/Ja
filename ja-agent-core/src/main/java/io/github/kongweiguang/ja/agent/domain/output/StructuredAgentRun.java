/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.output;

import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import java.util.concurrent.CompletionStage;

/**
 * Typed run handle exposing the governing contract and the validated structured result.
 *
 * @author kongweiguang
 * @param <T> validated structured result type
 */
public interface StructuredAgentRun<T> extends AgentRun {
    /** Returns the immutable contract governing this run's final answer. */
    OutputContract<T> contract();

    /** Returns the terminal structured result carrying value, strategy, and correction metadata. */
    CompletionStage<StructuredResult<T>> structuredResult();
}
