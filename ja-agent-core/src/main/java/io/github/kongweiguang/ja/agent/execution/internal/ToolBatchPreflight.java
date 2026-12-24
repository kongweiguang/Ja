/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.output.StructuredOutputJson;
import io.github.kongweiguang.ja.agent.suspension.AskUserTool;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.suspension.InputRequest;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionRequest;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.JsonSchemaValidator;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Side-effect-free single-pass preflight evaluator that freezes every tool call of an assistant
 * turn into {@link ToolIntent} ledger rows and an optional unified {@link SuspensionBatch}.
 *
 * <p>Preflight evaluates every call in original assistant order without short-circuiting on earlier
 * suspension requests, ensuring a later explicit deny or invalid transform always takes precedence
 * over an earlier approval or input request. Zero tool side effects run during this phase.
 *
 * @author kongweiguang
 */
public final class ToolBatchPreflight {
    /** Reserved built-in tool name recognized when the caller delegates child-wait creation. */
    public static final String WAIT_SUBTASKS_TOOL = "wait_subtasks";
    private static final String ABORTED_MESSAGE = "Operation aborted";
    private static final String PREFLIGHT_ACTOR = "preflight";
    private static final int MAX_ERROR_CHARS = 4_096;

    private final JsonSchemaValidator schemaValidator;
    private final ApprovalPolicy approvalPolicy;
    private final List<ToolGuardrail> guardrails;
    private final List<AgentMiddleware> middlewares;
    private final Clock clock;
    private final BiFunction<RunKey, ToolCall, Optional<ChildWaitRequest>> childWaitResolver;

    /**
     * Creates a preflight evaluator with default approval policy, UTC clock, and no child-wait
     * delegation.
     */
    public ToolBatchPreflight(
            JsonSchemaValidator schemaValidator,
            List<ToolGuardrail> guardrails,
            List<AgentMiddleware> middlewares) {
        this(
                schemaValidator,
                ApprovalPolicy.defaults(),
                guardrails,
                middlewares,
                Clock.systemUTC(),
                (runKey, call) -> Optional.empty());
    }

    /** Creates a preflight evaluator with all policy, clock, and child-wait ports explicit. */
    public ToolBatchPreflight(
            JsonSchemaValidator schemaValidator,
            ApprovalPolicy approvalPolicy,
            List<ToolGuardrail> guardrails,
            List<AgentMiddleware> middlewares,
            Clock clock,
            Function<ToolCall, Optional<ChildWaitRequest>> childWaitResolver) {
        this(
                schemaValidator,
                approvalPolicy,
                guardrails,
                middlewares,
                clock,
                childWaitResolver == null
                        ? (runKey, call) -> Optional.empty()
                        : (runKey, call) -> childWaitResolver.apply(call));
    }

    /**
     * Creates a preflight evaluator whose child-wait resolver receives both the owning parent
     * {@link RunKey} and the validated {@link ToolCall} so ownership and current child states can
     * be checked before parking the parent run.
     */
    public static ToolBatchPreflight withScopedChildWait(
            JsonSchemaValidator schemaValidator,
            ApprovalPolicy approvalPolicy,
            List<ToolGuardrail> guardrails,
            List<AgentMiddleware> middlewares,
            Clock clock,
            BiFunction<RunKey, ToolCall, Optional<ChildWaitRequest>> childWaitResolver) {
        return new ToolBatchPreflight(
                schemaValidator, approvalPolicy, guardrails, middlewares, clock, childWaitResolver);
    }

