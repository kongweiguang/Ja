/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.output;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import java.util.List;
import java.util.Objects;

/**
 * Coordinator selecting and preparing the effective structured-output strategy for a model route.
 *
 * <p>{@code AUTO} mode prefers native strict JSON Schema only when the route supports it and the
 * contract schema fits the strict provider subset; otherwise it falls back to the synthetic-tool
 * strategy when tool calling exists. Explicit modes fail fast instead of silently changing protocol.
 * Fallback after a provider rejection is restricted to format/schema client or protocol failures.
 *
 * @author kongweiguang
 */
public final class StructuredOutputCoordinator {
    private final NativeJsonSchemaStrategy nativeStrategy;
    private final ToolFallbackStrategy toolFallbackStrategy;
    private final ProviderSchemaSubsetValidator schemaSubsetValidator;

    /** Creates a coordinator with the default stateless strategies and schema subset validator. */
    public StructuredOutputCoordinator() {
        this(
                new NativeJsonSchemaStrategy(),
                new ToolFallbackStrategy(),
                new ProviderSchemaSubsetValidator());
    }

    /**
     * Creates a coordinator with explicit collaborators, useful for isolated tests or custom wiring.
     *
     * @param nativeStrategy native JSON Schema strategy
     * @param toolFallbackStrategy synthetic-tool fallback strategy
     * @param schemaSubsetValidator strict schema subset validator
     */
    public StructuredOutputCoordinator(
            NativeJsonSchemaStrategy nativeStrategy,
            ToolFallbackStrategy toolFallbackStrategy,
            ProviderSchemaSubsetValidator schemaSubsetValidator) {
        this.nativeStrategy = Objects.requireNonNull(nativeStrategy, "nativeStrategy");
        this.toolFallbackStrategy =
                Objects.requireNonNull(toolFallbackStrategy, "toolFallbackStrategy");
        this.schemaSubsetValidator =
                Objects.requireNonNull(schemaSubsetValidator, "schemaSubsetValidator");
    }

    /**
     * Selects the effective strategy for the contract and route.
     *
     * @param contract structured-output contract
     * @param capabilities selected model capabilities
     * @param hasBusinessTools whether business tools are exposed on the run
     * @return selected strategy
     */
    public StructuredOutputStrategy select(
            OutputContract<?> contract, ModelCapabilities capabilities, boolean hasBusinessTools) {
        return selectStrategy(contract, capabilities, hasBusinessTools);
    }

    /**
     * Selects the effective strategy for the contract and route.
     *
     * @param contract structured-output contract
     * @param capabilities selected model capabilities
     * @param hasBusinessTools whether business tools are exposed on the run
     * @return selected strategy
     */
    public StructuredOutputStrategy selectStrategy(
            OutputContract<?> contract, ModelCapabilities capabilities, boolean hasBusinessTools) {
        if (contract == null) {
            throw JaException.invalidArgument("contract is required");
        }
        if (capabilities == null) {
            throw JaException.invalidArgument("capabilities are required");
        }
        return switch (contract.strategy()) {
            case NATIVE_JSON_SCHEMA -> requireNative(contract, capabilities, hasBusinessTools);
            case TOOL_FALLBACK -> requireToolFallback(capabilities, hasBusinessTools);
            case AUTO -> {
                if (nativeStrategy.supports(capabilities, hasBusinessTools)
                        && schemaSubsetValidator.isCompatible(contract.schema())) {
                    yield nativeStrategy;
                }
                if (toolFallbackStrategy.supports(capabilities, hasBusinessTools)) {
                    yield toolFallbackStrategy;
                }
                throw JaException.clientError(
                        "No structured-output strategy is supported by the selected model capabilities",
                        null);
            }
        };
    }

    /**
     * Resolves a checkpointed concrete mode without reselecting against current model/tool capabilities.
     *
     * @param mode persisted effective output strategy
     * @return the stateless strategy implementation for that mode
     */
    public StructuredOutputStrategy strategyForMode(OutputStrategyMode mode) {
        Objects.requireNonNull(mode, "mode");
        return switch (mode) {
            case NATIVE_JSON_SCHEMA -> nativeStrategy;
            case TOOL_FALLBACK -> toolFallbackStrategy;
            case AUTO -> throw JaException.invalidArgument("A checkpointed effective strategy cannot be AUTO");
        };
    }

