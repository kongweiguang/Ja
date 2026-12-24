/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.properties;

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
import io.github.kongweiguang.ja.ai.model.ModelRouteSupport;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.noear.solon.core.Props;
import org.noear.solon.core.util.ConvertUtil;

/**
 * External configuration for the Ja 1.0 agent runtime in Solon applications.
 *
 * <p>Binding runs explicitly over Solon {@link Props} so camelCase and kebab-case keys work
 * identically even when applications depend only on bare {@code org.noear:solon} without an
 * optional JSON/YAML object-mapping module. {@link #toRuntimeSettings()} maps bound values into
 * core's immutable {@link RuntimeSettings} so defaults, validation, and redaction stay shared
 * across Spring Boot and Solon.
 *
 * @author kongweiguang
 */
public class JaAgentProperties {
    private static final int DEFAULT_MAX_TOKENS = 4_096;

    private boolean enabled = true;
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
    private final StoreProperties store = new StoreProperties();
    private final CompactionProperties compaction = new CompactionProperties();
    private final BudgetProperties budget = new BudgetProperties();
    private final ToolExecutionProperties toolExecution = new ToolExecutionProperties();
    private final LoopGuardProperties loopGuard = new LoopGuardProperties();
    private final PromptCacheProperties promptCache = new PromptCacheProperties();
    private final AdmissionProperties admission = new AdmissionProperties();
    private final PendingQueueProperties pendingQueue = new PendingQueueProperties();
    private final HttpProperties http = new HttpProperties();
    private final SseProperties sse = new SseProperties();
    private final RetryProperties retry = new RetryProperties();
    private final ObservabilityProperties observability = new ObservabilityProperties();
    private final ApprovalProperties approval = new ApprovalProperties();
    private final SubrunProperties subrun = new SubrunProperties();
    private final AttachmentProperties attachments = new AttachmentProperties();

    /**
     * Binds {@code ja.agent.*} keys from the root Solon {@link Props} container.
     *
     * @param rootProps root application properties; may be {@code null} for defaults
     * @return bound properties instance
     */
    public static JaAgentProperties bind(Props rootProps) {
        if (rootProps == null) {
            return new JaAgentProperties();
        }
        rejectObsoleteRoutingProperties(rootProps, "ja.agent.");
        return bindPrefix(rootProps.getProp("ja.agent"));
    }

    /** Fails fast with migration guidance when any removed routing property is configured. */
    private static void rejectObsoleteRoutingProperties(Props props, String prefix) {
        String[] relativeKeys = {
                "model.endpoint",
                "compaction.summary.model-endpoint",
                "compaction.summary.modelEndpoint"
        };
        for (String relativeKey : relativeKeys) {
            if (props.keySet().contains(prefix + relativeKey)) {
                throw obsoleteRoutingProperty("ja.agent." + relativeKey);
            }
        }
        for (String relativeKey : relativeKeys) {
            String lookupKey = prefix + relativeKey;
            if (props.containsKey(lookupKey) || props.get(lookupKey) != null) {
                throw obsoleteRoutingProperty("ja.agent." + relativeKey);
            }
        }
    }

    /** Creates the migration error naming the obsolete key and its replacement. */
    private static IllegalArgumentException obsoleteRoutingProperty(String reportedKey) {
        String replacement = reportedKey.startsWith("ja.agent.compaction.summary.")
                ? "ja.agent.compaction.summary.model-base-url"
                : "ja.agent.model.base-url";
        return new IllegalArgumentException(
                "Property '" + reportedKey + "' was removed in Ja 1.0; use '"
                        + replacement + "' instead");
    }

    /**
     * Binds keys relative to an already-scoped {@code ja.agent} {@link Props} slice.
     *
     * @param jaProps scoped properties slice; may be {@code null} for defaults
     * @return bound properties instance
     */
    public static JaAgentProperties bindPrefix(Props jaProps) {
        JaAgentProperties properties = new JaAgentProperties();
        if (jaProps == null || jaProps.isEmpty()) {
            return properties;
        }
        rejectObsoleteRoutingProperties(jaProps, "");
        properties.setEnabled(readBoolean(jaProps, properties.isEnabled(), "enabled"));
        properties.setSystemPrompt(readString(jaProps, properties.getSystemPrompt(),
                "systemPrompt", "system-prompt"));
        properties.setDefaultProfile(readString(jaProps, properties.getDefaultProfile(),
                "defaultProfile", "default-profile"));
        properties.setMaxTurns(readInt(jaProps, properties.getMaxTurns(),
                "maxTurns", "max-turns"));
        properties.setShutdownTimeout(readDuration(jaProps, properties.getShutdownTimeout(),
                "shutdownTimeout", "shutdown-timeout"));
        properties.setExecutingClaimLease(readDuration(jaProps, properties.getExecutingClaimLease(),
                "executingClaimLease", "executing-claim-lease"));
        properties.setAutoRecovery(readNullableBoolean(jaProps, properties.getAutoRecovery(),
                "autoRecovery", "auto-recovery"));
        properties.setRecoveryInterval(readDuration(jaProps, properties.getRecoveryInterval(),
                "recoveryInterval", "recovery-interval"));
        properties.setMaxCachedSessions(readInt(jaProps, properties.getMaxCachedSessions(),
                "maxCachedSessions", "max-cached-sessions"));
        properties.setToolExecutionMode(readEnum(jaProps, ToolExecutionMode.class,
                properties.getToolExecutionMode(), "toolExecutionMode", "tool-execution-mode"));
        properties.setSteeringMode(readEnum(jaProps, QueueDrainMode.class,
                properties.getSteeringMode(), "steeringMode", "steering-mode"));
        properties.setFollowUpMode(readEnum(jaProps, QueueDrainMode.class,
                properties.getFollowUpMode(), "followUpMode", "follow-up-mode"));

        bindModel(jaProps.getProp("model"), properties.getModel());
        bindStore(jaProps.getProp("store"), properties.getStore());
        bindCompaction(jaProps.getProp("compaction"), properties.getCompaction());
        bindBudget(jaProps.getProp("budget"), properties.getBudget());
        bindToolExecution(jaProps.getProp("tool-execution"), properties.getToolExecution());
        bindToolExecution(jaProps.getProp("toolExecution"), properties.getToolExecution());
        bindLoopGuard(jaProps.getProp("loop-guard"), properties.getLoopGuard());
        bindLoopGuard(jaProps.getProp("loopGuard"), properties.getLoopGuard());
        bindPromptCache(jaProps.getProp("prompt-cache"), properties.getPromptCache());
        bindPromptCache(jaProps.getProp("promptCache"), properties.getPromptCache());
        bindAdmission(jaProps.getProp("admission"), properties.getAdmission());
        bindPendingQueue(jaProps.getProp("pending-queue"), properties.getPendingQueue());
        bindPendingQueue(jaProps.getProp("pendingQueue"), properties.getPendingQueue());
        bindHttp(jaProps.getProp("http"), properties.getHttp());
        bindSse(jaProps.getProp("sse"), properties.getSse());
        bindRetry(jaProps.getProp("retry"), properties.getRetry());
        bindObservability(jaProps.getProp("observability"), properties.getObservability());
        bindApproval(jaProps.getProp("approval"), properties.getApproval());
        bindSubrun(jaProps.getProp("subrun"), properties.getSubrun());
        bindAttachments(jaProps.getProp("attachments"), properties.getAttachments());
        return properties;
    }

