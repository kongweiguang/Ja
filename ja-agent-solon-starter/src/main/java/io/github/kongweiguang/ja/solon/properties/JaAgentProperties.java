/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.properties;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.github.kongweiguang.ja.agent.domain.session.QueueDrainMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.noear.solon.core.Props;
import org.noear.solon.core.util.ConvertUtil;

/**
 * External configuration for the Ja agent runtime in Solon applications.
 *
 * <p>Binding runs explicitly over Solon {@link Props} so camelCase and kebab-case keys work
 * identically even when applications depend only on bare {@code org.noear:solon} without an
 * optional JSON/YAML object-mapping module. The API key is intentionally only a local-development
 * convenience; it is never included in diagnostic strings or logs.
 *
 * @author kongweiguang
 */
public class JaAgentProperties {
    private boolean enabled = true;
    private final ModelProperties model = new ModelProperties();
    private String systemPrompt = "";
    private int maxTurns = 16;
    private Duration shutdownTimeout = Duration.ofSeconds(5);
    private ToolExecutionMode toolExecutionMode = ToolExecutionMode.PARALLEL;
    private QueueDrainMode steeringMode = QueueDrainMode.ONE_AT_A_TIME;
    private QueueDrainMode followUpMode = QueueDrainMode.ONE_AT_A_TIME;
    private final StoreProperties store = new StoreProperties();
    private final CompactionProperties compaction = new CompactionProperties();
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
        return bindPrefix(rootProps.getProp("ja.agent"));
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
        properties.setEnabled(readBoolean(jaProps, properties.isEnabled(), "enabled"));
        properties.setSystemPrompt(readString(jaProps, properties.getSystemPrompt(),
                "systemPrompt", "system-prompt"));
        properties.setMaxTurns(readInt(jaProps, properties.getMaxTurns(),
                "maxTurns", "max-turns"));
        properties.setShutdownTimeout(readDuration(jaProps, properties.getShutdownTimeout(),
                "shutdownTimeout", "shutdown-timeout"));
        properties.setToolExecutionMode(readEnum(jaProps, ToolExecutionMode.class,
                properties.getToolExecutionMode(), "toolExecutionMode", "tool-execution-mode"));
        properties.setSteeringMode(readEnum(jaProps, QueueDrainMode.class,
                properties.getSteeringMode(), "steeringMode", "steering-mode"));
        properties.setFollowUpMode(readEnum(jaProps, QueueDrainMode.class,
                properties.getFollowUpMode(), "followUpMode", "follow-up-mode"));

