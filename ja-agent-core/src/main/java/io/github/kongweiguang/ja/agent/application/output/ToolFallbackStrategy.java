/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import io.github.kongweiguang.ja.agent.domain.output.OutputAttempt;
import io.github.kongweiguang.ja.agent.domain.output.OutputCandidate;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.agent.domain.output.StructuredOutputStrategy;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolChoice;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Structured-output strategy that injects a per-request synthetic tool to collect a schema-shaped object.
 *
 * <p>The synthetic tool exists only in the prepared completion request and is never registered in a
 * global catalog, approval flow, or business tool executor. Extract logic separates business calls
 * from submissions so mixed batches still execute business tools before the next final answer turn.
 *
 * @author kongweiguang
 */
public final class ToolFallbackStrategy implements StructuredOutputStrategy {
    /** Reserved synthetic tool name used only for structured-output final submissions. */
    public static final String STRUCTURED_OUTPUT_TOOL = "ja_submit_output";
    /** Model-facing description of the synthetic submission tool. */
    public static final String STRUCTURED_OUTPUT_TOOL_DESCRIPTION =
            "Submit the final structured answer matching the required JSON Schema.";
    private static final String INVALID_ARGUMENTS_MESSAGE =
            "ja_submit_output arguments could not be parsed as a JSON object";

    /** Creates a stateless synthetic-tool fallback strategy. */
    public ToolFallbackStrategy() {
    }

    /** Returns the explicit synthetic-tool fallback strategy mode. */
    @Override
    public OutputStrategyMode mode() {
        return OutputStrategyMode.TOOL_FALLBACK;
    }

    /**
     * Requires tool-calling capability; this strategy shapes the final answer through a tool call.
     *
     * @param capabilities selected model capabilities
     * @param hasBusinessTools whether the run exposes business tools
     * @return whether tool calling is available
     */
    @Override
    public boolean supports(ModelCapabilities capabilities, boolean hasBusinessTools) {
        Objects.requireNonNull(capabilities, "capabilities");
        return capabilities.tools();
    }

    /** Returns whether a tool name is the reserved synthetic structured-output tool. */
    public static boolean isSyntheticTool(String name) {
        return STRUCTURED_OUTPUT_TOOL.equals(name);
    }

    /**
     * Prepares a request with the synthetic submission tool using conservative named-tool-choice defaults.
     *
     * @param request base completion request
     * @param contract structured-output contract
     * @param attempt current attempt metadata
     * @return adapted completion request
     */
    @Override
    public CompletionRequest prepare(
            CompletionRequest request, OutputContract<?> contract, OutputAttempt attempt) {
        return prepare(request, contract, attempt, ModelCapabilities.builderDefaults());
    }

    /**
     * Prepares a request with the synthetic submission tool.
     *
     * <p>When only the final answer is allowed or no business tools were supplied, tools are reduced
     * to the synthetic tool and selection is forced to its name when supported, otherwise required.
     * With business tools on an ordinary turn, business tools stay first in original order and the
     * synthetic tool is appended under automatic tool choice. Native response format is cleared so
     * the tool-call channel remains the single structured-output mechanism. Correction diagnostics
     * are appended only as temporary request messages.
     *
     * @param request base completion request
     * @param contract structured-output contract
     * @param attempt current attempt metadata
     * @param capabilities selected model capabilities controlling named tool choice
     * @return adapted completion request
     */
    public CompletionRequest prepare(
            CompletionRequest request,
            OutputContract<?> contract,
            OutputAttempt attempt,
            ModelCapabilities capabilities) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(contract, "contract");
        Objects.requireNonNull(attempt, "attempt");
        Objects.requireNonNull(capabilities, "capabilities");
        for (ToolDefinition tool : request.tools()) {
            if (isSyntheticTool(tool.name())) {
                throw JaException.invalidArgument(
                        "Business tools must not use reserved structured-output tool name: "
                                + STRUCTURED_OUTPUT_TOOL);
            }
        }
        ToolDefinition syntheticTool = new ToolDefinition(
                STRUCTURED_OUTPUT_TOOL,
                STRUCTURED_OUTPUT_TOOL_DESCRIPTION,
                contract.schema());
        CompletionRequest.Builder builder = CompletionRequest.Builder.from(request)
                .responseFormat(null);
        boolean syntheticOnly = attempt.finalOnly() || request.tools().isEmpty();
        if (syntheticOnly) {
            builder.tools(List.of(syntheticTool));
            builder.toolChoice(capabilities.namedToolChoice()
                    ? ToolChoice.named(STRUCTURED_OUTPUT_TOOL)
                    : ToolChoice.required());
        } else {
            List<ToolDefinition> tools = new ArrayList<>(request.tools().size() + 1);
            tools.addAll(request.tools());
            tools.add(syntheticTool);
            builder.tools(tools);
            builder.toolChoice(ToolChoice.auto());
        }
        if (!attempt.previousViolations().isEmpty()) {
            builder.addMessage(UserMessage.text(
                    StructuredOutputDiagnostics.formatCorrectionPrompt(attempt.previousViolations())));
        }
        return builder.build();
    }

    /**
     * Extracts business tool calls, a single canonical synthetic submission, or a structured violation.
     *
     * <p>Any business call in the batch wins over a synthetic submission so mixed batches execute
     * business tools first and the premature synthetic call receives a non-accepted result in the
     * loop. Raw malformed synthetic arguments are never exposed in violations.
     *
     * @param assistant assistant response
     * @param contract structured-output contract
     * @return extracted candidate
     */
    @Override
    public OutputCandidate extract(AssistantMessage assistant, OutputContract<?> contract) {
        Objects.requireNonNull(assistant, "assistant");
        Objects.requireNonNull(contract, "contract");
        List<ToolCall> businessCalls = new ArrayList<>();
        List<ToolCall> submitCalls = new ArrayList<>();
        for (ToolCall toolCall : assistant.toolCalls()) {
            if (isSyntheticTool(toolCall.name())) {
                submitCalls.add(toolCall);
            } else {
                businessCalls.add(toolCall);
            }
        }
        if (!businessCalls.isEmpty()) {
            return new OutputCandidate.BusinessTools(assistant);
        }
        if (submitCalls.size() > 1) {
            return new OutputCandidate.Invalid(List.of(new OutputViolation(
                    "/", "multiple_submissions", "Multiple final output submissions in one turn")));
        }
        if (submitCalls.isEmpty()) {
            return new OutputCandidate.Invalid(List.of(new OutputViolation(
                    "/", "missing_submission", "Expected call to " + STRUCTURED_OUTPUT_TOOL + " tool")));
        }
        ToolCall submission = submitCalls.getFirst();
        if (submission.hasArgumentsError()) {
            return new OutputCandidate.Invalid(List.of(new OutputViolation(
                    "/", "invalid_arguments", INVALID_ARGUMENTS_MESSAGE)));
        }
        return new OutputCandidate.Json(canonicalJsonOf(submission.arguments()));
    }

    /** Serializes submitted arguments deterministically so strict validation sees one stable form. */
    private static String canonicalJsonOf(JsonObject arguments) {
        return StructuredOutputJson.canonical(arguments);
    }
}
