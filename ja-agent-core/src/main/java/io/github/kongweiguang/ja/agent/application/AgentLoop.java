/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.TurnDecision;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.run.TurnContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pi-style outer follow-up and inner tool/steering loops with explicit persistence invariants.
 *
 * @author kongweiguang
 */
public final class AgentLoop {
    private static final Logger LOGGER = LoggerFactory.getLogger(AgentLoop.class);

    private final AgentRuntime runtime;
    private final ContextProjection contextProjection = new ContextProjection();
    private final ToolBatchExecutor toolBatchExecutor;

    /** Creates the internal engine against one immutable runtime. */
    AgentLoop(AgentRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        toolBatchExecutor = new ToolBatchExecutor(runtime);
    }

    /** Creates an accepted run; the session publishes it before starting the executor. */
    DefaultAgentRun createRun(
            AgentSession session,
            String runId,
            List<Message> initialMessages,
            java.util.function.Consumer<DefaultAgentRun> terminalCallback) {
        return new DefaultAgentRun(
                session,
                runId,
                initialMessages,
                this,
                runtime.executor(),
                terminalCallback);
    }

    /** Executes the complete outer/inner loop and always publishes one explicit terminal result. */
    void execute(DefaultAgentRun run, List<Message> initialMessages) {
        Execution execution = new Execution(run, initialMessages, runtime.thinkingLevel());
        try {
            run.transition(RunState.RUNNING);
            run.emit(new AgentEvent.RunStarted(run.sessionId(), run.runId()));
            for (Message message : initialMessages) {
                run.emit(new AgentEvent.MessageStart(run.sessionId(), run.runId(), message));
                run.emit(new AgentEvent.MessageEnd(run.sessionId(), run.runId(), message));
            }
            executeOuterLoop(execution);
            run.cancellation().throwIfCancelled();
            run.transition(RunState.COMPLETED);
            AgentResult result = execution.result(RunState.COMPLETED, null);
            run.complete(
                    result,
                    new AgentEvent.RunCompleted(run.sessionId(), run.runId(), result));
        } catch (Throwable error) {
            JaException failure = asJaException(error);
            boolean cancelled = run.cancellation().isCancelled()
                    || failure.errorCode() == JaErrorCode.CANCELLED;
            RunState terminalState = cancelled ? RunState.CANCELLED : RunState.FAILED;
            transitionTerminal(run, terminalState);
            AgentResult result = execution.result(terminalState, failure.getMessage());
            run.complete(
                    result,
                    new AgentEvent.RunFailed(
                            run.sessionId(), run.runId(), failure, terminalState));
            if (!cancelled) {
                String diagnostic = SensitiveDataSanitizer.sanitizeDiagnostic(failure.getMessage(), 512);
                LOGGER.warn(
                        "Agent run {} failed in session {}: {}",
                        run.runId(),
                        run.sessionId(),
                        diagnostic);
            }
        }
    }

    /** Converts executor rejection before the first event into an explicit failed result. */
    void failBeforeStart(DefaultAgentRun run, RuntimeException error) {
        Execution execution = new Execution(run, List.of(), runtime.thinkingLevel());
        JaException failure = asJaException(error);
        run.transition(RunState.FAILED);
        AgentResult result = execution.result(RunState.FAILED, failure.getMessage());
        run.complete(
                result,
                new AgentEvent.RunFailed(run.sessionId(), run.runId(), failure, RunState.FAILED));
    }

    /** Runs the inner loop to a natural stop, then polls only the outer follow-up queue. */
    private void executeOuterLoop(Execution execution) {
        DefaultAgentRun run = execution.run;
        while (true) {
            executeInnerLoop(execution);
            run.cancellation().throwIfCancelled();
            List<UserMessage> followUps = run.session()
                    .followUpQueue()
                    .drain(runtime.followUpMode());
            if (followUps.isEmpty()) {
                return;
            }
            appendUserMessages(execution, followUps);
        }
    }

