/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.SystemMessage;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.application.output.NativeJsonSchemaStrategy;
import io.github.kongweiguang.ja.agent.application.output.StructuredOutputCoordinator;
import io.github.kongweiguang.ja.agent.application.output.StructuredOutputDiagnostics;
import io.github.kongweiguang.ja.agent.application.output.StructuredOutputValidator;
import io.github.kongweiguang.ja.agent.application.output.ToolFallbackStrategy;
import io.github.kongweiguang.ja.agent.application.output.ValidationOutcome;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.domain.context.CompactionResult;
import io.github.kongweiguang.ja.agent.domain.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.TurnDecision;
import io.github.kongweiguang.ja.agent.domain.output.OutputAttempt;
import io.github.kongweiguang.ja.agent.domain.output.OutputCandidate;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.agent.domain.output.StructuredOutputStrategy;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.run.TurnContext;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Pi-style outer follow-up and inner tool/steering loops with resumable approval segments,
 * strict structured-output contracts, and explicit persistence invariants.
 *
 * @author kongweiguang
 */
public final class AgentLoop {
    private static final Logger LOGGER = LoggerFactory.getLogger(AgentLoop.class);
    private static final String UNCOMMITTED_ASSISTANT_TIP = "uncommitted-assistant";
    private static final String SYNTHETIC_OPERATION_PREFIX = "ja-auto-run:";
    private static final String PREMATURE_SUBMISSION_MESSAGE =
            "Complete business tools before submitting final answer";

    private final AgentRuntime runtime;
    private final ContextProjection contextProjection = new ContextProjection();
    private final ToolBatchExecutor toolBatchExecutor;
    private final ToolBatchPreflight toolPreflight;
    private final StructuredOutputCoordinator structuredOutputCoordinator =
            new StructuredOutputCoordinator();
    private final StructuredOutputValidator structuredOutputValidator =
            new StructuredOutputValidator();
    private final ToolFallbackStrategy structuredOutputFallback = new ToolFallbackStrategy();

    /** Creates the internal engine against one immutable runtime. */
    AgentLoop(AgentRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.toolBatchExecutor =
                new ToolBatchExecutor(runtime, runtime.approvalPolicy(), runtime.clock());
        this.toolPreflight =
                new ToolBatchPreflight(runtime, runtime.approvalPolicy(), runtime.clock());
    }

    /** Creates an accepted run; the session publishes it before starting the executor. */
    DefaultAgentRun createRun(
            AgentSession session,
            String runId,
            List<Message> initialMessages,
            CancellationTokenSource cancellation,
            OutputContract<?> outputContract,
            String firstEntryId,
            String operationKey,
            int depth,
            String parentSessionId,
            String parentRunId,
            Consumer<DefaultAgentRun> terminalCallback) {
        return new DefaultAgentRun(
                session,
                runId,
                initialMessages,
                this,
                runtime.executor(),
                cancellation,
                outputContract,
                firstEntryId,
                operationKey,
                depth,
                parentSessionId,
                parentRunId,
                terminalCallback);
    }

    /** Legacy accepted-run factory preserving pre-Phase 8 call sites and tests. */
    DefaultAgentRun createRun(
            AgentSession session,
            String runId,
            List<Message> initialMessages,
            Consumer<DefaultAgentRun> terminalCallback) {
        return createRun(
                session,
                runId,
                initialMessages,
                new CancellationTokenSource(),
                null,
                null,
                null,
                0,
                null,
                null,
                terminalCallback);
    }