    /** Private canonical constructor backing both unscoped and parent-scoped resolvers. */
    private ToolBatchPreflight(
            JsonSchemaValidator schemaValidator,
            ApprovalPolicy approvalPolicy,
            List<ToolGuardrail> guardrails,
            List<AgentMiddleware> middlewares,
            Clock clock,
            BiFunction<RunKey, ToolCall, Optional<ChildWaitRequest>> childWaitResolver) {
        this.schemaValidator = Objects.requireNonNull(schemaValidator, "schemaValidator");
        this.approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        this.guardrails = List.copyOf(Objects.requireNonNull(guardrails, "guardrails"));
        this.middlewares = List.copyOf(Objects.requireNonNull(middlewares, "middlewares"));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.childWaitResolver = childWaitResolver == null
                ? (runKey, call) -> Optional.empty()
                : childWaitResolver;
    }

    /**
     * Freezes one assistant tool batch using a newly generated batch identifier.
     *
     * @param runKey tenant-scoped run identity
     * @param profile frozen run profile snapshot enforcing the top-level tool access ceiling
     * @param tools immutable tool catalog snapshot visible to this run
     * @param assistant assistant message whose tool calls will be frozen
     * @param cancellation cooperative cancellation token
     * @return immutable preflight plan containing intents and optional suspension batch
     */
    public PreparedToolBatch prepare(
            RunKey runKey,
            RunProfileSnapshot profile,
            ToolCatalog tools,
            AssistantMessage assistant,
            CancellationToken cancellation) {
        String batchId = "batch-" + UUID.randomUUID();
        return prepare(runKey, profile, tools, assistant, batchId, cancellation);
    }

    /** Freezes a generated-id batch using the supplied per-run approval policy. */
    public PreparedToolBatch prepare(
            RunKey runKey,
            RunProfileSnapshot profile,
            ToolCatalog tools,
            AssistantMessage assistant,
            CancellationToken cancellation,
            ApprovalPolicy effectiveApprovalPolicy) {
        String batchId = "batch-" + UUID.randomUUID();
        return prepare(
                runKey,
                profile,
                tools,
                assistant,
                batchId,
                null,
                cancellation,
                effectiveApprovalPolicy);
    }

    /**
     * Freezes one assistant tool batch under the supplied {@code batchId} without executing any
     * tool code.
     *
     * @param runKey tenant-scoped run identity
     * @param profile frozen run profile snapshot enforcing the top-level tool access ceiling
     * @param tools immutable tool catalog snapshot visible to this run
     * @param assistant assistant message whose tool calls will be frozen
     * @param batchId stable batch identity shared by generated intents and suspensions
     * @param cancellation cooperative cancellation token
     * @return immutable preflight plan containing intents and optional suspension batch
     */
    public PreparedToolBatch prepare(
            RunKey runKey,
            RunProfileSnapshot profile,
            ToolCatalog tools,
            AssistantMessage assistant,
            String batchId,
            CancellationToken cancellation) {
        return prepare(runKey, profile, tools, assistant, batchId, null, cancellation);
    }

    /** Freezes a named batch using the supplied per-run approval policy. */
    public PreparedToolBatch prepare(
            RunKey runKey,
            RunProfileSnapshot profile,
            ToolCatalog tools,
            AssistantMessage assistant,
            String batchId,
            CancellationToken cancellation,
            ApprovalPolicy effectiveApprovalPolicy) {
        return prepare(
                runKey,
                profile,
                tools,
                assistant,
                batchId,
                null,
                cancellation,
                effectiveApprovalPolicy);
    }

    /**
     * Freezes one assistant tool batch under the supplied {@code batchId} and optional frozen
     * per-turn tool allowlist without executing any tool code.
     *
     * @param runKey tenant-scoped run identity
     * @param profile frozen run profile snapshot enforcing the top-level tool access ceiling
     * @param tools immutable tool catalog snapshot visible to this run
     * @param assistant assistant message whose tool calls will be frozen
     * @param batchId stable batch identity shared by generated intents and suspensions
     * @param allowedTurnTools frozen turn-plan tool allowlist, or {@code null} when unrestricted
     * @param cancellation cooperative cancellation token
     * @return immutable preflight plan containing intents and optional suspension batch
     */
    public PreparedToolBatch prepare(
            RunKey runKey,
            RunProfileSnapshot profile,
            ToolCatalog tools,
            AssistantMessage assistant,
            String batchId,
            Set<String> allowedTurnTools,
            CancellationToken cancellation) {
        return prepare(
                runKey,
                profile,
                tools,
                assistant,
                batchId,
                allowedTurnTools,
                cancellation,
                approvalPolicy);
    }

