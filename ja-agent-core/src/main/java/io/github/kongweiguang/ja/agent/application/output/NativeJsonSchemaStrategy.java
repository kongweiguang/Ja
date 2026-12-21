/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.output;

import io.github.kongweiguang.ja.agent.domain.output.OutputAttempt;
import io.github.kongweiguang.ja.agent.domain.output.OutputCandidate;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.agent.domain.output.StructuredOutputStrategy;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ResponseFormat;
import io.github.kongweiguang.ja.ai.domain.model.ToolChoice;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.util.List;
import java.util.Objects;

/**
 * Structured-output strategy using the provider-native strict JSON Schema response format.
 *
 * <p>Text extraction deliberately does not strip markdown fences or apply regular-expression
 * heuristics; the model must emit exact JSON text. Correction turns clear tools and append a
 * temporary diagnostic user message without mutating persisted session history.
 *
 * @author kongweiguang
 */
public final class NativeJsonSchemaStrategy implements StructuredOutputStrategy {
    private static final String DEFAULT_FORMAT_NAME = "output";
    private static final int MAX_FORMAT_NAME_LENGTH = 64;

    /** Creates a stateless native JSON Schema strategy. */
    public NativeJsonSchemaStrategy() {
    }

    /** Returns the explicit native JSON Schema strategy mode. */
    @Override
    public OutputStrategyMode mode() {
        return OutputStrategyMode.NATIVE_JSON_SCHEMA;
    }

    /**
     * Requires native JSON Schema support and, when business tools are present, support for using
     * native schemas together with tools.
     *
     * @param capabilities selected model capabilities
     * @param hasBusinessTools whether the run exposes business tools
     * @return whether native strict schema output can be used
     */
    @Override
    public boolean supports(ModelCapabilities capabilities, boolean hasBusinessTools) {
        Objects.requireNonNull(capabilities, "capabilities");
        return capabilities.nativeJsonSchema()
                && (!hasBusinessTools || capabilities.nativeJsonSchemaWithTools());
    }

    /**
     * Attaches the strict response format and, for final-only correction turns, removes tools and
     * appends a temporary bounded diagnostic user message.
     *
     * @param request base completion request
     * @param contract structured-output contract
     * @param attempt current attempt metadata
     * @return adapted request preserving the original request messages
     */
    @Override
    public CompletionRequest prepare(
            CompletionRequest request, OutputContract<?> contract, OutputAttempt attempt) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(contract, "contract");
        Objects.requireNonNull(attempt, "attempt");
        ResponseFormat responseFormat =
                new ResponseFormat(sanitizeName(contract.id()), contract.schema(), true);
        CompletionRequest.Builder builder = CompletionRequest.Builder.from(request)
                .responseFormat(responseFormat);
        if (attempt.finalOnly()) {
            builder.tools(List.of()).toolChoice(ToolChoice.none());
            if (!attempt.previousViolations().isEmpty()) {
                builder.addMessage(UserMessage.text(
                        StructuredOutputDiagnostics.formatCorrectionPrompt(attempt.previousViolations())));
            }
        }
        return builder.build();
    }

    /**
     * Extracts a business-tool candidate, exact JSON text, or an empty-output violation.
     *
     * <p>Text blocks are collected strictly in encounter order and only outer whitespace is trimmed.
     * Markdown fences or prose surrounding JSON are intentionally left in place so strict parsing
     * rejects them instead of silently repairing malformed output.
     *
     * @param assistant assistant response
     * @param contract structured-output contract
     * @return extracted candidate
     */
    @Override
    public OutputCandidate extract(AssistantMessage assistant, OutputContract<?> contract) {
        Objects.requireNonNull(assistant, "assistant");
        Objects.requireNonNull(contract, "contract");
        if (!assistant.toolCalls().isEmpty()) {
            return new OutputCandidate.BusinessTools(assistant);
        }
        String text = assistant.text().strip();
        if (text.isEmpty()) {
            return new OutputCandidate.Invalid(List.of(new OutputViolation(
                    "/", "empty", "Assistant returned empty structured output")));
        }
        return new OutputCandidate.Json(text);
    }

    /**
     * Converts a contract identifier into a provider-safe response-format name within 64 characters.
     *
     * @param contractId validated contract identifier
     * @return provider-safe format name matching {@code [a-zA-Z0-9_-]{1,64}}
     */
    static String sanitizeName(String contractId) {
        if (contractId == null || contractId.isBlank()) {
            return DEFAULT_FORMAT_NAME;
        }
        StringBuilder sanitized = new StringBuilder(
                Math.min(contractId.length(), MAX_FORMAT_NAME_LENGTH));
        for (int index = 0; index < contractId.length()
                && sanitized.length() < MAX_FORMAT_NAME_LENGTH; index++) {
            char character = contractId.charAt(index);
            boolean allowed = (character >= 'a' && character <= 'z')
                    || (character >= 'A' && character <= 'Z')
                    || (character >= '0' && character <= '9')
                    || character == '_'
                    || character == '-';
            sanitized.append(allowed ? character : '_');
        }
        return sanitized.length() == 0 ? DEFAULT_FORMAT_NAME : sanitized.toString();
    }
}
