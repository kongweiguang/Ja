/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.domain.json.JsonNull;
import io.github.kongweiguang.ja.ai.domain.json.JsonNumber;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Side-effect-free preflight that freezes every call of an assistant tool batch before execution.
 *
 * <p>Preflight evaluates every tool call in original order, never short-circuiting on an approval
 * request, so a later explicit deny or invalid transform still wins over an earlier {@code Ask}.
 * No execution events are emitted and no tool code runs here; execution duration can therefore
 * never include approval waiting time.
 *
 * @author kongweiguang
 */
final class ToolBatchPreflight {
    private static final int MAX_ERROR_CHARS = 4_096;
    private static final String ABORTED_MESSAGE = "Operation aborted";

    private final AgentRuntime runtime;
    private final ApprovalPolicy approvalPolicy;
    private final Clock clock;

    /** Creates a preflight evaluator using the default approval policy and system UTC clock. */
    ToolBatchPreflight(AgentRuntime runtime) {
        this(runtime, ApprovalPolicy.defaults(), Clock.systemUTC());
    }

    /** Creates a preflight evaluator with an explicit approval policy and deterministic clock. */
    ToolBatchPreflight(AgentRuntime runtime, ApprovalPolicy approvalPolicy, Clock clock) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Freezes one complete tool batch without executing tools or emitting execution events.
     *
     * @param sessionKey owning tenant-scoped session identity
     * @param context immutable run context
     * @param assistant assistant message containing the calls to freeze
     * @param expectedSessionVersion committed session version bound to new approval requests
     * @param expectedTipEntryId committed session tip bound to new approval requests
     * @param cancellation cooperative cancellation token
     * @return immutable batch plan in exact original call order
     */
    PreparedToolBatch prepare(
            SessionKey sessionKey,
            RunContext context,
            AssistantMessage assistant,
            long expectedSessionVersion,
            String expectedTipEntryId,
            CancellationToken cancellation) {
        return prepare(
                sessionKey,
                context,
                assistant,
                expectedSessionVersion,
                expectedTipEntryId,
                cancellation,
                0,
                false);
    }

    /**
     * Freezes one complete tool batch with the supplied sub-run depth so disallowed child tools
     * become immediate locked errors before any approval or execution can happen.
     *
     * @param allowSyntheticStructuredTool whether the synthetic structured-output tool is active
     *     for this run so it is not rejected by the child allowlist before structured extraction
     */
    PreparedToolBatch prepare(
            SessionKey sessionKey,
            RunContext context,
            AssistantMessage assistant,
            long expectedSessionVersion,
            String expectedTipEntryId,
            CancellationToken cancellation,
            int subRunDepth,
            boolean allowSyntheticStructuredTool) {
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(assistant, "assistant");
        Objects.requireNonNull(cancellation, "cancellation");
        String batchId = "batch-" + UUID.randomUUID();
        List<FrozenToolCall> frozenCalls = new ArrayList<>();
        List<ApprovalRequest> approvals = new ArrayList<>();
        List<ToolCall> toolCalls = assistant.toolCalls();
        for (int callIndex = 0; callIndex < toolCalls.size(); callIndex++) {
            ToolCall call = toolCalls.get(callIndex);
            ToolCallContext callContext = toolCallContext(sessionKey, context, call);
            PreparedCall preparedCall = preflightCall(
                    batchId,
                    callIndex,
                    callContext,
                    context,
                    call,
                    expectedSessionVersion,
                    expectedTipEntryId,
                    cancellation,
                    subRunDepth,
                    allowSyntheticStructuredTool);
            frozenCalls.add(preparedCall.frozenCall());
            if (preparedCall.approval() != null) {
                approvals.add(preparedCall.approval());
            }
        }
        return new PreparedToolBatch(batchId, frozenCalls, approvals, approvalPolicy.policyRevision());
    }

