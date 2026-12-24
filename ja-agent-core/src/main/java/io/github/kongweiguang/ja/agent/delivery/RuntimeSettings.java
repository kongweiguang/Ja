/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ModelRouteSupport;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import java.time.Duration;
import java.util.Objects;

/**
 * Framework-neutral validated runtime configuration shared by core builders and starter bindings.
 *
 * <p>Starter modules bind Spring Boot or Solon properties directly into this immutable record so
 * validation, defaults, and redaction live in exactly one place.
 *
 * @author kongweiguang
 * @param model optional default model identifier
 * @param baseUrl optional provider base URL override
 * @param apiKey optional provider credential, redacted by {@link #toString()}
 * @param apiProtocol model wire protocol identifier
 * @param systemPrompt optional default system prompt
 * @param thinkingLevel default reasoning effort level
 * @param maxTokens positive default maximum output tokens per model request
 * @param maxTurns positive default maximum model turns per run
 * @param contextBudget default context-window compaction budget
 * @param contextPolicy default detailed context policy
 * @param runBudget default cumulative execution budget
 * @param toolExecutionPolicy default tool timeout, concurrency, and replay limits
 * @param loopGuardPolicy default loop-detection thresholds
 * @param promptCachePolicy default provider-neutral prompt-cache policy
 * @param admissionPolicy default concurrency admission policy
 * @param shutdownTimeout non-negative graceful runtime shutdown timeout
 * @param executingClaimLease positive lease duration for active execution claims
 * @param sseBufferSize positive per-subscriber live event buffer capacity
 * @param sseHeartbeatInterval positive SSE heartbeat interval
 * @param sseMaxTimeout positive maximum SSE subscription lifetime
 * @param temperature optional default sampling temperature (finite and {@code >= 0.0} when set)
 * @param httpOptions non-null OkHttp transport tuning and timeout configuration
 * @param ttftTimeout optional time-to-first-effective-output timeout (strictly positive when set)
 * @param provider optional provider label override
 * @param credentialId optional explicit credential lookup id
 * @param anonymous whether the primary route intentionally sends no credential
 */
