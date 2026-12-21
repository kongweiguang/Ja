/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.properties;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.agent.domain.session.QueueDrainMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.NestedConfigurationProperty;

/**
 * External configuration for the Ja agent runtime.
 *
 * <p>The API key is intentionally only a local-development convenience. It is never included in
 * this class's diagnostic string and is never logged by the auto-configuration.
 *
 * @author kongweiguang
 */
@ConfigurationProperties(prefix = "ja.agent")
public class JaAgentProperties {
    private boolean enabled = true;
    @NestedConfigurationProperty
    private final ModelProperties model = new ModelProperties();
    private String systemPrompt = "";
    private int maxTurns = 16;
    private Duration shutdownTimeout = Duration.ofSeconds(5);
    private ToolExecutionMode toolExecutionMode = ToolExecutionMode.PARALLEL;
    private QueueDrainMode steeringMode = QueueDrainMode.ONE_AT_A_TIME;
    private QueueDrainMode followUpMode = QueueDrainMode.ONE_AT_A_TIME;
    @NestedConfigurationProperty
    private final StoreProperties store = new StoreProperties();
    @NestedConfigurationProperty
    private final CompactionProperties compaction = new CompactionProperties();
    @NestedConfigurationProperty
    private final RetryProperties retry = new RetryProperties();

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
        /** Defaults to {@link ModelApi#OPENAI_COMPLETIONS}; the literal keeps metadata explicit. */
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

        /** Returns the optional local-development API key without exposing it to accidental JSON serialization. */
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
        private int contextWindowTokens = 128_000;
        private int outputReserveTokens = 8_192;
        private double autoCompactThreshold = 0.80;
        private int keepRecentTurns = 4;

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
}