    /** Runs the fixed preflight order for one call and returns its frozen plan and optional request. */
    private PreparedCall preflightCall(
            String batchId,
            int callIndex,
            ToolCallContext callContext,
            RunContext context,
            ToolCall call,
            long expectedSessionVersion,
            String expectedTipEntryId,
            CancellationToken cancellation,
            int subRunDepth,
            boolean allowSyntheticStructuredTool) {
        if (cancellation.isCancelled()) {
            return immediate(
                    callIndex,
                    call,
                    call.arguments(),
                    ToolResult.error(ABORTED_MESSAGE),
                    null,
                    null);
        }
        // P0-01: A child run may never execute a tool excluded by its sub-run allowlist, even if
        // the provider hallucinates the call; mark it as a locked error before any approval check.
        if (subRunDepth > 0
                && !runtime.isToolAllowedForDepth(call.name(), subRunDepth)
                && !(allowSyntheticStructuredTool
                        && io.github.kongweiguang.ja.agent.application.output.ToolFallbackStrategy
                                .isSyntheticTool(call.name()))) {
            return immediate(
                    callIndex,
                    call,
                    call.arguments(),
                    ToolResult.error(safeError(
                            "Tool '" + call.name() + "' is not allowed for this sub-run")),
                    null,
                    null);
        }
        Optional<AgentTool> foundTool = runtime.tools().find(call.name());
        if (foundTool.isEmpty()) {
            return immediate(
                    callIndex,
                    call,
                    call.arguments(),
                    ToolResult.error(safeError("Unknown tool: " + call.name())),
                    null,
                    null);
        }
        AgentTool tool = foundTool.get();
        if (call.hasArgumentsError()) {
            return immediate(
                    callIndex,
                    call,
                    call.arguments(),
                    ToolResult.error(safeError("Invalid tool arguments: " + call.argumentsError())),
                    null,
                    null);
        }
        CallState state = new CallState(call.arguments());
        try {
            List<String> errors = validate(tool, state.arguments);
            if (!errors.isEmpty()) {
                return immediate(
                        callIndex,
                        call,
                        state.arguments,
                        ToolResult.error(safeError(
                                "Tool arguments failed Schema validation: " + String.join("; ", errors))),
                        null,
                        null);
            }
            for (ToolGuardrail guardrail : runtime.guardrails()) {
                applyDecision(tool, state, guardrail.evaluate(callContext, tool, state.arguments));
                if (state.error != null) {
                    return immediate(
                            callIndex, call, state.arguments, state.error, null, null);
                }
            }
            for (AgentMiddleware middleware : runtime.middlewares()) {
                applyDecision(tool, state, middleware.beforeToolCall(callContext, tool, state.arguments));
                if (state.error != null) {
                    return immediate(
                            callIndex, call, state.arguments, state.error, null, null);
                }
            }
            if (tool.flags().requiresApproval()) {
                state.askRequested = true;
                if (state.askReason == null || state.askReason.isBlank()) {
                    state.askReason = "Tool '" + tool.definition().name() + "' requires explicit approval";
                }
            }
            List<String> finalErrors = validate(tool, state.arguments);
            if (!finalErrors.isEmpty()) {
                return immediate(
                        callIndex,
                        call,
                        state.arguments,
                        ToolResult.error(safeError(
                                "Tool arguments failed Schema validation: " + String.join("; ", finalErrors))),
                        null,
                        null);
            }
            String fingerprint = computeToolFingerprint(tool);
            String toolRevision = toolRevision(tool);
            if (state.askRequested) {
                String approvalId = "apr-" + UUID.randomUUID();
                JsonObject argumentSummary =
                        approvalPolicy.argumentProjector().project(callContext, tool, state.arguments);
                Instant createdAt = clock.instant();
                ApprovalRequest approval = new ApprovalRequest(
                        approvalId,
                        batchId,
                        callContext.sessionKey(),
                        context.runId(),
                        context.turnIndex(),
                        callIndex,
                        call.id(),
                        call.name(),
                        argumentSummary,
                        state.askReason,
                        expectedSessionVersion,
                        expectedTipEntryId,
                        createdAt,
                        createdAt.plus(approvalPolicy.timeout()));
                FrozenToolCall frozen = new FrozenToolCall(
                        callIndex,
                        call,
                        state.arguments,
                        FrozenCallDisposition.REQUIRE_APPROVAL,
                        approvalId,
                        null,
                        fingerprint,
                        toolRevision);
                return new PreparedCall(frozen, approval);
            }
            FrozenToolCall frozen = new FrozenToolCall(
                    callIndex,
                    call,
                    state.arguments,
                    FrozenCallDisposition.ALLOW,
                    null,
                    null,
                    fingerprint,
                    toolRevision);
            return new PreparedCall(frozen, null);
        } catch (RuntimeException error) {
            return immediate(
                    callIndex,
                    call,
                    state.arguments,
                    ToolResult.error(safeError("Tool preflight failed: " + safeMessage(error))),
                    null,
                    null);
        }
    }