    /** Runs compaction, model, tool, middleware, and steering steps until the inner loop naturally stops. */
    private void executeInnerLoop(Execution execution) {
        DefaultAgentRun run = execution.run;
        while (true) {
            run.cancellation().throwIfCancelled();
            if (execution.turns >= runtime.maxTurns()) {
                throw JaException.internalError(
                        "Configured maxTurns circuit breaker reached: " + runtime.maxTurns(), null);
            }
            int turnIndex = execution.turns + 1;
            compactIfNeeded(execution);
            run.cancellation().throwIfCancelled();
            RunContext runContext = execution.context(turnIndex, runtime.model());
            List<Message> messages = contextProjection.project(run.session().tree());
            for (AgentMiddleware middleware : runtime.middlewares()) {
                messages = List.copyOf(Objects.requireNonNull(
                        middleware.transformContext(runContext, messages),
                        "transformContext result"));
            }
            CompletionRequest request = assembleRequest(runContext, messages);
            for (AgentMiddleware middleware : runtime.middlewares()) {
                request = Objects.requireNonNull(
                        middleware.prepareRequest(runContext, request), "prepareRequest result");
            }
            run.emit(new AgentEvent.TurnStarted(run.sessionId(), run.runId(), turnIndex));
            AssistantMessage assistantMessage = streamAssistant(run, request);
            run.session().appendMessages(run, List.of(assistantMessage));
            execution.recordAssistant(assistantMessage, turnIndex);
            run.emit(new AgentEvent.MessageEnd(run.sessionId(), run.runId(), assistantMessage));

            ToolBatchExecutor.BatchResult batch = executeToolBatch(
                    run, runContext.withTurnIndex(turnIndex), request.model(), assistantMessage);
            if (!batch.messages().isEmpty()) {
                run.session().appendMessages(
                        run, batch.messages().stream().map(Message.class::cast).toList());
                execution.newMessages.addAll(batch.messages().stream().map(Message.class::cast).toList());
            }
            throwForUnsuccessfulAssistant(run, assistantMessage);

            TurnContext turnContext = new TurnContext(
                    run.sessionId(),
                    run.runId(),
                    turnIndex,
                    request.model(),
                    runtime.thinkingLevel(),
                    execution.totalUsage,
                    assistantMessage,
                    batch.messages());
            TurnDecision decision = afterTurn(turnContext);
            run.emit(new AgentEvent.TurnEnd(
                    run.sessionId(),
                    run.runId(),
                    turnIndex,
                    assistantMessage,
                    batch.messages()));
            if (decision instanceof TurnDecision.Stop || batch.terminate()) {
                return;
            }
            run.cancellation().throwIfCancelled();
            List<UserMessage> steering = run.session()
                    .steeringQueue()
                    .drain(runtime.steeringMode());
            if (!steering.isEmpty()) {
                appendUserMessages(execution, steering);
            }
            boolean continuationRequested = decision instanceof TurnDecision.Continue;
            if (!assistantMessage.hasToolCalls() && steering.isEmpty() && !continuationRequested) {
                return;
            }
        }
    }

    /** Executes or explicitly closes every tool call according to the assistant's terminal reason. */
    private ToolBatchExecutor.BatchResult executeToolBatch(
            DefaultAgentRun run,
            RunContext runContext,
            ModelRef effectiveModel,
            AssistantMessage assistantMessage) {
        if (!assistantMessage.hasToolCalls()) {
            return new ToolBatchExecutor.BatchResult(List.of(), List.of(), false);
        }
        RunContext toolContext = new RunContext(
                run.sessionId(),
                run.runId(),
                runContext.turnIndex(),
                effectiveModel,
                runtime.thinkingLevel(),
                runContext.usage());
        if (assistantMessage.stopReason() == StopReason.LENGTH) {
            return toolBatchExecutor.failTruncated(run, toolContext, assistantMessage);
        }
        if (assistantMessage.stopReason() == StopReason.ABORTED) {
            return toolBatchExecutor.failNotExecuted(
                    run, toolContext, assistantMessage, "Operation aborted");
        }
        if (assistantMessage.stopReason() == StopReason.ERROR) {
            return toolBatchExecutor.failNotExecuted(
                    run, toolContext, assistantMessage, "Model response failed; tool call was not executed");
        }
        return toolBatchExecutor.execute(run, toolContext, assistantMessage, run.cancellation());
    }

    /** Throws only after any visible calls from an unsuccessful assistant message have been closed. */
    private static void throwForUnsuccessfulAssistant(
            DefaultAgentRun run, AssistantMessage assistantMessage) {
        if (assistantMessage.stopReason() == StopReason.ERROR) {
            String message = assistantMessage.errorMessage() == null
                    ? "Model provider returned an error"
                    : SensitiveDataSanitizer.sanitize(assistantMessage.errorMessage());
            throw JaException.providerError(message, false, null, null);
        }
        if (assistantMessage.stopReason() == StopReason.ABORTED) {
            throw JaException.cancelled("Model provider aborted the response");
        }
        run.cancellation().throwIfCancelled();
    }

    /** Runs after-turn middleware in order and uses the first explicit decision. */
    private TurnDecision afterTurn(TurnContext context) {
        for (AgentMiddleware middleware : runtime.middlewares()) {
            Optional<TurnDecision> decision = middleware.afterTurn(context);
            if (decision != null && decision.isPresent()) {
                return decision.get();
            }
        }
        return null;
    }

