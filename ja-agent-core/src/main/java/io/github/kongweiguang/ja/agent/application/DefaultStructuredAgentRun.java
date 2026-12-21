/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;

/**
 * Typed structured-run wrapper delegating lifecycle events and cancellation to one run handle.
 *
 * <p>Completion preserves the validated typed value for {@code COMPLETED} runs and always completes
 * {@link #structuredResult()} with a null value for failed or cancelled runs, never exposing an
 * invalid candidate as an accepted result.
 *
 * @author kongweiguang
 * @param <T> validated structured result type
 */
final class DefaultStructuredAgentRun<T> implements StructuredAgentRun<T> {
    private final AgentRun delegate;
    private final OutputContract<T> contract;
    private final CompletableFuture<StructuredResult<T>> structuredResult = new CompletableFuture<>();

    /** Creates a typed wrapper around a delegate run. */
    private DefaultStructuredAgentRun(AgentRun delegate, OutputContract<T> contract) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.contract = Objects.requireNonNull(contract, "contract");
    }

    /** Wraps a live default run and mirrors its eventual terminal structured outcome. */
    static <T> DefaultStructuredAgentRun<T> wrap(DefaultAgentRun delegate, OutputContract<T> contract) {
        Objects.requireNonNull(delegate, "delegate");
        DefaultStructuredAgentRun<T> wrapper = new DefaultStructuredAgentRun<>(delegate, contract);
        CompletableFuture<StructuredResult<?>> rawFuture = new CompletableFuture<>();
        delegate.attachStructuredFuture(rawFuture);
        rawFuture.whenComplete((rawResult, error) -> {
            Throwable failure = unwrap(error);
            if (failure != null) {
                wrapper.structuredResult.completeExceptionally(failure);
                return;
            }
            if (rawResult == null) {
                wrapper.structuredResult.completeExceptionally(JaException.internalError(
                        "Structured run completed without a structured result", null));
                return;
            }
            @SuppressWarnings("unchecked")
            StructuredResult<T> typed = (StructuredResult<T>) rawResult;
            wrapper.structuredResult.complete(typed);
        });
        return wrapper;
    }

    /** Wraps a non-executing restored run with its already validated typed outcome. */
    static <T> DefaultStructuredAgentRun<T> restored(
            RestoredAgentRun delegate, OutputContract<T> contract, StructuredResult<T> restoredResult) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(restoredResult, "restoredResult");
        DefaultStructuredAgentRun<T> wrapper = new DefaultStructuredAgentRun<>(delegate, contract);
        wrapper.structuredResult.complete(restoredResult);
        return wrapper;
    }

    /** Returns the exact contract governing this run's final answer. */
    @Override
    public OutputContract<T> contract() {
        return contract;
    }

    /** Returns the terminal typed structured result future. */
    @Override
    public CompletionStage<StructuredResult<T>> structuredResult() {
        return structuredResult;
    }

    /** Returns the wrapped run identity. */
    @Override
    public String runId() {
        return delegate.runId();
    }

    /** Returns the wrapped owning session identity. */
    @Override
    public String sessionId() {
        return delegate.sessionId();
    }

    /** Returns the wrapped lifecycle state. */
    @Override
    public RunState state() {
        return delegate.state();
    }

    /** Returns the wrapped replayable event stream. */
    @Override
    public EventStream<AgentEvent, AgentResult> events() {
        return delegate.events();
    }

    /** Delegates cooperative cancellation to the underlying run. */
    @Override
    public void abort(String reason) {
        delegate.abort(reason);
    }

    /** Unwraps asynchronous completion wrappers while preserving the original failure. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
