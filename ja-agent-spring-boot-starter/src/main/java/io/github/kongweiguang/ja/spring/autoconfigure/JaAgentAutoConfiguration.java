/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import io.github.kongweiguang.ja.ai.domain.json.JsonCodec;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.Credentials;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.infrastructure.http.OkHttpTransport;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.domain.context.ContextBudget;
import io.github.kongweiguang.ja.agent.domain.context.DefaultCompactionStrategy;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.spring.properties.JaAgentProperties;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;

/**
 * Conditional Spring Boot composition root for the Ja agent runtime.
 *
 * <p>Only stable Ja APIs are referenced here. JDBC, Skills, MCP, and other integrations participate
 * through their ordinary Spring beans, so this auto-configuration remains compilable and usable
 * while those optional modules are developed independently.
 *
 * @author kongweiguang
 */
@AutoConfiguration
@ConditionalOnClass({AgentRuntime.class, ProviderRegistry.class})
@EnableConfigurationProperties(JaAgentProperties.class)
@ConditionalOnProperty(prefix = "ja.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class JaAgentAutoConfiguration {
    private static final URI LOCAL_ENDPOINT = URI.create("http://localhost/ja-agent");

    /**
     * Creates the tool post-processor early enough to observe every application bean.
     *
     * <p>The static factory method avoids early instantiation of the enclosing auto-configuration.
     */
    @Bean
    @ConditionalOnMissingBean(JaToolBeanScanner.class)
    public static JaToolBeanScanner jaToolBeanScanner() {
        return new JaToolBeanScanner();
    }

    /** Creates a first-present-wins resolver with explicit local configuration before the environment. */
    @Bean
    @ConditionalOnMissingBean(CredentialResolver.class)
    public CredentialResolver credentialResolver(JaAgentProperties properties) {
        JaAgentProperties.ModelProperties model = properties.getModel();
        String apiKey = model.getApiKey();
        CredentialResolver environment = Credentials.fromEnvironment();
        if (apiKey == null || apiKey.isBlank()) {
            return environment;
        }
        String credentialId = model.getCredentialId();
        CredentialResolver explicit = credentialId == null || credentialId.isBlank()
                ? Credentials.fixed(apiKey)
                : Credentials.fixed(credentialId, apiKey);
        return Credentials.composite(explicit, environment);
    }

    /** Creates the configured bounded exponential backoff policy. */
    @Bean
    @ConditionalOnMissingBean(RetryPolicy.class)
    public RetryPolicy retryPolicy(JaAgentProperties properties) {
        JaAgentProperties.RetryProperties retry = properties.getRetry();
        return RetryPolicy.exponential(
                retry.getMaxAttempts(), retry.getInitialDelay(), retry.getMaxDelay());
    }

    /** Creates the default owned transport, while allowing an application transport to replace it. */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(HttpTransport.class)
    public HttpTransport httpTransport() {
        return new OkHttpTransport();
    }

    /**
     * Creates built-in providers and appends all application providers in Spring order.
     *
     * <p>The registry resolves the newest matching provider, so an application provider can replace
     * a built-in protocol without modifying this class.
     */
    @Bean
    @ConditionalOnMissingBean(ProviderRegistry.class)
    public ProviderRegistry providerRegistry(
            HttpTransport transport,
            CredentialResolver credentialResolver,
            RetryPolicy retryPolicy,
            ObjectProvider<ModelProvider> modelProviders) {
        JsonCodec codec = new JacksonJsonCodec();
        ProviderRegistry registry = ProviderRegistry.createDefault(
                transport, codec, credentialResolver, retryPolicy);
        modelProviders.orderedStream().forEach(registry::register);
        return registry;
    }

    /** Creates the configured default store; any host SessionStore bean takes precedence. */
    @Bean
    @ConditionalOnMissingBean(SessionStore.class)
    public SessionStore sessionStore(JaAgentProperties properties) {
        JaAgentProperties.StoreProperties store = properties.getStore();
        if (store.getType() == JaAgentProperties.StoreType.JSONL) {
            return new JsonlSessionStore(jsonlDirectory(store.getDirectory()));
        }
        return new InMemorySessionStore();
    }

    /**
     * Builds one shared runtime from configuration and all discovered open extension points.
     *
     * <p>Object providers keep optional integrations decoupled. Customizers are deliberately last:
     * they can add or replace application policy before the builder becomes immutable.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(AgentRuntime.class)
    public AgentRuntime agentRuntime(
            JaAgentProperties properties,
            CredentialResolver credentialResolver,
            ProviderRegistry providerRegistry,
            ObjectProvider<SessionStore> sessionStore,
            ObjectProvider<AgentTool> agentTools,
            ObjectProvider<AgentMiddleware> middlewares,
            ObjectProvider<ToolGuardrail> guardrails,
            ObjectProvider<AgentExtension> extensions,
            ObjectProvider<PromptSection> promptSections,
            ObjectProvider<OutputContract<?>> outputContracts,
            ObjectProvider<Clock> clock,
            ObjectProvider<AgentRuntimeCustomizer> customizers,
            JaToolBeanScanner toolScanner,
            ConfigurableApplicationContext applicationContext) {
        toolScanner.scan(applicationContext);
        JaAgentProperties.ApprovalProperties approval = properties.getApproval();
        JaAgentProperties.SubrunProperties subrun = properties.getSubrun();
        JaAgentProperties.AttachmentProperties attachments = properties.getAttachments();
        AgentRuntime.Builder builder = AgentRuntime.builder()
                .model(modelRef(properties.getModel()))
                .credentialResolver(credentialResolver)
                .providerRegistry(providerRegistry)
                .systemPrompt(nullToEmpty(properties.getSystemPrompt()))
                .maxTurns(properties.getMaxTurns())
                .shutdownTimeout(properties.getShutdownTimeout())
                .toolExecutionMode(properties.getToolExecutionMode())
                .steeringMode(properties.getSteeringMode())
                .followUpMode(properties.getFollowUpMode())
                .thinkingLevel(properties.getModel().getThinkingLevel())
                .sessionStore(sessionStore.getIfAvailable(InMemorySessionStore::new))
                .compaction(contextBudget(properties), new DefaultCompactionStrategy())
                .approvalPolicy(new ApprovalPolicy(
                        approval.getTimeout(),
                        DefaultApprovalArgumentProjector.strictDefault(),
                        approval.getPolicyRevision()))
                .subRunPolicy(new SubRunPolicy(
                        subrun.getMaxDepth(),
                        subrun.getMaxConcurrentChildren(),
                        subrun.isInheritAttachments(),
                        subrun.getAllowedTools()))
                .enableSubtaskTool(subrun.isEnableSubtaskTool())
                .attachmentLimits(new AttachmentLimits(
                        attachments.getMaxFileBytes(),
                        attachments.getMaxRequestBytes(),
                        attachments.getMaxAttachmentsPerMessage(),
                        attachments.getMaxAttachmentsPerRequest(),
                        AttachmentLimits.defaults().allowedMimeTypes()));

        // Request defaults run first so application middleware can intentionally override them.
        if (properties.getModel().getTemperature() != null
                || properties.getModel().getMaxTokens() != null) {
            builder.middleware(new ModelRequestMiddleware(properties.getModel()));
        }
        agentTools.orderedStream().forEach(builder::tool);
        toolScanner.tools().forEach(builder::tool);
        middlewares.orderedStream().forEach(builder::middleware);
        guardrails.orderedStream().forEach(builder::guardrail);
        extensions.orderedStream().forEach(builder::extension);
        promptSections.orderedStream().forEach(builder::promptSection);
        outputContracts.orderedStream().forEach(builder::outputContract);
        clock.ifAvailable(builder::clock);
        customizers.orderedStream().forEach(customizer -> customizer.customize(builder));
        return builder.build();
    }

    /** Converts external model settings to the core's immutable route, supplying known endpoints. */
    private static ModelRef modelRef(JaAgentProperties.ModelProperties model) {
        String api = requireText(model.getApi(), "ja.agent.model.api");
        String provider = requireText(model.getProvider(), "ja.agent.model.provider");
        String name = requireText(model.getName(), "ja.agent.model.name");
        URI endpoint = model.getEndpoint() == null ? defaultEndpoint(api) : model.getEndpoint();
        CompatibilityProfile compatibility = isKnownProtocol(api)
                ? CompatibilityProfile.standard()
                : CompatibilityProfile.openAiCompatible();
        return new ModelRef(
                provider, name, api, endpoint, model.getCredentialId(), compatibility);
    }

    /** Returns the standard endpoint for built-in protocols and a harmless local route for extensions. */
    private static URI defaultEndpoint(String api) {
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS -> URI.create("https://api.openai.com/v1/chat/completions");
            case ModelApi.OPENAI_RESPONSES -> URI.create("https://api.openai.com/v1/responses");
            case ModelApi.ANTHROPIC_MESSAGES -> URI.create("https://api.anthropic.com/v1/messages");
            case ModelApi.MOCK -> URI.create("http://localhost/mock");
            default -> LOCAL_ENDPOINT;
        };
    }

    /** Returns whether the protocol has a built-in vendor compatibility preset. */
    private static boolean isKnownProtocol(String api) {
        return ModelApi.OPENAI_COMPLETIONS.equals(api)
                || ModelApi.OPENAI_RESPONSES.equals(api)
                || ModelApi.ANTHROPIC_MESSAGES.equals(api)
                || ModelApi.MOCK.equals(api);
    }

    /** Creates the core context budget from the external compaction settings. */
    private static ContextBudget contextBudget(JaAgentProperties properties) {
        JaAgentProperties.CompactionProperties compaction = properties.getCompaction();
        return new ContextBudget(
                compaction.getContextWindowTokens(),
                compaction.getOutputReserveTokens(),
                compaction.getAutoCompactThreshold(),
                compaction.getKeepRecentTurns());
    }

    /** Resolves a JSONL path without writing into the application directory by default. */
    private static Path jsonlDirectory(String configuredDirectory) {
        if (configuredDirectory != null && !configuredDirectory.isBlank()) {
            return Path.of(configuredDirectory);
        }
        return Path.of(System.getProperty("java.io.tmpdir"), "ja-agent-sessions");
    }

    /** Normalizes a nullable prompt to the non-null value required by the core builder. */
    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** Rejects missing route fields with a configuration-specific message. */
    private static String requireText(String value, String propertyName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(propertyName + " must not be blank");
        }
        return value;
    }

    /**
     * Applies optional model request defaults which are not present on the core runtime builder.
     *
     * @author kongweiguang
     */
    static final class ModelRequestMiddleware implements AgentMiddleware {
        private final Double temperature;
        private final Integer maxTokens;

        /** Captures only non-secret request defaults, never the containing properties object. */
        ModelRequestMiddleware(JaAgentProperties.ModelProperties model) {
            temperature = model.getTemperature();
            maxTokens = model.getMaxTokens();
        }

        /** Runs before application middleware so explicit application policy remains authoritative. */
        @Override
        public int order() {
            return Integer.MIN_VALUE;
        }

        /** Copies the immutable request while replacing only configured sampling values. */
        @Override
        public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
            return CompletionRequest.Builder.from(request)
                    .temperature(temperature == null ? request.temperature() : temperature)
                    .maxTokens(maxTokens == null ? request.maxTokens() : maxTokens)
                    .build();
        }
    }
}