    /**
     * Freezes one batch with a per-run approval policy while retaining the shared evaluator.
     *
     * <p>The policy is an invocation argument, not mutable evaluator state, so concurrent runs
     * cannot leak approval revisions, timeouts, or projectors into one another.
     */
    public PreparedToolBatch prepare(
            RunKey runKey,
            RunProfileSnapshot profile,
            ToolCatalog tools,
            AssistantMessage assistant,
            String batchId,
            Set<String> allowedTurnTools,
            CancellationToken cancellation,
            ApprovalPolicy effectiveApprovalPolicy) {
        ApprovalPolicy approvalPolicy = effectiveApprovalPolicy == null
                ? this.approvalPolicy
                : effectiveApprovalPolicy;
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(profile, "profile");
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(assistant, "assistant");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(cancellation, "cancellation");
        if (batchId.isBlank()) {
            throw JaException.invalidArgument("batchId cannot be blank");
        }
        Instant now = clock.instant();
        List<ToolCall> toolCalls = assistant.toolCalls();
        List<ToolIntent> intents = new ArrayList<>(toolCalls.size());
        List<SuspensionItem> suspensionItems = new ArrayList<>();
        for (int callIndex = 0; callIndex < toolCalls.size(); callIndex++) {
            ToolCall call = toolCalls.get(callIndex);
            PreparedCall prepared = preflightCall(
                    runKey,
                    profile,
                    tools,
                    allowedTurnTools,
                    batchId,
                    callIndex,
                    call,
                    suspensionItems.size(),
                    now,
                    cancellation,
                    approvalPolicy);
            intents.add(prepared.intent());
            if (prepared.suspensionItem() != null) {
                suspensionItems.add(prepared.suspensionItem());
            }
        }
        Optional<SuspensionBatch> suspensionBatch = suspensionItems.isEmpty()
                ? Optional.empty()
                : Optional.of(new SuspensionBatch(
                        batchId,
                        runKey,
                        0L,
                        SuspensionState.OPEN,
                        suspensionItems,
                        now,
                        null));
        return new PreparedToolBatch(
                batchId, intents, suspensionBatch, approvalPolicy.policyRevision());
    }

