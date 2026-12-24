/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.properties;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.context.ContextBudget;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.delivery.EventDeliveryOptions;
import io.github.kongweiguang.ja.agent.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.governance.CostPolicy;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionPolicy;
import io.github.kongweiguang.ja.agent.governance.LoopGuardPolicy;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.run.QueueDrainMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRouteSupport;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

/**
 * External Spring Boot configuration for the Ja 1.0 agent runtime.
 *
 * <p>All framework-neutral defaults, limits, and redaction invariants converge through
 * {@link #toRuntimeSettings()} so Spring Boot and Solon starters bind onto the exact same core
 * {@link RuntimeSettings} contract.
 *
 * @author kongweiguang
 */
@ConfigurationProperties(prefix = "ja.agent")
public class JaAgentProperties {
    private static final int DEFAULT_MAX_TOKENS = 4_096;

    private boolean enabled = true;
    @NestedConfigurationProperty
    private final ModelProperties model = new ModelProperties();
    private String systemPrompt = "";
    private String defaultProfile;
    private int maxTurns = 16;
    private Duration shutdownTimeout = Duration.ofSeconds(15L);
    private Duration executingClaimLease = Duration.ofSeconds(60L);
    private Boolean autoRecovery;
    private Duration recoveryInterval = AgentRuntime.DEFAULT_RECOVERY_INTERVAL;
    private int maxCachedSessions = AgentRuntime.DEFAULT_MAX_CACHED_SESSIONS;
    private QueueDrainMode steeringMode = QueueDrainMode.ONE_AT_A_TIME;
    private QueueDrainMode followUpMode = QueueDrainMode.ONE_AT_A_TIME;
    @NestedConfigurationProperty
    private final StoreProperties store = new StoreProperties();
    @NestedConfigurationProperty
    private final CompactionProperties compaction = new CompactionProperties();
    @NestedConfigurationProperty
    private final RetryProperties retry = new RetryProperties();
    @NestedConfigurationProperty
    private final BudgetProperties budget = new BudgetProperties();
    @NestedConfigurationProperty
    private final ToolExecutionProperties toolExecution = new ToolExecutionProperties();
    @NestedConfigurationProperty
    private final LoopGuardProperties loopGuard = new LoopGuardProperties();
    @NestedConfigurationProperty
    private final PromptCacheProperties promptCache = new PromptCacheProperties();
    @NestedConfigurationProperty
    private final AdmissionProperties admission = new AdmissionProperties();
    @NestedConfigurationProperty
    private final PendingQueueProperties pendingQueue = new PendingQueueProperties();
    @NestedConfigurationProperty
    private final HttpProperties http = new HttpProperties();
    @NestedConfigurationProperty
    private final SseProperties sse = new SseProperties();
    @NestedConfigurationProperty
    private final ObservabilityProperties observability = new ObservabilityProperties();
    @NestedConfigurationProperty
    private final ApprovalProperties approval = new ApprovalProperties();
    @NestedConfigurationProperty
    private final SubrunProperties subrun = new SubrunProperties();
    @NestedConfigurationProperty
    private final AttachmentProperties attachments = new AttachmentProperties();

    /**
     * Converts these mutable Spring-bound properties into an immutable, validated core
     * {@link RuntimeSettings} snapshot.
     *
     * <p>Centralizing the conversion prevents Spring Boot and Solon starters from drifting on
     * defaults, policy validation, or secret redaction.
     *
     * @return immutable framework-neutral runtime settings
     */
    public RuntimeSettings toRuntimeSettings() {
        ContextBudget contextBudget = compaction.toContextBudget();
        ContextPolicy contextPolicy = compaction.toContextPolicy(contextBudget);
        int resolvedMaxTokens = model.getMaxTokens() == null ? DEFAULT_MAX_TOKENS : model.getMaxTokens();
        return RuntimeSettings.builder()
                .provider(model.getProvider())
                .model(model.getName())
                .baseUrl(model.getBaseUrl())
                .credentialId(model.getCredentialId())
                .anonymous(model.isAnonymous())
                .apiKey(model.getApiKey())
                .apiProtocol(model.getApi())
                .systemPrompt(systemPrompt)
                .thinkingLevel(model.getThinkingLevel())
                .temperature(model.getTemperature())
                .maxTokens(resolvedMaxTokens)
                .ttftTimeout(model.getTtftTimeout())
                .maxTurns(maxTurns)
                .contextBudget(contextBudget)
                .contextPolicy(contextPolicy)
                .runBudget(budget.toRunBudget())
                .toolExecutionPolicy(toolExecution.toToolExecutionPolicy())
                .loopGuardPolicy(loopGuard.toLoopGuardPolicy())
                .promptCachePolicy(promptCache.toPromptCachePolicy())
                .admissionPolicy(admission.toExecutionAdmissionPolicy())
                .httpOptions(http.toTransportOptions())
                .shutdownTimeout(shutdownTimeout)
                .executingClaimLease(executingClaimLease)
                .sseBufferSize(sse.getBufferSize())
                .sseHeartbeatInterval(sse.getHeartbeatInterval())
                .sseMaxTimeout(sse.getMaxTimeout())
                .build();
    }

    /** Returns whether auto-configuration is enabled. */
    public boolean isEnabled() {
        return enabled;
    }

    /** Sets whether auto-configuration is enabled. */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /** Returns model route and request settings. */
    public ModelProperties getModel() {
        return model;
    }

    /** Returns the base system prompt. */
    public String getSystemPrompt() {
        return systemPrompt;
    }

    /** Sets the base system prompt. */
    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    /** Returns the optional default profile identifier selected when a run omits {@code profileId}. */
    public String getDefaultProfile() {
        return defaultProfile;
    }

    /** Sets the optional default profile identifier. */
    public void setDefaultProfile(String defaultProfile) {
        this.defaultProfile = defaultProfile;
    }

    /** Returns the maximum number of model turns in one run. */
    public int getMaxTurns() {
        return maxTurns;
    }

    /** Sets the maximum number of model turns in one run. */
    public void setMaxTurns(int maxTurns) {
        this.maxTurns = maxTurns;
    }

    /** Returns the finite deadline applied when closing the runtime and its sessions. */
    public Duration getShutdownTimeout() {
        return shutdownTimeout;
    }

    /** Sets the finite deadline applied when closing the runtime and its sessions. */
    public void setShutdownTimeout(Duration shutdownTimeout) {
        this.shutdownTimeout = shutdownTimeout;
    }

    /** Returns the active execution lease duration used for ownership fencing. */
    public Duration getExecutingClaimLease() {
        return executingClaimLease;
    }

    /** Sets the active execution lease duration used for ownership fencing. */
    public void setExecutingClaimLease(Duration executingClaimLease) {
        this.executingClaimLease = executingClaimLease;
    }

    /**
     * Returns the explicit auto-recovery setting, or {@code null} when resolved automatically
     * from {@link #getStore()}.
     */
    public Boolean getAutoRecovery() {
        return autoRecovery;
    }