public record RuntimeSettings(
        String model,
        String baseUrl,
        String apiKey,
        String apiProtocol,
        String systemPrompt,
        ThinkingLevel thinkingLevel,
        int maxTokens,
        int maxTurns,
        ContextBudget contextBudget,
        ContextPolicy contextPolicy,
        RunBudget runBudget,
        ToolExecutionPolicy toolExecutionPolicy,
        LoopGuardPolicy loopGuardPolicy,
        PromptCachePolicy promptCachePolicy,
        ExecutionAdmissionPolicy admissionPolicy,
        Duration shutdownTimeout,
        Duration executingClaimLease,
        int sseBufferSize,
        Duration sseHeartbeatInterval,
        Duration sseMaxTimeout,
        Double temperature,
        OkHttpTransportOptions httpOptions,
        Duration ttftTimeout,
        String provider,
        String credentialId,
        boolean anonymous) {
    /**
     * Backward-compatible constructor defaulting {@code provider}, {@code credentialId} to
     * {@code null} and {@code anonymous} to {@code false}.
     */
    public RuntimeSettings(
            String model,
            String baseUrl,
            String apiKey,
            String apiProtocol,
            String systemPrompt,
            ThinkingLevel thinkingLevel,
            int maxTokens,
            int maxTurns,
            ContextBudget contextBudget,
            ContextPolicy contextPolicy,
            RunBudget runBudget,
            ToolExecutionPolicy toolExecutionPolicy,
            LoopGuardPolicy loopGuardPolicy,
            PromptCachePolicy promptCachePolicy,
            ExecutionAdmissionPolicy admissionPolicy,
            Duration shutdownTimeout,
            Duration executingClaimLease,
            int sseBufferSize,
            Duration sseHeartbeatInterval,
            Duration sseMaxTimeout,
            Double temperature,
            OkHttpTransportOptions httpOptions,
            Duration ttftTimeout) {
        this(
                model,
                baseUrl,
                apiKey,
                apiProtocol,
                systemPrompt,
                thinkingLevel,
                maxTokens,
                maxTurns,
                contextBudget,
                contextPolicy,
                runBudget,
                toolExecutionPolicy,
                loopGuardPolicy,
                promptCachePolicy,
                admissionPolicy,
                shutdownTimeout,
                executingClaimLease,
                sseBufferSize,
                sseHeartbeatInterval,
                sseMaxTimeout,
                temperature,
                httpOptions,
                ttftTimeout,
                null,
                null,
                false);
    }
    /**
     * Backward-compatible constructor defaulting {@code ttftTimeout} to {@code null}.
     */
    public RuntimeSettings(
            String model,
            String baseUrl,
            String apiKey,
            String apiProtocol,
            String systemPrompt,
            ThinkingLevel thinkingLevel,
            int maxTokens,
            int maxTurns,
            ContextBudget contextBudget,
            ContextPolicy contextPolicy,
            RunBudget runBudget,
            ToolExecutionPolicy toolExecutionPolicy,
            LoopGuardPolicy loopGuardPolicy,
            PromptCachePolicy promptCachePolicy,
            ExecutionAdmissionPolicy admissionPolicy,
            Duration shutdownTimeout,
            Duration executingClaimLease,
            int sseBufferSize,
            Duration sseHeartbeatInterval,
            Duration sseMaxTimeout,
            Double temperature,
            OkHttpTransportOptions httpOptions) {
        this(
                model,
                baseUrl,
                apiKey,
                apiProtocol,
                systemPrompt,
                thinkingLevel,
                maxTokens,
                maxTurns,
                contextBudget,
                contextPolicy,
                runBudget,
                toolExecutionPolicy,
                loopGuardPolicy,
                promptCachePolicy,
                admissionPolicy,
                shutdownTimeout,
                executingClaimLease,
                sseBufferSize,
                sseHeartbeatInterval,
                sseMaxTimeout,
                temperature,
                httpOptions,
                null);
    }

    /**
     * Backward-compatible constructor defaulting {@code temperature} and {@code ttftTimeout} to
     * {@code null}, and {@code httpOptions} to {@link OkHttpTransportOptions#defaults()}.
     */
    public RuntimeSettings(
            String model,
            String baseUrl,
            String apiKey,
            String apiProtocol,
            String systemPrompt,
            ThinkingLevel thinkingLevel,
            int maxTokens,
            int maxTurns,
            ContextBudget contextBudget,
            ContextPolicy contextPolicy,
            RunBudget runBudget,
            ToolExecutionPolicy toolExecutionPolicy,
            LoopGuardPolicy loopGuardPolicy,
            PromptCachePolicy promptCachePolicy,
            ExecutionAdmissionPolicy admissionPolicy,
            Duration shutdownTimeout,
            Duration executingClaimLease,
            int sseBufferSize,
            Duration sseHeartbeatInterval,
            Duration sseMaxTimeout) {
        this(
                model,
                baseUrl,
                apiKey,
                apiProtocol,
                systemPrompt,
                thinkingLevel,
                maxTokens,
                maxTurns,
                contextBudget,
                contextPolicy,
                runBudget,
                toolExecutionPolicy,
                loopGuardPolicy,
                promptCachePolicy,
                admissionPolicy,
                shutdownTimeout,
                executingClaimLease,
                sseBufferSize,
                sseHeartbeatInterval,
                sseMaxTimeout,
                null,
                OkHttpTransportOptions.defaults());
    }

    /** Validates bounds, rejects missing required policies, and normalizes optional strings. */
    public RuntimeSettings {
        model = normalizeOptional(model);
        baseUrl = normalizeOptional(baseUrl);
        apiKey = normalizeOptional(apiKey);
        if (apiProtocol == null || apiProtocol.isBlank()) {
            throw JaException.invalidArgument("apiProtocol cannot be blank");
        }
        apiProtocol = apiProtocol.strip();
        systemPrompt = normalizeOptional(systemPrompt);
        Objects.requireNonNull(thinkingLevel, "thinkingLevel");
        requirePositive(maxTokens, "maxTokens");
        requirePositive(maxTurns, "maxTurns");
        Objects.requireNonNull(contextBudget, "contextBudget");
        Objects.requireNonNull(contextPolicy, "contextPolicy");
        Objects.requireNonNull(runBudget, "runBudget");
        Objects.requireNonNull(toolExecutionPolicy, "toolExecutionPolicy");
        Objects.requireNonNull(loopGuardPolicy, "loopGuardPolicy");
        Objects.requireNonNull(promptCachePolicy, "promptCachePolicy");
        Objects.requireNonNull(admissionPolicy, "admissionPolicy");
        Objects.requireNonNull(shutdownTimeout, "shutdownTimeout");
        if (shutdownTimeout.isNegative()) {
            throw JaException.invalidArgument("shutdownTimeout cannot be negative");
        }
        requirePositiveDuration(executingClaimLease, "executingClaimLease");
        requirePositive(sseBufferSize, "sseBufferSize");
        requirePositiveDuration(sseHeartbeatInterval, "sseHeartbeatInterval");
        requirePositiveDuration(sseMaxTimeout, "sseMaxTimeout");
        if (temperature != null && (!Double.isFinite(temperature) || temperature < 0.0)) {
            throw JaException.invalidArgument("temperature must be finite and >= 0.0");
        }
        Objects.requireNonNull(httpOptions, "httpOptions");
        if (ttftTimeout != null && (ttftTimeout.isZero() || ttftTimeout.isNegative())) {
            throw JaException.invalidArgument("ttftTimeout must be positive");
        }
        provider = normalizeOptional(provider);
        credentialId = normalizeOptional(credentialId);
        if (anonymous || ModelRef.ANONYMOUS_CREDENTIAL_ID.equals(credentialId)) {
            if (apiKey != null) {
                throw JaException.invalidArgument(
                        "anonymous route cannot be combined with an inline apiKey");
            }
            if (credentialId != null && !ModelRef.ANONYMOUS_CREDENTIAL_ID.equals(credentialId)) {
                throw JaException.invalidArgument(
                        "anonymous route cannot be combined with explicit credentialId '"
                                + credentialId + "'");
            }
        }
    }

    /** Returns validated defaults suitable for local tests and thin starter fallbacks. */
    public static RuntimeSettings defaults() {
        return builder().build();
    }

    /** Creates a mutable builder pre-populated with framework-neutral defaults. */
    public static Builder builder() {
        return new Builder();
    }

    /** Creates a mutable builder initialized from this immutable settings snapshot. */
    public Builder toBuilder() {
        return new Builder()
                .model(model)
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .apiProtocol(apiProtocol)
                .systemPrompt(systemPrompt)
                .thinkingLevel(thinkingLevel)
                .maxTokens(maxTokens)
                .maxTurns(maxTurns)
                .contextBudget(contextBudget)
                .contextPolicy(contextPolicy)
                .runBudget(runBudget)
                .toolExecutionPolicy(toolExecutionPolicy)
                .loopGuardPolicy(loopGuardPolicy)
                .promptCachePolicy(promptCachePolicy)
                .admissionPolicy(admissionPolicy)
                .shutdownTimeout(shutdownTimeout)
                .executingClaimLease(executingClaimLease)
                .sseBufferSize(sseBufferSize)
                .sseHeartbeatInterval(sseHeartbeatInterval)
                .sseMaxTimeout(sseMaxTimeout)
                .temperature(temperature)
                .httpOptions(httpOptions)
                .ttftTimeout(ttftTimeout)
                .provider(provider)
                .credentialId(credentialId)
                .anonymous(anonymous);
    }

    /** Redacts {@link #apiKey()} so diagnostic logs never expose credentials. */
    @Override
    public String toString() {
        return "RuntimeSettings["
                + "model=" + model
                + ", baseUrl=" + (baseUrl == null
                        ? null
                        : ModelRouteSupport.redactEndpoint(baseUrl))
                + ", apiKey=" + (apiKey == null ? "null" : "***")
                + ", apiProtocol=" + apiProtocol
                + ", provider=" + provider
                + ", credentialId=" + credentialId
                + ", anonymous=" + anonymous
                + ", thinkingLevel=" + thinkingLevel
                + ", maxTokens=" + maxTokens
                + ", maxTurns=" + maxTurns
                + ", temperature=" + temperature
                + ", shutdownTimeout=" + shutdownTimeout
                + ", executingClaimLease=" + executingClaimLease
                + ", sseBufferSize=" + sseBufferSize
                + ", sseHeartbeatInterval=" + sseHeartbeatInterval
                + ", sseMaxTimeout=" + sseMaxTimeout
                + ", httpOptions=" + httpOptions
                + ", ttftTimeout=" + ttftTimeout
                + "]";
    }

    /** Trims optional text fields and normalizes blank values to null. */
    private static String normalizeOptional(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.strip();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Rejects non-positive integer limits. */
    private static void requirePositive(int value, String name) {
        if (value <= 0) {
            throw JaException.invalidArgument(name + " must be positive");
        }
    }

    /** Rejects null, zero, or negative durations. */
    private static void requirePositiveDuration(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw JaException.invalidArgument(name + " must be positive");
        }
    }

    /**
     * Mutable builder for {@link RuntimeSettings}.
     *
     * @author kongweiguang
     */
    public static final class Builder {
        private String model;
        private String baseUrl;
        private String apiKey;
        private String apiProtocol = ModelApi.OPENAI_COMPLETIONS;
        private String systemPrompt;
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private int maxTokens = 4_096;
        private int maxTurns = 16;
        private ContextBudget contextBudget = ContextBudget.defaults();
        private ContextPolicy contextPolicy;
        private RunBudget runBudget = RunBudget.unlimited();
        private ToolExecutionPolicy toolExecutionPolicy = ToolExecutionPolicy.defaults();
        private LoopGuardPolicy loopGuardPolicy = LoopGuardPolicy.defaults();
        private PromptCachePolicy promptCachePolicy = PromptCachePolicy.off();
        private ExecutionAdmissionPolicy admissionPolicy = ExecutionAdmissionPolicy.defaults();
        private Duration shutdownTimeout = Duration.ofSeconds(15);
        private Duration executingClaimLease = Duration.ofSeconds(60);
        private int sseBufferSize = 256;
        private Duration sseHeartbeatInterval = Duration.ofSeconds(15);
        private Duration sseMaxTimeout = Duration.ofMinutes(10);
        private Double temperature;
        private OkHttpTransportOptions httpOptions = OkHttpTransportOptions.defaults();
        private Duration ttftTimeout;
        private String provider;
        private String credentialId;
        private boolean anonymous;

        /** Sets the optional default model identifier. */
        public Builder model(String value) {
            model = value;
            return this;
        }

        /** Sets the optional provider base URL override. */
        public Builder baseUrl(String value) {
            baseUrl = value;
            return this;
        }

        /** Sets the optional provider API key. */
        public Builder apiKey(String value) {
            apiKey = value;
            return this;
        }

        /** Sets the model wire protocol identifier. */
        public Builder apiProtocol(String value) {
            apiProtocol = value;
            return this;
        }

        /** Sets the optional default system prompt. */
        public Builder systemPrompt(String value) {
            systemPrompt = value;
            return this;
        }

        /** Sets the default reasoning effort level. */
        public Builder thinkingLevel(ThinkingLevel value) {
            thinkingLevel = value;
            return this;
        }

        /** Sets the default maximum output tokens per model call. */
        public Builder maxTokens(int value) {
            maxTokens = value;
            return this;
        }

        /** Sets the default maximum turns per run. */
        public Builder maxTurns(int value) {
            maxTurns = value;
            return this;
        }

        /** Sets the default context-window budget. */
        public Builder contextBudget(ContextBudget value) {
            contextBudget = value;
            return this;
        }

        /** Sets the default detailed context policy; derived from {@code contextBudget} when unset. */
        public Builder contextPolicy(ContextPolicy value) {
            contextPolicy = value;
            return this;
        }

        /** Sets the default cumulative run budget. */
        public Builder runBudget(RunBudget value) {
            runBudget = value;
            return this;
        }

        /** Sets the default tool execution policy. */
        public Builder toolExecutionPolicy(ToolExecutionPolicy value) {
            toolExecutionPolicy = value;
            return this;
        }

        /** Sets the default loop-guard policy. */
        public Builder loopGuardPolicy(LoopGuardPolicy value) {
            loopGuardPolicy = value;
            return this;
        }

        /** Sets the default prompt-cache policy. */
        public Builder promptCachePolicy(PromptCachePolicy value) {
            promptCachePolicy = value;
            return this;
        }

        /** Sets the default execution admission policy. */
        public Builder admissionPolicy(ExecutionAdmissionPolicy value) {
            admissionPolicy = value;
            return this;
        }

        /** Sets the graceful shutdown timeout. */
        public Builder shutdownTimeout(Duration value) {
            shutdownTimeout = value;
            return this;
        }

        /** Sets the executing claim lease duration. */
        public Builder executingClaimLease(Duration value) {
            executingClaimLease = value;
            return this;
        }

        /** Sets the per-subscriber SSE buffer capacity. */
        public Builder sseBufferSize(int value) {
            sseBufferSize = value;
            return this;
        }

        /** Sets the SSE heartbeat interval. */
        public Builder sseHeartbeatInterval(Duration value) {
            sseHeartbeatInterval = value;
            return this;
        }

        /** Sets the maximum SSE subscription timeout. */
        public Builder sseMaxTimeout(Duration value) {
            sseMaxTimeout = value;
            return this;
        }

        /** Sets the optional default sampling temperature ({@code null} leaves provider default). */
        public Builder temperature(Double value) {
            temperature = value;
            return this;
        }

        /** Sets the OkHttp transport tuning and timeout options. */
        public Builder httpOptions(OkHttpTransportOptions value) {
            httpOptions = value;
            return this;
        }

        /** Sets the optional time-to-first-effective-output timeout ({@code null} disables TTFT guard). */
        public Builder ttftTimeout(Duration value) {
            ttftTimeout = value;
            return this;
        }

        /** Sets the optional provider label override. */
        public Builder provider(String value) {
            provider = value;
            return this;
        }

        /** Sets the optional explicit credential lookup id. */
        public Builder credentialId(String value) {
            credentialId = value;
            return this;
        }

        /** Sets whether the primary route intentionally sends no credential. */
        public Builder anonymous(boolean value) {
            anonymous = value;
            return this;
        }

        /** Builds an immutable validated {@link RuntimeSettings} snapshot. */
        public RuntimeSettings build() {
            ContextPolicy resolvedPolicy = contextPolicy != null
                    ? contextPolicy
                    : ContextPolicy.fromBudget(Objects.requireNonNull(contextBudget, "contextBudget"));
            return new RuntimeSettings(
                    model,
                    baseUrl,
                    apiKey,
                    apiProtocol,
                    systemPrompt,
                    thinkingLevel,
                    maxTokens,
                    maxTurns,
                    contextBudget,
                    resolvedPolicy,
                    runBudget,
                    toolExecutionPolicy,
                    loopGuardPolicy,
                    promptCachePolicy,
                    admissionPolicy,
                    shutdownTimeout,
                    executingClaimLease,
                    sseBufferSize,
                    sseHeartbeatInterval,
                    sseMaxTimeout,
                    temperature,
                    httpOptions,
                    ttftTimeout,
                    provider,
                    credentialId,
                    anonymous);
        }
    }
}