    /**
     * Converts bound Solon properties into core's immutable validated {@link RuntimeSettings}.
     *
     * @return validated runtime settings snapshot with redacted {@code toString()}
     */
    public RuntimeSettings toRuntimeSettings() {
        ContextPolicy contextPolicy = toContextPolicy();
        int effectiveMaxTokens = model.getMaxTokens() != null
                ? model.getMaxTokens()
                : DEFAULT_MAX_TOKENS;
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
                .maxTokens(effectiveMaxTokens)
                .ttftTimeout(model.getTtftTimeout())
                .maxTurns(maxTurns)
                .contextBudget(contextPolicy.budget())
                .contextPolicy(contextPolicy)
                .runBudget(budget.toRunBudget())
                .toolExecutionPolicy(toolExecution.toToolExecutionPolicy())
                .loopGuardPolicy(loopGuard.toLoopGuardPolicy())
                .promptCachePolicy(promptCache.toPromptCachePolicy())
                .admissionPolicy(admission.toAdmissionPolicy())
                .httpOptions(http.toTransportOptions())
                .shutdownTimeout(shutdownTimeout)
                .executingClaimLease(executingClaimLease)
                .sseBufferSize(sse.getBufferSize())
                .sseHeartbeatInterval(sse.getHeartbeatInterval())
                .sseMaxTimeout(sse.getMaxTimeout())
                .build();
    }

    /**
     * Builds the unified {@link ContextPolicy} while clamping token reserves so small test windows
     * satisfy compaction invariants without throwing.
     */
    public ContextPolicy toContextPolicy() {
        ContextBudget contextBudget = new ContextBudget(
                compaction.getContextWindowTokens(),
                compaction.getOutputReserveTokens(),
                compaction.getAutoCompactThreshold(),
                compaction.getKeepRecentTurns());
        int usable = contextBudget.usableInputTokens();
        int safetyMargin = compaction.getSafetyMarginTokens() < 0
                ? compaction.getSafetyMarginTokens()
                : Math.min(compaction.getSafetyMarginTokens(), usable / 10);
        int keepRecent = compaction.getKeepRecentTokens() <= 0
                ? compaction.getKeepRecentTokens()
                : Math.min(compaction.getKeepRecentTokens(), Math.max(1, usable / 2));
        double rawTarget = compaction.getTargetUtilization();
        double targetUtil = Double.isFinite(rawTarget) && rawTarget > 0.0 && rawTarget <= 1.0
                ? Math.min(rawTarget, contextBudget.autoCompactThreshold())
                : rawTarget;
        int rawProtected = compaction.getPruning().getProtectRecentTokens();
        int protectedTools = rawProtected < 0
                ? rawProtected
                : Math.min(rawProtected, usable / 4);
        int rawMaxSummary = compaction.getSummary().getMaxTokens();
        int maxSummaryCap = Math.max(1, Math.max(contextBudget.outputReserveTokens(), usable / 4));
        int maxSummary = rawMaxSummary <= 0
                ? rawMaxSummary
                : Math.max(1, Math.min(rawMaxSummary, maxSummaryCap));
        return new ContextPolicy(
                contextBudget,
                compaction.isEnabled(),
                safetyMargin,
                keepRecent,
                targetUtil,
                protectedTools,
                maxSummary,
                compaction.getSummary().getMaxCalls(),
                compaction.getPruning().isEnabled(),
                compaction.getOverflowRecovery().isEnabled(),
                compaction.getOverflowRecovery().getMaxAttempts());
    }

    /** Binds {@code ja.agent.model.*} settings without exposing credentials. */
    private static void bindModel(Props props, ModelProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setProvider(readString(props, target.getProvider(), "provider"));
        target.setName(readString(props, target.getName(), "name"));
        target.setApi(readString(props, target.getApi(), "api"));
        String baseUrl = readRaw(props, "baseUrl", "base-url");
        if (baseUrl != null && !baseUrl.isBlank()) {
            target.setBaseUrl(baseUrl.trim());
        }
        target.setCredentialId(readString(props, target.getCredentialId(),
                "credentialId", "credential-id"));
        target.setAnonymous(readBoolean(props, target.isAnonymous(), "anonymous"));
        String apiKey = readRaw(props, "apiKey", "api-key");
        if (apiKey != null) {
            target.setApiKey(apiKey);
        }
        target.setThinkingLevel(readEnum(props, ThinkingLevel.class,
                target.getThinkingLevel(), "thinkingLevel", "thinking-level"));
        target.setTemperature(readNullableDouble(props, target.getTemperature(), "temperature"));
        target.setMaxTokens(readNullableInt(props, target.getMaxTokens(),
                "maxTokens", "max-tokens"));
        target.setTtftTimeout(readDuration(props, target.getTtftTimeout(),
                "ttftTimeout", "ttft-timeout"));
    }