    /**
     * Convenience path that selects a strategy and prepares the request in one step.
     *
     * @param request base completion request
     * @param contract structured-output contract
     * @param attempt current attempt metadata
     * @param capabilities selected model capabilities
     * @return prepared request adapted to the selected strategy
     */
    public CompletionRequest prepare(
            CompletionRequest request,
            OutputContract<?> contract,
            OutputAttempt attempt,
            ModelCapabilities capabilities) {
        if (request == null) {
            throw JaException.invalidArgument("request is required");
        }
        boolean hasBusinessTools = !request.tools().isEmpty();
        StructuredOutputStrategy strategy = selectStrategy(contract, capabilities, hasBusinessTools);
        if (strategy == toolFallbackStrategy) {
            return toolFallbackStrategy.prepare(request, contract, attempt, capabilities);
        }
        return strategy.prepare(request, contract, attempt);
    }

    /**
     * Returns whether a failure from a native-schema attempt permits one fallback to tool calling.
     *
     * <p>Only explicit {@code AUTO} contracts on tool-capable routes qualify, and only failures
     * affirmatively classified as {@link JaErrorCode#UNSUPPORTED_RESPONSE_FORMAT} indicate the
     * provider rejected structured output, {@code response_format}, or {@code json_schema}.
     * Generic client/protocol errors, authentication, rate limits, network failures, cancellation,
     * unknown outcomes, and attachment errors never trigger format degradation because they carry
     * no affirmative evidence that the structured-output format itself was rejected.
     *
     * @param contract contract governing the run
     * @param capabilities selected model capabilities
     * @param error failure observed during the native attempt
     * @return {@code true} only for eligible format/schema rejection failures
     */
    public boolean canFallbackFromNative(
            OutputContract<?> contract, ModelCapabilities capabilities, JaException error) {
        if (contract == null || capabilities == null || error == null) {
            return false;
        }
        if (contract.strategy() != OutputStrategyMode.AUTO) {
            return false;
        }
        if (!capabilities.tools()) {
            return false;
        }
        return error.errorCode() == JaErrorCode.UNSUPPORTED_RESPONSE_FORMAT;
    }

    /**
     * Formats bounded, sanitized correction diagnostics for model feedback.
     *
     * @param violations prior validation failures
     * @return compact safe JSON correction payload
     */
    public String formatCorrectionPrompt(List<OutputViolation> violations) {
        return StructuredOutputDiagnostics.formatCorrectionPrompt(violations);
    }

    /** Validates explicit native mode capability and strict schema subset before selection. */
    private NativeJsonSchemaStrategy requireNative(
            OutputContract<?> contract, ModelCapabilities capabilities, boolean hasBusinessTools) {
        if (!nativeStrategy.supports(capabilities, hasBusinessTools)) {
            throw JaException.invalidArgument(
                    hasBusinessTools
                            ? "Native JSON Schema structured output is not supported with business tools by the selected model"
                            : "Native JSON Schema structured output is not supported by the selected model");
        }
        List<String> incompatibilities = schemaSubsetValidator.validate(contract);
        if (!incompatibilities.isEmpty()) {
            List<String> bounded = incompatibilities.size() <= 8
                    ? incompatibilities
                    : incompatibilities.subList(0, 8);
            throw JaException.invalidArgument(
                    "Output contract schema is not compatible with the strict native JSON Schema subset: "
                            + String.join("; ", bounded));
        }
        return nativeStrategy;
    }

    /** Validates explicit tool-fallback mode capability before selection. */
    private ToolFallbackStrategy requireToolFallback(
            ModelCapabilities capabilities, boolean hasBusinessTools) {
        if (!toolFallbackStrategy.supports(capabilities, hasBusinessTools)) {
            throw JaException.invalidArgument(
                    "Tool fallback structured output requires a model with tool calling support");
        }
        return toolFallbackStrategy;
    }
}
