/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two-phase tool batch executor with preflight, cancellation-aware execution, and original-order finalize.
 *
 * @author kongweiguang
 */
final class ToolBatchExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolBatchExecutor.class);
    private static final String ABORTED_MESSAGE = "Operation aborted";
    private static final int MAX_ERROR_CHARS = 4_096;

    private final AgentRuntime runtime;

    /** Creates an executor against immutable shared runtime ports. */
    ToolBatchExecutor(AgentRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    /** Runs a complete assistant tool batch without executing truncated or invalid calls. */
    BatchResult execute(
            DefaultAgentRun run,
            RunContext context,
            AssistantMessage assistantMessage,
            CancellationToken cancellation) {
        List<Plan> plans = new ArrayList<>();
        for (ToolCall call : assistantMessage.toolCalls()) {
            plans.add(preflight(run, context, call, cancellation));
        }
        boolean parallel = runtime.toolExecutionMode() == ToolExecutionMode.PARALLEL
                && plans.stream()
                        .filter(this::isExecutable)
                        .allMatch(plan -> plan.tool.executionMode() == ToolExecutionMode.PARALLEL);
        List<CompletedCall> completed = parallel
                ? executeParallel(run, plans, cancellation)
                : executeSequential(run, plans, cancellation);
        return batchResult(completed, true);
    }

    /** Converts every call from a length-truncated assistant message into an explicit non-executed error. */
    BatchResult failTruncated(DefaultAgentRun run, RunContext context, AssistantMessage assistantMessage) {
        return failNotExecuted(
                run,
                context,
                assistantMessage,
                "Tool call was not executed because the response hit the output token limit and its "
                        + "arguments may be truncated. Re-issue the call with complete arguments.");
    }

    /** Closes every visible call without execution for provider error or cancellation terminal paths. */
    BatchResult failNotExecuted(
            DefaultAgentRun run,
            RunContext context,
            AssistantMessage assistantMessage,
            String reason) {
        List<Plan> plans = new ArrayList<>();
        for (ToolCall call : assistantMessage.toolCalls()) {
            Plan plan = new Plan(context(context, call), call, null, call.arguments());
            run.emit(new AgentEvent.ToolExecutionStart(
                    context.sessionId(), context.runId(), call.id(), call.name(), call.arguments()));
            plan.tool = runtime.tools().find(call.name()).orElse(null);
            plan.immediateResult = ToolResult.error(
                    safeError("Tool call '" + call.name() + "': " + reason));
            plans.add(plan);
        }
        List<CompletedCall> completed = new ArrayList<>();
        for (Plan plan : plans) {
            completed.add(finalize(run, plan, new RawResult(plan.immediateResult)));
        }
        return batchResult(completed, false);
    }

    /** Performs lookup, parse checks, Schema validation, guardrails, and middleware before any execution. */
    private Plan preflight(
            DefaultAgentRun run, RunContext context, ToolCall call, CancellationToken cancellation) {
        Plan plan = new Plan(context(context, call), call, null, call.arguments());
        run.emit(new AgentEvent.ToolExecutionStart(
                context.sessionId(), context.runId(), call.id(), call.name(), call.arguments()));
        if (cancellation.isCancelled()) {
            plan.immediateResult = ToolResult.error(ABORTED_MESSAGE);
            return plan;
        }
        Optional<AgentTool> tool = runtime.tools().find(call.name());
        if (tool.isEmpty()) {
            plan.immediateResult = ToolResult.error(safeError("Unknown tool: " + call.name()));
            return plan;
        }
        plan.tool = tool.get();
        if (call.hasArgumentsError()) {
            plan.immediateResult = ToolResult.error(
                    safeError("Invalid tool arguments: " + call.argumentsError()));
            return plan;
        }
        try {
            List<String> errors = validate(plan.tool, plan.arguments);
            if (!errors.isEmpty()) {
                plan.immediateResult = ToolResult.error(safeError(
                        "Tool arguments failed Schema validation: " + String.join("; ", errors)));
                return plan;
            }
            for (ToolGuardrail guardrail : runtime.guardrails()) {
                ToolResult denied = applyDecision(
                        plan,
                        guardrail.evaluate(plan.context, plan.tool, plan.arguments));
                if (denied != null) {
                    plan.immediateResult = denied;
                    return plan;
                }
            }
            for (AgentMiddleware middleware : runtime.middlewares()) {
                ToolResult denied = applyDecision(
                        plan,
                        middleware.beforeToolCall(plan.context, plan.tool, plan.arguments));
                if (denied != null) {
                    plan.immediateResult = denied;
                    return plan;
                }
            }
            List<String> transformedErrors = validate(plan.tool, plan.arguments);
            if (!transformedErrors.isEmpty()) {
                plan.immediateResult = ToolResult.error(safeError(
                        "Transformed tool arguments failed Schema validation: "
                                + String.join("; ", transformedErrors)));
            }
        } catch (RuntimeException error) {
            plan.immediateResult = ToolResult.error(safeError("Tool preflight failed: " + safeMessage(error)));
        }
        return plan;
    }

    /** Applies one decision and immediately revalidates every transformation before another policy runs. */
    private ToolResult applyDecision(Plan plan, GuardrailDecision decision) {
        Objects.requireNonNull(decision, "guardrail decision");
        if (decision instanceof GuardrailDecision.Deny deny) {
            return ToolResult.error(safeError(deny.reason())).withTerminate(deny.terminate());
        }
        if (decision instanceof GuardrailDecision.Transform transform) {
            plan.arguments = transform.updatedArguments();
            List<String> errors = validate(plan.tool, plan.arguments);
            if (!errors.isEmpty()) {
                return ToolResult.error(safeError(
                        "Transformed tool arguments failed Schema validation: "
                                + String.join("; ", errors)));
            }
        }
        return null;
    }

    /** Validates current arguments through the replaceable Schema port. */
    private List<String> validate(AgentTool tool, JsonObject arguments) {
        return runtime.schemaValidator().validate(tool.definition().parameters(), arguments);
    }

    /** Executes all eligible plans on bounded named virtual threads, then finalizes in assistant order. */
    private List<CompletedCall> executeParallel(
            DefaultAgentRun run, List<Plan> plans, CancellationToken cancellation) {
        int maximumThreads = Math.max(1, plans.size());
        try (ExecutorService executor = new ThreadPoolExecutor(
                0,
                maximumThreads,
                1L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new NamedVirtualThreadFactory("ja-tool-" + run.runId() + "-"))) {
            Map<Plan, Future<RawResult>> futures = new LinkedHashMap<>();
            for (Plan plan : plans) {
                if (isExecutable(plan)) {
                    futures.put(plan, executor.submit(() -> executeRaw(run, plan, cancellation)));
                }
            }
            List<CompletedCall> completed = new ArrayList<>();
            for (Plan plan : plans) {
                RawResult raw = plan.immediateResult != null
                        ? new RawResult(plan.immediateResult)
                        : await(futures.get(plan), cancellation);
                completed.add(finalize(run, plan, raw));
            }
            return completed;
        }
    }

    /** Executes one plan at a time and still finalizes every immediate or aborted call in original order. */
    private List<CompletedCall> executeSequential(
            DefaultAgentRun run, List<Plan> plans, CancellationToken cancellation) {
        List<CompletedCall> completed = new ArrayList<>();
        for (Plan plan : plans) {
            RawResult raw;
            if (plan.immediateResult != null) {
                raw = new RawResult(plan.immediateResult);
            } else if (cancellation.isCancelled()) {
                raw = new RawResult(ToolResult.error(ABORTED_MESSAGE));
            } else {
                raw = executeRaw(run, plan, cancellation);
            }
            completed.add(finalize(run, plan, raw));
        }
        return completed;
    }

    /** Executes one tool and races its asynchronous result against explicit cooperative cancellation. */
    private RawResult executeRaw(DefaultAgentRun run, Plan plan, CancellationToken cancellation) {
        long startedAt = System.nanoTime();
        AtomicBoolean terminated = new AtomicBoolean();
        CompletableFuture<ToolResult> outcome = new CompletableFuture<>();
        ToolUpdateSink updates = partial -> publishUpdate(run, plan, partial, terminated);
        AutoCloseable registration = cancellation.onCancel(() -> {
            terminated.set(true);
            outcome.completeExceptionally(JaException.cancelled(cancellation.reason()));
        });
        try {
            cancellation.throwIfCancelled();
            runtime.toolExecutor().execute(
                    () -> invokeTool(plan, cancellation, updates, outcome, terminated));
            ToolResult result = outcome.join();
            return new RawResult(result.withDuration(elapsedSince(startedAt)));
        } catch (Throwable error) {
            Duration duration = elapsedSince(startedAt);
            if (cancellation.isCancelled()) {
                return new RawResult(ToolResult.error(
                                ABORTED_MESSAGE + "; the running tool outcome may be unknown")
                        .withDuration(duration));
            }
            return new RawResult(ToolResult.error(safeError(
                            "Tool execution failed: " + safeMessage(unwrap(error))))
                    .withDuration(duration));
        } finally {
            terminated.set(true);
            closeRegistration(registration);
        }
    }

    /**
     * Invokes user code on the separate tool executor so a synchronous blocking call cannot prevent the
     * waiting run thread from observing cancellation and closing the remaining batch.
     */
    private static void invokeTool(
            Plan plan,
            CancellationToken cancellation,
            ToolUpdateSink updates,
            CompletableFuture<ToolResult> outcome,
            AtomicBoolean terminated) {
        if (terminated.get() || cancellation.isCancelled()) {
            return;
        }
        try {
            CompletionStage<ToolResult> stage = plan.tool.execute(
                    plan.context, plan.arguments, cancellation, updates);
            if (stage == null) {
                throw JaException.internalError("Tool returned a null CompletionStage", null);
            }
            stage.whenComplete((result, error) -> {
                terminated.set(true);
                if (error != null) {
                    outcome.completeExceptionally(unwrap(error));
                } else if (result == null) {
                    outcome.completeExceptionally(JaException.internalError("Tool returned a null result", null));
                } else {
                    outcome.complete(result);
                }
            });
        } catch (Throwable error) {
            terminated.set(true);
            outcome.completeExceptionally(error);
        }
    }

    /** Publishes projected progressive output without allowing a broken observer to fail the tool. */
    private void publishUpdate(
            DefaultAgentRun run, Plan plan, ToolResult partial, AtomicBoolean terminated) {
        if (partial == null || terminated.get()) {
            return;
        }
        try {
            ToolResult projected = runtime.toolOutputProjector().project(plan.context, plan.tool, partial);
            run.emit(new AgentEvent.ToolExecutionUpdate(
                    plan.context.sessionId(),
                    plan.context.runId(),
                    plan.call.id(),
                    plan.call.name(),
                    projected));
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Tool update projection failed for {}: {}",
                    plan.call.name(),
                    safeMessage(error));
        }
    }

    /** Applies after-call middleware and output protection before emitting and mapping the final result. */
    private CompletedCall finalize(DefaultAgentRun run, Plan plan, RawResult raw) {
        ToolResult result = Objects.requireNonNull(raw.result(), "raw result");
        if (plan.tool != null) {
            try {
                for (AgentMiddleware middleware : runtime.middlewares()) {
                    result = Objects.requireNonNull(
                            middleware.afterToolCall(plan.context, plan.tool, plan.arguments, result),
                            "afterToolCall result");
                }
                result = runtime.toolOutputProjector().project(plan.context, plan.tool, result);
            } catch (RuntimeException error) {
                result = ToolResult.error(safeError("Tool result processing failed: " + safeMessage(error)))
                        .withTerminate(result.terminate())
                        .withDuration(result.duration());
            }
        }
        result = result.withDuration(raw.result().duration());
        ToolResultMessage message = new ToolResultMessage(
                plan.call.id(),
                plan.call.name(),
                result.content(),
                result.isError(),
                Instant.now(),
                result.duration());
        run.emit(new AgentEvent.ToolExecutionEnd(
                plan.context.sessionId(),
                plan.context.runId(),
                plan.call.id(),
                plan.call.name(),
                result));
        return new CompletedCall(plan, result, message);
    }

    /** Waits for one worker while preserving interruption and cancellation as closed error outcomes. */
    private static RawResult await(Future<RawResult> future, CancellationToken cancellation) {
        if (future == null) {
            return new RawResult(ToolResult.error(ABORTED_MESSAGE));
        }
        try {
            return future.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new RawResult(ToolResult.error(ABORTED_MESSAGE));
        } catch (ExecutionException | CancellationException error) {
            if (cancellation.isCancelled()) {
                return new RawResult(ToolResult.error(ABORTED_MESSAGE));
            }
            return new RawResult(ToolResult.error(safeError(
                    "Tool execution failed: " + safeMessage(unwrap(error)))));
        }
    }

    /** Maps finalized calls to immutable messages and computes all-result batch termination. */
    private static BatchResult batchResult(List<CompletedCall> completed, boolean allowTermination) {
        List<ToolResultMessage> messages = completed.stream().map(CompletedCall::message).toList();
        List<ToolResult> results = completed.stream().map(CompletedCall::result).toList();
        boolean terminate = allowTermination
                && !completed.isEmpty()
                && completed.stream().allMatch(completedCall -> completedCall.result().terminate()
                        || (completedCall.plan().tool != null
                                && completedCall.plan().tool.flags().returnDirect()));
        return new BatchResult(messages, results, terminate);
    }

    /** Creates explicit per-call correlation data; no thread-local state is consulted. */
    private static ToolCallContext context(RunContext context, ToolCall call) {
        return new ToolCallContext(
                context.sessionId(),
                context.runId(),
                context.runId() + ":" + context.turnIndex(),
                call.id(),
                call.name(),
                Map.of("turnIndex", context.turnIndex()));
    }

    /** Returns whether a plan still requires actual tool invocation. */
    private boolean isExecutable(Plan plan) {
        return plan.tool != null && plan.immediateResult == null;
    }

    /** Measures elapsed time with the monotonic clock. */
    private static Duration elapsedSince(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }

    /** Unwraps asynchronous completion wrappers while retaining the original failure. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Returns a sanitized, bounded error message without leaking credentials from tool arguments. */
    private static String safeMessage(Throwable error) {
        Throwable unwrapped = unwrap(error);
        String message = unwrapped.getMessage() == null || unwrapped.getMessage().isBlank()
                ? unwrapped.getClass().getSimpleName()
                : unwrapped.getMessage();
        return safeError(message);
    }

    /** Redacts and bounds a diagnostic string before writing it to results, events, or logs. */
    private static String safeError(String message) {
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_CHARS);
    }

    /** Closes a cancellation registration without masking the tool outcome. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn(
                    "Failed to close tool cancellation registration: {}",
                    safeMessage(error));
        }
    }

    /** One mutable preflight plan confined to the batch thread before safe publication to workers. */
    private static final class Plan {
        private final ToolCallContext context;
        private final ToolCall call;
        private AgentTool tool;
        private JsonObject arguments;
        private ToolResult immediateResult;

        /** Captures original call identity while allowing validated argument transformation. */
        private Plan(ToolCallContext context, ToolCall call, AgentTool tool, JsonObject arguments) {
            this.context = context;
            this.call = call;
            this.tool = tool;
            this.arguments = arguments;
        }
    }

    /** Raw execution outcome before after-call middleware. */
    private record RawResult(ToolResult result) {
    }

    /** Final result correlated to its original plan. */
    private record CompletedCall(Plan plan, ToolResult result, ToolResultMessage message) {
    }

    /** Immutable original-order batch outcome used by the agent loop. */
    record BatchResult(List<ToolResultMessage> messages, List<ToolResult> results, boolean terminate) {
        BatchResult {
            messages = List.copyOf(messages);
            results = List.copyOf(results);
        }
    }
}
