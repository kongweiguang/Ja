/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.agent.domain.output.StructuredOutputStrategy;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.PendingMessageQueue;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Mutable per-run accounting and continuation state confined to one virtual-thread execution segment.
 *
 * <p>Active duration excludes approval waiting time by accumulating only time spent inside active
 * execution segments. On restoration, usage, turns, active duration, correction attempts, and
 * pending queue snapshots come from the immutable continuation, while new messages are rebuilt
 * strictly from the persisted run's first history entry forward without re-summing usage.
 *
 * @author kongweiguang
 */
final class RunExecution {
    final DefaultAgentRun run;
    private final List<Message> newMessages;
    private final ThinkingLevel thinkingLevel;
    private final Instant segmentStartedAt;
    private final Duration priorActiveDuration;

    private Usage totalUsage = Usage.ZERO;
    private AssistantMessage finalMessage;
    private int turns;
    private int correctionAttempts;
    private String finalEntryId;
    private List<OutputViolation> pendingViolations = List.of();
    private StructuredOutputStrategy structuredStrategy;
    private OutputStrategyMode restoredStrategy;
    private boolean nativeFallbackUsed;
    private Object structuredValue;
    private OutputStrategyMode strategyUsed;
    private boolean runCompleteRequested;

    /** Captures one new execution segment starting at the supplied server clock instant. */
    private RunExecution(
            DefaultAgentRun run,
            List<Message> newMessages,
            ThinkingLevel thinkingLevel,
            Instant segmentStartedAt,
            Duration priorActiveDuration) {
        this.run = Objects.requireNonNull(run, "run");
        this.newMessages = Objects.requireNonNull(newMessages, "newMessages");
        this.thinkingLevel = Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        this.segmentStartedAt = Objects.requireNonNull(segmentStartedAt, "segmentStartedAt");
        this.priorActiveDuration = Objects.requireNonNull(priorActiveDuration, "priorActiveDuration");
        if (priorActiveDuration.isNegative()) {
            throw JaException.invalidArgument("priorActiveDuration cannot be negative");
        }
    }

    /**
     * Starts a fresh execution segment with the already persisted initial messages.
     *
     * @param run owning run handle
     * @param initialMessages initial messages already committed by the session start transaction
     * @param thinkingLevel effective reasoning level for this run
     * @param now server clock instant marking the segment start
     * @return fresh execution accumulators
     */
    static RunExecution start(
            DefaultAgentRun run,
            List<Message> initialMessages,
            ThinkingLevel thinkingLevel,
            Instant now) {
        Objects.requireNonNull(initialMessages, "initialMessages");
        return new RunExecution(
                run,
                new ArrayList<>(initialMessages),
                thinkingLevel,
                now,
                Duration.ZERO);
    }