    /**
     * Sets whether background recovery scanning starts automatically with the runtime ({@code null}
     * defaults to {@code true} for {@link StoreType#JDBC} and {@code false} otherwise).
     */
    public void setAutoRecovery(Boolean autoRecovery) {
        this.autoRecovery = autoRecovery;
    }

    /**
     * Resolves the effective auto-recovery flag using store-aware defaults when unspecified:
     * durable {@link StoreType#JDBC} defaults to {@code true}, while local stores default to
     * {@code false}.
     */
    public boolean resolveAutoRecovery() {
        return autoRecovery != null ? autoRecovery : store.getType() == StoreType.JDBC;
    }

    /** Returns the sweep interval used when background recovery scanning is enabled. */
    public Duration getRecoveryInterval() {
        return recoveryInterval;
    }

    /** Sets the sweep interval used when background recovery scanning is enabled. */
    public void setRecoveryInterval(Duration recoveryInterval) {
        this.recoveryInterval = recoveryInterval;
    }

    /** Returns the maximum number of idle session facades cached in memory. */
    public int getMaxCachedSessions() {
        return maxCachedSessions;
    }

    /** Sets the maximum number of idle session facades cached in memory. */
    public void setMaxCachedSessions(int maxCachedSessions) {
        this.maxCachedSessions = maxCachedSessions;
    }

    /** Returns the tool execution mode, delegating to {@link #getToolExecution()} as the single source. */
    public ToolExecutionMode getToolExecutionMode() {
        return toolExecution.getMode();
    }

    /** Sets the tool execution mode on {@link #getToolExecution()} so top-level and nested keys stay aligned. */
    public void setToolExecutionMode(ToolExecutionMode toolExecutionMode) {
        toolExecution.setMode(toolExecutionMode);
    }

    /** Returns the inner-loop steering queue policy. */
    public QueueDrainMode getSteeringMode() {
        return steeringMode;
    }

    /** Sets the inner-loop steering queue policy. */
    public void setSteeringMode(QueueDrainMode steeringMode) {
        this.steeringMode = steeringMode;
    }

    /** Returns the outer-loop follow-up queue policy. */
    public QueueDrainMode getFollowUpMode() {
        return followUpMode;
    }

    /** Sets the outer-loop follow-up queue policy. */
    public void setFollowUpMode(QueueDrainMode followUpMode) {
        this.followUpMode = followUpMode;
    }

    /** Returns session storage settings. */
    public StoreProperties getStore() {
        return store;
    }

    /** Returns compaction settings. */
    public CompactionProperties getCompaction() {
        return compaction;
    }

    /** Returns provider retry settings. */
    public RetryProperties getRetry() {
        return retry;
    }

    /** Returns default cumulative run budget settings. */
    public BudgetProperties getBudget() {
        return budget;
    }

    /** Returns tool execution timeout, concurrency, and replay settings. */
    public ToolExecutionProperties getToolExecution() {
        return toolExecution;
    }

    /** Returns loop-detection guard settings. */
    public LoopGuardProperties getLoopGuard() {
        return loopGuard;
    }

    /** Returns provider-neutral prompt-cache settings. */
    public PromptCacheProperties getPromptCache() {
        return promptCache;
    }

    /** Returns concurrency admission control settings. */
    public AdmissionProperties getAdmission() {
        return admission;
    }

    /** Returns memory bounds enforced on pending steering and follow-up queues. */
    public PendingQueueProperties getPendingQueue() {
        return pendingQueue;
    }

    /** Returns OkHttp provider transport timeout, dispatcher, and connection-pool settings. */
    public HttpProperties getHttp() {
        return http;
    }

    /** Returns SSE delivery buffer, heartbeat, poll interval, and maximum lifetime settings. */
    public SseProperties getSse() {
        return sse;
    }

    /** Returns optional observability middleware settings. */
    public ObservabilityProperties getObservability() {
        return observability;
    }

    /** Returns approval policy settings. */
    public ApprovalProperties getApproval() {
        return approval;
    }

    /** Returns sub-run policy settings. */
    public SubrunProperties getSubrun() {
        return subrun;
    }

    /** Returns attachment budget settings. */
    public AttachmentProperties getAttachments() {
        return attachments;
    }

    /** Supported built-in agent store types. */
    public enum StoreType {
        /** Keep sessions in process memory. */
        MEMORY,
        /** Persist one JSONL file per session. */
        JSONL,
        /** Persist sessions, runs, checkpoints, and journals via optional {@code ja-agent-store-jdbc}. */
        JDBC
    }

    /**
     * Model route and optional request defaults.
     *
     * @author kongweiguang
     */
    public static class ModelProperties {
        private String provider;
        private String name;
        /** Defaults to {@link ModelApi#OPENAI_COMPLETIONS}; the literal keeps metadata explicit. */
        private String api = "openai-completions";
        private String baseUrl;
        private String credentialId;
        private boolean anonymous;
        private String apiKey;
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private Double temperature;
        private Integer maxTokens;
        private Duration ttftTimeout;

        /** Returns the provider identifier. */
        public String getProvider() {
            return provider;
        }

        /** Sets the provider identifier. */
        public void setProvider(String provider) {
            this.provider = provider;
        }

        /** Returns the upstream model name. */
        public String getName() {
            return name;
        }

        /** Sets the upstream model name. */
        public void setName(String name) {
            this.name = name;
        }

        /** Returns the open protocol identifier. */
        public String getApi() {
            return api;
        }

        /** Sets the open protocol identifier. */
        public void setApi(String api) {
            this.api = api;
        }

        /** Returns the optional provider base URL. */
        public String getBaseUrl() {
            return baseUrl;
        }

        /** Sets the optional provider base URL. */
        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
        }

        /** Returns the credential lookup id, never the credential itself. */
        public String getCredentialId() {
            return credentialId;
        }

        /** Sets the credential lookup id. */
        public void setCredentialId(String credentialId) {
            this.credentialId = credentialId;
        }

        /** Returns whether this route intentionally sends no credential. */
        public boolean isAnonymous() {
            return anonymous;
        }

        /** Sets whether this route intentionally sends no credential. */
        public void setAnonymous(boolean anonymous) {
            this.anonymous = anonymous;
        }

        /** Returns the optional local-development API key without exposing it to JSON serialization. */
        @JsonIgnore
        public String getApiKey() {
            return apiKey;
        }

        /** Sets the optional local-development API key. */
        public void setApiKey(String apiKey) {
            this.apiKey = apiKey;
        }

        /** Returns the requested reasoning level. */
        public ThinkingLevel getThinkingLevel() {
            return thinkingLevel;
        }

        /** Sets the requested reasoning level. */
        public void setThinkingLevel(ThinkingLevel thinkingLevel) {
            this.thinkingLevel = thinkingLevel;
        }

        /** Returns the optional default sampling temperature. */
        public Double getTemperature() {
            return temperature;
        }

        /** Sets the optional default sampling temperature. */
        public void setTemperature(Double temperature) {
            this.temperature = temperature;
        }

        /** Returns the optional output token bound; {@code null} falls back to core defaults. */
        public Integer getMaxTokens() {
            return maxTokens;
        }