    /** Binds {@code ja.agent.store.*} settings. */
    private static void bindStore(Props props, StoreProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setType(readEnum(props, StoreType.class, target.getType(), "type"));
        target.setDirectory(readString(props, target.getDirectory(), "directory"));
        target.setAutoInstallSchema(readBoolean(props, target.isAutoInstallSchema(),
                "autoInstallSchema", "auto-install-schema"));
    }

    /** Binds {@code ja.agent.compaction.*} settings. */
    private static void bindCompaction(Props props, CompactionProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setEnabled(readBoolean(props, target.isEnabled(), "enabled"));
        target.setContextWindowTokens(readInt(props, target.getContextWindowTokens(),
                "contextWindowTokens", "context-window-tokens"));
        target.setOutputReserveTokens(readInt(props, target.getOutputReserveTokens(),
                "outputReserveTokens", "output-reserve-tokens"));
        target.setAutoCompactThreshold(readDouble(props, target.getAutoCompactThreshold(),
                "autoCompactThreshold", "auto-compact-threshold"));
        target.setKeepRecentTurns(readInt(props, target.getKeepRecentTurns(),
                "keepRecentTurns", "keep-recent-turns"));
        target.setKeepRecentTokens(readInt(props, target.getKeepRecentTokens(),
                "keepRecentTokens", "keep-recent-tokens"));
        target.setTargetUtilization(readDouble(props, target.getTargetUtilization(),
                "targetUtilization", "target-utilization"));
        target.setSafetyMarginTokens(readInt(props, target.getSafetyMarginTokens(),
                "safetyMarginTokens", "safety-margin-tokens"));
        bindCompactionPruning(props.getProp("pruning"), target.getPruning());
        bindCompactionSummary(props.getProp("summary"), target.getSummary());
        bindCompactionOverflowRecovery(props.getProp("overflow-recovery"), target.getOverflowRecovery());
        bindCompactionOverflowRecovery(props.getProp("overflowRecovery"), target.getOverflowRecovery());
    }

    /** Binds {@code ja.agent.compaction.pruning.*} settings. */
    private static void bindCompactionPruning(
            Props props, CompactionProperties.PruningProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setEnabled(readBoolean(props, target.isEnabled(), "enabled"));
        target.setProtectRecentTokens(readInt(props, target.getProtectRecentTokens(),
                "protectRecentTokens", "protect-recent-tokens"));
        target.setMaxPreviewChars(readInt(props, target.getMaxPreviewChars(),
                "maxPreviewChars", "max-preview-chars"));
    }

    /** Binds {@code ja.agent.compaction.summary.*} settings. */
    private static void bindCompactionSummary(
            Props props, CompactionProperties.SummaryProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setMode(readEnum(props, CompactionProperties.SummaryMode.class,
                target.getMode(), "mode"));
        target.setMaxTokens(readInt(props, target.getMaxTokens(),
                "maxTokens", "max-tokens"));
        target.setMaxCalls(readInt(props, target.getMaxCalls(),
                "maxCalls", "max-calls"));
        target.setModelProvider(readString(props, target.getModelProvider(),
                "modelProvider", "model-provider"));
        target.setModelName(readString(props, target.getModelName(),
                "modelName", "model-name"));
        target.setModelApi(readString(props, target.getModelApi(),
                "modelApi", "model-api"));
        String modelBaseUrl = readRaw(props, "modelBaseUrl", "model-base-url");
        if (modelBaseUrl != null && !modelBaseUrl.isBlank()) {
            target.setModelBaseUrl(modelBaseUrl.trim());
        }
        target.setModelCredentialId(readString(props, target.getModelCredentialId(),
                "modelCredentialId", "model-credential-id"));
        target.setModelAnonymous(readBoolean(props, target.isModelAnonymous(),
                "modelAnonymous", "model-anonymous"));
    }

    /** Binds {@code ja.agent.compaction.overflow-recovery.*} settings. */
    private static void bindCompactionOverflowRecovery(
            Props props, CompactionProperties.OverflowRecoveryProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setEnabled(readBoolean(props, target.isEnabled(), "enabled"));
        target.setMaxAttempts(readInt(props, target.getMaxAttempts(),
                "maxAttempts", "max-attempts"));
    }

    /** Binds {@code ja.agent.budget.*} settings. */
    private static void bindBudget(Props props, BudgetProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setMaxModelCalls(readNullableInt(props, target.getMaxModelCalls(),
                "maxModelCalls", "max-model-calls"));
        target.setMaxToolCalls(readNullableInt(props, target.getMaxToolCalls(),
                "maxToolCalls", "max-tool-calls"));
        target.setMaxInputTokens(readNullableLong(props, target.getMaxInputTokens(),
                "maxInputTokens", "max-input-tokens"));
        target.setMaxOutputTokens(readNullableLong(props, target.getMaxOutputTokens(),
                "maxOutputTokens", "max-output-tokens"));
        target.setMaxTotalTokens(readNullableLong(props, target.getMaxTotalTokens(),
                "maxTotalTokens", "max-total-tokens"));
        target.setMaxActiveDuration(readDuration(props, target.getMaxActiveDuration(),
                "maxActiveDuration", "max-active-duration"));
        target.setDeadline(readInstant(props, target.getDeadline(), "deadline"));
        target.setMaxCostAmount(readBigDecimal(props, target.getMaxCostAmount(),
                "maxCostAmount", "max-cost-amount"));
        target.setMaxCostCurrency(readString(props, target.getMaxCostCurrency(),
                "maxCostCurrency", "max-cost-currency"));
        target.setCostPolicy(readEnum(props, CostPolicy.class, target.getCostPolicy(),
                "costPolicy", "cost-policy"));
    }