    /**
     * Computes the deterministic business idempotency key preserved across safe replays and owner
     * handoffs.
     */
    public static String computeExecutionKey(
            RunKey runKey, String batchId, int callIndex, String toolCallId) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(toolCallId, "toolCallId");
        String material = runKey.tenantId()
                + "|"
                + runKey.userId()
                + "|"
                + runKey.sessionId()
                + "|"
                + runKey.runId()
                + "|"
                + batchId
                + "|"
                + callIndex
                + "|"
                + toolCallId;
        return sha256Hex(material);
    }

    /**
     * Computes the deterministic SHA-256 fingerprint over tool name, authoritative
     * {@link ToolOrigin} (including MCP server id and remote tool name), canonical parameter schema,
     * replay policy, read-only flag, effective approval requirement, approval policy revision, and
     * environment fingerprint.
     */
    public static String computeToolFingerprint(AgentTool tool, ApprovalPolicy policy) {
        Objects.requireNonNull(tool, "tool");
        Objects.requireNonNull(policy, "policy");
        return computeToolFingerprint(tool, policy.requiresApproval(tool), policy.policyRevision());
    }

    /** Computes the deterministic tool fingerprint using the tool's own approval flag. */
    public static String computeToolFingerprint(AgentTool tool) {
        Objects.requireNonNull(tool, "tool");
        return computeToolFingerprint(tool, tool.flags().requiresApproval(), null);
    }

    /** Shared canonical fingerprint calculation used by both preflight and execution checks. */
    private static String computeToolFingerprint(
            AgentTool tool, boolean requiresApproval, String policyRevision) {
        ToolDefinition definition = Objects.requireNonNull(tool.definition(), "tool.definition");
        ToolFlags flags = Objects.requireNonNull(tool.flags(), "tool.flags");
        ToolOrigin origin = Objects.requireNonNull(tool.origin(), "tool.origin");
        String schemaJson = StructuredOutputJson.canonical(definition.parameters());
        String envFingerprint = tool.environmentFingerprint();
        String normalizedEnv = envFingerprint == null ? "" : envFingerprint;
        String normalizedPolicy = policyRevision == null ? "" : policyRevision;
        String material = definition.name()
                + "|origin:" + origin.canonicalKey()
                + "|"
                + schemaJson
                + "|"
                + flags.replayPolicy().name()
                + "|"
                + flags.readOnly()
                + "|"
                + requiresApproval
                + (normalizedPolicy.isEmpty() ? "" : "|policy:" + normalizedPolicy)
                + (normalizedEnv.isEmpty() ? "" : "|env:" + normalizedEnv);
        return sha256Hex(material);
    }

    /** Evaluates one call through ceilings, lookup, schema, guardrails, middleware, and suspension. */
    private PreparedCall preflightCall(
            RunKey runKey,
            RunProfileSnapshot profile,
            ToolCatalog tools,
            Set<String> allowedTurnTools,
            String batchId,
            int callIndex,
            ToolCall call,
            int nextSuspensionOrdinal,
            Instant now,
            CancellationToken cancellation,
            ApprovalPolicy approvalPolicy) {
        String executionKey = computeExecutionKey(runKey, batchId, callIndex, call.id());
        if (cancellation.isCancelled()) {
            return resolved(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    call.arguments(),
                    fallbackFingerprint(call.name()),
                    ReplayPolicy.NEVER,
                    executionKey,
                    ToolIntentState.CANCELLED,
                    ABORTED_MESSAGE,
                    now,
                    ToolOrigin.local());
        }
        AgentTool tool = resolveTool(tools, call.name());
        if (tool == null) {
            if (!profile.isToolAllowed(call.name())) {
                String message = safeError(
                        "Tool '" + call.name() + "' is not allowed by profile '"
                                + profile.profileId() + "'");
                return resolved(
                        runKey,
                        batchId,
                        callIndex,
                        call,
                        call.arguments(),
                        fallbackFingerprint(call.name()),
                        ReplayPolicy.NEVER,
                        executionKey,
                        ToolIntentState.REJECTED,
                        message,
                        now,
                        ToolOrigin.local());
            }
            if (allowedTurnTools != null && !allowedTurnTools.contains(call.name())) {
                String message = safeError(
                        "Tool '" + call.name() + "' is not allowed by the current turn plan");
                return resolved(
                        runKey,
                        batchId,
                        callIndex,
                        call,
                        call.arguments(),
                        fallbackFingerprint(call.name()),
                        ReplayPolicy.NEVER,
                        executionKey,
                        ToolIntentState.REJECTED,
                        message,
                        now,
                        ToolOrigin.local());
            }
            if (WAIT_SUBTASKS_TOOL.equals(call.name())) {
                if (approvalPolicy.requiresApproval(call.name())) {
                    return resolved(
                            runKey,
                            batchId,
                            callIndex,
                            call,
                            call.arguments(),
                            fallbackFingerprint(call.name()),
                            ReplayPolicy.NEVER,
                            executionKey,
                            ToolIntentState.REJECTED,
                            safeError("Tool '" + call.name()
                                    + "' requires explicit approval and cannot be bypassed by "
                                    + "built-in suspension tool '" + call.name() + "'"),
                            now,
                            ToolOrigin.local());
                }
                Optional<ChildWaitRequest> delegated = childWaitResolver.apply(runKey, call);
                if (delegated.isPresent()) {
                    ChildWaitRequest waitRequest = delegated.get();
                    ToolIntent intent = preparedIntent(
                            runKey,
                            batchId,
                            callIndex,
                            call,
                            call.arguments(),
                            fallbackFingerprint(call.name()),
                            ReplayPolicy.SAFE,
                            executionKey,
                            now,
                            ToolOrigin.local());
                    SuspensionItem item = pendingItem(
                            batchId,
                            nextSuspensionOrdinal,
                            intent.intentId(),
                            waitRequest,
                            waitRequest.waitUntil());
                    return new PreparedCall(intent, item);
                }
            }
            return resolved(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    call.arguments(),
                    fallbackFingerprint(call.name()),
                    ReplayPolicy.NEVER,
                    executionKey,
                    ToolIntentState.FAILED,
                    safeError("Unknown tool: " + call.name()),
                    now,
                    ToolOrigin.local());
        }
        ToolOrigin origin = Objects.requireNonNull(tool.origin(), "tool.origin");
        if (!profile.permits(tool)) {
            String message = safeError(
                    "Tool '" + call.name() + "' is not allowed by profile '"
                            + profile.profileId() + "'");
            return resolved(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    call.arguments(),
                    computeToolFingerprint(tool, approvalPolicy),
                    ReplayPolicy.NEVER,
                    executionKey,
                    ToolIntentState.REJECTED,
                    message,
                    now,
                    origin);
        }
        if (allowedTurnTools != null && !allowedTurnTools.contains(call.name())) {
            String message = safeError(
                    "Tool '" + call.name() + "' is not allowed by the current turn plan");
            return resolved(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    call.arguments(),
                    computeToolFingerprint(tool, approvalPolicy),
                    ReplayPolicy.NEVER,
                    executionKey,
                    ToolIntentState.REJECTED,
                    message,
                    now,
                    origin);
        }
        String fingerprint = computeToolFingerprint(tool, approvalPolicy);
        ReplayPolicy replayPolicy = tool.flags().replayPolicy();
        if (call.hasArgumentsError()) {
            return resolved(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    call.arguments(),
                    fingerprint,
                    replayPolicy,
                    executionKey,
                    ToolIntentState.FAILED,
                    safeError("Invalid tool arguments: " + call.argumentsError()),
                    now,
                    origin);
        }
        CallState state = new CallState(call.arguments());
        ToolCallContext callContext = new ToolCallContext(
                runKey.sessionKey(),
                runKey,
                call.id(),
                executionKey,
                0,
                cancellation,
                ToolUpdateSink.noop());
        try {
            List<String> initialErrors = validate(tool, state.arguments);
            if (!initialErrors.isEmpty()) {
                return resolved(
                        runKey,
                        batchId,
                        callIndex,
                        call,
                        state.arguments,
                        fingerprint,
                        replayPolicy,
                        executionKey,
                        ToolIntentState.FAILED,
                        safeError("Tool arguments failed Schema validation: "
                                + String.join("; ", initialErrors)),
                        now,
                        origin);
            }
            for (ToolGuardrail guardrail : guardrails) {
                applyDecision(tool, state, guardrail.evaluate(callContext, tool, state.arguments));
                if (state.terminalState != null) {
                    return resolved(
                            runKey,
                            batchId,
                            callIndex,
                            call,
                            state.arguments,
                            fingerprint,
                            replayPolicy,
                            executionKey,
                            state.terminalState,
                            state.terminalMessage,
                            now,
                            origin);
                }
            }
            for (AgentMiddleware middleware : middlewares) {
                applyDecision(tool, state, middleware.beforeToolCall(callContext, tool, state.arguments));
                if (state.terminalState != null) {
                    return resolved(
                            runKey,
                            batchId,
                            callIndex,
                            call,
                            state.arguments,
                            fingerprint,
                            replayPolicy,
                            executionKey,
                            state.terminalState,
                            state.terminalMessage,
                            now,
                            origin);
                }
            }
            List<String> finalErrors = validate(tool, state.arguments);
            if (!finalErrors.isEmpty()) {
                return resolved(
                        runKey,
                        batchId,
                        callIndex,
                        call,
                        state.arguments,
                        fingerprint,
                        replayPolicy,
                        executionKey,
                        ToolIntentState.FAILED,
                        safeError("Tool arguments failed Schema validation: "
                                + String.join("; ", finalErrors)),
                        now,
                        origin);
            }
            return buildPreparedOutcome(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    tool,
                    callContext,
                    state,
                    fingerprint,
                    replayPolicy,
                    executionKey,
                    nextSuspensionOrdinal,
                    now,
                    origin,
                    approvalPolicy);
        } catch (RuntimeException error) {
            return resolved(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    state.arguments,
                    fingerprint,
                    replayPolicy,
                    executionKey,
                    ToolIntentState.FAILED,
                    safeError("Tool preflight failed: " + safeMessage(error)),
                    now,
                    origin);
        }
    }

    /** Produces either an executable intent or a suspended intent for a validated call. */
    private PreparedCall buildPreparedOutcome(
            RunKey runKey,
            String batchId,
            int callIndex,
            ToolCall call,
            AgentTool tool,
            ToolCallContext callContext,
            CallState state,
            String fingerprint,
            ReplayPolicy replayPolicy,
            String executionKey,
            int nextSuspensionOrdinal,
            Instant now,
            ToolOrigin origin,
            ApprovalPolicy approvalPolicy) {
        boolean policyApproval = approvalPolicy.requiresApproval(tool);
        if ((policyApproval || state.askApproval != null)
                && (state.askInput != null
                        || AskUserTool.TOOL_NAME.equals(call.name())
                        || WAIT_SUBTASKS_TOOL.equals(call.name()))) {
            String bypassSource = state.askInput != null
                    ? "AskInput"
                    : "built-in suspension tool '" + call.name() + "'";
            return resolved(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    state.arguments,
                    fingerprint,
                    replayPolicy,
                    executionKey,
                    ToolIntentState.REJECTED,
                    safeError("Tool '" + call.name()
                            + "' requires explicit approval and cannot be bypassed by "
                            + bypassSource),
                    now,
                    origin);
        }
        if (AskUserTool.TOOL_NAME.equals(call.name())) {
            InputRequest request;
            try {
                request = AskUserTool.parseRequest(state.arguments, schemaValidator);
            } catch (RuntimeException error) {
                return resolved(
                        runKey,
                        batchId,
                        callIndex,
                        call,
                        state.arguments,
                        fingerprint,
                        replayPolicy,
                        executionKey,
                        ToolIntentState.FAILED,
                        safeError(safeMessage(error)),
                        now,
                        origin);
            }
            ToolIntent intent = preparedIntent(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    state.arguments,
                    fingerprint,
                    replayPolicy,
                    executionKey,
                    now,
                    origin);
            SuspensionItem item = pendingItem(
                    batchId,
                    nextSuspensionOrdinal,
                    intent.intentId(),
                    request,
                    now.plus(approvalPolicy.timeout()));
            return new PreparedCall(intent, item);
        }
        if (WAIT_SUBTASKS_TOOL.equals(call.name())) {
            ToolCall effectiveCall = new ToolCall(call.id(), call.name(), state.arguments, null);
            Optional<ChildWaitRequest> delegated = childWaitResolver.apply(runKey, effectiveCall);
            if (delegated.isPresent()) {
                ChildWaitRequest waitRequest = delegated.get();
                ToolIntent intent = preparedIntent(
                        runKey,
                        batchId,
                        callIndex,
                        call,
                        state.arguments,
                        fingerprint,
                        replayPolicy,
                        executionKey,
                        now,
                        origin);
                SuspensionItem item = pendingItem(
                        batchId,
                        nextSuspensionOrdinal,
                        intent.intentId(),
                        waitRequest,
                        waitRequest.waitUntil());
                return new PreparedCall(intent, item);
            }
        }
        if (state.askInput != null) {
            InputRequest inputRequest = new InputRequest(
                    state.askInput.title(), state.askInput.description(), state.askInput.schema());
            ToolIntent intent = preparedIntent(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    state.arguments,
                    fingerprint,
                    replayPolicy,
                    executionKey,
                    now,
                    origin);
            SuspensionItem item = pendingItem(
                    batchId,
                    nextSuspensionOrdinal,
                    intent.intentId(),
                    inputRequest,
                    now.plus(approvalPolicy.timeout()));
            return new PreparedCall(intent, item);
        }
        if (state.askApproval != null || policyApproval) {
            String reason = state.askApproval != null
                    ? state.askApproval.reason()
                    : "Tool '" + tool.definition().name() + "' requires explicit approval";
            // Projection is a mandatory redaction floor. Guardrails may explain why approval
            // is needed, but their raw argument summary must never replace the safe projection.
            JsonObject summary = approvalPolicy
                    .argumentProjector()
                    .project(callContext, tool, state.arguments);
            ApprovalRequest approvalRequest =
                    new ApprovalRequest(call.id(), call.name(), summary, reason);
            ToolIntent intent = preparedIntent(
                    runKey,
                    batchId,
                    callIndex,
                    call,
                    state.arguments,
                    fingerprint,
                    replayPolicy,
                    executionKey,
                    now,
                    origin);
            Instant expiresAt = now.plus(approvalPolicy.timeoutFor(tool.definition().name()));
            SuspensionItem item = pendingItem(
                    batchId, nextSuspensionOrdinal, intent.intentId(), approvalRequest, expiresAt);
            return new PreparedCall(intent, item);
        }
        ToolIntent intent = preparedIntent(
                runKey,
                batchId,
                callIndex,
                call,
                state.arguments,
                fingerprint,
                replayPolicy,
                executionKey,
                now,
                origin);
        return new PreparedCall(intent, null);
    }

    /** Applies one sealed guardrail or middleware decision without short-circuiting asks. */
    private void applyDecision(AgentTool tool, CallState state, GuardrailDecision decision) {
        Objects.requireNonNull(decision, "guardrail decision");
        switch (decision) {
            case GuardrailDecision.Allow ignored -> {
                // Evaluation continues unchanged.
            }
            case GuardrailDecision.Deny deny -> {
                state.terminalState = ToolIntentState.REJECTED;
                state.terminalMessage = safeError(deny.reason());
            }
            case GuardrailDecision.Transform transform -> {
                state.arguments = transform.arguments();
                List<String> errors = validate(tool, state.arguments);
                if (!errors.isEmpty()) {
                    state.terminalState = ToolIntentState.FAILED;
                    state.terminalMessage = safeError(
                            "Transformed tool arguments failed Schema validation: "
                                    + String.join("; ", errors));
                }
            }
            case GuardrailDecision.AskApproval ask -> {
                if (state.askApproval == null) {
                    state.askApproval = ask;
                }
            }
            case GuardrailDecision.AskInput ask -> {
                List<String> schemaErrors =
                        AskUserTool.validateInputSchema(ask.schema(), schemaValidator);
                if (!schemaErrors.isEmpty()) {
                    state.terminalState = ToolIntentState.FAILED;
                    state.terminalMessage = safeError(
                            "Invalid user-input schema from guardrail: "
                                    + String.join("; ", schemaErrors));
                    return;
                }
                if (state.askInput == null) {
                    state.askInput = ask;
                }
            }
            default -> throw JaException.internalError(
                    "Unsupported GuardrailDecision: " + decision.getClass().getName(), null);
        }
    }

    /** Resolves registered tools and falls back to built-in {@code ask_user} when permitted. */
    private static AgentTool resolveTool(ToolCatalog tools, String name) {
        Optional<AgentTool> registered = tools.find(name);
        if (registered.isPresent()) {
            return registered.get();
        }
        if (AskUserTool.TOOL_NAME.equals(name)) {
            return AskUserTool.instance();
        }
        return null;
    }

    /** Validates arguments against a tool's parameter schema using the configured port. */
    private List<String> validate(AgentTool tool, JsonObject arguments) {
        List<String> errors =
                schemaValidator.validate(tool.definition().parameters(), arguments);
        return errors == null
                ? List.of("Schema validator returned no validation result")
                : errors;
    }

    /** Creates one frozen {@link ToolIntentState#PREPARED} ledger row. */
    private static ToolIntent preparedIntent(
            RunKey runKey,
            String batchId,
            int callIndex,
            ToolCall call,
            JsonObject arguments,
            String fingerprint,
            ReplayPolicy replayPolicy,
            String executionKey,
            Instant now,
            ToolOrigin origin) {
        return new ToolIntent(
                runKey,
                batchId,
                callIndex,
                call.id(),
                call.name(),
                arguments,
                fingerprint,
                replayPolicy,
                executionKey,
                ToolIntentState.PREPARED,
                0,
                0L,
                null,
                null,
                null,
                now,
                origin);
    }

    /** Creates one already-closed preflight {@link ToolIntent} carrying its safe error result. */
    private static PreparedCall resolved(
            RunKey runKey,
            String batchId,
            int callIndex,
            ToolCall call,
            JsonObject arguments,
            String fingerprint,
            ReplayPolicy replayPolicy,
            String executionKey,
            ToolIntentState state,
            String message,
            Instant now,
            ToolOrigin origin) {
        ToolResult errorResult = ToolResult.error(message);
        ToolIntent intent = new ToolIntent(
                runKey,
                batchId,
                callIndex,
                call.id(),
                call.name(),
                arguments,
                fingerprint,
                replayPolicy,
                executionKey,
                state,
                0,
                0L,
                errorResult,
                PREFLIGHT_ACTOR,
                message,
                now,
                origin);
        return new PreparedCall(intent, null);
    }

    /** Creates a pending suspension item correlated to its owning frozen tool intent. */
    private static SuspensionItem pendingItem(
            String batchId,
            int ordinal,
            String intentId,
            SuspensionRequest request,
            Instant expiresAt) {
        return new SuspensionItem(
                batchId + ":s" + ordinal,
                ordinal,
                intentId,
                request,
                expiresAt,
                ItemState.PENDING,
                null,
                null,
                null,
                null);
    }

    /** Builds a deterministic placeholder fingerprint when no tool definition exists. */
    private static String fallbackFingerprint(String toolName) {
        return sha256Hex(
                toolName + "|origin:" + ToolOrigin.local().canonicalKey() + "|{}|NEVER|false|false");
    }

    /** Computes a lowercase hexadecimal SHA-256 digest over UTF-8 text. */
    private static String sha256Hex(String material) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /** Extracts a bounded sanitized message from an unexpected preflight exception. */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return safeError(message);
    }

    /** Redacts and truncates diagnostic strings before entering tool results or intents. */
    private static String safeError(String message) {
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_CHARS);
    }

    /** Mutable per-call preflight accumulator confined to the single preflight pass. */
    private static final class CallState {
        private JsonObject arguments;
        private ToolIntentState terminalState;
        private String terminalMessage;
        private GuardrailDecision.AskApproval askApproval;
        private GuardrailDecision.AskInput askInput;

        private CallState(JsonObject arguments) {
            this.arguments = arguments;
        }
    }

    /** Per-call pair of a frozen intent and an optional suspension item. */
    private record PreparedCall(ToolIntent intent, SuspensionItem suspensionItem) {
    }
}