    /** Applies one policy decision, revalidating every transform before another policy executes. */
    private void applyDecision(AgentTool tool, CallState state, GuardrailDecision decision) {
        Objects.requireNonNull(decision, "guardrail decision");
        if (decision instanceof GuardrailDecision.Deny deny) {
            state.error = ToolResult.error(safeError(deny.reason())).withTerminate(deny.terminate());
            return;
        }
        if (decision instanceof GuardrailDecision.Transform transform) {
            state.arguments = transform.updatedArguments();
            List<String> errors = validate(tool, state.arguments);
            if (!errors.isEmpty()) {
                state.error = ToolResult.error(safeError(
                        "Transformed tool arguments failed Schema validation: "
                                + String.join("; ", errors)));
            }
            return;
        }
        if (decision instanceof GuardrailDecision.Ask ask) {
            if (!state.askRequested) {
                state.askRequested = true;
                state.askReason = ask.reason();
            } else if (state.askReason == null || state.askReason.isBlank()) {
                state.askReason = ask.reason();
            }
        }
    }

    /** Validates current arguments through the replaceable Schema port. */
    private List<String> validate(AgentTool tool, JsonObject arguments) {
        List<String> errors = runtime.schemaValidator().validate(tool.definition().parameters(), arguments);
        return errors == null ? List.of("Schema validator returned no validation result") : errors;
    }

    /** Builds one frozen immediate-error call with no associated approval request. */
    private static PreparedCall immediate(
            int callIndex,
            ToolCall call,
            JsonObject arguments,
            ToolResult result,
            String fingerprint,
            String toolRevision) {
        FrozenToolCall frozen = new FrozenToolCall(
                callIndex,
                call,
                arguments,
                FrozenCallDisposition.IMMEDIATE_ERROR,
                null,
                result,
                fingerprint,
                toolRevision);
        return new PreparedCall(frozen, null);
    }

    /**
     * Creates explicit per-call identity context carrying the full tenant-scoped session key.
     *
     * @param sessionKey owning tenant-scoped session identity
     * @param context immutable run context
     * @param call model-requested tool call
     * @return immutable tool-call context without thread-local state
     */
    static ToolCallContext toolCallContext(
            SessionKey sessionKey, RunContext context, ToolCall call) {
        return new ToolCallContext(
                sessionKey,
                context.runId(),
                context.runId() + ":" + context.turnIndex(),
                call.id(),
                call.name(),
                Map.of("turnIndex", context.turnIndex()));
    }