    /** Compacts at the configured boundary and always restores RUNNING unless cancellation won the race. */
    private void compactIfNeeded(Execution execution) {
        DefaultAgentRun run = execution.run;
        run.transition(RunState.COMPACTING);
        try {
            run.session().compactForRun(run, false);
        } finally {
            if (run.state() == RunState.COMPACTING) {
                run.transition(RunState.RUNNING);
            }
        }
    }

    /** Assembles base and named system prompts, projected messages, tools, and run metadata. */
    private CompletionRequest assembleRequest(RunContext context, List<Message> messages) {
        List<Message> requestMessages = new ArrayList<>(messages);
        if (!runtime.promptSections().isEmpty()) {
            Map<String, String> sections = new LinkedHashMap<>();
            for (PromptSection section : runtime.promptSections()) {
                sections.put(section.name(), section.content());
            }
            requestMessages.add(0, new SystemMessage("", sections, Instant.now()));
        }
        CompletionRequest.Builder builder = CompletionRequest.builder()
                .model(context.model())
                .systemPrompt(runtime.systemPrompt().isBlank() ? null : runtime.systemPrompt())
                .messages(requestMessages)
                .tools(runtime.tools().definitions())
                .thinkingLevel(runtime.thinkingLevel())
                .metadata("sessionId", context.sessionId())
                .metadata("runId", context.runId())
                .metadata("turnIndex", context.turnIndex());
        if (runtime.contextBudget().outputReserveTokens() > 0) {
            builder.maxTokens(runtime.contextBudget().outputReserveTokens());
        }
        return builder.build();
    }

    /** Appends queued user messages atomically before publishing their start/end events. */
    private static void appendUserMessages(Execution execution, List<UserMessage> messages) {
        List<Message> appended = new ArrayList<>(messages);
        execution.run.session().appendMessages(execution.run, appended);
        for (Message message : appended) {
            execution.newMessages.add(message);
            execution.run.emit(new AgentEvent.MessageStart(
                    execution.run.sessionId(), execution.run.runId(), message));
            execution.run.emit(new AgentEvent.MessageEnd(
                    execution.run.sessionId(), execution.run.runId(), message));
        }
    }

    /**
     * Streams provider deltas in sequence, reconciles retained history, and returns only the final message.
     *
     * <p>Partial assistant snapshots are never persisted. This prevents recoverable stream failures from
     * leaking half-written tool calls or text into the next model context.
     */
    private AssistantMessage streamAssistant(DefaultAgentRun run, CompletionRequest request) {
        ModelProvider provider = runtime.providerRegistry().resolve(request.model());
        EventStream<AssistantMessageEvent, AssistantMessage> stream = provider.stream(
                request, run.cancellation());
        AtomicBoolean messageStarted = new AtomicBoolean();
        AtomicLong forwardedSequence = new AtomicLong();
        CountDownLatch terminated = new CountDownLatch(1);
        AutoCloseable registration = stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<AssistantMessageEvent> event) {
                forwardProviderEvent(run, event, messageStarted);
                forwardedSequence.set(event.sequence());
            }

            @Override
            public void onError(Throwable error) {
                terminated.countDown();
            }