    /** Binds {@code ja.agent.tool-execution.*} settings. */
    private static void bindToolExecution(Props props, ToolExecutionProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setTimeout(readDuration(props, target.getTimeout(), "timeout"));
        target.setMode(readEnum(props, ToolExecutionMode.class, target.getMode(), "mode"));
        target.setMaxConcurrent(readInt(props, target.getMaxConcurrent(),
                "maxConcurrent", "max-concurrent"));
        target.setMaxReplayAttempts(readInt(props, target.getMaxReplayAttempts(),
                "maxReplayAttempts", "max-replay-attempts"));
    }

    /** Binds {@code ja.agent.loop-guard.*} settings. */
    private static void bindLoopGuard(Props props, LoopGuardProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setEnabled(readBoolean(props, target.isEnabled(), "enabled"));
        target.setWindowSize(readInt(props, target.getWindowSize(),
                "windowSize", "window-size"));
        target.setRepeatThreshold(readInt(props, target.getRepeatThreshold(),
                "repeatThreshold", "repeat-threshold"));
        target.setConsecutiveFailureThreshold(readInt(props, target.getConsecutiveFailureThreshold(),
                "consecutiveFailureThreshold", "consecutive-failure-threshold"));
        Set<String> exempt = readSet(props, "exemptTools", "exempt-tools");
        if (exempt != null) {
            target.setExemptTools(exempt);
        }
    }

    /** Binds {@code ja.agent.prompt-cache.*} settings. */
    private static void bindPromptCache(Props props, PromptCacheProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setMode(readEnum(props, PromptCachePolicy.Mode.class, target.getMode(), "mode"));
        target.setCacheKey(readString(props, target.getCacheKey(), "cacheKey", "cache-key"));
        target.setRetention(readString(props, target.getRetention(), "retention"));
        target.setCacheSystemPrompt(readNullableBoolean(props, target.getCacheSystemPrompt(),
                "cacheSystemPrompt", "cache-system-prompt"));
        target.setCacheTools(readNullableBoolean(props, target.getCacheTools(),
                "cacheTools", "cache-tools"));
        target.setCacheHistoryBreakpoint(readNullableBoolean(props, target.getCacheHistoryBreakpoint(),
                "cacheHistoryBreakpoint", "cache-history-breakpoint"));
    }

    /** Binds {@code ja.agent.admission.*} settings. */
    private static void bindAdmission(Props props, AdmissionProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setMaxGlobalConcurrentRuns(readInt(props, target.getMaxGlobalConcurrentRuns(),
                "maxGlobalConcurrentRuns", "max-global-concurrent-runs"));
        target.setMaxTenantConcurrentRuns(readInt(props, target.getMaxTenantConcurrentRuns(),
                "maxTenantConcurrentRuns", "max-tenant-concurrent-runs"));
        target.setMaxConcurrentToolsPerRun(readInt(props, target.getMaxConcurrentToolsPerRun(),
                "maxConcurrentToolsPerRun", "max-concurrent-tools-per-run"));
        target.setMaxGlobalConcurrentTools(readInt(props, target.getMaxGlobalConcurrentTools(),
                "maxGlobalConcurrentTools", "max-global-concurrent-tools"));
        target.setAcquireTimeout(readDuration(props, target.getAcquireTimeout(),
                "acquireTimeout", "acquire-timeout"));
    }

    /** Binds {@code ja.agent.pending-queue.*} settings. */
    private static void bindPendingQueue(Props props, PendingQueueProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setMaxItems(readInt(props, target.getMaxItems(), "maxItems", "max-items"));
        target.setMaxBytes(readLong(props, target.getMaxBytes(), "maxBytes", "max-bytes"));
    }

    /** Binds {@code ja.agent.http.*} settings onto {@link HttpProperties}. */
    private static void bindHttp(Props props, HttpProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setConnectTimeout(readDuration(props, target.getConnectTimeout(),
                "connectTimeout", "connect-timeout"));
        target.setReadTimeout(readDuration(props, target.getReadTimeout(),
                "readTimeout", "read-timeout"));
        target.setWriteTimeout(readDuration(props, target.getWriteTimeout(),
                "writeTimeout", "write-timeout"));
        target.setCallTimeout(readDuration(props, target.getCallTimeout(),
                "callTimeout", "call-timeout"));
        target.setMaxRequests(readInt(props, target.getMaxRequests(),
                "maxRequests", "max-requests"));
        target.setMaxRequestsPerHost(readInt(props, target.getMaxRequestsPerHost(),
                "maxRequestsPerHost", "max-requests-per-host"));
        target.setMaxIdleConnections(readInt(props, target.getMaxIdleConnections(),
                "maxIdleConnections", "max-idle-connections"));
        target.setKeepAliveDuration(readDuration(props, target.getKeepAliveDuration(),
                "keepAliveDuration", "keep-alive-duration"));
    }

    /** Binds {@code ja.agent.sse.*} settings. */
    private static void bindSse(Props props, SseProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setBufferSize(readInt(props, target.getBufferSize(), "bufferSize", "buffer-size"));
        target.setHeartbeatInterval(readDuration(props, target.getHeartbeatInterval(),
                "heartbeatInterval", "heartbeat-interval"));
        target.setMaxTimeout(readDuration(props, target.getMaxTimeout(),
                "maxTimeout", "max-timeout"));
        target.setJournalPollInterval(readDuration(props, target.getJournalPollInterval(),
                "journalPollInterval", "journal-poll-interval"));
    }

    /** Binds {@code ja.agent.retry.*} settings. */
    private static void bindRetry(Props props, RetryProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setMaxAttempts(readInt(props, target.getMaxAttempts(),
                "maxAttempts", "max-attempts"));
        target.setInitialDelay(readDuration(props, target.getInitialDelay(),
                "initialDelay", "initial-delay"));
        target.setMaxDelay(readDuration(props, target.getMaxDelay(),
                "maxDelay", "max-delay"));
    }