    /** Creates a restored suspended handle initialized in {@code WAITING_APPROVAL}. */
    DefaultAgentRun createSuspendedRun(
            AgentSession session,
            String runId,
            OutputContract<?> outputContract,
            RunContinuation continuation,
            Consumer<DefaultAgentRun> terminalCallback) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(continuation, "continuation");
        StoredRun stored = session.store().findRun(session.key(), runId).orElse(null);
        String firstEntryId = continuation.firstEntryId() != null
                ? continuation.firstEntryId()
                : stored == null ? null : stored.firstEntryId();
        int depth = stored != null ? stored.depth() : continuation.subRunDepth();
        String parentSessionId = stored == null ? null : stored.parentSessionId();
        String parentRunId = stored == null ? null : stored.parentRunId();
        DefaultAgentRun run = new DefaultAgentRun(
                session,
                runId,
                List.of(),
                this,
                runtime.executor(),
                new CancellationTokenSource(),
                outputContract,
                firstEntryId,
                continuation.operationKey(),
                depth,
                parentSessionId,
                parentRunId,
                terminalCallback);
        run.initializeWaitingApproval();
        return run;
    }

    /** Executes the complete outer/inner loop and always publishes one explicit terminal result. */
    void execute(DefaultAgentRun run, List<Message> initialMessages) {
        // P1-04: Start ONE run-segment lease heartbeat covering the ENTIRE active execution
        // segment — initial start through all model calls and tool executions — so a second
        // runtime cannot take over while this segment is legitimately still running.
        try (SegmentLease segmentLease = runtime.approvalCoordinator()
                .startRunSegmentLeaseRenewal(run.session(), run, null)) {
            RunExecution execution = RunExecution.start(
                    run, initialMessages, runtime.thinkingLevel(), runtime.clock().instant());
            try {
                run.transition(RunState.RUNNING);
                run.emit(new AgentEvent.RunStarted(run.sessionId(), run.runId()));
                for (Message message : initialMessages) {
                    run.emit(new AgentEvent.MessageStart(run.sessionId(), run.runId(), message));
                    run.emit(new AgentEvent.MessageEnd(run.sessionId(), run.runId(), message));
                }
                ExecutionOutcome outcome = executeOuterLoop(execution);
                if (outcome == ExecutionOutcome.SUSPENDED) {
                    return;
                }
                completeRunSuccessfully(run, execution);
            } catch (Throwable error) {
                handleRunFailure(run, execution, error);
            }
        } catch (RuntimeException leaseError) {
            throw JaException.internalError("Failed to close run-segment lease heartbeat", leaseError);
        }
    }

    /** Converts executor rejection before the first event into an explicit failed result. */
    void failBeforeStart(DefaultAgentRun run, RuntimeException error) {
        RunExecution execution = RunExecution.start(
                run,
                run.initialMessages(),
                runtime.thinkingLevel(),
                runtime.clock().instant());
        handleRunFailure(run, execution, error);
    }

    /**
     * Resumes a run from a durable post-tool checkpoint after a crash that occurred between
     * {@code completeBatch} committing tool results and the next model turn.
     *
     * <p>The tool results are already committed in history; this path rebuilds execution state
     * from the checkpoint and continues directly at {@code turnIndex + 1} without re-executing
     * any tool, preserving the no-replay invariant for completed side effects.
     */
    void resumeFromPostToolCheckpoint(DefaultAgentRun run, RunContinuation continuation) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(continuation, "continuation");
        // P1-04: Continuous run-segment lease heartbeat across the ENTIRE recovered segment.
        try (SegmentLease segmentLease = runtime.approvalCoordinator()
                .startRunSegmentLeaseRenewal(run.session(), run, null)) {
            RunExecution execution = null;
            try {
                run.transition(RunState.RUNNING);
                run.emit(new AgentEvent.RunResumed(
                        run.sessionId(), run.runId(), "post-tool-checkpoint", continuation.turnIndex()));
                SessionTree tree = run.session().tree();
                // P1-10: Preflight historical attachment references before materializing any bodies.
                run.session().preflightRecoveryAttachments(tree);
                execution = RunExecution.restore(
                        run,
                        continuation,
                        tree,
                        run.session().attachmentResolver(),
                        runtime.clock().instant());
                // Advance past the committed tool results: the next action is a fresh model turn.
                execution.recordPostToolCheckpointResume();
                ExecutionOutcome inner = executeInnerLoop(execution);
                if (inner == ExecutionOutcome.SUSPENDED) {
                    return;
                }
                if (execution.runCompleteRequested()) {
                    completeRunSuccessfully(run, execution);
                    return;
                }
                ExecutionOutcome outer = executeOuterLoopFromCompletedInner(execution);
                if (outer == ExecutionOutcome.SUSPENDED) {
                    return;
                }
                completeRunSuccessfully(run, execution);
            } catch (Throwable error) {
                RunExecution failureExecution = execution != null
                        ? execution
                        : RunExecution.start(
                                run, List.of(), runtime.thinkingLevel(), runtime.clock().instant());
                handleRunFailure(run, failureExecution, error);
            }
        } catch (RuntimeException leaseError) {
            throw JaException.internalError("Failed to close run-segment lease heartbeat", leaseError);
        }
    }

    /**
     * Resumes one suspended run from its exclusive approval claim without re-issuing the original
     * model request, executes the frozen batch once, commits results atomically, and continues the
     * normal loop from the completed turn boundary. Unexpected flow states fail explicitly rather
     * than leaving a recovered run unresolved.
     */
    void resume(DefaultAgentRun run, ApprovalClaim claim) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(claim, "claim");
        RunContinuation continuation = claim.batch().continuation();
        // P1-04: Start ONE run-segment lease heartbeat covering the ENTIRE active execution
        // segment — approval-tool execution AND all subsequent model calls — so a second runtime
        // cannot take over while this segment is legitimately still running. The heartbeat also
        // renews the active EXECUTING batch claim lease while executing the batch.
        try (SegmentLease segmentLease = runtime.approvalCoordinator()
                .startRunSegmentLeaseRenewal(run.session(), run, claim)) {
            RunExecution execution = null;
            boolean toolExecutionBegun = false;
            boolean batchClosed = false;
            try {
                // Cancellation wins cleanly before dispatch; the outer guard reconciles the claim.
                run.cancellation().throwIfCancelled();
                run.transition(RunState.RUNNING);
                run.emit(new AgentEvent.RunResumed(
                        run.sessionId(), run.runId(), claim.batchId(), continuation.turnIndex()));
                SessionTree tree = run.session().tree();
                // P1-10: Preflight historical attachment references before materializing any bodies.
                run.session().preflightRecoveryAttachments(tree);
                execution = RunExecution.restore(
                        run,
                        continuation,
                        tree,
                        run.session().attachmentResolver(),
                        runtime.clock().instant());
                execution.noteAssistantEntry(claim.batch().assistantEntryId());
                AssistantMessage assistant = execution.finalMessage();
                if (assistant == null) {
                    SessionEntry entry = tree.findEntry(claim.batch().assistantEntryId())
                            .orElseThrow(() -> JaException.internalError(
                                    "Suspended run '" + run.runId()
                                            + "' assistant entry is missing: "
                                            + claim.batch().assistantEntryId(),
                                    null));
                    Message decoded = MessageCodec.fromJson(
                            entry.payload(), run.session().attachmentResolver());
                    if (!(decoded instanceof AssistantMessage restoredAssistant)) {
                        throw JaException.internalError(
                                "Suspended run '" + run.runId()
                                        + "' assistant entry is not an assistant message",
                                null);
                    }
                    assistant = restoredAssistant;
                    execution.setFinalMessage(assistant);
                }
                int turnIndex = continuation.turnIndex();
                ModelRef effectiveModel = runtime.model();
                RunContext toolContext = new RunContext(
                        run.sessionId(),
                        run.runId(),
                        turnIndex,
                        effectiveModel,
                        execution.thinkingLevel(),
                        execution.totalUsage());
                ToolBatchExecutor.BatchResult batch;
                run.setCurrentAssistantEntryId(claim.batch().assistantEntryId());
                try {
                    toolExecutionBegun = true;
                    batch = toolBatchExecutor.executeApproved(
                            run,
                            toolContext,
                            claim.batch(),
                            claim.resolutions(),
                            run.cancellation());
                    try {
                        RunContinuation advanced = advancedPostToolContinuation(run, execution);
                        runtime.approvalCoordinator()
                                .completeBatch(run, claim, batch.messages(), advanced);
                        batchClosed = true;
                    } catch (RuntimeException commitError) {
                        LOGGER.error(
                                "Failed to persist tool results for resumed run {} batch {}; side-effect outcome may be unknown: {}",
                                run.runId(),
                                claim.batchId(),
                                SensitiveDataSanitizer.sanitizeDiagnostic(
                                        safeMessage(commitError), 256));
                        markOutcomeUnknownQuietly(run, claim);
                        throw commitError;
                    }
                } catch (RuntimeException executionError) {
                    LOGGER.error(
                            "Resumed tool execution failed for run {} batch {}; side-effect outcome may be unknown: {}",
                            run.runId(),
                            claim.batchId(),
                            SensitiveDataSanitizer.sanitizeDiagnostic(
                                    safeMessage(executionError), 256));
                    markOutcomeUnknownQuietly(run, claim);
                    throw executionError;
                } finally {
                    run.setCurrentAssistantEntryId(null);
                }
                execution.addToolResults(batch.messages());
                InnerFlow flow = completeTurn(
                        execution, assistant, batch, turnIndex, effectiveModel);
                switch (flow) {
                    case CONTINUE -> {
                        ExecutionOutcome inner = executeInnerLoop(execution);
                        if (inner == ExecutionOutcome.SUSPENDED) {
                            return;
                        }
                        if (execution.runCompleteRequested()) {
                            completeRunSuccessfully(run, execution);
                            return;
                        }
                        ExecutionOutcome outer = executeOuterLoopFromCompletedInner(execution);
                        if (outer == ExecutionOutcome.SUSPENDED) {
                            return;
                        }
                        completeRunSuccessfully(run, execution);
                    }
                    case RUN_COMPLETE -> completeRunSuccessfully(run, execution);
                    case STOP -> {
                        ExecutionOutcome outer = executeOuterLoopFromCompletedInner(execution);
                        if (outer == ExecutionOutcome.SUSPENDED) {
                            return;
                        }
                        completeRunSuccessfully(run, execution);
                    }
                    case SUSPENDED -> {
                        // completeTurn never suspends directly; a later segment returns above.
                    }
                    default -> throw JaException.internalError(
                            "Unknown inner flow after approved batch: " + flow, null);
                }
            } catch (Throwable error) {
                if (!batchClosed) {
                    if (toolExecutionBegun) {
                        markOutcomeUnknownQuietly(run, claim);
                    } else {
                        // No tool side effect began: close every frozen call with a durable cancellation
                        // result rather than abandoning the acquired claim after worker scheduling.
                        runtime.approvalCoordinator()
                                .reconcileAbandonedClaim(
                                        run.session(),
                                        claim,
                                        run.cancellation().isCancelled()
                                                ? run.cancellation().reason()
                                                : "Resumed execution failed before tool dispatch");
                    }
                }
                RunExecution failureExecution = execution != null
                        ? execution
                        : RunExecution.start(
                                run, List.of(), runtime.thinkingLevel(), runtime.clock().instant());
                handleRunFailure(run, failureExecution, error);
            }
        } catch (RuntimeException leaseError) {
            throw JaException.internalError("Failed to close run-segment lease heartbeat", leaseError);
        }
    }

    /** Runs the inner loop, then drains outer follow-ups unless the structured run already completed. */
    private ExecutionOutcome executeOuterLoop(RunExecution execution) {
        ExecutionOutcome inner = executeInnerLoop(execution);
        if (inner == ExecutionOutcome.SUSPENDED) {
            return ExecutionOutcome.SUSPENDED;
        }
        if (execution.runCompleteRequested()) {
            return ExecutionOutcome.COMPLETED;
        }
        return executeOuterLoopFromCompletedInner(execution);
    }

    /** Drains follow-ups after an inner loop natural stop and resumes inner work for each batch. */
    private ExecutionOutcome executeOuterLoopFromCompletedInner(RunExecution execution) {
        DefaultAgentRun run = execution.run;
        while (true) {
            if (execution.runCompleteRequested()) {
                return ExecutionOutcome.COMPLETED;
            }
            run.cancellation().throwIfCancelled();
            List<UserMessage> followUps = run.session()
                    .followUpQueue()
                    .drain(runtime.followUpMode());
            if (followUps.isEmpty()) {
                return ExecutionOutcome.COMPLETED;
            }
            appendUserMessages(execution, followUps);
            ExecutionOutcome inner = executeInnerLoop(execution);
            if (inner == ExecutionOutcome.SUSPENDED) {
                return ExecutionOutcome.SUSPENDED;
            }
        }
    }

    /**
     * Runs compaction, model, tool, middleware, and steering steps until suspension or inner stop,
     * rejecting unknown flow states instead of silently returning an inconsistent outcome.
     */
    private ExecutionOutcome executeInnerLoop(RunExecution execution) {
        DefaultAgentRun run = execution.run;
        OutputContract<?> contract = run.outputContract();
        while (true) {
            run.cancellation().throwIfCancelled();
            if (execution.turns() >= runtime.maxTurns()) {
                throw JaException.internalError(
                        "Configured maxTurns circuit breaker reached: " + runtime.maxTurns(), null);
            }
            int turnIndex = execution.turns() + 1;
            long responseSchemaTokens = contract == null
                    ? 0L
                    : runtime.tokenEstimator().estimateText(contract.schema().toString());
            ContextPolicy contextPolicy = runtime.contextPolicy();
            ContextManager contextManager = run.session().contextManager();
            List<ToolDefinition> effectiveTools = runtime.effectiveToolDefinitions(run.depth());
            ModelRef preModel = runtime.model();
            long fixedRequestTokens = contextManager.fixedRequestTokens(
                    runtime.systemPrompt(), runtime.promptSections(), effectiveTools, responseSchemaTokens);
            SessionTree preTree = run.session().tree();
            ContextUsage preUsage = contextManager.measure(
                    preTree,
                    contextPolicy,
                    preModel,
                    runtime.systemPrompt(),
                    runtime.promptSections(),
                    effectiveTools,
                    responseSchemaTokens,
                    null);
            contextManager.assertFixedOverheadWithinBudget(preUsage, contextPolicy);
            run.emit(new AgentEvent.ContextUsageUpdated(run.sessionId(), run.runId(), preUsage));

            RunContext runContext = execution.context(turnIndex, preModel);
            // P1-10: Preflight historical attachment references before loading any bytes.
            ModelCapabilities preCapabilities = runtime.providerRegistry()
                    .resolve(preModel)
                    .capabilities(preModel);
            run.session().preflightHistoricalAttachments(preTree, preCapabilities);
            List<Message> messages = contextProjection.project(
                    preTree, run.session().attachmentResolver());
            for (AgentMiddleware middleware : runtime.middlewares()) {
                messages = List.copyOf(Objects.requireNonNull(
                        middleware.transformContext(runContext, messages),
                        "transformContext result"));
            }

            ContextUsage currentUsage = preUsage;
            boolean compacted = false;
            if (currentUsage.exceedsTrigger() && contextPolicy.autoEnabled()) {
                // Tier 1: request-local observation pruning before spending tokens on summarization.
                ContextManager.PruneStep pruned =
                        contextManager.pruneObservationsIfNeeded(messages, currentUsage, contextPolicy);
                if (pruned.prunedCount() > 0) {
                    messages = pruned.messages();
                    currentUsage = pruned.usage();
                    run.emit(new AgentEvent.ContextUsageUpdated(
                            run.sessionId(), run.runId(), currentUsage));
                }
                // Tier 2: durable compaction boundary only when still over the trigger.
                if (currentUsage.exceedsTrigger()) {
                    CompactionResult result = compactIfNeeded(
                            execution,
                            CompactionRequest.threshold(),
                            fixedRequestTokens,
                            currentUsage);
                    compacted = result instanceof CompactionResult.Applied;
                }
            }
            run.cancellation().throwIfCancelled();

            if (compacted) {
                SessionTree refreshedTree = run.session().tree();
                run.session().preflightHistoricalAttachments(refreshedTree, preCapabilities);
                messages = contextProjection.project(
                        refreshedTree, run.session().attachmentResolver());
                for (AgentMiddleware middleware : runtime.middlewares()) {
                    messages = List.copyOf(Objects.requireNonNull(
                            middleware.transformContext(runContext, messages),
                            "transformContext result"));
                }
                preTree = refreshedTree;
                currentUsage = contextManager.measure(
                        preTree,
                        contextPolicy,
                        preModel,
                        runtime.systemPrompt(),
                        runtime.promptSections(),
                        effectiveTools,
                        responseSchemaTokens,
                        messages);
                run.emit(new AgentEvent.ContextUsageUpdated(
                        run.sessionId(), run.runId(), currentUsage));
            }
            CompletionRequest baseRequest = assembleRequest(runContext, messages, run.depth());
            ModelRef effectiveModel = baseRequest.model();
            ModelProvider provider = runtime.providerRegistry().resolve(effectiveModel);
            ModelCapabilities capabilities = provider.capabilities(effectiveModel);
            boolean hasBusinessTools = !runtime.tools().definitions().isEmpty();

            StructuredOutputStrategy structuredStrategy = null;
            if (contract != null) {
                structuredStrategy = execution.structuredStrategy();
                if (structuredStrategy == null) {
                    // P1-09: Reuse the recovered effective strategy instead of reselecting from
                    // scratch after approval suspension or post-tool recovery.
                    structuredStrategy = execution.nativeFallbackUsed()
                            ? structuredOutputFallback
                            : strategyForRestoredMode(execution.restoredStrategy());
                    if (structuredStrategy == null) {
                        structuredStrategy = structuredOutputCoordinator.select(
                                contract, capabilities, hasBusinessTools);
                    }
                    execution.setStructuredStrategy(structuredStrategy);
                }
            }
            run.emit(new AgentEvent.TurnStarted(run.sessionId(), run.runId(), turnIndex));

            AssistantMessage assistant;
            int modelAttempt = 1;
            int overflowRecoveryAttempts = 0;
            while (true) {
                CompletionRequest attemptRequest = baseRequest;
                if (contract != null) {
                    attemptRequest = prepareStructuredRequest(
                            baseRequest, contract, structuredStrategy, execution, capabilities);
                }
                for (AgentMiddleware middleware : runtime.middlewares()) {
                    attemptRequest = Objects.requireNonNull(
                            middleware.prepareRequest(runContext, attemptRequest),
                            "prepareRequest result");
                }
                ContextManager.AnchorBasis anchorBasis = contextManager.captureAnchorBasis(
                        preTree,
                        attemptRequest.systemPrompt(),
                        runtime.promptSections(),
                        attemptRequest.tools(),
                        responseSchemaTokens,
                        currentUsage.estimatedInputTokens());
                AtomicBoolean visibleDeltaEmitted = new AtomicBoolean();
                try {
                    assistant = streamAssistant(
                            execution,
                            attemptRequest,
                            turnIndex,
                            modelAttempt,
                            contract != null,
                            visibleDeltaEmitted);
                    if (assistant.stopReason() != StopReason.ERROR
                            && assistant.stopReason() != StopReason.ABORTED
                            && !run.cancellation().isCancelled()
                            && assistant.usage().promptTokensForApi(effectiveModel.api()) > 0L) {
                        contextManager.recordProviderUsage(
                                anchorBasis, effectiveModel, effectiveModel.api(), assistant.usage());
                        ContextUsage anchored = contextManager.measure(
                                preTree,
                                contextPolicy,
                                effectiveModel,
                                attemptRequest.systemPrompt(),
                                runtime.promptSections(),
                                attemptRequest.tools(),
                                responseSchemaTokens,
                                messages);
                        run.emit(new AgentEvent.ContextUsageUpdated(
                                run.sessionId(), run.runId(), anchored));
                    }
                    break;
                } catch (RuntimeException error) {
                    JaException failure = asJaException(error);
                    if (failure.errorCode() == JaErrorCode.CONTEXT_LENGTH_EXCEEDED
                            && contextPolicy.overflowRecoveryEnabled()
                            && overflowRecoveryAttempts < contextPolicy.maxOverflowRecoveryAttempts()
                            && !visibleDeltaEmitted.get()) {
                        overflowRecoveryAttempts++;
                        CompactionResult recovery = compactIfNeeded(
                                execution,
                                CompactionRequest.overflow(),
                                fixedRequestTokens,
                                currentUsage);
                        if (!(recovery instanceof CompactionResult.Applied)) {
                            run.emit(new AgentEvent.ContextCompactionFailed(
                                    run.sessionId(),
                                    run.runId(),
                                    CompactionTrigger.OVERFLOW,
                                    "Overflow compaction did not produce a new boundary",
                                    false));
                            throw failure;
                        }
                        SessionTree recoveredTree = run.session().tree();
                        run.session().preflightHistoricalAttachments(recoveredTree, capabilities);
                        List<Message> recoveredMessages = contextProjection.project(
                                recoveredTree, run.session().attachmentResolver());
                        for (AgentMiddleware middleware : runtime.middlewares()) {
                            recoveredMessages = List.copyOf(Objects.requireNonNull(
                                    middleware.transformContext(runContext, recoveredMessages),
                                    "transformContext result"));
                        }
                        ContextUsage recoveredUsage = contextManager.measure(
                                recoveredTree,
                                contextPolicy,
                                effectiveModel,
                                runtime.systemPrompt(),
                                runtime.promptSections(),
                                effectiveTools,
                                responseSchemaTokens,
                                recoveredMessages);
                        if (recoveredUsage.exceedsTrigger() && contextPolicy.observationPruningEnabled()) {
                            ContextManager.PruneStep aggressivePrune =
                                    contextManager.pruneObservationsIfNeeded(
                                            recoveredMessages, recoveredUsage, contextPolicy, 0, 1_200);
                            if (aggressivePrune.prunedCount() > 0) {
                                recoveredMessages = aggressivePrune.messages();
                                recoveredUsage = aggressivePrune.usage();
                            }
                        }
                        preTree = recoveredTree;
                        messages = recoveredMessages;
                        currentUsage = recoveredUsage;
                        baseRequest = assembleRequest(runContext, recoveredMessages, run.depth());
                        run.emit(new AgentEvent.ContextUsageUpdated(
                                run.sessionId(), run.runId(), currentUsage));
                        modelAttempt++;
                        continue;
                    }
                    if (contract != null
                            && structuredStrategy.mode() == OutputStrategyMode.NATIVE_JSON_SCHEMA
                            && !execution.nativeFallbackUsed()
                            && structuredOutputCoordinator.canFallbackFromNative(
                                    contract, capabilities, failure)) {
                        execution.markNativeFallbackUsed();
                        structuredStrategy = structuredOutputFallback;
                        execution.setStructuredStrategy(structuredStrategy);
                        modelAttempt++;
                        continue;
                    }
                    throw error;
                }
            }

            boolean structured = contract != null;
            AssistantMessage persistedAssistant = assistant;
            boolean syntheticCallsPresent = false;
            if (structured) {
                if (!assistant.hasToolCalls()
                        && (assistant.stopReason() == StopReason.ERROR
                                || assistant.stopReason() == StopReason.ABORTED)) {
                    execution.recordUnpersistedAssistant(assistant, turnIndex);
                    if (assistant.stopReason() == StopReason.ABORTED
                            || run.cancellation().isCancelled()) {
                        throw JaException.cancelled("Model provider aborted the response");
                    }
                    String errorText = assistant.errorMessage() == null
                            ? "Model provider returned an error"
                            : SensitiveDataSanitizer.sanitizeDiagnostic(
                                    assistant.errorMessage(), 1_024);
                    throw JaException.providerError(errorText, false, null, null);
                }
                boolean normalStopReason = assistant.stopReason() == StopReason.STOP
                        || assistant.stopReason() == StopReason.TOOL_USE;
                // P1-07: Classify truncated or malformed synthetic structured submissions BEFORE
                // the abnormal StopReason.LENGTH tool-turn branch so they consume correction budget
                // instead of leaking invalid candidates into durable history.
                ToolCall truncatedSynthetic = findSyntheticCall(assistant);
                boolean brokenSynthetic = truncatedSynthetic != null
                        && (assistant.stopReason() == StopReason.LENGTH
                                || truncatedSynthetic.hasArgumentsError());
                if (brokenSynthetic) {
                    boolean truncated = assistant.stopReason() == StopReason.LENGTH;
                    List<OutputViolation> violations = List.of(new OutputViolation(
                            "/",
                            truncated ? "truncated" : "invalid_arguments",
                            truncated
                                    ? "Structured output submission was truncated by the output token limit"
                                    : "Structured output submission arguments could not be parsed"));
                    rejectStructuredCandidate(
                            execution,
                            contract,
                            structuredStrategy,
                            assistant,
                            turnIndex,
                            violations);
                    continue;
                }
                if (!assistant.hasToolCalls() || normalStopReason) {
                    OutputCandidate candidate =
                            structuredStrategy.extract(assistant, contract);
                    if (candidate instanceof OutputCandidate.BusinessTools) {
                        if (!execution.pendingViolations().isEmpty()) {
                            List<OutputViolation> violations = List.of(new OutputViolation(
                                    "/",
                                    "final_only",
                                    "Business tools are not allowed during structured-output correction"));
                            rejectStructuredCandidate(
                                    execution,
                                    contract,
                                    structuredStrategy,
                                    assistant,
                                    turnIndex,
                                    violations);
                            continue;
                        }
                        syntheticCallsPresent = containsSyntheticCalls(assistant);
                        persistedAssistant = syntheticCallsPresent
                                ? sanitizeMixedSyntheticTurn(assistant)
                                : assistant;
                    } else {
                        ValidationOutcome<?> outcome =
                                validateStructuredCandidate(contract, candidate);
                        if (outcome instanceof ValidationOutcome.Valid<?> valid) {
                            acceptStructuredFinal(
                                    execution,
                                    structuredStrategy,
                                    assistant,
                                    valid,
                                    turnIndex,
                                    effectiveModel);
                            return ExecutionOutcome.COMPLETED;
                        }
                        rejectStructuredCandidate(
                                execution,
                                contract,
                                structuredStrategy,
                                assistant,
                                turnIndex,
                                violationsOf(outcome));
                        continue;
                    }
                } else {
                    syntheticCallsPresent = containsSyntheticCalls(assistant);
                    persistedAssistant = syntheticCallsPresent
                            ? sanitizeMixedSyntheticTurn(assistant)
                            : assistant;
                }
            }

            boolean abnormalToolTurn = assistant.hasToolCalls()
                    && assistant.stopReason() != StopReason.STOP
                    && assistant.stopReason() != StopReason.TOOL_USE;
            ToolBatchExecutor.BatchResult batch;
            if (abnormalToolTurn) {
                SessionSnapshot after =
                        run.session().appendMessagesBatch(run, List.of(persistedAssistant));
                execution.noteAssistantEntry(after.tipEntryId());
                execution.recordAssistant(persistedAssistant, turnIndex);
                emitAssistantBoundary(run, persistedAssistant, structured);
                RunContext toolContext = new RunContext(
                        run.sessionId(),
                        run.runId(),
                        turnIndex,
                        effectiveModel,
                        execution.thinkingLevel(),
                        runContext.usage());
                if (assistant.stopReason() == StopReason.LENGTH) {
                    batch = toolBatchExecutor.failTruncated(run, toolContext, persistedAssistant);
                } else if (assistant.stopReason() == StopReason.ABORTED) {
                    batch = toolBatchExecutor.failNotExecuted(
                            run, toolContext, persistedAssistant, "Operation aborted");
                } else {
                    batch = toolBatchExecutor.failNotExecuted(
                            run,
                            toolContext,
                            persistedAssistant,
                            "Model response failed; tool call was not executed");
                }
                persistToolResults(execution, batch.messages());
                throwForUnsuccessfulAssistant(run, persistedAssistant);
            } else if (assistant.hasToolCalls()) {
                RunContext toolContext = new RunContext(
                        run.sessionId(),
                        run.runId(),
                        turnIndex,
                        effectiveModel,
                        execution.thinkingLevel(),
                        runContext.usage());
                SessionSnapshot before = run.session().snapshot();
                String expectedTip = before.tipEntryId() == null
                        ? UNCOMMITTED_ASSISTANT_TIP
                        : before.tipEntryId();
                PreparedToolBatch prepared = toolPreflight.prepare(
                        run.session().key(),
                        toolContext,
                        persistedAssistant,
                        before.version() + 1L,
                        expectedTip,
                        run.cancellation(),
                        run.depth(),
                        structured
                                && structuredStrategy != null
                                && structuredStrategy.mode() == OutputStrategyMode.TOOL_FALLBACK);
                if (structured && syntheticCallsPresent) {
                    prepared = overrideSyntheticCalls(prepared);
                }
                if (prepared.requiresApproval()) {
                    execution.recordAssistant(persistedAssistant, turnIndex);
                    emitAssistantBoundary(run, persistedAssistant, structured);
                    String routeFingerprint =
                            ApprovalRecovery.computeRouteFingerprint(effectiveModel);
                    RunContinuation continuation = execution.snapshot(
                            routeFingerprint,
                            RunExecution.snapshotQueue(run.session().steeringQueue()),
                            RunExecution.snapshotQueue(run.session().followUpQueue()));
                    runtime.approvalCoordinator().suspend(
                            run, prepared, persistedAssistant, continuation);
                    SessionSnapshot afterSuspend = run.session().snapshot();
                    if (afterSuspend.tipEntryId() != null) {
                        execution.noteAssistantEntry(afterSuspend.tipEntryId());
                    }
                    return ExecutionOutcome.SUSPENDED;
                }
                SessionSnapshot after =
                        run.session().appendMessagesBatch(run, List.of(persistedAssistant));
                execution.noteAssistantEntry(after.tipEntryId());
                execution.recordAssistant(persistedAssistant, turnIndex);
                emitAssistantBoundary(run, persistedAssistant, structured);
                run.setCurrentAssistantEntryId(after.tipEntryId());
                try {
                    batch = toolBatchExecutor.executePrepared(
                            run,
                            run.session().key(),
                            toolContext,
                            prepared,
                            run.cancellation());
                    persistToolResults(execution, batch.messages());
                } finally {
                    run.setCurrentAssistantEntryId(null);
                }
            } else {
                SessionSnapshot after =
                        run.session().appendMessagesBatch(run, List.of(assistant));
                execution.noteAssistantEntry(after.tipEntryId());
                execution.recordAssistant(assistant, turnIndex);
                emitAssistantBoundary(run, assistant, false);
                throwForUnsuccessfulAssistant(run, assistant);
                batch = new ToolBatchExecutor.BatchResult(List.of(), List.of(), false);
            }

            InnerFlow flow = completeTurn(
                    execution, persistedAssistant, batch, turnIndex, effectiveModel);
            switch (flow) {
                case CONTINUE -> {
                    // Continue to the next inner turn.
                }
                case RUN_COMPLETE, STOP -> {
                    return ExecutionOutcome.COMPLETED;
                }
                case SUSPENDED -> {
                    return ExecutionOutcome.SUSPENDED;
                }
                default -> throw JaException.internalError(
                        "Unknown inner flow: " + flow, null);
            }
        }
    }

    /**
     * Applies after-turn middleware, emits {@code TurnEnd}, handles structured returnDirect
     * validation, and decides whether the inner loop continues, stops, or completes immediately.
     */
    private InnerFlow completeTurn(
            RunExecution execution,
            AssistantMessage assistant,
            ToolBatchExecutor.BatchResult batch,
            int turnIndex,
            ModelRef model) {
        DefaultAgentRun run = execution.run;
        OutputContract<?> contract = run.outputContract();
        TurnContext turnContext = new TurnContext(
                run.sessionId(),
                run.runId(),
                turnIndex,
                model,
                execution.thinkingLevel(),
                execution.totalUsage(),
                assistant,
                batch.messages());
        TurnDecision decision = afterTurn(turnContext);
        run.emit(new AgentEvent.TurnEnd(
                run.sessionId(),
                run.runId(),
                turnIndex,
                assistant,
                batch.messages()));
        if (decision instanceof TurnDecision.Stop || batch.terminate()) {
            if (contract != null && batch.terminate()) {
                if (tryAcceptStructuredReturnDirect(
                        execution, assistant, batch, turnIndex, model)) {
                    execution.requestRunComplete();
                    return InnerFlow.RUN_COMPLETE;
                }
                return InnerFlow.CONTINUE;
            }
            return InnerFlow.STOP;
        }
        run.cancellation().throwIfCancelled();
        List<UserMessage> steering = run.session()
                .steeringQueue()
                .drain(runtime.steeringMode());
        if (!steering.isEmpty()) {
            appendUserMessages(execution, steering);
        }
        boolean continuationRequested = decision instanceof TurnDecision.Continue;
        if (!assistant.hasToolCalls() && steering.isEmpty() && !continuationRequested) {
            return InnerFlow.STOP;
        }
        return InnerFlow.CONTINUE;
    }

    /**
     * Validates one returnDirect business tool result as a structured-output candidate; a valid
     * value persists a canonical final assistant and completes the structured run.
     */
    private boolean tryAcceptStructuredReturnDirect(
            RunExecution execution,
            AssistantMessage assistant,
            ToolBatchExecutor.BatchResult batch,
            int turnIndex,
            ModelRef model) {
        DefaultAgentRun run = execution.run;
        OutputContract<?> contract = run.outputContract();
        if (contract == null || assistant.toolCalls().isEmpty() || batch.messages().isEmpty()) {
            return false;
        }
        StructuredOutputStrategy strategy = resolveStructuredStrategy(execution, contract, model);
        Map<String, ToolResultMessage> byCallId = new HashMap<>();
        for (ToolResultMessage message : batch.messages()) {
            byCallId.put(message.toolCallId(), message);
        }
        for (ToolCall call : assistant.toolCalls()) {
            AgentTool tool = runtime.tools().find(call.name()).orElse(null);
            if (tool == null || !tool.flags().returnDirect()) {
                continue;
            }
            ToolResultMessage message = byCallId.get(call.id());
            if (message == null || message.isError()) {
                continue;
            }
            String rawJson = visibleText(message).strip();
            if (rawJson.isEmpty()) {
                continue;
            }
            ValidationOutcome<?> outcome = validateStructuredText(contract, rawJson);
            if (outcome instanceof ValidationOutcome.Valid<?> valid) {
                AssistantMessage canonical =
                        canonicalAssistant(assistant, valid.canonicalJson());
                SessionSnapshot after =
                        run.session().appendMessagesBatch(run, List.of(canonical));
                execution.noteAssistantEntry(after.tipEntryId());
                execution.acceptReturnDirect(canonical, valid.value(), strategy.mode());
                run.emit(new AgentEvent.MessageStart(run.sessionId(), run.runId(), canonical));
                run.emit(new AgentEvent.MessageEnd(run.sessionId(), run.runId(), canonical));
                return true;
            }
        }
        return false;
    }

    /** Accepts one strictly validated structured final answer and persists its canonical message. */
    private void acceptStructuredFinal(
            RunExecution execution,
            StructuredOutputStrategy strategy,
            AssistantMessage assistant,
            ValidationOutcome.Valid<?> valid,
            int turnIndex,
            ModelRef model) {
        DefaultAgentRun run = execution.run;
        AssistantMessage canonical = canonicalAssistant(assistant, valid.canonicalJson());
        SessionSnapshot after = run.session().appendMessagesBatch(run, List.of(canonical));
        execution.noteAssistantEntry(after.tipEntryId());
        execution.recordAssistant(canonical, turnIndex);
        run.emit(new AgentEvent.MessageStart(run.sessionId(), run.runId(), canonical));
        run.emit(new AgentEvent.MessageEnd(run.sessionId(), run.runId(), canonical));
        TurnContext turnContext = new TurnContext(
                run.sessionId(),
                run.runId(),
                turnIndex,
                model,
                execution.thinkingLevel(),
                execution.totalUsage(),
                canonical,
                List.of());
        afterTurn(turnContext);
        run.emit(new AgentEvent.TurnEnd(
                run.sessionId(), run.runId(), turnIndex, canonical, List.of()));
        execution.acceptStructured(valid.value(), strategy.mode());
        execution.requestRunComplete();
    }

    /**
     * Records one invalid unpersisted structured candidate and either schedules one bounded
     * final-only correction attempt or fails with {@code C0210} when the budget is exhausted.
     */
    private void rejectStructuredCandidate(
            RunExecution execution,
            OutputContract<?> contract,
            StructuredOutputStrategy strategy,
            AssistantMessage assistant,
            int turnIndex,
            List<OutputViolation> violations) {
        execution.recordUnpersistedAssistant(assistant, turnIndex);
        List<OutputViolation> sanitized =
                StructuredOutputDiagnostics.sanitizeViolations(violations);
        if (sanitized.isEmpty()) {
            sanitized = List.of(new OutputViolation(
                    "/", "schema", "Value does not satisfy the output contract."));
        }
        if (execution.correctionAttempts() < contract.maxCorrectionAttempts()) {
            int attempt = execution.incrementCorrectionAttempts();
            execution.setPendingViolations(sanitized);
            execution.run.emit(new AgentEvent.OutputCorrectionRequested(
                    execution.run.sessionId(),
                    execution.run.runId(),
                    turnIndex,
                    attempt,
                    strategy.mode().name(),
                    correctionReason(sanitized)));
            return;
        }
        String message = "Structured output failed validation after "
                + execution.correctionAttempts()
                + " correction attempt(s): "
                + correctionReason(sanitized);
        throw JaException.outputValidationFailed(
                SensitiveDataSanitizer.sanitizeDiagnostic(message, 1_024));
    }

    /** Formats one bounded, redacted correction reason for events and failure diagnostics. */
    private static String correctionReason(List<OutputViolation> violations) {
        OutputViolation first = violations.getFirst();
        String combined = first.path() + " " + first.code() + ": " + first.message();
        String safe = SensitiveDataSanitizer.sanitizeDiagnostic(combined, 512);
        return safe == null || safe.isBlank() ? "Structured output validation failed" : safe;
    }

    /** Applies the selected structured-output strategy to one base model request. */
    private CompletionRequest prepareStructuredRequest(
            CompletionRequest baseRequest,
            OutputContract<?> contract,
            StructuredOutputStrategy strategy,
            RunExecution execution,
            ModelCapabilities capabilities) {
        List<OutputViolation> pending = execution.pendingViolations();
        OutputAttempt attempt = new OutputAttempt(
                execution.correctionAttempts(), !pending.isEmpty(), pending);
        if (strategy instanceof ToolFallbackStrategy toolFallback) {
            return toolFallback.prepare(baseRequest, contract, attempt, capabilities);
        }
        return strategy.prepare(baseRequest, contract, attempt);
    }

    /** Resolves and caches the structured strategy after restoration when it was not yet selected. */
    private StructuredOutputStrategy resolveStructuredStrategy(
            RunExecution execution, OutputContract<?> contract, ModelRef model) {
        StructuredOutputStrategy strategy = execution.structuredStrategy();
        if (strategy != null) {
            return strategy;
        }
        if (execution.nativeFallbackUsed()) {
            strategy = structuredOutputFallback;
            execution.setStructuredStrategy(strategy);
            return strategy;
        }
        strategy = strategyForRestoredMode(execution.restoredStrategy());
        if (strategy != null) {
            execution.setStructuredStrategy(strategy);
            return strategy;
        }
        ModelProvider provider = runtime.providerRegistry().resolve(model);
        ModelCapabilities capabilities = provider.capabilities(model);
        strategy = structuredOutputCoordinator.select(
                contract, capabilities, !runtime.tools().definitions().isEmpty());
        execution.setStructuredStrategy(strategy);
        return strategy;
    }

    /** Maps a recovered effective strategy mode to its stateless strategy, or null for AUTO/absent. */
    private StructuredOutputStrategy strategyForRestoredMode(OutputStrategyMode mode) {
        if (mode == OutputStrategyMode.TOOL_FALLBACK) {
            return structuredOutputFallback;
        }
        if (mode == OutputStrategyMode.NATIVE_JSON_SCHEMA) {
            return new NativeJsonSchemaStrategy();
        }
        return null;
    }

    /** Validates one extracted structured candidate through the strict pipeline. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private ValidationOutcome<?> validateStructuredCandidate(
            OutputContract<?> contract, OutputCandidate candidate) {
        return structuredOutputValidator.validate((OutputContract) contract, candidate);
    }

    /** Validates one raw JSON text candidate through the strict pipeline. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private ValidationOutcome<?> validateStructuredText(
            OutputContract<?> contract, String rawJson) {
        return structuredOutputValidator.validate((OutputContract) contract, rawJson);
    }

    /** Extracts sanitized violations from an invalid validation outcome. */
    private static List<OutputViolation> violationsOf(ValidationOutcome<?> outcome) {
        if (outcome instanceof ValidationOutcome.Invalid<?> invalid) {
            return invalid.violations();
        }
        return List.of(new OutputViolation(
                "/", "schema", "Value does not satisfy the output contract."));
    }

    /** Builds a canonical final assistant carrying exact JSON text and original response metadata. */
    private static AssistantMessage canonicalAssistant(
            AssistantMessage source, String canonicalJson) {
        return new AssistantMessage(
                List.of(TextContent.of(canonicalJson)),
                source.api(),
                source.provider(),
                source.model(),
                source.responseId(),
                source.usage(),
                StopReason.STOP,
                null,
                source.timestamp(),
                source.duration());
    }

    /** Returns whether any tool call targets the reserved synthetic structured-output tool. */
    private static boolean containsSyntheticCalls(AssistantMessage assistant) {
        for (ToolCall call : assistant.toolCalls()) {
            if (ToolFallbackStrategy.isSyntheticTool(call.name())) {
                return true;
            }
        }
        return false;
    }

    /** Replaces synthetic tool-call arguments with an empty object before any durable write. */
    private static AssistantMessage sanitizeSyntheticCalls(AssistantMessage assistant) {
        List<ContentBlock> sanitized = new ArrayList<>(assistant.content().size());
        boolean changed = false;
        for (ContentBlock block : assistant.content()) {
            if (block instanceof ToolCall call
                    && ToolFallbackStrategy.isSyntheticTool(call.name())) {
                sanitized.add(ToolCall.of(call.id(), call.name(), JsonObject.empty()));
                changed = true;
            } else {
                sanitized.add(block);
            }
        }
        if (!changed) {
            return assistant;
        }
        return new AssistantMessage(
                sanitized,
                assistant.api(),
                assistant.provider(),
                assistant.model(),
                assistant.responseId(),
                assistant.usage(),
                assistant.stopReason(),
                assistant.errorMessage(),
                assistant.timestamp(),
                assistant.duration());
    }

    /**
     * Builds a dedicated safe assistant projection for mixed business+synthetic turns: keeps only
     * the required business tool calls plus the sanitized synthetic pairing stub, stripping all
     * accompanying text/thinking so an invalid structured candidate embedded in assistant text
     * never leaks into durable history, message events, or {@link AgentResult#newMessages()}.
     */
    private static AssistantMessage sanitizeMixedSyntheticTurn(AssistantMessage assistant) {
        List<ContentBlock> sanitized = new ArrayList<>(assistant.content().size());
        boolean changed = false;
        for (ContentBlock block : assistant.content()) {
            if (block instanceof ToolCall call) {
                if (ToolFallbackStrategy.isSyntheticTool(call.name())) {
                    sanitized.add(ToolCall.of(call.id(), call.name(), JsonObject.empty()));
                    changed = true;
                } else {
                    sanitized.add(block);
                }
            } else {
                // Drop accompanying assistant text/thinking from mixed structured turns.
                changed = true;
            }
        }
        if (!changed) {
            return assistant;
        }
        return new AssistantMessage(
                sanitized,
                assistant.api(),
                assistant.provider(),
                assistant.model(),
                assistant.responseId(),
                assistant.usage(),
                assistant.stopReason(),
                assistant.errorMessage(),
                assistant.timestamp(),
                assistant.duration());
    }

    /** Returns the first synthetic structured-output tool call, or null when none is present. */
    private static ToolCall findSyntheticCall(AssistantMessage assistant) {
        for (ToolCall call : assistant.toolCalls()) {
            if (ToolFallbackStrategy.isSyntheticTool(call.name())) {
                return call;
            }
        }
        return null;
    }

    /**
     * Replaces every frozen synthetic call with an explicit non-executed immediate error while
     * preserving all business frozen calls, approval requests, indices, and policy revision.
     */
    private static PreparedToolBatch overrideSyntheticCalls(PreparedToolBatch prepared) {
        List<FrozenToolCall> calls = new ArrayList<>(prepared.calls().size());
        for (FrozenToolCall frozen : prepared.calls()) {
            if (ToolFallbackStrategy.isSyntheticTool(frozen.originalCall().name())) {
                calls.add(new FrozenToolCall(
                        frozen.callIndex(),
                        frozen.originalCall(),
                        JsonObject.empty(),
                        FrozenCallDisposition.IMMEDIATE_ERROR,
                        null,
                        ToolResult.error(PREMATURE_SUBMISSION_MESSAGE),
                        null,
                        null));
            } else {
                calls.add(frozen);
            }
        }
        return new PreparedToolBatch(
                prepared.batchId(), calls, prepared.approvals(), prepared.policyRevision());
    }

    /** Returns the visible text of a tool result message in block order. */
    private static String visibleText(ToolResultMessage message) {
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : message.content()) {
            if (block instanceof TextContent content) {
                text.append(content.text());
            }
        }
        return text.toString();
    }

    /** Emits assistant start when streaming was buffered, then always emits the message end. */
    private static void emitAssistantBoundary(
            DefaultAgentRun run, AssistantMessage assistant, boolean includeStart) {
        if (includeStart) {
            run.emit(new AgentEvent.MessageStart(run.sessionId(), run.runId(), assistant));
        }
        run.emit(new AgentEvent.MessageEnd(run.sessionId(), run.runId(), assistant));
    }

    /** Persists one original-order tool-result batch and appends it to execution accounting. */
    private static void persistToolResults(
            RunExecution execution, List<ToolResultMessage> messages) {
        if (messages.isEmpty()) {
            return;
        }
        DefaultAgentRun run = execution.run;
        List<Message> persisted = new ArrayList<>(messages.size());
        for (ToolResultMessage message : messages) {
            persisted.add(message);
        }
        run.session().appendMessagesBatch(run, persisted);
        execution.addToolResults(messages);
    }

    /** Releases the active run as completed after verifying every structured contract accepted. */
    private void completeRunSuccessfully(DefaultAgentRun run, RunExecution execution) {
        if (run.outputContract() != null && execution.structuredValue() == null) {
            throw JaException.outputValidationFailed(
                    "Structured run completed without a validated structured output");
        }
        completeRun(run, execution, RunState.COMPLETED, null);
    }

    /** Converts any failure into one explicit terminal state and publishes the result once. */
    private void handleRunFailure(DefaultAgentRun run, RunExecution execution, Throwable error) {
        if (run.state().isTerminal()) {
            LOGGER.warn(
                    "Ignoring failure for already terminal run {}: {}",
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            return;
        }
        JaException failure = asJaException(error);
        boolean cancelled = run.cancellation().isCancelled()
                || failure.errorCode() == JaErrorCode.CANCELLED;
        RunState terminalState = cancelled ? RunState.CANCELLED : RunState.FAILED;
        completeRun(run, execution, terminalState, failure);
        if (!cancelled) {
            LOGGER.warn(
                    "Agent run {} failed in session {}: {}",
                    run.runId(),
                    run.sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(failure.getMessage(), 512));
        }
    }

    /** Builds the terminal result, structured outcome, durable record, and terminal event. */
    private void completeRun(
            DefaultAgentRun run,
            RunExecution execution,
            RunState terminalState,
            JaException failure) {
        String errorMessage = failure == null ? null : failure.getMessage();
        RunState finalState = terminalState;
        AgentResult result = execution.result(finalState, errorMessage);
        if (run.outputContract() != null) {
            // Persist structured accounting in session metadata rather than appending a history
            // entry, so entry counts and tip/finalEntryId semantics remain untouched.
            OutputStrategyMode effectiveStrategy = execution.structuredStrategy() != null
                    ? execution.structuredStrategy().mode()
                    : execution.restoredStrategy() != null
                            ? execution.restoredStrategy()
                            : execution.strategyUsed();
            run.session().persistStructuredAccounting(
                    run.runId(),
                    effectiveStrategy,
                    execution.strategyUsed(),
                    execution.correctionAttempts(),
                    execution.nativeFallbackUsed());
        }
        JaException persistFailure = null;
        try {
            persistTerminalRun(run, execution, result, failure);
        } catch (RuntimeException persistenceError) {
            // P1-04B: Never swallow terminal persistence failures into a fake COMPLETED state.
            persistFailure = JaException.internalError(
                    "Failed to persist terminal run state: " + safeMessage(persistenceError),
                    persistenceError);
            finalState = RunState.FAILED;
            failure = persistFailure;
            result = execution.result(RunState.FAILED, persistFailure.getMessage());
        }
        if (run.outputContract() != null) {
            StructuredResult<?> structured = finalState == RunState.COMPLETED
                    ? structuredResult(
                            result,
                            execution.structuredValue(),
                            execution.correctionAttempts(),
                            execution.strategyUsed())
                    : structuredResult(
                            result,
                            null,
                            execution.correctionAttempts(),
                            execution.strategyUsed());
            run.setStructuredOutcome(structured);
        }
        transitionTerminal(run, finalState);
        AgentEvent terminalEvent;
        if (finalState == RunState.COMPLETED) {
            terminalEvent = new AgentEvent.RunCompleted(run.sessionId(), run.runId(), result);
        } else {
            JaException eventFailure;
            if (failure != null) {
                eventFailure = failure;
            } else if (finalState == RunState.CANCELLED) {
                eventFailure = JaException.cancelled(
                        defaultMessage(result.errorMessage(), "Agent run was cancelled"));
            } else {
                eventFailure = JaException.internalError(
                        defaultMessage(result.errorMessage(), "Agent run failed"), null);
            }
            terminalEvent = new AgentEvent.RunFailed(
                    run.sessionId(), run.runId(), eventFailure, finalState);
        }
        run.complete(result, terminalEvent);
    }

    /** Creates one raw typed structured outcome without unsafe external casts at call sites. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static StructuredResult<?> structuredResult(
            AgentResult result,
            Object value,
            int correctionAttempts,
            OutputStrategyMode strategyUsed) {
        return new StructuredResult(result, value, correctionAttempts, strategyUsed);
    }

    /**
     * Atomically records the terminal durable StoredRun through finishRun before result
     * publication, preserving exact final entry, accounting, outcome, and error code.
     */
    private void persistTerminalRun(
            DefaultAgentRun run,
            RunExecution execution,
            AgentResult result,
            JaException failure) {
        SessionKey key = run.session().key();
        Optional<StoredRun> existingOpt =
                run.session().store().findRun(key, run.runId());
        if (existingOpt.isEmpty()) {
            throw new SessionConflictException(
                    run.sessionId(),
                    "Run id '" + run.runId() + "' does not exist for this session");
        }
        StoredRun existing = existingOpt.get();
        Instant now = runtime.clock().instant();
        String finalEntryId = execution.finalEntryId() != null
                ? execution.finalEntryId()
                : existing.finalEntryId();
        OutputContract<?> contract = run.outputContract();
        String contractId = existing.outputContractId() != null
                ? existing.outputContractId()
                : contract == null ? null : contract.id();
        String contractFingerprint = existing.outputContractFingerprint() != null
                ? existing.outputContractFingerprint()
                : contract == null ? null : contract.fingerprint();
        String parentSessionId = existing.parentSessionId() != null
                ? existing.parentSessionId()
                : run.parentSessionId();
        String parentRunId = existing.parentRunId() != null
                ? existing.parentRunId()
                : run.parentRunId();
        String errorCode = failure == null ? null : failure.errorCode().code();
        StoredRun terminalRun = new StoredRun(
                existing.sessionKey(),
                run.runId(),
                result.state(),
                existing.version() + 1L,
                existing.firstEntryId() != null
                        ? existing.firstEntryId()
                        : run.firstEntryId(),
                finalEntryId,
                result.turns(),
                result.totalUsage(),
                result.duration(),
                contractId,
                contractFingerprint,
                parentSessionId,
                parentRunId,
                existing.depth(),
                errorCode,
                result.errorMessage(),
                existing.createdAt(),
                now,
                now);
        SessionSnapshot snapshot = run.session().snapshot();
        String operationKey = run.operationKey() != null
                ? run.operationKey()
                : SYNTHETIC_OPERATION_PREFIX + run.runId();
        // Terminal publication uses the same owner-and-generation fence as every earlier write.
        run.session().store().finishRunOwned(
                key,
                snapshot.version(),
                snapshot.tipEntryId(),
                EntryBatch.of(List.of()),
                terminalRun,
                operationKey,
                run.executionOwnership());
    }

    /** Marks a claimed batch outcome unknown without masking the original fatal failure. */
    private void markOutcomeUnknownQuietly(DefaultAgentRun run, ApprovalClaim claim) {
        try {
            runtime.approvalCoordinator().markOutcomeUnknown(run.session(), claim);
        } catch (RuntimeException error) {
            LOGGER.error(
                    "Unable to mark approval batch {} outcome unknown for run {}: {}",
                    claim.batchId(),
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /**
     * Captures the exact advanced continuation which the store commits with tool completion.
     *
     * <p>Strategy selection, correction count, native-fallback consumption, usage, active time,
     * and both pending queues are snapshotted before the single atomic store call. Advancing one
     * turn here lets recovery continue at the next model request without inferring lost accounting.
     */
    private RunContinuation advancedPostToolContinuation(
            DefaultAgentRun run, RunExecution execution) {
        String routeFingerprint = ApprovalRecovery.computeRouteFingerprint(runtime.model());
        return execution.snapshot(
                        routeFingerprint,
                        RunExecution.snapshotQueue(run.session().steeringQueue()),
                        RunExecution.snapshotQueue(run.session().followUpQueue()))
                .nextPostToolTurn();
    }

    /** Runs the inner loop to a natural stop, then polls only the outer follow-up queue. */
    private static String defaultMessage(String message, String fallback) {
        return message == null || message.isBlank() ? fallback : message;
    }

    /** Executes or explicitly closes every tool call according to the assistant's terminal reason. */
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

    /**
     * Compacts at the configured boundary using race-safe state CAS so concurrent {@code abort()}
     * never causes an illegal transition exception while unwinding from summarization.
     */
    private CompactionResult compactIfNeeded(
            RunExecution execution,
            CompactionRequest request,
            long fixedRequestTokens,
            ContextUsage usage) {
        DefaultAgentRun run = execution.run;
        if (!run.compareAndSetState(RunState.RUNNING, RunState.COMPACTING)) {
            run.cancellation().throwIfCancelled();
            return new CompactionResult.Skipped(CompactionResult.SkipReason.DISABLED, usage);
        }
        run.emit(new AgentEvent.ContextCompactionStarted(
                run.sessionId(), run.runId(), request.trigger(), usage.effectiveInputTokens()));
        try {
            return run.session().compactForRun(run, request, fixedRequestTokens, usage);
        } catch (RuntimeException error) {
            if (!run.cancellation().isCancelled()
                    && !(error instanceof JaException ja && ja.errorCode() == JaErrorCode.CANCELLED)) {
                String reason = SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256);
                run.emit(new AgentEvent.ContextCompactionFailed(
                        run.sessionId(),
                        run.runId(),
                        request.trigger(),
                        reason == null || reason.isBlank() ? "Compaction failed" : reason,
                        request.trigger() != CompactionTrigger.OVERFLOW));
            }
            throw error;
        } finally {
            run.compareAndSetState(RunState.COMPACTING, RunState.RUNNING);
        }
    }

    /** Assembles base and named system prompts, projected messages, tools, and run metadata. */
    private CompletionRequest assembleRequest(RunContext context, List<Message> messages, int depth) {
        List<Message> requestMessages = new ArrayList<>(messages);
        if (!runtime.promptSections().isEmpty()) {
            Map<String, String> sections = new LinkedHashMap<>();
            for (PromptSection section : runtime.promptSections()) {
                sections.put(section.name(), section.content());
            }
            requestMessages.add(0, new SystemMessage("", sections, Instant.now()));
        }
        // P0-01: Child runs only see tools permitted by the sub-run allowlist.
        CompletionRequest.Builder builder = CompletionRequest.builder()
                .model(context.model())
                .systemPrompt(runtime.systemPrompt().isBlank() ? null : runtime.systemPrompt())
                .messages(requestMessages)
                .tools(runtime.effectiveToolDefinitions(depth))
                .thinkingLevel(context.thinkingLevel())
                .metadata("sessionId", context.sessionId())
                .metadata("runId", context.runId())
                .metadata("turnIndex", context.turnIndex());
        // Bug 3: Only explicit maxTokens caps provider output; outputReserveTokens is budget-only.
        Integer explicitMaxTokens = runtime.maxTokens();
        if (explicitMaxTokens != null && explicitMaxTokens > 0) {
            builder.maxTokens(explicitMaxTokens);
        }
        return builder.build();
    }

    /** Appends queued user messages atomically before publishing their start/end events. */
    private static void appendUserMessages(RunExecution execution, List<UserMessage> messages) {
        List<Message> appended = new ArrayList<>(messages);
        DefaultAgentRun run = execution.run;
        run.session().appendMessagesBatch(run, appended);
        for (Message message : appended) {
            execution.addNewMessage(message);
            run.emit(new AgentEvent.MessageStart(run.sessionId(), run.runId(), message));
            run.emit(new AgentEvent.MessageEnd(run.sessionId(), run.runId(), message));
        }
    }

    /**
     * Streams provider deltas in sequence, validates attachments and emits model-call lifecycle
     * events, and returns only the final assistant message.
     *
     * <p>Structured-output runs buffer provider message events until the candidate is classified so
     * invalid final candidates never leak partial or unvalidated assistant messages.
     */
    private AssistantMessage streamAssistant(
            RunExecution execution,
            CompletionRequest request,
            int turnIndex,
            int attempt,
            boolean bufferEvents,
            AtomicBoolean visibleDeltaEmitted) {
        DefaultAgentRun run = execution.run;
        ModelRef model = request.model();
        ModelProvider provider = runtime.providerRegistry().resolve(model);
        ModelCapabilities capabilities = provider.capabilities(model);
        runtime.attachmentPolicy().validate(request.messages(), capabilities);
        run.emit(new AgentEvent.ModelCallStarted(
                run.sessionId(),
                run.runId(),
                turnIndex,
                attempt,
                model.provider(),
                model.api(),
                model.model()));
        long callStartedAt = System.nanoTime();
        EventStream<AssistantMessageEvent, AssistantMessage> stream;
        try {
            stream = provider.stream(request, run.cancellation());
        } catch (RuntimeException error) {
            emitModelCallEnded(
                    run,
                    turnIndex,
                    attempt,
                    Usage.ZERO,
                    elapsedSince(callStartedAt),
                    outcomeForFailure(run, error));
            throw error;
        }
        if (stream == null) {
            JaException error = JaException.internalError(
                    "Model provider returned a null event stream", null);
            emitModelCallEnded(
                    run,
                    turnIndex,
                    attempt,
                    Usage.ZERO,
                    elapsedSince(callStartedAt),
                    "error");
            throw error;
        }
        AtomicBoolean messageStarted = new AtomicBoolean();
        AtomicLong forwardedSequence = new AtomicLong();
        CountDownLatch terminated = new CountDownLatch(1);
        AutoCloseable registration;
        try {
            registration = stream.subscribe(new EventSubscriber<>() {
                @Override
                public void onEvent(SequencedEvent<AssistantMessageEvent> event) {
                    if (!bufferEvents) {
                        forwardProviderEvent(run, event, messageStarted, visibleDeltaEmitted);
                    }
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
        } catch (RuntimeException error) {
            emitModelCallEnded(
                    run,
                    turnIndex,
                    attempt,
                    Usage.ZERO,
                    elapsedSince(callStartedAt),
                    outcomeForFailure(run, error));
            stream.close();
            throw error;
        }
        try {
            AssistantMessage assistantMessage = null;
            Throwable failure = null;
            try {
                assistantMessage = stream.result().toCompletableFuture().join();
            } catch (Throwable error) {
                failure = unwrap(error);
            }
            awaitTermination(terminated);
            if (!bufferEvents) {
                reconcileProviderEvents(run, stream, forwardedSequence, messageStarted, visibleDeltaEmitted);
            }
            Duration duration = elapsedSince(callStartedAt);
            if (failure != null) {
                emitModelCallEnded(
                        run,
                        turnIndex,
                        attempt,
                        Usage.ZERO,
                        duration,
                        outcomeForFailure(run, failure));
                throw propagate(failure);
            }
            if (assistantMessage == null) {
                JaException error = JaException.protocolError(
                        "Model provider completed without an assistant message");
                emitModelCallEnded(
                        run, turnIndex, attempt, Usage.ZERO, duration, "error");
                throw error;
            }
            emitModelCallEnded(
                    run,
                    turnIndex,
                    attempt,
                    assistantMessage.usage(),
                    duration,
                    outcomeForAssistant(run, assistantMessage));
            if (!bufferEvents && !messageStarted.get()) {
                run.emit(new AgentEvent.MessageStart(
                        run.sessionId(), run.runId(), assistantMessage));
            }
            return assistantMessage;
        } finally {
            closeRegistration(registration);
            stream.close();
        }
    }

    /** Emits one model-call end event with actual usage, duration, and outcome classification. */
    private static void emitModelCallEnded(
            DefaultAgentRun run,
            int turnIndex,
            int attempt,
            Usage usage,
            Duration duration,
            String outcome) {
        run.emit(new AgentEvent.ModelCallEnded(
                run.sessionId(),
                run.runId(),
                turnIndex,
                attempt,
                usage,
                duration,
                outcome));
    }

    /** Classifies a completed assistant response for model-call lifecycle accounting. */
    private static String outcomeForAssistant(
            DefaultAgentRun run, AssistantMessage assistantMessage) {
        if (run.cancellation().isCancelled()
                || assistantMessage.stopReason() == StopReason.ABORTED) {
            return "cancelled";
        }
        if (assistantMessage.stopReason() == StopReason.ERROR) {
            return "error";
        }
        return "success";
    }

    /** Classifies a provider failure for model-call lifecycle accounting. */
    private static String outcomeForFailure(DefaultAgentRun run, Throwable error) {
        Throwable unwrapped = unwrap(error);
        if (run.cancellation().isCancelled()
                || (unwrapped instanceof JaException ja
                        && ja.errorCode() == JaErrorCode.CANCELLED)) {
            return "cancelled";
        }
        return "error";
    }

    /** Computes monotonic call duration without allowing a negative elapsed value. */
    private static Duration elapsedSince(long startedAtNanos) {
        return Duration.ofNanos(Math.max(0L, System.nanoTime() - startedAtNanos));
    }

    /** Forwards one provider event while reserving Done/Error for final result handling. */
    private static void forwardProviderEvent(
            DefaultAgentRun run,
            SequencedEvent<AssistantMessageEvent> sequenced,
            AtomicBoolean messageStarted,
            AtomicBoolean visibleDeltaEmitted) {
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
        visibleDeltaEmitted.set(true);
        run.emit(new AgentEvent.MessageDelta(run.sessionId(), run.runId(), event));
    }

    /** Replays any retained events not delivered before the subscriber's terminal callback. */
    private static void reconcileProviderEvents(
            DefaultAgentRun run,
            EventStream<AssistantMessageEvent, AssistantMessage> stream,
            AtomicLong forwardedSequence,
            AtomicBoolean messageStarted,
            AtomicBoolean visibleDeltaEmitted) {
        for (SequencedEvent<AssistantMessageEvent> event
                : stream.historySince(forwardedSequence.get())) {
            forwardProviderEvent(run, event, messageStarted, visibleDeltaEmitted);
            forwardedSequence.set(event.sequence());
        }
    }

    /** Waits for ordered subscriber termination and preserves interruption as cancellation. */
    private static void awaitTermination(CountDownLatch terminated) {
        try {
            terminated.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled(
                    "Interrupted while awaiting the model stream", error);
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
                "Agent run failed: "
                        + SensitiveDataSanitizer.sanitize(safeMessage(unwrapped)),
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
                "Agent stream failed: "
                        + SensitiveDataSanitizer.sanitize(safeMessage(unwrapped)),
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

    /** Internal turn-boundary decision returned by {@link #completeTurn}. */
    private enum InnerFlow {
        /** Continue with another inner model/tool turn. */
        CONTINUE,
        /** Natural inner stop; outer follow-ups may still continue the run. */
        STOP,
        /** Whole structured run completed and must skip outer follow-ups. */
        RUN_COMPLETE,
        /** A later segment suspended for approval. */
        SUSPENDED
    }
}
