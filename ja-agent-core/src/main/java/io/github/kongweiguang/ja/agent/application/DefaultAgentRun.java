/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mutable run handle whose state transitions and terminal publication are atomic and idempotent.
 *
 * @author kongweiguang
 */
final class DefaultAgentRun implements AgentRun {
    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultAgentRun.class);

    private final AgentSession session;
    private final String runId;
    private final List<Message> initialMessages;
    private final AgentLoop loop;
    private final ExecutorService executor;
    private final Consumer<DefaultAgentRun> terminalCallback;
    private final CancellationTokenSource cancellation = new CancellationTokenSource();
    private final AtomicReference<RunState> state = new AtomicReference<>(RunState.ACCEPTED);
    private final AtomicBoolean started = new AtomicBoolean();
    private final DefaultEventStream<AgentEvent, AgentResult> events;
    private volatile AgentResult terminalResult;

    /** Creates an accepted run; the session publishes it before calling {@link #start()}. */
    DefaultAgentRun(
            AgentSession session,
            String runId,
            List<Message> initialMessages,
            AgentLoop loop,
            ExecutorService executor,
            Consumer<DefaultAgentRun> terminalCallback) {
        this.session = Objects.requireNonNull(session, "session");
        this.runId = Objects.requireNonNull(runId, "runId");
        this.initialMessages = List.copyOf(initialMessages);
        this.loop = Objects.requireNonNull(loop, "loop");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.terminalCallback = Objects.requireNonNull(terminalCallback, "terminalCallback");
        events = new DefaultEventStream<>(
                DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY,
                DefaultEventStream.DEFAULT_HISTORY_CAPACITY,
                () -> abort("Event stream cancelled"));
    }

    /** Starts the virtual-thread execution once; repeated calls have no additional effect. */
    void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> loop.execute(this, initialMessages));
        } catch (RuntimeException error) {
            loop.failBeforeStart(this, error);
        }
    }

    /** Returns the run identity. */
    @Override
    public String runId() {
        return runId;
    }

    /** Returns the owning session identity. */
    @Override
    public String sessionId() {
        return session.sessionId();
    }

    /** Returns the current lifecycle snapshot. */
    @Override
    public RunState state() {
        return state.get();
    }

    /** Returns the replayable run event stream. */
    @Override
    public DefaultEventStream<AgentEvent, AgentResult> events() {
        return events;
    }

    /** Requests cancellation once and leaves terminal closure to the execution loop. */
    @Override
    public void abort(String reason) {
        String effectiveReason = reason == null || reason.isBlank() ? "Cancelled" : reason;
        while (true) {
            RunState current = state.get();
            if (current.isTerminal()) {
                return;
            }
            if (current == RunState.CANCEL_REQUESTED) {
                cancellation.cancel(effectiveReason);
                return;
            }
            RunState next = current.transitionTo(RunState.CANCEL_REQUESTED);
            if (state.compareAndSet(current, next)) {
                cancellation.cancel(effectiveReason);
                return;
            }
        }
    }

    /** Publishes a non-terminal event if the stream is still active. */
    void emit(AgentEvent event) {
        events.emit(event);
    }

    /** Performs one compare-and-set lifecycle transition. */
    void transition(RunState target) {
        while (true) {
            RunState current = state.get();
            RunState next = current.transitionTo(target);
            if (current == next || state.compareAndSet(current, next)) {
                return;
            }
        }
    }

    /**
     * Releases the session and records terminal bookkeeping before publishing result, so observers never
     * mistake a completed future for a still-owned session or an unrecorded idempotent operation.
     */
    void complete(AgentResult result, AgentEvent terminalEvent) {
        terminalResult = result;
        try {
            terminalCallback.accept(this);
        } catch (RuntimeException error) {
            String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
            LOGGER.warn(
                    "Terminal callback failed for run {}: {}",
                    runId,
                    SensitiveDataSanitizer.sanitizeDiagnostic(message, 256));
        } finally {
            events.complete(terminalEvent, result);
        }
    }

    /** Returns the terminal result being published for internal completion bookkeeping. */
    AgentResult terminalResult() {
        return terminalResult;
    }

    /** Returns the explicit cancellation token passed to providers and tools. */
    CancellationTokenSource cancellation() {
        return cancellation;
    }

    /** Returns the owning session for internal persistence coordination. */
    AgentSession session() {
        return session;
    }
}