    /** Binds {@code ja.agent.observability.*} settings. */
    private static void bindObservability(Props props, ObservabilityProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setEnabled(readBoolean(props, target.isEnabled(), "enabled"));
        target.setMetricsEnabled(readBoolean(props, target.isMetricsEnabled(),
                "metricsEnabled", "metrics-enabled"));
        target.setTracingEnabled(readBoolean(props, target.isTracingEnabled(),
                "tracingEnabled", "tracing-enabled"));
        target.setHistogramEnabled(readBoolean(props, target.isHistogramEnabled(),
                "histogramEnabled", "histogram-enabled"));
        Set<String> providers = readSet(props, "allowedProviders", "allowed-providers");
        if (providers != null) {
            target.setAllowedProviders(providers);
        }
        Set<String> models = readSet(props, "allowedModels", "allowed-models");
        if (models != null) {
            target.setAllowedModels(models);
        }
        Set<String> toolNames = readSet(props, "allowedToolNames", "allowed-tool-names");
        if (toolNames != null) {
            target.setAllowedToolNames(toolNames);
        }
    }

    /** Binds {@code ja.agent.approval.*} settings. */
    private static void bindApproval(Props props, ApprovalProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setTimeout(readDuration(props, target.getTimeout(), "timeout"));
        target.setPolicyRevision(readString(props, target.getPolicyRevision(),
                "policyRevision", "policy-revision"));
        Set<String> requiredTools = readSet(props, "requiredTools", "required-tools");
        if (requiredTools != null) {
            target.setRequiredTools(requiredTools);
        }
    }

    /** Binds {@code ja.agent.subrun.*} settings. */
    private static void bindSubrun(Props props, SubrunProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setMaxDepth(readInt(props, target.getMaxDepth(), "maxDepth", "max-depth"));
        target.setMaxConcurrentChildren(readInt(props, target.getMaxConcurrentChildren(),
                "maxConcurrentChildren", "max-concurrent-children"));
        target.setInheritAttachments(readBoolean(props, target.isInheritAttachments(),
                "inheritAttachments", "inherit-attachments"));
        target.setEnableSubtaskTool(readBoolean(props, target.isEnableSubtaskTool(),
                "enableSubtaskTool", "enable-subtask-tool"));
        Set<String> allowedTools = readSet(props, "allowedTools", "allowed-tools");
        if (allowedTools != null) {
            target.setAllowedTools(allowedTools);
        }
    }

    /** Binds {@code ja.agent.attachments.*} settings. */
    private static void bindAttachments(Props props, AttachmentProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setMaxFileBytes(readLong(props, target.getMaxFileBytes(),
                "maxFileBytes", "max-file-bytes"));
        target.setMaxRequestBytes(readLong(props, target.getMaxRequestBytes(),
                "maxRequestBytes", "max-request-bytes"));
        target.setMaxAttachmentsPerMessage(readInt(props, target.getMaxAttachmentsPerMessage(),
                "maxAttachmentsPerMessage", "max-attachments-per-message"));
        target.setMaxAttachmentsPerRequest(readInt(props, target.getMaxAttachmentsPerRequest(),
                "maxAttachmentsPerRequest", "max-attachments-per-request"));
    }