    /**
     * Rebuilds one execution segment from a durable approval continuation checkpoint.
     *
     * <p>New messages are decoded strictly from {@code continuation.firstEntryId()} forward along
     * the active tree path so messages from earlier runs are never duplicated. Usage is restored
     * from the checkpoint rather than recomputed from decoded assistants.
     *
     * @param run resumed run handle
     * @param continuation immutable frozen continuation checkpoint
     * @param tree current session tree used for message reconstruction
     * @param resolver optional attachment resolver used while decoding persisted messages
     * @param now server clock instant marking the resumed segment start
     * @return restored execution accumulators ready to execute the frozen batch
     */
    static RunExecution restore(
            DefaultAgentRun run,
            RunContinuation continuation,
            SessionTree tree,
            io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver resolver,
            Instant now) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(continuation, "continuation");
        Objects.requireNonNull(tree, "tree");
        List<Message> restoredMessages = new ArrayList<>();
        String latestAssistantEntryId = null;
        String firstEntryId = continuation.firstEntryId();
        if (firstEntryId != null) {
            List<SessionEntry> path = tree.activePath();
            int startIndex = -1;
            for (int index = 0; index < path.size(); index++) {
                if (path.get(index).id().equals(firstEntryId)) {
                    startIndex = index;
                    break;
                }
            }
            if (startIndex < 0) {
                throw JaException.internalError(
                        "Run continuation first entry is missing from the active session path: "
                                + firstEntryId,
                        null);
            }
            for (int index = startIndex; index < path.size(); index++) {
                SessionEntry entry = path.get(index);
                if (entry.type() != EntryType.MESSAGE) {
                    continue;
                }
                Message message = MessageCodec.fromJson(entry.payload(), resolver);
                restoredMessages.add(message);
                if (message instanceof AssistantMessage) {
                    latestAssistantEntryId = entry.id();
                }
            }
        }
        RunExecution execution = new RunExecution(
                run,
                restoredMessages,
                continuation.thinkingLevel(),
                now,
                continuation.activeDuration());
        execution.totalUsage = continuation.totalUsage();
        execution.turns = continuation.turnIndex();
        execution.correctionAttempts = continuation.correctionAttempts();
        execution.finalMessage = latestAssistant(restoredMessages);
        execution.finalEntryId = latestAssistantEntryId;
        execution.nativeFallbackUsed = continuation.nativeFallbackUsed();
        execution.restoredStrategy = continuation.effectiveStrategy();
        restoreQueue(run.session().steeringQueue(), continuation.pendingSteering());
        restoreQueue(run.session().followUpQueue(), continuation.pendingFollowUps());
        return execution;
    }

    /**
     * Captures the exact continuation checkpoint for a suspension transaction.
     *
     * <p>Active duration includes only this execution segment up to the supplied server clock, so
     * approval waiting time between segments is never counted.
     *
     * @param routeFingerprint safe route fingerprint of the effective model
     * @param steering immutable pending steering queue snapshot
     * @param followUps immutable pending follow-up queue snapshot
     * @return immutable continuation checkpoint
     */
    RunContinuation snapshot(
            String routeFingerprint, List<UserMessage> steering, List<UserMessage> followUps) {
        OutputContract<?> contract = run.outputContract();
        OutputStrategyMode effectiveStrategy = resolveEffectiveStrategy(contract);
        return new RunContinuation(
                run.runId(),
                run.operationKey(),
                run.firstEntryId(),
                turns,
                totalUsage,
                activeDuration(),
                Objects.requireNonNull(routeFingerprint, "routeFingerprint"),
                thinkingLevel,
                contract == null ? null : contract.id(),
                contract == null ? null : contract.fingerprint(),
                correctionAttempts,
                run.depth(),
                steering,
                followUps,
                effectiveStrategy,
                nativeFallbackUsed);
    }

    /**
     * Resolves the effective structured-output strategy mode for the continuation snapshot.
     *
     * <p>When a strategy has already been selected (including an AUTO run that degraded to
     * tool fallback), its mode is persisted so a restored run never retries native schema after
     * suspension. Falls back to the contract's configured strategy when no selection exists yet.
     */
    private OutputStrategyMode resolveEffectiveStrategy(OutputContract<?> contract) {
        if (structuredStrategy != null) {
            return structuredStrategy.mode();
        }
        if (strategyUsed != null) {
            return strategyUsed;
        }
        if (nativeFallbackUsed) {
            return OutputStrategyMode.TOOL_FALLBACK;
        }
        if (restoredStrategy != null) {
            return restoredStrategy;
        }
        return contract == null ? null : contract.strategy();
    }

    /**
     * Advances accounting past already-committed tool results when resuming from a post-tool
     * crash checkpoint, so the loop continues at the next model turn without replaying tools.
     */
    void recordPostToolCheckpointResume() {
        // Atomic checkpoints store the next model turn (turnIndex + 1). The inner loop increments
        // before its next request, so restore the prior boundary here to execute exactly that turn.
        turns = Math.max(0, turns - 1);
        pendingViolations = List.of();
    }

    /**
     * Builds the terminal result with sanitized diagnostics and accumulated active duration.
     *
     * @param terminalState terminal lifecycle state
     * @param errorMessage optional failure or cancellation message
     * @return immutable terminal result
     */
    AgentResult result(RunState terminalState, String errorMessage) {
        String sanitizedError = errorMessage == null
                ? null
                : SensitiveDataSanitizer.sanitizeDiagnostic(errorMessage, 1_024);
        return new AgentResult(
                run.sessionId(),
                run.runId(),
                terminalState,
                finalMessage,
                newMessages,
                totalUsage,
                turns,
                activeDuration(),
                sanitizedError);
    }

    /** Records one accepted, durably persisted assistant response and its accounting. */
    void recordAssistant(AssistantMessage assistantMessage, int turnIndex) {
        finalMessage = assistantMessage;
        totalUsage = totalUsage.plus(assistantMessage.usage());
        newMessages.add(assistantMessage);
        turns = turnIndex;
    }

    /**
     * Records usage and turn progress for a model response that is intentionally not persisted,
     * such as an invalid structured-output candidate awaiting correction.
     */
    void recordUnpersistedAssistant(AssistantMessage assistantMessage, int turnIndex) {
        totalUsage = totalUsage.plus(assistantMessage.usage());
        turns = turnIndex;
    }

    /** Adds persisted user messages appended by steering or follow-up drains. */
    void addNewMessage(Message message) {
        newMessages.add(Objects.requireNonNull(message, "message"));
    }

    /** Appends persisted original-order tool results to this run's new-message history. */
    void addToolResults(List<ToolResultMessage> messages) {
        for (ToolResultMessage message : messages) {
            newMessages.add(Objects.requireNonNull(message, "message"));
        }
    }

    /** Records the latest persisted assistant entry identity for terminal run bookkeeping. */
    void noteAssistantEntry(String entryId) {
        if (entryId != null && !entryId.isBlank()) {
            finalEntryId = entryId;
        }
    }

    /** Records an accepted validated structured value and the strategy that produced it. */
    void acceptStructured(Object value, OutputStrategyMode mode) {
        structuredValue = Objects.requireNonNull(value, "value");
        strategyUsed = Objects.requireNonNull(mode, "mode");
        pendingViolations = List.of();
    }

    /**
     * Records a validated canonical final assistant derived from a returnDirect business tool
     * result, preserving the already accumulated turn usage and count.
     */
    void acceptReturnDirect(AssistantMessage canonical, Object value, OutputStrategyMode mode) {
        newMessages.add(Objects.requireNonNull(canonical, "canonical"));
        finalMessage = canonical;
        structuredValue = Objects.requireNonNull(value, "value");
        strategyUsed = Objects.requireNonNull(mode, "mode");
        pendingViolations = List.of();
    }

    /** Sets the latest assistant message after decoding a suspended assistant entry on restore. */
    void setFinalMessage(AssistantMessage assistantMessage) {
        finalMessage = Objects.requireNonNull(assistantMessage, "assistantMessage");
    }

    /** Returns the owning run handle. */
    DefaultAgentRun run() {
        return run;
    }

    /** Returns the accumulated assistant usage for the whole run. */
    Usage totalUsage() {
        return totalUsage;
    }

    /** Returns the number of model turns accounted so far. */
    int turns() {
        return turns;
    }

    /** Returns the effective reasoning level of this run. */
    ThinkingLevel thinkingLevel() {
        return thinkingLevel;
    }

    /** Returns the latest accepted assistant message, or null when none exists. */
    AssistantMessage finalMessage() {
        return finalMessage;
    }

    /** Returns the persisted entry identity of the latest assistant message. */
    String finalEntryId() {
        return finalEntryId;
    }

    /** Returns the bounded structured-output correction attempts consumed so far. */
    int correctionAttempts() {
        return correctionAttempts;
    }

    /** Increments and returns the correction attempt counter. */
    int incrementCorrectionAttempts() {
        correctionAttempts++;
        return correctionAttempts;
    }

    /** Returns validation violations from the previous invalid correction attempt. */
    List<OutputViolation> pendingViolations() {
        return pendingViolations;
    }

    /** Stores sanitized validation diagnostics used only by the next temporary correction request. */
    void setPendingViolations(List<OutputViolation> violations) {
        pendingViolations = List.copyOf(Objects.requireNonNull(violations, "violations"));
    }

    /** Returns the selected structured-output strategy, if one has been resolved. */
    StructuredOutputStrategy structuredStrategy() {
        return structuredStrategy;
    }

    /** Returns the persisted effective strategy mode restored from a continuation, if any. */
    OutputStrategyMode restoredStrategy() {
        return restoredStrategy;
    }

    /** Records the selected or degraded structured-output strategy for subsequent requests. */
    void setStructuredStrategy(StructuredOutputStrategy strategy) {
        structuredStrategy = Objects.requireNonNull(strategy, "strategy");
    }

    /** Returns whether the single AUTO native-to-tool-fallback degradation was already consumed. */
    boolean nativeFallbackUsed() {
        return nativeFallbackUsed;
    }

    /** Marks the single AUTO native-to-tool-fallback degradation as consumed. */
    void markNativeFallbackUsed() {
        nativeFallbackUsed = true;
    }

    /** Returns the validated structured value accepted for this run. */
    Object structuredValue() {
        return structuredValue;
    }

    /** Returns the strategy mode that produced the accepted structured value. */
    OutputStrategyMode strategyUsed() {
        return strategyUsed;
    }

    /** Returns whether this execution has already requested whole-run completion. */
    boolean runCompleteRequested() {
        return runCompleteRequested;
    }

    /** Marks that the outer loop must complete immediately without draining follow-ups. */
    void requestRunComplete() {
        runCompleteRequested = true;
    }

    /** Computes accumulated active duration excluding any approval wait between segments. */
    Duration activeDuration() {
        Instant now = run.session().runtime().clock().instant();
        Duration elapsed = Duration.between(segmentStartedAt, now);
        if (elapsed.isNegative()) {
            elapsed = Duration.ZERO;
        }
        return priorActiveDuration.plus(elapsed);
    }

    /** Creates the next immutable run context snapshot with current accounting. */
    RunContext context(int turnIndex, io.github.kongweiguang.ja.ai.domain.model.ModelRef model) {
        return new RunContext(
                run.sessionId(),
                run.runId(),
                turnIndex,
                model,
                thinkingLevel,
                totalUsage);
    }

    /**
     * Reads a pending queue snapshot through its underlying thread-safe queue because the frozen
     * domain wrappers expose only mutation/drain helpers while the delegate owns snapshot/restore.
     */
    static List<UserMessage> snapshotQueue(Object queue) {
        return pendingDelegate(queue).snapshot();
    }

    /** Restores pending messages through the underlying thread-safe queue without reordering. */
    static void restoreQueue(Object queue, List<UserMessage> messages) {
        pendingDelegate(queue).restore(messages);
    }

    /** Resolves the private delegate holding the thread-safe pending message queue. */
    private static PendingMessageQueue pendingDelegate(Object queue) {
        Objects.requireNonNull(queue, "queue");
        try {
            Field field = queue.getClass().getDeclaredField("delegate");
            field.setAccessible(true);
            return (PendingMessageQueue) field.get(queue);
        } catch (ReflectiveOperationException error) {
            throw JaException.internalError(
                    "Unable to access pending message queue snapshot",
                    error);
        }
    }

    /** Returns the last assistant message in encounter order, or null when absent. */
    private static AssistantMessage latestAssistant(List<Message> messages) {
        AssistantMessage latest = null;
        for (Message message : messages) {
            if (message instanceof AssistantMessage assistant) {
                latest = assistant;
            }
        }
        return latest;
    }
}