        bindModel(jaProps.getProp("model"), properties.getModel());
        bindStore(jaProps.getProp("store"), properties.getStore());
        bindCompaction(jaProps.getProp("compaction"), properties.getCompaction());
        bindRetry(jaProps.getProp("retry"), properties.getRetry());
        bindObservability(jaProps.getProp("observability"), properties.getObservability());
        bindApproval(jaProps.getProp("approval"), properties.getApproval());
        bindSubrun(jaProps.getProp("subrun"), properties.getSubrun());
        bindAttachments(jaProps.getProp("attachments"), properties.getAttachments());
        return properties;
    }

    /** Binds {@code ja.agent.model.*} settings without exposing credentials. */
    private static void bindModel(Props props, ModelProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setProvider(readString(props, target.getProvider(), "provider"));
        target.setName(readString(props, target.getName(), "name"));
        target.setApi(readString(props, target.getApi(), "api"));
        String endpoint = readRaw(props, "endpoint");
        if (endpoint != null && !endpoint.isBlank()) {
            target.setEndpoint(URI.create(endpoint.trim()));
        }
        target.setCredentialId(readString(props, target.getCredentialId(),
                "credentialId", "credential-id"));
        String apiKey = readRaw(props, "apiKey", "api-key");
        if (apiKey != null) {
            target.setApiKey(apiKey);
        }
        target.setThinkingLevel(readEnum(props, ThinkingLevel.class,
                target.getThinkingLevel(), "thinkingLevel", "thinking-level"));
        target.setTemperature(readNullableDouble(props, target.getTemperature(), "temperature"));
        target.setMaxTokens(readNullableInt(props, target.getMaxTokens(),
                "maxTokens", "max-tokens"));
    }

    /** Binds {@code ja.agent.store.*} settings. */
    private static void bindStore(Props props, StoreProperties target) {
        if (props == null || props.isEmpty()) {
            return;
        }
        target.setType(readEnum(props, StoreType.class, target.getType(), "type"));
        target.setDirectory(readString(props, target.getDirectory(), "directory"));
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
        String endpoint = readRaw(props, "modelEndpoint", "model-endpoint");
        if (endpoint != null && !endpoint.isBlank()) {
            target.setModelEndpoint(URI.create(endpoint.trim()));
        }
        target.setModelCredentialId(readString(props, target.getModelCredentialId(),
                "modelCredentialId", "model-credential-id"));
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

    /** Returns the tool execution policy. */
    public ToolExecutionMode getToolExecutionMode() {
        return toolExecutionMode;
    }

    /** Sets the tool execution policy. */
    public void setToolExecutionMode(ToolExecutionMode toolExecutionMode) {
        this.toolExecutionMode = toolExecutionMode;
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
        JSONL
    }

    /**
     * Model route and optional request defaults.
     *
     * @author kongweiguang
     */
    public static class ModelProperties {
        private String provider = "openai";
        private String name = "gpt-4.1-mini";
        private String api = "openai-completions";
        private URI endpoint;
        private String credentialId = "OPENAI_API_KEY";
        private String apiKey;
        private ThinkingLevel thinkingLevel = ThinkingLevel.OFF;
        private Double temperature;
        private Integer maxTokens;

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

        /** Returns the complete protocol endpoint, if explicitly configured. */
        public URI getEndpoint() {
            return endpoint;
        }

        /** Sets the complete protocol endpoint. */
        public void setEndpoint(URI endpoint) {
            this.endpoint = endpoint;
        }

        /** Returns the credential lookup id, never the credential itself. */
        public String getCredentialId() {
            return credentialId;
        }

        /** Sets the credential lookup id. */
        public void setCredentialId(String credentialId) {
            this.credentialId = credentialId;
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

        /** Returns a diagnostic representation with the credential always redacted. */
        @Override
        public String toString() {
            return "ModelProperties(provider=" + provider
                    + ", name=" + name
                    + ", api=" + api
                    + ", endpoint=" + endpoint
                    + ", credentialId=" + credentialId
                    + ", apiKey=" + (apiKey == null || apiKey.isBlank() ? "<empty>" : "<redacted>")
                    + ", thinkingLevel=" + thinkingLevel
                    + ", temperature=" + temperature
                    + ", maxTokens=" + maxTokens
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
            private URI modelEndpoint;
            private String modelCredentialId;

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

            /** Returns the optional dedicated summary protocol endpoint. */
            public URI getModelEndpoint() {
                return modelEndpoint;
            }

            /** Sets the optional dedicated summary protocol endpoint. */
            public void setModelEndpoint(URI modelEndpoint) {
                this.modelEndpoint = modelEndpoint;
            }

            /** Returns the optional dedicated summary credential lookup id. */
            public String getModelCredentialId() {
                return modelCredentialId;
            }

            /** Sets the optional dedicated summary credential lookup id. */
            public void setModelCredentialId(String modelCredentialId) {
                this.modelCredentialId = modelCredentialId;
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
        private Duration initialDelay = Duration.ofMillis(300);
        private Duration maxDelay = Duration.ofSeconds(10);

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
        private Set<String> allowedProviders = Set.of("openai", "anthropic", "mock");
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
     * Approval policy timeout and policy revision identity.
     *
     * @author kongweiguang
     */
    public static class ApprovalProperties {
        private Duration timeout = Duration.ofHours(24);
        private String policyRevision = "v1";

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