    /** Reads the first present raw string value across alternate key spellings. */
    private static String readRaw(Props props, String... keys) {
        for (String key : keys) {
            String value = props.getProperty(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** Reads a string setting, preserving the current default when no key is present. */
    private static String readString(Props props, String defaultValue, String... keys) {
        String value = readRaw(props, keys);
        return value == null ? defaultValue : value;
    }

    /** Reads a boolean setting across camelCase and kebab-case keys. */
    private static boolean readBoolean(Props props, boolean defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Boolean.parseBoolean(value.trim());
    }

    /** Reads an optional boolean setting, leaving it unchanged when absent or blank. */
    private static Boolean readNullableBoolean(Props props, Boolean defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Boolean.valueOf(value.trim());
    }

    /** Reads a required integer setting across alternate key spellings. */
    private static int readInt(Props props, int defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Integer.parseInt(value.trim());
    }

    /** Reads an optional integer setting, leaving it unchanged when absent or blank. */
    private static Integer readNullableInt(Props props, Integer defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Integer.valueOf(value.trim());
    }

    /** Reads a required long setting across alternate key spellings. */
    private static long readLong(Props props, long defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Long.parseLong(value.trim());
    }

    /** Reads an optional long setting, leaving it unchanged when absent or blank. */
    private static Long readNullableLong(Props props, Long defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Long.valueOf(value.trim());
    }

    /** Reads a required double setting across alternate key spellings. */
    private static double readDouble(Props props, double defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Double.parseDouble(value.trim());
    }

    /** Reads an optional double setting, leaving it unchanged when absent or blank. */
    private static Double readNullableDouble(Props props, Double defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Double.valueOf(value.trim());
    }

    /** Reads an optional ISO-8601 instant, leaving it unchanged when absent or blank. */
    private static Instant readInstant(Props props, Instant defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return Instant.parse(value.trim());
    }

    /** Reads an optional decimal amount, leaving it unchanged when absent or blank. */
    private static BigDecimal readBigDecimal(Props props, BigDecimal defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        return new BigDecimal(value.trim());
    }

    /**
     * Parses shorthand durations ({@code 500ms}, {@code 2s}, {@code 5m}, {@code 24h}, {@code 1d})
     * or ISO-8601 durations ({@code PT2S}), avoiding Solon's {@code ConvertUtil.durationOf} gap on
     * millisecond suffixes.
     */
    private static Duration readDuration(Props props, Duration defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String trimmed = value.trim();
        if (trimmed.startsWith("PT") || trimmed.startsWith("pt")
                || trimmed.startsWith("P") || trimmed.startsWith("p")) {
            return Duration.parse(trimmed);
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.endsWith("ms")) {
            return Duration.ofMillis(Long.parseLong(lower.substring(0, lower.length() - 2).trim()));
        }
        if (lower.endsWith("ns")) {
            return Duration.ofNanos(Long.parseLong(lower.substring(0, lower.length() - 2).trim()));
        }
        if (lower.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(lower.substring(0, lower.length() - 1).trim()));
        }
        if (lower.endsWith("m")) {
            return Duration.ofMinutes(Long.parseLong(lower.substring(0, lower.length() - 1).trim()));
        }
        if (lower.endsWith("h")) {
            return Duration.ofHours(Long.parseLong(lower.substring(0, lower.length() - 1).trim()));
        }
        if (lower.endsWith("d")) {
            return Duration.ofDays(Long.parseLong(lower.substring(0, lower.length() - 1).trim()));
        }
        Duration converted = ConvertUtil.durationOf(trimmed);
        if (converted == null) {
            throw new IllegalArgumentException("Invalid duration for " + keys[0] + ": " + trimmed);
        }
        return converted;
    }

    /** Parses an enum case-insensitively while treating hyphens and underscores identically. */
    private static <E extends Enum<E>> E readEnum(
            Props props, Class<E> enumType, E defaultValue, String... keys) {
        String value = readRaw(props, keys);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        String normalized = value.trim().replace('-', '_').toUpperCase(Locale.ROOT);
        return Enum.valueOf(enumType, normalized);
    }

    /**
     * Reads a string set from either comma-separated syntax or Solon indexed entries
     * ({@code key[0]}, {@code key[1]}). Returns {@code null} when none of the keys are configured
     * so callers keep their default set intact.
     */
    private static Set<String> readSet(Props props, String... keys) {
        for (String key : keys) {
            String raw = props.getProperty(key);
            if (raw != null) {
                return splitCommaSet(raw);
            }
            List<String> list = props.getList(key);
            if (list != null && !list.isEmpty()) {
                return normalizeSet(list);
            }
        }
        return null;
    }

    /** Splits a comma-separated property string, discarding blank items while keeping order. */
    private static Set<String> splitCommaSet(String raw) {
        if (raw.isBlank()) {
            return Set.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (String token : raw.split(",")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                values.add(trimmed);
            }
        }
        return Set.copyOf(values);
    }

    /** Copies list entries into an immutable set while trimming blanks. */
    private static Set<String> normalizeSet(List<String> items) {
        Set<String> values = new LinkedHashSet<>();
        for (String item : items) {
            if (item != null && !item.isBlank()) {
                values.add(item.trim());
            }
        }
        return Set.copyOf(values);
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

    /** Returns the optional default registered profile identifier. */
    public String getDefaultProfile() {
        return defaultProfile;
    }

    /** Sets the optional default registered profile identifier. */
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

    /** Returns the lease duration for active execution claims. */
    public Duration getExecutingClaimLease() {
        return executingClaimLease;
    }

    /** Sets the lease duration for active execution claims. */
    public void setExecutingClaimLease(Duration executingClaimLease) {
        this.executingClaimLease = executingClaimLease;
    }

    /**
     * Returns the explicit auto-recovery setting, or {@code null} when resolved automatically from
     * {@link #getStore()}.
     */
    public Boolean getAutoRecovery() {
        return autoRecovery;
    }

    /**
     * Sets whether automatic background recovery scanning starts on build ({@code null} defaults to
     * {@code true} for {@link StoreType#JDBC} and {@code false} otherwise).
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

    /** Returns the sweep interval for automatic recovery scanning. */
    public Duration getRecoveryInterval() {
        return recoveryInterval;
    }

    /** Sets the sweep interval for automatic recovery scanning. */
    public void setRecoveryInterval(Duration recoveryInterval) {
        this.recoveryInterval = recoveryInterval;
    }

    /** Returns the maximum number of idle session facades retained in memory. */
    public int getMaxCachedSessions() {
        return maxCachedSessions;
    }

    /** Sets the maximum number of idle session facades retained in memory. */
    public void setMaxCachedSessions(int maxCachedSessions) {
        this.maxCachedSessions = maxCachedSessions;
    }

    /** Returns the tool execution mode, delegating to {@link #getToolExecution()}. */
    public ToolExecutionMode getToolExecutionMode() {
        return toolExecution.getMode();
    }

    /** Sets the tool execution mode, delegating to {@link #getToolExecution()}. */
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

    /** Returns default cumulative run budget settings. */
    public BudgetProperties getBudget() {
        return budget;
    }

    /** Returns tool execution timeout, concurrency, and replay settings. */
    public ToolExecutionProperties getToolExecution() {
        return toolExecution;
    }

    /** Returns loop-guard detection settings. */
    public LoopGuardProperties getLoopGuard() {
        return loopGuard;
    }

    /** Returns provider-neutral prompt-cache settings. */
    public PromptCacheProperties getPromptCache() {
        return promptCache;
    }

    /** Returns concurrency admission settings. */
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

    /** Returns SSE buffer, heartbeat, poll interval, and timeout settings. */
    public SseProperties getSse() {
        return sse;
    }

    /** Returns provider retry settings. */
    public RetryProperties getRetry() {
        return retry;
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

    /** Supported built-in session store types. */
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

        /** Returns the optional sampling temperature. */
        public Double getTemperature() {
            return temperature;
        }

        /** Sets the optional sampling temperature. */
        public void setTemperature(Double temperature) {
            this.temperature = temperature;
        }

        /** Returns the optional output token bound. */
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
     * Default cumulative run budget caps converted to {@link RunBudget}.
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

        /** Converts configured caps to an immutable {@link RunBudget}. */
        public RunBudget toRunBudget() {
            MoneyAmount maxCost = null;
            if (maxCostAmount != null) {
                if (maxCostCurrency == null || maxCostCurrency.isBlank()) {
                    throw new IllegalArgumentException(
                            "ja.agent.budget.max-cost-currency must be set when max-cost-amount is configured");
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

        /** Returns the maximum model calls per run, or {@code null} when uncapped. */
        public Integer getMaxModelCalls() {
            return maxModelCalls;
        }

        /** Sets the maximum model calls per run. */
        public void setMaxModelCalls(Integer maxModelCalls) {
            this.maxModelCalls = maxModelCalls;
        }

        /** Returns the maximum tool calls per run, or {@code null} when uncapped. */
        public Integer getMaxToolCalls() {
            return maxToolCalls;
        }

        /** Sets the maximum tool calls per run. */
        public void setMaxToolCalls(Integer maxToolCalls) {
            this.maxToolCalls = maxToolCalls;
        }

        /** Returns the maximum input tokens per run, or {@code null} when uncapped. */
        public Long getMaxInputTokens() {
            return maxInputTokens;
        }

        /** Sets the maximum input tokens per run. */
        public void setMaxInputTokens(Long maxInputTokens) {
            this.maxInputTokens = maxInputTokens;
        }

        /** Returns the maximum output tokens per run, or {@code null} when uncapped. */
        public Long getMaxOutputTokens() {
            return maxOutputTokens;
        }

        /** Sets the maximum output tokens per run. */
        public void setMaxOutputTokens(Long maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
        }

        /** Returns the maximum total tokens per run, or {@code null} when uncapped. */
        public Long getMaxTotalTokens() {
            return maxTotalTokens;
        }

        /** Sets the maximum total tokens per run. */
        public void setMaxTotalTokens(Long maxTotalTokens) {
            this.maxTotalTokens = maxTotalTokens;
        }

        /** Returns the maximum active duration excluding suspension waits. */
        public Duration getMaxActiveDuration() {
            return maxActiveDuration;
        }

        /** Sets the maximum active duration excluding suspension waits. */
        public void setMaxActiveDuration(Duration maxActiveDuration) {
            this.maxActiveDuration = maxActiveDuration;
        }

        /** Returns the absolute wall-clock deadline. */
        public Instant getDeadline() {
            return deadline;
        }

        /** Sets the absolute wall-clock deadline. */
        public void setDeadline(Instant deadline) {
            this.deadline = deadline;
        }

        /** Returns the maximum estimated monetary cost amount. */
        public BigDecimal getMaxCostAmount() {
            return maxCostAmount;
        }

        /** Sets the maximum estimated monetary cost amount. */
        public void setMaxCostAmount(BigDecimal maxCostAmount) {
            this.maxCostAmount = maxCostAmount;
        }

        /** Returns the three-letter ISO currency code for {@link #getMaxCostAmount()}. */
        public String getMaxCostCurrency() {
            return maxCostCurrency;
        }

        /** Sets the three-letter ISO currency code for {@link #getMaxCostAmount()}. */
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
     * Tool execution timeout, mode, concurrency, and replay settings.
     *
     * @author kongweiguang
     */
    public static class ToolExecutionProperties {
        private Duration timeout = Duration.ofSeconds(30L);
        private ToolExecutionMode mode = ToolExecutionMode.PARALLEL;
        private int maxConcurrent = 8;
        private int maxReplayAttempts = 1;

        /** Converts bound settings to core's immutable {@link ToolExecutionPolicy}. */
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

        /** Returns the maximum concurrent tool calls per batch. */
        public int getMaxConcurrent() {
            return maxConcurrent;
        }

        /** Sets the maximum concurrent tool calls per batch. */
        public void setMaxConcurrent(int maxConcurrent) {
            this.maxConcurrent = maxConcurrent;
        }

        /** Returns the maximum automated replay attempts for safe intents. */
        public int getMaxReplayAttempts() {
            return maxReplayAttempts;
        }

        /** Sets the maximum automated replay attempts for safe intents. */
        public void setMaxReplayAttempts(int maxReplayAttempts) {
            this.maxReplayAttempts = maxReplayAttempts;
        }
    }

    /**
     * Repeated-call and consecutive-failure loop detection settings.
     *
     * @author kongweiguang
     */
    public static class LoopGuardProperties {
        private boolean enabled = true;
        private int windowSize = 8;
        private int repeatThreshold = 3;
        private int consecutiveFailureThreshold = 3;
        private Set<String> exemptTools = Set.of("ask_user", "wait_subtasks");

        /** Converts bound settings to core's immutable {@link LoopGuardPolicy}. */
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

        /** Returns tool names excluded from loop detection. */
        public Set<String> getExemptTools() {
            return exemptTools;
        }

        /** Sets tool names excluded from loop detection. */
        public void setExemptTools(Set<String> exemptTools) {
            this.exemptTools = copySet(exemptTools);
        }
    }

    /**
     * Provider-neutral prompt caching configuration.
     *
     * @author kongweiguang
     */
    public static class PromptCacheProperties {
        private PromptCachePolicy.Mode mode = PromptCachePolicy.Mode.OFF;
        private String cacheKey;
        private String retention;
        private Boolean cacheSystemPrompt;
        private Boolean cacheTools;
        private Boolean cacheHistoryBreakpoint;

        /** Converts bound settings to core's immutable {@link PromptCachePolicy}. */
        public PromptCachePolicy toPromptCachePolicy() {
            if (mode == null || mode == PromptCachePolicy.Mode.OFF) {
                return PromptCachePolicy.off();
            }
            PromptCachePolicy preset = switch (mode) {
                case AUTO -> PromptCachePolicy.auto(cacheKey);
                case EPHEMERAL -> PromptCachePolicy.ephemeral(cacheKey);
                case EXTENDED -> PromptCachePolicy.extended(cacheKey, retention);
                case OFF -> PromptCachePolicy.off();
                default -> throw new IllegalArgumentException("Unsupported prompt cache mode: " + mode);
            };
            return new PromptCachePolicy(
                    preset.mode(),
                    cacheKey,
                    retention,
                    cacheSystemPrompt != null ? cacheSystemPrompt : preset.cacheSystemPrompt(),
                    cacheTools != null ? cacheTools : preset.cacheTools(),
                    cacheHistoryBreakpoint != null
                            ? cacheHistoryBreakpoint
                            : preset.cacheHistoryBreakpoint());
        }

        /** Returns the prompt-cache mode. */
        public PromptCachePolicy.Mode getMode() {
            return mode;
        }

        /** Sets the prompt-cache mode. */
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

        /** Returns the optional cache retention hint. */
        public String getRetention() {
            return retention;
        }

        /** Sets the optional cache retention hint. */
        public void setRetention(String retention) {
            this.retention = retention;
        }

        /** Returns the optional override for caching system prompts. */
        public Boolean getCacheSystemPrompt() {
            return cacheSystemPrompt;
        }

        /** Sets the optional override for caching system prompts. */
        public void setCacheSystemPrompt(Boolean cacheSystemPrompt) {
            this.cacheSystemPrompt = cacheSystemPrompt;
        }

        /** Returns the optional override for caching tool definitions. */
        public Boolean getCacheTools() {
            return cacheTools;
        }

        /** Sets the optional override for caching tool definitions. */
        public void setCacheTools(Boolean cacheTools) {
            this.cacheTools = cacheTools;
        }

        /** Returns the optional override for placing a history cache breakpoint. */
        public Boolean getCacheHistoryBreakpoint() {
            return cacheHistoryBreakpoint;
        }

        /** Sets the optional override for placing a history cache breakpoint. */
        public void setCacheHistoryBreakpoint(Boolean cacheHistoryBreakpoint) {
            this.cacheHistoryBreakpoint = cacheHistoryBreakpoint;
        }
    }

    /**
     * Concurrency admission limits converted to {@link ExecutionAdmissionPolicy}.
     *
     * @author kongweiguang
     */
    public static class AdmissionProperties {
        private int maxGlobalConcurrentRuns = 64;
        private int maxTenantConcurrentRuns = 16;
        private int maxConcurrentToolsPerRun = 4;
        private int maxGlobalConcurrentTools = 32;
        private Duration acquireTimeout = Duration.ofSeconds(10L);

        /** Converts bound settings to core's immutable {@link ExecutionAdmissionPolicy}. */
        public ExecutionAdmissionPolicy toAdmissionPolicy() {
            return new ExecutionAdmissionPolicy(
                    maxGlobalConcurrentRuns,
                    maxTenantConcurrentRuns,
                    maxConcurrentToolsPerRun,
                    maxGlobalConcurrentTools,
                    acquireTimeout);
        }

        /** Returns the maximum global concurrent runs. */
        public int getMaxGlobalConcurrentRuns() {
            return maxGlobalConcurrentRuns;
        }

        /** Sets the maximum global concurrent runs. */
        public void setMaxGlobalConcurrentRuns(int maxGlobalConcurrentRuns) {
            this.maxGlobalConcurrentRuns = maxGlobalConcurrentRuns;
        }

        /** Returns the maximum concurrent runs per tenant. */
        public int getMaxTenantConcurrentRuns() {
            return maxTenantConcurrentRuns;
        }

        /** Sets the maximum concurrent runs per tenant. */
        public void setMaxTenantConcurrentRuns(int maxTenantConcurrentRuns) {
            this.maxTenantConcurrentRuns = maxTenantConcurrentRuns;
        }

        /** Returns the maximum concurrent tool calls per run. */
        public int getMaxConcurrentToolsPerRun() {
            return maxConcurrentToolsPerRun;
        }

        /** Sets the maximum concurrent tool calls per run. */
        public void setMaxConcurrentToolsPerRun(int maxConcurrentToolsPerRun) {
            this.maxConcurrentToolsPerRun = maxConcurrentToolsPerRun;
        }

        /** Returns the maximum global concurrent tool calls. */
        public int getMaxGlobalConcurrentTools() {
            return maxGlobalConcurrentTools;
        }

        /** Sets the maximum global concurrent tool calls. */
        public void setMaxGlobalConcurrentTools(int maxGlobalConcurrentTools) {
            this.maxGlobalConcurrentTools = maxGlobalConcurrentTools;
        }

        /** Returns the admission permit wait timeout. */
        public Duration getAcquireTimeout() {
            return acquireTimeout;
        }

        /** Sets the admission permit wait timeout. */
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
     * SSE delivery buffering, heartbeat, journal poll interval, and maximum lifetime settings.
     *
     * @author kongweiguang
     */
    public static class SseProperties {
        private int bufferSize = 256;
        private Duration heartbeatInterval = Duration.ofSeconds(15L);
        private Duration maxTimeout = Duration.ofMinutes(10L);
        private Duration journalPollInterval = EventDeliveryOptions.DEFAULT_JOURNAL_POLL_INTERVAL;

        /** Returns the per-subscriber live event buffer capacity. */
        public int getBufferSize() {
            return bufferSize;
        }

        /** Sets the per-subscriber live event buffer capacity. */
        public void setBufferSize(int bufferSize) {
            this.bufferSize = bufferSize;
        }

        /** Returns the interval between keep-alive heartbeat frames. */
        public Duration getHeartbeatInterval() {
            return heartbeatInterval;
        }

        /** Sets the interval between keep-alive heartbeat frames. */
        public void setHeartbeatInterval(Duration heartbeatInterval) {
            this.heartbeatInterval = heartbeatInterval;
        }

        /** Returns the maximum lifetime for an SSE subscription. */
        public Duration getMaxTimeout() {
            return maxTimeout;
        }

        /** Sets the maximum lifetime for an SSE subscription. */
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
        private int outputReserveTokens = 4_096;
        private double autoCompactThreshold = 0.80;
        private int keepRecentTurns = 4;
        private int keepRecentTokens = 16_384;
        private double targetUtilization = 0.55;
        private int safetyMarginTokens = 2_048;
        private final PruningProperties pruning = new PruningProperties();
        private final SummaryProperties summary = new SummaryProperties();
        private final OverflowRecoveryProperties overflowRecovery = new OverflowRecoveryProperties();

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

        /** Returns whether the built-in subtask tool is registered. */
        public boolean isEnableSubtaskTool() {
            return enableSubtaskTool;
        }

        /** Sets whether the built-in subtask tool is registered. */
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