    /**
     * Computes a deterministic SHA-256 fingerprint over tool identity, schema, and capabilities so
     * approvals frozen against one tool definition cannot silently execute a changed definition.
     *
     * @param tool resolved tool strategy
     * @return lowercase hexadecimal SHA-256 fingerprint
     */
    static String computeToolFingerprint(AgentTool tool) {
        Objects.requireNonNull(tool, "tool");
        ToolDefinition definition = Objects.requireNonNull(tool.definition(), "tool.definition");
        ToolFlags flags = Objects.requireNonNull(tool.flags(), "tool.flags");
        String material = "name=" + lengthPrefixed(definition.name())
                + ";description=" + lengthPrefixed(definition.description())
                + ";parameters=" + lengthPrefixed(canonicalJson(definition.parameters()))
                + ";flags=" + lengthPrefixed(flags.toString());
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(material.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /** Returns the compact revision marker stored beside the definition fingerprint. */
    static String toolRevision(AgentTool tool) {
        Objects.requireNonNull(tool, "tool");
        return tool.flags().requiresApproval() + ":" + tool.executionMode().name();
    }

    /** Prefixes text with its character length so concatenated fingerprint fields stay unambiguous. */
    private static String lengthPrefixed(String value) {
        String safeValue = value == null ? "" : value;
        return safeValue.length() + ":" + safeValue;
    }

    /** Serializes JSON with sorted object keys and normalized numbers for stable hashing. */
    private static String canonicalJson(JsonValue value) {
        Objects.requireNonNull(value, "json value");
        StringBuilder out = new StringBuilder();
        appendCanonical(value, out);
        return out.toString();
    }

    /** Appends one canonical JSON value without provider codec dependencies. */
    private static void appendCanonical(JsonValue value, StringBuilder out) {
        switch (value) {
            case JsonNull ignored -> out.append("null");
            case JsonBoolean bool -> out.append(bool.value() ? "true" : "false");
            case JsonNumber number -> out.append(
                    io.github.kongweiguang.ja.agent.application.output.StructuredOutputJson
                            .formatNumber(number.value()));
            case JsonString string -> appendQuoted(string.value(), out);
            case JsonArray array -> {
                out.append('[');
                for (int index = 0; index < array.size(); index++) {
                    if (index > 0) {
                        out.append(',');
                    }
                    appendCanonical(array.get(index), out);
                }
                out.append(']');
            }
            case JsonObject object -> {
                out.append('{');
                List<String> keys = new ArrayList<>(object.fields().keySet());
                Collections.sort(keys);
                for (int index = 0; index < keys.size(); index++) {
                    if (index > 0) {
                        out.append(',');
                    }
                    String key = keys.get(index);
                    appendQuoted(key, out);
                    out.append(':');
                    appendCanonical(object.get(key), out);
                }
                out.append('}');
            }
        }
    }

    /** Escapes a JSON string deterministically using only standard JSON escapes. */
    private static void appendQuoted(String value, StringBuilder out) {
        out.append('"');
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            switch (current) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (current < 0x20) {
                        out.append("\\u");
                        out.append(hexDigit((current >> 12) & 0x0f));
                        out.append(hexDigit((current >> 8) & 0x0f));
                        out.append(hexDigit((current >> 4) & 0x0f));
                        out.append(hexDigit(current & 0x0f));
                    } else {
                        out.append(current);
                    }
                }
            }
        }
        out.append('"');
    }

    /** Converts one nibble to a lowercase hexadecimal character. */
    private static char hexDigit(int value) {
        return (char) (value < 10 ? '0' + value : 'a' + (value - 10));
    }

    /** Returns a sanitized error message for unexpected preflight exceptions. */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return safeError(message);
    }

    /** Redacts and bounds diagnostic text before it enters a tool result. */
    private static String safeError(String message) {
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_CHARS);
    }

    /** Mutable per-call preflight state confined to the single preflight thread. */
    private static final class CallState {
        private JsonObject arguments;
        private ToolResult error;
        private boolean askRequested;
        private String askReason;

        /** Captures the initial arguments so later transforms replace them atomically. */
        private CallState(JsonObject arguments) {
            this.arguments = arguments;
        }
    }

    /** Immutable per-call result pairing the frozen plan with an optional approval request. */
    private record PreparedCall(FrozenToolCall frozenCall, ApprovalRequest approval) {
    }
}