        /** Sets the optional output token bound. */
        public void setMaxTokens(Integer maxTokens) {
            this.maxTokens = maxTokens;
        }

        /** Returns the optional time-to-first-effective-output timeout ({@code null} disables TTFT guard). */
        public Duration getTtftTimeout() {
            return ttftTimeout;
        }

        /** Sets the optional time-to-first-effective-output timeout. */
        public void setTtftTimeout(Duration ttftTimeout) {
            this.ttftTimeout = ttftTimeout;
        }

        /** Returns a diagnostic representation with the credential always redacted. */
        @Override
        public String toString() {
            return "ModelProperties(provider=" + provider
                    + ", name=" + name
                    + ", api=" + api
                    + ", baseUrl=" + (baseUrl == null
                            ? null
                            : ModelRouteSupport.redactEndpoint(baseUrl))
                    + ", credentialId=" + credentialId
                    + ", anonymous=" + anonymous
                    + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<empty>" : "<redacted>")
                    + ", thinkingLevel=" + thinkingLevel
                    + ", temperature=" + temperature
                    + ", maxTokens=" + maxTokens
                    + ", ttftTimeout=" + ttftTimeout
                    + ")";
        }
    }

    /**
     * Session store selection.
     *
     * @author kongweiguang
     */
    public static class StoreProperties {
        private StoreType type = StoreType.MEMORY;
        private String directory;
        private boolean autoInstallSchema;

        /** Returns the selected store type. */
        public StoreType getType() {
            return type;
        }

        /** Sets the selected store type. */
        public void setType(StoreType type) {
            this.type = type;
        }

        /** Returns the JSONL directory, or {@code null} to use the local temporary default. */
        public String getDirectory() {
            return directory;
        }

        /** Sets the JSONL directory. */
        public void setDirectory(String directory) {
            this.directory = directory;
        }

        /**
         * Returns whether {@code JdbcAgentSchema.install(DataSource)} runs automatically at startup;
         * defaults to {@code false} so production deployments verify schemas instead of mutating DDL.
         */
        public boolean isAutoInstallSchema() {
            return autoInstallSchema;
        }

        /** Sets whether startup installs the JDBC schema automatically instead of only verifying it. */
        public void setAutoInstallSchema(boolean autoInstallSchema) {
            this.autoInstallSchema = autoInstallSchema;
        }
    }

    /**
     * Default cumulative run budget ceilings enforced across model calls, tools, tokens, time, and cost.
     *
     * @author kongweiguang
     */
    public static class BudgetProperties {
        private Integer maxModelCalls;
        private Integer maxToolCalls;
        private Long maxInputTokens;
        private Long maxOutputTokens;
        private Long maxTotalTokens;
        private Duration maxActiveDuration;
        private Instant deadline;
        private BigDecimal maxCostAmount;
        private String maxCostCurrency;
        private CostPolicy costPolicy = CostPolicy.TRACK_IF_AVAILABLE;

        /** Builds an immutable {@link RunBudget}, pairing cost amount and currency explicitly. */
        public RunBudget toRunBudget() {
            MoneyAmount maxCost = null;
            if (maxCostAmount != null) {
                if (maxCostCurrency == null || maxCostCurrency.isBlank()) {
                    throw new IllegalArgumentException(
                            "ja.agent.budget.max-cost-currency must not be blank when maxCostAmount is set");
                }
                maxCost = new MoneyAmount(maxCostAmount, maxCostCurrency);
            }
            return RunBudget.builder()
                    .maxModelCalls(maxModelCalls)
                    .maxToolCalls(maxToolCalls)
                    .maxInputTokens(maxInputTokens)
                    .maxOutputTokens(maxOutputTokens)
                    .maxTotalTokens(maxTotalTokens)
                    .maxActiveDuration(maxActiveDuration)
                    .deadline(deadline)
                    .maxCost(maxCost)
                    .costPolicy(costPolicy)
                    .build();
        }

        /** Returns the maximum number of model calls per run, or {@code null} if uncapped. */
        public Integer getMaxModelCalls() {
            return maxModelCalls;
        }

        /** Sets the maximum number of model calls per run. */
        public void setMaxModelCalls(Integer maxModelCalls) {
            this.maxModelCalls = maxModelCalls;
        }

        /** Returns the maximum number of tool calls per run, or {@code null} if uncapped. */
        public Integer getMaxToolCalls() {
            return maxToolCalls;
        }

        /** Sets the maximum number of tool calls per run. */
        public void setMaxToolCalls(Integer maxToolCalls) {
            this.maxToolCalls = maxToolCalls;
        }

        /** Returns the maximum cumulative input tokens per run, or {@code null} if uncapped. */
        public Long getMaxInputTokens() {
            return maxInputTokens;
        }

        /** Sets the maximum cumulative input tokens per run. */
        public void setMaxInputTokens(Long maxInputTokens) {
            this.maxInputTokens = maxInputTokens;
        }

        /** Returns the maximum cumulative output tokens per run, or {@code null} if uncapped. */
        public Long getMaxOutputTokens() {
            return maxOutputTokens;
        }

        /** Sets the maximum cumulative output tokens per run. */
        public void setMaxOutputTokens(Long maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
        }

        /** Returns the maximum cumulative total tokens per run, or {@code null} if uncapped. */
        public Long getMaxTotalTokens() {
            return maxTotalTokens;
        }

        /** Sets the maximum cumulative total tokens per run. */
        public void setMaxTotalTokens(Long maxTotalTokens) {
            this.maxTotalTokens = maxTotalTokens;
        }

        /** Returns the maximum active duration excluding suspension waits, or {@code null} if uncapped. */
        public Duration getMaxActiveDuration() {
            return maxActiveDuration;
        }

        /** Sets the maximum active duration excluding suspension waits. */
        public void setMaxActiveDuration(Duration maxActiveDuration) {
            this.maxActiveDuration = maxActiveDuration;
        }

        /** Returns the absolute wall-clock deadline, or {@code null} if uncapped. */
        public Instant getDeadline() {
            return deadline;
        }

        /** Sets the absolute wall-clock deadline. */
        public void setDeadline(Instant deadline) {
            this.deadline = deadline;
        }

        /** Returns the optional monetary cost ceiling amount. */
        public BigDecimal getMaxCostAmount() {
            return maxCostAmount;
        }

        /** Sets the optional monetary cost ceiling amount. */
        public void setMaxCostAmount(BigDecimal maxCostAmount) {
            this.maxCostAmount = maxCostAmount;
        }

        /** Returns the ISO 3-letter currency code paired with {@link #getMaxCostAmount()}. */
        public String getMaxCostCurrency() {
            return maxCostCurrency;
        }

        /** Sets the ISO 3-letter currency code paired with {@link #getMaxCostAmount()}. */
        public void setMaxCostCurrency(String maxCostCurrency) {
            this.maxCostCurrency = maxCostCurrency;
        }

        /** Returns the pricing-strictness policy controlling missing-pricing behavior. */
        public CostPolicy getCostPolicy() {
            return costPolicy;
        }

        /** Sets the pricing-strictness policy controlling missing-pricing behavior. */
        public void setCostPolicy(CostPolicy costPolicy) {
            this.costPolicy = costPolicy == null ? CostPolicy.TRACK_IF_AVAILABLE : costPolicy;
        }
    }

    /**
     * Tool invocation timeout, batch execution mode, concurrency, and safe-replay bounds.
     *
     * @author kongweiguang
     */
    public static class ToolExecutionProperties {
        private Duration timeout = Duration.ofSeconds(30L);
        private ToolExecutionMode mode = ToolExecutionMode.PARALLEL;
        private int maxConcurrent = 8;
        private int maxReplayAttempts = 1;

        /** Builds an immutable {@link ToolExecutionPolicy}. */
        public ToolExecutionPolicy toToolExecutionPolicy() {
            return new ToolExecutionPolicy(timeout, mode, maxConcurrent, maxReplayAttempts);
        }

        /** Returns the per-tool invocation timeout. */
        public Duration getTimeout() {
            return timeout;
        }

        /** Sets the per-tool invocation timeout. */
        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        /** Returns the batch tool execution mode. */
        public ToolExecutionMode getMode() {
            return mode;
        }

        /** Sets the batch tool execution mode. */
        public void setMode(ToolExecutionMode mode) {
            this.mode = mode;
        }

        /** Returns the maximum number of concurrent tool calls per batch. */
        public int getMaxConcurrent() {
            return maxConcurrent;
        }

        /** Sets the maximum number of concurrent tool calls per batch. */
        public void setMaxConcurrent(int maxConcurrent) {
            this.maxConcurrent = maxConcurrent;
        }

        /** Returns the maximum automated safe-replay attempts per tool intent. */
        public int getMaxReplayAttempts() {
            return maxReplayAttempts;
        }

        /** Sets the maximum automated safe-replay attempts per tool intent. */
        public void setMaxReplayAttempts(int maxReplayAttempts) {
            this.maxReplayAttempts = maxReplayAttempts;
        }
    }

    /**
     * Repeated-call and consecutive-failure loop guard settings.
     *
     * @author kongweiguang
     */
    public static class LoopGuardProperties {
        private boolean enabled = true;
        private int windowSize = 8;
        private int repeatThreshold = 3;
        private int consecutiveFailureThreshold = 3;
        private Set<String> exemptTools = Set.of("ask_user", "wait_subtasks");

        /** Builds an immutable {@link LoopGuardPolicy}, collapsing disabled configurations cleanly. */
        public LoopGuardPolicy toLoopGuardPolicy() {
            if (!enabled) {
                return LoopGuardPolicy.disabled();
            }
            return new LoopGuardPolicy(
                    true, windowSize, repeatThreshold, consecutiveFailureThreshold, exemptTools);
        }

        /** Returns whether loop detection is enabled. */
        public boolean isEnabled() {
            return enabled;
        }

        /** Sets whether loop detection is enabled. */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /** Returns the sliding observation window size. */
        public int getWindowSize() {
            return windowSize;
        }

        /** Sets the sliding observation window size. */
        public void setWindowSize(int windowSize) {
            this.windowSize = windowSize;
        }

        /** Returns the repeated identical call threshold. */
        public int getRepeatThreshold() {
            return repeatThreshold;
        }

        /** Sets the repeated identical call threshold. */
        public void setRepeatThreshold(int repeatThreshold) {
            this.repeatThreshold = repeatThreshold;
        }

        /** Returns the consecutive tool failure threshold. */
        public int getConsecutiveFailureThreshold() {
            return consecutiveFailureThreshold;
        }

        /** Sets the consecutive tool failure threshold. */
        public void setConsecutiveFailureThreshold(int consecutiveFailureThreshold) {
            this.consecutiveFailureThreshold = consecutiveFailureThreshold;
        }

        /** Returns tool names exempted from loop detection. */
        public Set<String> getExemptTools() {
            return exemptTools;
        }

        /** Sets tool names exempted from loop detection. */
        public void setExemptTools(Set<String> exemptTools) {
            this.exemptTools = copySet(exemptTools);
        }
    }

    /**
     * Provider-neutral prompt caching hints mapped by each protocol adapter.
     *
     * @author kongweiguang
     */
    public static class PromptCacheProperties {
        private PromptCachePolicy.Mode mode = PromptCachePolicy.Mode.OFF;
        private String cacheKey;
        private String retention;
        private boolean cacheSystemPrompt;
        private boolean cacheTools;
        private boolean cacheHistoryBreakpoint;

        /** Builds an immutable {@link PromptCachePolicy}, ensuring {@code OFF} clears all flags. */
        public PromptCachePolicy toPromptCachePolicy() {
            if (mode == null || mode == PromptCachePolicy.Mode.OFF) {
                return PromptCachePolicy.off();
            }
            return new PromptCachePolicy(
                    mode, cacheKey, retention, cacheSystemPrompt, cacheTools, cacheHistoryBreakpoint);
        }

        /** Returns the caching strategy mode. */
        public PromptCachePolicy.Mode getMode() {
            return mode;
        }

        /** Sets the caching strategy mode. */
        public void setMode(PromptCachePolicy.Mode mode) {
            this.mode = mode;
        }

        /** Returns the optional routing cache key. */
        public String getCacheKey() {
            return cacheKey;
        }

        /** Sets the optional routing cache key. */
        public void setCacheKey(String cacheKey) {
            this.cacheKey = cacheKey;
        }

        /** Returns the optional provider retention hint (such as {@code 5m} or {@code 1h}). */
        public String getRetention() {
            return retention;
        }

        /** Sets the optional provider retention hint. */
        public void setRetention(String retention) {
            this.retention = retention;
        }

        /** Returns whether the stable system prompt prefix is cached. */
        public boolean isCacheSystemPrompt() {
            return cacheSystemPrompt;
        }

        /** Sets whether the stable system prompt prefix is cached. */
        public void setCacheSystemPrompt(boolean cacheSystemPrompt) {
            this.cacheSystemPrompt = cacheSystemPrompt;
        }

        /** Returns whether the stable tool definition block is cached. */
        public boolean isCacheTools() {
            return cacheTools;
        }

        /** Sets whether the stable tool definition block is cached. */
        public void setCacheTools(boolean cacheTools) {
            this.cacheTools = cacheTools;
        }

        /** Returns whether a breakpoint is placed on conversation history. */
        public boolean isCacheHistoryBreakpoint() {
            return cacheHistoryBreakpoint;
        }

        /** Sets whether a breakpoint is placed on conversation history. */
        public void setCacheHistoryBreakpoint(boolean cacheHistoryBreakpoint) {
            this.cacheHistoryBreakpoint = cacheHistoryBreakpoint;
        }
    }

    /**
     * Global, per-tenant, and tool-level concurrency admission caps.
     *
     * @author kongweiguang
     */
    public static class AdmissionProperties {
        private int maxGlobalConcurrentRuns = 64;
        private int maxTenantConcurrentRuns = 16;
        private int maxConcurrentToolsPerRun = 4;
        private int maxGlobalConcurrentTools = 32;
        private Duration acquireTimeout = Duration.ofSeconds(10L);

        /** Builds an immutable {@link ExecutionAdmissionPolicy}. */
        public ExecutionAdmissionPolicy toExecutionAdmissionPolicy() {
            return new ExecutionAdmissionPolicy(
                    maxGlobalConcurrentRuns,
                    maxTenantConcurrentRuns,
                    maxConcurrentToolsPerRun,
                    maxGlobalConcurrentTools,
                    acquireTimeout);
        }

        /** Returns the global concurrent active run limit. */
        public int getMaxGlobalConcurrentRuns() {
            return maxGlobalConcurrentRuns;
        }

        /** Sets the global concurrent active run limit. */
        public void setMaxGlobalConcurrentRuns(int maxGlobalConcurrentRuns) {
            this.maxGlobalConcurrentRuns = maxGlobalConcurrentRuns;
        }

        /** Returns the per-tenant concurrent active run limit. */
        public int getMaxTenantConcurrentRuns() {
            return maxTenantConcurrentRuns;
        }

        /** Sets the per-tenant concurrent active run limit. */
        public void setMaxTenantConcurrentRuns(int maxTenantConcurrentRuns) {
            this.maxTenantConcurrentRuns = maxTenantConcurrentRuns;
        }

        /** Returns the concurrent tool limit per run. */
        public int getMaxConcurrentToolsPerRun() {
            return maxConcurrentToolsPerRun;
        }

        /** Sets the concurrent tool limit per run. */
        public void setMaxConcurrentToolsPerRun(int maxConcurrentToolsPerRun) {
            this.maxConcurrentToolsPerRun = maxConcurrentToolsPerRun;
        }

        /** Returns the global concurrent tool limit. */
        public int getMaxGlobalConcurrentTools() {
            return maxGlobalConcurrentTools;
        }

        /** Sets the global concurrent tool limit. */
        public void setMaxGlobalConcurrentTools(int maxGlobalConcurrentTools) {
            this.maxGlobalConcurrentTools = maxGlobalConcurrentTools;
        }

        /** Returns the maximum wait duration when acquiring an admission permit. */
        public Duration getAcquireTimeout() {
            return acquireTimeout;
        }

        /** Sets the maximum wait duration when acquiring an admission permit. */
        public void setAcquireTimeout(Duration acquireTimeout) {
            this.acquireTimeout = acquireTimeout;
        }
    }

    /**
     * Memory bounds enforced on per-session steering and follow-up message queues.
     *
     * @author kongweiguang
     */
    public static class PendingQueueProperties {
        private int maxItems = PendingQueuePolicy.defaults().maxItems();
        private long maxBytes = PendingQueuePolicy.defaults().maxBytes();

        /** Converts bound settings to core's immutable {@link PendingQueuePolicy}. */
        public PendingQueuePolicy toPendingQueuePolicy() {
            return new PendingQueuePolicy(maxItems, maxBytes);
        }

        /** Returns the maximum number of queued pending messages. */
        public int getMaxItems() {
            return maxItems;
        }

        /** Sets the maximum number of queued pending messages. */
        public void setMaxItems(int maxItems) {
            this.maxItems = maxItems;
        }

        /** Returns the maximum cumulative payload bytes permitted in a pending queue. */
        public long getMaxBytes() {
            return maxBytes;
        }

        /** Sets the maximum cumulative payload bytes permitted in a pending queue. */
        public void setMaxBytes(long maxBytes) {
            this.maxBytes = maxBytes;
        }
    }

    /**
     * OkHttp provider transport timeout, dispatcher, and connection-pool settings.
     *
     * @author kongweiguang
     */
    public static class HttpProperties {
        private Duration connectTimeout = OkHttpTransportOptions.DEFAULT_CONNECT_TIMEOUT;
        private Duration readTimeout = OkHttpTransportOptions.DEFAULT_READ_TIMEOUT;
        private Duration writeTimeout = OkHttpTransportOptions.DEFAULT_WRITE_TIMEOUT;
        private Duration callTimeout;
        private int maxRequests = OkHttpTransportOptions.DEFAULT_MAX_REQUESTS;
        private int maxRequestsPerHost = OkHttpTransportOptions.DEFAULT_MAX_REQUESTS_PER_HOST;
        private int maxIdleConnections = OkHttpTransportOptions.DEFAULT_MAX_IDLE_CONNECTIONS;
        private Duration keepAliveDuration = OkHttpTransportOptions.DEFAULT_KEEP_ALIVE_DURATION;

        /** Builds an immutable validated {@link OkHttpTransportOptions} snapshot. */
        public OkHttpTransportOptions toTransportOptions() {
            return new OkHttpTransportOptions(
                    connectTimeout,
                    readTimeout,
                    writeTimeout,
                    callTimeout,
                    maxRequests,
                    maxRequestsPerHost,
                    maxIdleConnections,
                    keepAliveDuration);
        }

        /** Returns the TCP/TLS connect timeout. */
        public Duration getConnectTimeout() {
            return connectTimeout;
        }

        /** Sets the TCP/TLS connect timeout. */
        public void setConnectTimeout(Duration connectTimeout) {
            this.connectTimeout = connectTimeout;
        }

        /** Returns the socket read timeout. */
        public Duration getReadTimeout() {
            return readTimeout;
        }

        /** Sets the socket read timeout. */
        public void setReadTimeout(Duration readTimeout) {
            this.readTimeout = readTimeout;
        }

        /** Returns the socket write timeout. */
        public Duration getWriteTimeout() {
            return writeTimeout;
        }

        /** Sets the socket write timeout. */
        public void setWriteTimeout(Duration writeTimeout) {
            this.writeTimeout = writeTimeout;
        }

        /** Returns the optional overall call timeout, or {@code null} when uncapped. */
        public Duration getCallTimeout() {
            return callTimeout;
        }

        /** Sets the optional overall call timeout ({@code null} disables it). */
        public void setCallTimeout(Duration callTimeout) {
            this.callTimeout = callTimeout;
        }

        /** Returns the maximum total concurrent dispatcher requests. */
        public int getMaxRequests() {
            return maxRequests;
        }

        /** Sets the maximum total concurrent dispatcher requests. */
        public void setMaxRequests(int maxRequests) {
            this.maxRequests = maxRequests;
        }

        /** Returns the maximum concurrent dispatcher requests per host. */
        public int getMaxRequestsPerHost() {
            return maxRequestsPerHost;
        }

        /** Sets the maximum concurrent dispatcher requests per host. */
        public void setMaxRequestsPerHost(int maxRequestsPerHost) {
            this.maxRequestsPerHost = maxRequestsPerHost;
        }

        /** Returns the maximum idle pooled connections. */
        public int getMaxIdleConnections() {
            return maxIdleConnections;
        }

        /** Sets the maximum idle pooled connections. */
        public void setMaxIdleConnections(int maxIdleConnections) {
            this.maxIdleConnections = maxIdleConnections;
        }

        /** Returns the idle connection keep-alive duration. */
        public Duration getKeepAliveDuration() {
            return keepAliveDuration;
        }

        /** Sets the idle connection keep-alive duration. */
        public void setKeepAliveDuration(Duration keepAliveDuration) {
            this.keepAliveDuration = keepAliveDuration;
        }
    }

    /**
     * Streaming delivery buffer capacity, keep-alive heartbeat interval, journal polling cadence,
     * and maximum stream timeout.
     *
     * @author kongweiguang
     */
    public static class SseProperties {
        private int bufferSize = 256;
        private Duration heartbeatInterval = Duration.ofSeconds(15L);
        private Duration maxTimeout = Duration.ofMinutes(10L);
        private Duration journalPollInterval = EventDeliveryOptions.DEFAULT_JOURNAL_POLL_INTERVAL;

        /** Returns the bounded per-subscriber live event buffer size. */
        public int getBufferSize() {
            return bufferSize;
        }

        /** Sets the bounded per-subscriber live event buffer size. */
        public void setBufferSize(int bufferSize) {
            this.bufferSize = bufferSize;
        }

        /** Returns the keep-alive heartbeat interval. */
        public Duration getHeartbeatInterval() {
            return heartbeatInterval;
        }

        /** Sets the keep-alive heartbeat interval. */
        public void setHeartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
        }

        /** Returns the maximum allowed lifetime for one SSE subscription. */
        public Duration getMaxTimeout() {
            return maxTimeout;
        }

        /** Sets the maximum allowed lifetime for one SSE subscription. */
        public void setMaxTimeout(Duration maxTimeout) {
            this.maxTimeout = maxTimeout;
        }

        /** Returns the coalesced durable journal catch-up poll interval. */
        public Duration getJournalPollInterval() {
            return journalPollInterval;
        }

        /** Sets the coalesced durable journal catch-up poll interval. */
        public void setJournalPollInterval(Duration journalPollInterval) {
            this.journalPollInterval = journalPollInterval;
        }
    }

    /**
     * Context-window and automatic compaction policy.
     *
     * @author kongweiguang
     */
    public static class CompactionProperties {
        private boolean enabled = true;
        private int contextWindowTokens = 128_000;
        private int outputReserveTokens = 8_192;
        private double autoCompactThreshold = 0.80;
        private int keepRecentTurns = 4;
        private int keepRecentTokens = 16_384;
        private double targetUtilization = 0.55;
        private int safetyMarginTokens = 2_048;
        @NestedConfigurationProperty
        private final PruningProperties pruning = new PruningProperties();
        @NestedConfigurationProperty
        private final SummaryProperties summary = new SummaryProperties();
        @NestedConfigurationProperty
        private final OverflowRecoveryProperties overflowRecovery = new OverflowRecoveryProperties();

        /** Builds the immutable {@link ContextBudget} from bound window settings. */
        public ContextBudget toContextBudget() {
            return new ContextBudget(
                    contextWindowTokens,
                    outputReserveTokens,
                    autoCompactThreshold,
                    keepRecentTurns);
        }

        /**
         * Builds the immutable {@link ContextPolicy} while clamping reserves so small test windows
         * satisfy compaction invariants without failing startup.
         */
        public ContextPolicy toContextPolicy(ContextBudget budget) {
            int usable = budget.usableInputTokens();
            int safetyMargin = safetyMarginTokens < 0
                    ? safetyMarginTokens
                    : Math.min(safetyMarginTokens, usable / 10);
            int keepRecent = keepRecentTokens <= 0
                    ? keepRecentTokens
                    : Math.min(keepRecentTokens, Math.max(1, usable / 2));
            double targetUtil = Double.isFinite(targetUtilization)
                    && targetUtilization > 0.0
                    && targetUtilization <= 1.0
                    ? Math.min(targetUtilization, budget.autoCompactThreshold())
                    : targetUtilization;
            int rawProtected = pruning.getProtectRecentTokens();
            int protectedTools = rawProtected < 0
                    ? rawProtected
                    : Math.min(rawProtected, usable / 4);
            int rawMaxSummary = summary.getMaxTokens();
            int maxSummaryCap = Math.max(1, Math.max(budget.outputReserveTokens(), usable / 4));
            int maxSummary = rawMaxSummary <= 0
                    ? rawMaxSummary
                    : Math.max(1, Math.min(rawMaxSummary, maxSummaryCap));
            return new ContextPolicy(
                    budget,
                    enabled,
                    safetyMargin,
                    keepRecent,
                    targetUtil,
                    protectedTools,
                    maxSummary,
                    summary.getMaxCalls(),
                    pruning.isEnabled(),
                    overflowRecovery.isEnabled(),
                    overflowRecovery.getMaxAttempts());
        }

        /** Returns whether automatic threshold compaction is enabled. */
        public boolean isEnabled() {
            return enabled;
        }

        /** Sets whether automatic threshold compaction is enabled. */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /** Returns the total context window in tokens. */
        public int getContextWindowTokens() {
            return contextWindowTokens;
        }

        /** Sets the total context window in tokens. */
        public void setContextWindowTokens(int contextWindowTokens) {
            this.contextWindowTokens = contextWindowTokens;
        }

        /** Returns the tokens reserved for assistant output. */
        public int getOutputReserveTokens() {
            return outputReserveTokens;
        }

        /** Sets the tokens reserved for assistant output. */
        public void setOutputReserveTokens(int outputReserveTokens) {
            this.outputReserveTokens = outputReserveTokens;
        }

        /** Returns the automatic compaction threshold. */
        public double getAutoCompactThreshold() {
            return autoCompactThreshold;
        }

        /** Sets the automatic compaction threshold. */
        public void setAutoCompactThreshold(double autoCompactThreshold) {
            this.autoCompactThreshold = autoCompactThreshold;
        }

        /** Returns the number of recent turns retained during compaction. */
        public int getKeepRecentTurns() {
            return keepRecentTurns;
        }

        /** Sets the number of recent turns retained during compaction. */
        public void setKeepRecentTurns(int keepRecentTurns) {
            this.keepRecentTurns = keepRecentTurns;
        }

        /** Returns the target token budget of recent history retained verbatim. */
        public int getKeepRecentTokens() {
            return keepRecentTokens;
        }

        /** Sets the target token budget of recent history retained verbatim. */
        public void setKeepRecentTokens(int keepRecentTokens) {
            this.keepRecentTokens = keepRecentTokens;
        }

        /** Returns the fraction of effective input limit targeted after compaction. */
        public double getTargetUtilization() {
            return targetUtilization;
        }

        /** Sets the fraction of effective input limit targeted after compaction. */
        public void setTargetUtilization(double targetUtilization) {
            this.targetUtilization = targetUtilization;
        }

        /** Returns the safety margin subtracted from usable input to absorb estimator drift. */
        public int getSafetyMarginTokens() {
            return safetyMarginTokens;
        }

        /** Sets the safety margin subtracted from usable input to absorb estimator drift. */
        public void setSafetyMarginTokens(int safetyMarginTokens) {
            this.safetyMarginTokens = safetyMarginTokens;
        }

        /** Returns stale tool observation pruning settings. */
        public PruningProperties getPruning() {
            return pruning;
        }

        /** Returns compaction summary generation settings. */
        public SummaryProperties getSummary() {
            return summary;
        }

        /** Returns reactive provider overflow recovery settings. */
        public OverflowRecoveryProperties getOverflowRecovery() {
            return overflowRecovery;
        }

        /** Summarization mode used when building the default summary generator. */
        public enum SummaryMode {
            /** Always use the offline deterministic summary generator. */
            DETERMINISTIC,
            /** Always call the resolved model provider for rolling summaries with deterministic fallback. */
            MODEL,
            /** Use model summarization on non-mock routes and deterministic summarization on mock routes. */
            AUTO
        }

        /**
         * Settings for pruning stale large tool observations before summarization.
         *
         * @author kongweiguang
         */
        public static class PruningProperties {
            private boolean enabled = true;
            private int protectRecentTokens = 8_192;
            private int maxPreviewChars = 1_200;

            /** Returns whether stale tool observation pruning is enabled. */
            public boolean isEnabled() {
                return enabled;
            }

            /** Sets whether stale tool observation pruning is enabled. */
            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            /** Returns the token budget protecting recent tool observations from pruning. */
            public int getProtectRecentTokens() {
                return protectRecentTokens;
            }

            /** Sets the token budget protecting recent tool observations from pruning. */
            public void setProtectRecentTokens(int protectRecentTokens) {
                this.protectRecentTokens = protectRecentTokens;
            }

            /** Returns the maximum preview characters retained when pruning a tool observation. */
            public int getMaxPreviewChars() {
                return maxPreviewChars;
            }

            /** Sets the maximum preview characters retained when pruning a tool observation. */
            public void setMaxPreviewChars(int maxPreviewChars) {
                this.maxPreviewChars = maxPreviewChars;
            }
        }

        /**
         * Summary generation mode, bounds, and optional dedicated model route override.
         *
         * @author kongweiguang
         */
        public static class SummaryProperties {
            private SummaryMode mode = SummaryMode.DETERMINISTIC;
            private int maxTokens = 3_072;
            private int maxCalls = 4;
            private String modelProvider;
            private String modelName;
            private String modelApi;
            private String modelBaseUrl;
            private String modelCredentialId;
            private boolean modelAnonymous;

            /** Returns the summarization mode. */
            public SummaryMode getMode() {
                return mode;
            }

            /** Sets the summarization mode. */
            public void setMode(SummaryMode mode) {
                this.mode = mode;
            }

            /** Returns the maximum output tokens requested for each summarization call. */
            public int getMaxTokens() {
                return maxTokens;
            }

            /** Sets the maximum output tokens requested for each summarization call. */
            public void setMaxTokens(int maxTokens) {
                this.maxTokens = maxTokens;
            }

            /** Returns the maximum sequential summarization calls allowed per compaction. */
            public int getMaxCalls() {
                return maxCalls;
            }

            /** Sets the maximum sequential summarization calls allowed per compaction. */
            public void setMaxCalls(int maxCalls) {
                this.maxCalls = maxCalls;
            }

            /** Returns the optional dedicated summary provider identifier. */
            public String getModelProvider() {
                return modelProvider;
            }

            /** Sets the optional dedicated summary provider identifier. */
            public void setModelProvider(String modelProvider) {
                this.modelProvider = modelProvider;
            }

            /** Returns the optional dedicated summary model name. */
            public String getModelName() {
                return modelName;
            }

            /** Sets the optional dedicated summary model name. */
            public void setModelName(String modelName) {
                this.modelName = modelName;
            }

            /** Returns the optional dedicated summary protocol identifier. */
            public String getModelApi() {
                return modelApi;
            }

            /** Sets the optional dedicated summary protocol identifier. */
            public void setModelApi(String modelApi) {
                this.modelApi = modelApi;
            }

            /** Returns the optional dedicated summary protocol base URL. */
            public String getModelBaseUrl() {
                return modelBaseUrl;
            }

            /** Sets the optional dedicated summary protocol base URL. */
            public void setModelBaseUrl(String modelBaseUrl) {
                this.modelBaseUrl = modelBaseUrl;
            }

            /** Returns the optional dedicated summary credential lookup id. */
            public String getModelCredentialId() {
                return modelCredentialId;
            }

            /** Sets the optional dedicated summary credential lookup id. */
            public void setModelCredentialId(String modelCredentialId) {
                this.modelCredentialId = modelCredentialId;
            }

            /** Returns whether the dedicated summary route intentionally sends no credential. */
            public boolean isModelAnonymous() {
                return modelAnonymous;
            }

            /** Sets whether the dedicated summary route intentionally sends no credential. */
            public void setModelAnonymous(boolean modelAnonymous) {
                this.modelAnonymous = modelAnonymous;
            }
        }

        /**
         * Settings for reactive compaction triggered by provider context-length overflow.
         *
         * @author kongweiguang
         */
        public static class OverflowRecoveryProperties {
            private boolean enabled = true;
            private int maxAttempts = 1;

            /** Returns whether reactive overflow recovery compaction is enabled. */
            public boolean isEnabled() {
                return enabled;
            }

            /** Sets whether reactive overflow recovery compaction is enabled. */
            public void setEnabled(boolean enabled) {
                this.enabled = enabled;
            }

            /** Returns the maximum reactive overflow recovery attempts per request. */
            public int getMaxAttempts() {
                return maxAttempts;
            }

            /** Sets the maximum reactive overflow recovery attempts per request. */
            public void setMaxAttempts(int maxAttempts) {
                this.maxAttempts = maxAttempts;
            }
        }
    }

    /**
     * Bounded exponential retry policy for provider requests.
     *
     * @author kongweiguang
     */
    public static class RetryProperties {
        private int maxAttempts = 3;
        private Duration initialDelay = Duration.ofMillis(300L);
        private Duration maxDelay = Duration.ofSeconds(10L);

        /** Returns the maximum attempts including the initial request. */
        public int getMaxAttempts() {
            return maxAttempts;
        }

        /** Sets the maximum attempts including the initial request. */
        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        /** Returns the initial retry delay. */
        public Duration getInitialDelay() {
            return initialDelay;
        }

        /** Sets the initial retry delay. */
        public void setInitialDelay(Duration initialDelay) {
            this.initialDelay = initialDelay;
        }

        /** Returns the maximum retry delay. */
        public Duration getMaxDelay() {
            return maxDelay;
        }

        /** Sets the maximum retry delay. */
        public void setMaxDelay(Duration maxDelay) {
            this.maxDelay = maxDelay;
        }
    }

    /**
     * Optional observability auto-configuration and low-cardinality allowlists.
     *
     * @author kongweiguang
     */
    public static class ObservabilityProperties {
        private boolean enabled = true;
        private boolean metricsEnabled = true;
        private boolean tracingEnabled;
        private boolean histogramEnabled;
        private Set<String> allowedProviders = Set.of("openai", "anthropic", "google", "mock");
        private Set<String> allowedModels = Set.of();
        private Set<String> allowedToolNames = Set.of();

        /** Returns whether the observability auto-configuration is active. */
        public boolean isEnabled() {
            return enabled;
        }

        /** Sets whether the observability auto-configuration is active. */
        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        /** Returns whether Micrometer metrics are enabled. */
        public boolean isMetricsEnabled() {
            return metricsEnabled;
        }

        /** Sets whether Micrometer metrics are enabled. */
        public void setMetricsEnabled(boolean metricsEnabled) {
            this.metricsEnabled = metricsEnabled;
        }

        /** Returns whether Micrometer Observation tracing is enabled. */
        public boolean isTracingEnabled() {
            return tracingEnabled;
        }

        /** Sets whether Micrometer Observation tracing is enabled. */
        public void setTracingEnabled(boolean tracingEnabled) {
            this.tracingEnabled = tracingEnabled;
        }

        /** Returns whether exported timers publish percentile histograms. */
        public boolean isHistogramEnabled() {
            return histogramEnabled;
        }

        /** Sets whether exported timers publish percentile histograms. */
        public void setHistogramEnabled(boolean histogramEnabled) {
            this.histogramEnabled = histogramEnabled;
        }

        /** Returns allowed provider tag values; everything else maps to other. */
        public Set<String> getAllowedProviders() {
            return allowedProviders;
        }

        /** Sets allowed provider tag values. */
        public void setAllowedProviders(Set<String> allowedProviders) {
            this.allowedProviders = copySet(allowedProviders);
        }

        /** Returns allowed model identifiers; everything else maps to other. */
        public Set<String> getAllowedModels() {
            return allowedModels;
        }

        /** Sets allowed model identifiers. */
        public void setAllowedModels(Set<String> allowedModels) {
            this.allowedModels = copySet(allowedModels);
        }

        /** Returns allowed tool names; everything else maps to other. */
        public Set<String> getAllowedToolNames() {
            return allowedToolNames;
        }

        /** Sets allowed tool names. */
        public void setAllowedToolNames(Set<String> allowedToolNames) {
            this.allowedToolNames = copySet(allowedToolNames);
        }
    }

    /**
     * Approval policy timeout, policy revision identity, and extra required-approval tool names.
     *
     * @author kongweiguang
     */
    public static class ApprovalProperties {
        private Duration timeout = Duration.ofHours(24L);
        private String policyRevision = "v1";
        private Set<String> requiredTools = Set.of();

        /** Returns the lifetime applied to newly created approval requests. */
        public Duration getTimeout() {
            return timeout;
        }

        /** Sets the lifetime applied to newly created approval requests. */
        public void setTimeout(Duration timeout) {
            this.timeout = timeout;
        }

        /** Returns the persisted approval policy revision. */
        public String getPolicyRevision() {
            return policyRevision;
        }

        /** Sets the persisted approval policy revision. */
        public void setPolicyRevision(String policyRevision) {
            this.policyRevision = policyRevision;
        }

        /** Returns tool names forced to require approval by policy. */
        public Set<String> getRequiredTools() {
            return requiredTools;
        }

        /** Sets tool names forced to require approval by policy. */
        public void setRequiredTools(Set<String> requiredTools) {
            this.requiredTools = copySet(requiredTools);
        }
    }

    /**
     * Sub-run depth, concurrency, attachment inheritance, and delegated tool settings.
     *
     * @author kongweiguang
     */
    public static class SubrunProperties {
        private int maxDepth = 2;
        private int maxConcurrentChildren = 4;
        private boolean inheritAttachments;
        private boolean enableSubtaskTool;
        private Set<String> allowedTools = Set.of();

        /** Returns the maximum child run depth. */
        public int getMaxDepth() {
            return maxDepth;
        }

        /** Sets the maximum child run depth. */
        public void setMaxDepth(int maxDepth) {
            this.maxDepth = maxDepth;
        }

        /** Returns the maximum concurrent child runs per parent run. */
        public int getMaxConcurrentChildren() {
            return maxConcurrentChildren;
        }

        /** Sets the maximum concurrent child runs per parent run. */
        public void setMaxConcurrentChildren(int maxConcurrentChildren) {
            this.maxConcurrentChildren = maxConcurrentChildren;
        }

        /** Returns whether children may inherit authorized parent attachments. */
        public boolean isInheritAttachments() {
            return inheritAttachments;
        }

        /** Sets whether children may inherit authorized parent attachments. */
        public void setInheritAttachments(boolean inheritAttachments) {
            this.inheritAttachments = inheritAttachments;
        }

        /** Returns whether the built-in subtask tools are registered. */
        public boolean isEnableSubtaskTool() {
            return enableSubtaskTool;
        }

        /** Sets whether the built-in subtask tools are registered. */
        public void setEnableSubtaskTool(boolean enableSubtaskTool) {
            this.enableSubtaskTool = enableSubtaskTool;
        }

        /** Returns the delegated tool allowlist; empty inherits parent tools. */
        public Set<String> getAllowedTools() {
            return allowedTools;
        }

        /** Sets the delegated tool allowlist. */
        public void setAllowedTools(Set<String> allowedTools) {
            this.allowedTools = copySet(allowedTools);
        }
    }

    /**
     * Attachment byte, count, and format budget applied before provider mapping.
     *
     * @author kongweiguang
     */
    public static class AttachmentProperties {
        private long maxFileBytes = AttachmentLimits.DEFAULT_MAX_FILE_BYTES;
        private long maxRequestBytes = AttachmentLimits.DEFAULT_MAX_REQUEST_BYTES;
        private int maxAttachmentsPerMessage = AttachmentLimits.DEFAULT_MAX_ATTACHMENTS_PER_MESSAGE;
        private int maxAttachmentsPerRequest = AttachmentLimits.DEFAULT_MAX_ATTACHMENTS_PER_REQUEST;

        /** Returns the decoded byte cap for one attachment. */
        public long getMaxFileBytes() {
            return maxFileBytes;
        }

        /** Sets the decoded byte cap for one attachment. */
        public void setMaxFileBytes(long maxFileBytes) {
            this.maxFileBytes = maxFileBytes;
        }

        /** Returns the decoded byte cap across one request. */
        public long getMaxRequestBytes() {
            return maxRequestBytes;
        }

        /** Sets the decoded byte cap across one request. */
        public void setMaxRequestBytes(long maxRequestBytes) {
            this.maxRequestBytes = maxRequestBytes;
        }

        /** Returns the attachment count cap for one message. */
        public int getMaxAttachmentsPerMessage() {
            return maxAttachmentsPerMessage;
        }

        /** Sets the attachment count cap for one message. */
        public void setMaxAttachmentsPerMessage(int maxAttachmentsPerMessage) {
            this.maxAttachmentsPerMessage = maxAttachmentsPerMessage;
        }

        /** Returns the attachment count cap across one request. */
        public int getMaxAttachmentsPerRequest() {
            return maxAttachmentsPerRequest;
        }

        /** Sets the attachment count cap across one request. */
        public void setMaxAttachmentsPerRequest(int maxAttachmentsPerRequest) {
            this.maxAttachmentsPerRequest = maxAttachmentsPerRequest;
        }
    }

    /** Copies a nullable set defensively for immutable property snapshots. */
    private static Set<String> copySet(Set<String> values) {
        return values == null ? Set.of() : Set.copyOf(values);
    }
}