            @Override
            public void onComplete() {
                terminated.countDown();
            }
        });
        try {
            AssistantMessage assistantMessage = null;
            Throwable failure = null;
            try {
                assistantMessage = stream.result().toCompletableFuture().join();
            } catch (Throwable error) {
                failure = unwrap(error);
            }
            awaitTermination(terminated);
            reconcileProviderEvents(run, stream, forwardedSequence, messageStarted);
            if (failure != null) {
                throw propagate(failure);
            }
            if (!messageStarted.get()) {
                run.emit(new AgentEvent.MessageStart(
                        run.sessionId(), run.runId(), assistantMessage));
            }
            return assistantMessage;
        } finally {
            closeRegistration(registration);
            stream.close();
        }
    }

    /** Forwards one provider event while reserving Done/Error for final result handling. */
    private static void forwardProviderEvent(
            DefaultAgentRun run,
            SequencedEvent<AssistantMessageEvent> sequenced,
            AtomicBoolean messageStarted) {
        AssistantMessageEvent event = sequenced.event();
        if (event instanceof AssistantMessageEvent.Start start) {
            if (messageStarted.compareAndSet(false, true)) {
                run.emit(new AgentEvent.MessageStart(
                        run.sessionId(), run.runId(), start.partial()));
            }
            return;
        }
        if (event instanceof AssistantMessageEvent.Done
                || event instanceof AssistantMessageEvent.Error) {
            return;
        }
        run.emit(new AgentEvent.MessageDelta(run.sessionId(), run.runId(), event));
    }

    /** Replays any retained events not delivered before the subscriber's terminal callback. */
    private static void reconcileProviderEvents(
            DefaultAgentRun run,
            EventStream<AssistantMessageEvent, AssistantMessage> stream,
            AtomicLong forwardedSequence,
            AtomicBoolean messageStarted) {
        for (SequencedEvent<AssistantMessageEvent> event : stream.historySince(forwardedSequence.get())) {
            forwardProviderEvent(run, event, messageStarted);
            forwardedSequence.set(event.sequence());
        }
    }

    /** Waits for ordered subscriber termination and preserves interruption as cancellation. */
    private static void awaitTermination(CountDownLatch terminated) {
        try {
            terminated.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Interrupted while awaiting the model stream", error);
        }
    }

    /** Moves to a terminal state through CANCEL_REQUESTED whenever required by the state machine. */
    private static void transitionTerminal(DefaultAgentRun run, RunState terminalState) {
        RunState current = run.state();
        if (current == terminalState || current.isTerminal()) {
            return;
        }
        if (terminalState == RunState.CANCELLED && current != RunState.CANCEL_REQUESTED) {
            run.transition(RunState.CANCEL_REQUESTED);
        }
        run.transition(terminalState);
    }

    /** Converts arbitrary failures to sanitized structured exceptions without exposing credential text. */
    private static JaException asJaException(Throwable error) {
        Throwable unwrapped = unwrap(error);
        if (unwrapped instanceof JaException jaException) {
            return sanitizeFailure(jaException);
        }
        return JaException.internalError(
                "Agent run failed: " + SensitiveDataSanitizer.sanitize(safeMessage(unwrapped)),
                unwrapped);
    }

    /** Sanitizes an existing failure message while preserving its structured retry and HTTP metadata. */
    private static JaException sanitizeFailure(JaException failure) {
        String original = failure.getMessage();
        String sanitized = SensitiveDataSanitizer.sanitizeDiagnostic(original, 1_024);
        if (Objects.equals(original, sanitized)) {
            return failure;
        }
        return new JaException(
                failure.errorCode(),
                failure.retryable(),
                failure.httpStatus(),
                failure.retryAfter(),
                sanitized,
                failure.getCause());
    }

    /** Returns a runtime failure for asynchronous unwrapping call sites. */
    private static RuntimeException propagate(Throwable error) {
        Throwable unwrapped = unwrap(error);
        if (unwrapped instanceof RuntimeException runtimeException) {
            return sanitizeFailure(asJaException(runtimeException));
        }
        return JaException.internalError(
                "Agent stream failed: " + SensitiveDataSanitizer.sanitize(safeMessage(unwrapped)),
                unwrapped);
    }

    /** Unwraps completion and execution wrappers. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Returns a concise failure message for logs and terminal results. */
    private static String safeMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
    }

    /** Closes a provider subscription without masking the stream result. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn(
                    "Failed to close provider event subscription: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Mutable per-run accumulation confined to one virtual-thread execution. */
    private static final class Execution {
        private final DefaultAgentRun run;
        private final List<Message> newMessages;
        private final ThinkingLevel thinkingLevel;
        private final long startedAt = System.nanoTime();
        private Usage totalUsage = Usage.ZERO;
        private AssistantMessage finalMessage;
        private int turns;

        /** Captures only this run's messages and monotonic start time. */
        private Execution(
                DefaultAgentRun run, List<Message> initialMessages, ThinkingLevel thinkingLevel) {
            this.run = run;
            this.thinkingLevel = thinkingLevel;
            newMessages = new ArrayList<>(initialMessages);
        }

        /** Records one complete assistant response and its usage after durable append succeeds. */
        private void recordAssistant(AssistantMessage assistantMessage, int turnIndex) {
            finalMessage = assistantMessage;
            totalUsage = totalUsage.plus(assistantMessage.usage());
            newMessages.add(assistantMessage);
            turns = turnIndex;
        }

        /** Creates an explicit immutable context snapshot. */
        private RunContext context(int turnIndex, ModelRef model) {
            return new RunContext(
                    run.sessionId(),
                    run.runId(),
                    turnIndex,
                    model,
                    thinkingLevel,
                    totalUsage);
        }

        /** Builds the terminal result with sanitized diagnostics and actual monotonic duration. */
        private AgentResult result(RunState state, String errorMessage) {
            String sanitizedError = errorMessage == null
                    ? null
                    : SensitiveDataSanitizer.sanitizeDiagnostic(errorMessage, 1_024);
            return new AgentResult(
                    run.sessionId(),
                    run.runId(),
                    state,
                    finalMessage,
                    newMessages,
                    totalUsage,
                    turns,
                    Duration.ofNanos(System.nanoTime() - startedAt),
                    sanitizedError);
        }
    }
}
