/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.output.OutputContracts;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.middleware.TurnPlanner;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.TurnPlan;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
import io.github.kongweiguang.ja.agent.run.QueueDrainMode;
import io.github.kongweiguang.ja.agent.subrun.SubRunPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.DefaultApprovalArgumentProjector;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.JaTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.tool.Tools;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import io.github.kongweiguang.ja.agent.store.local.JsonlAgentStore;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.spi.SseEventListener;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.solon.JaAgentSolonPlugin;
import io.github.kongweiguang.ja.agent.solon.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.solon.web.AgentSseBridge;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.noear.solon.Solon;
import org.noear.solon.SolonApp;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.BeanWrap;
import org.noear.solon.core.Props;

/**
 * Verifies conditional Solon auto-configuration, 1.0 {@link RuntimeSettings} parity, optional bean
 * wiring, proxy tool discovery, shutdown lifecycle, and SPI plugin startup ({@code SP01–SP08}).
 *
 * @author kongweiguang
 */
class JaAgentSolonAutoConfigurationTest {

    /** Starts with no application code and checks zero-configuration defaults ({@code SP01}). */
    @Test
    void defaultConfigurationAssemblesRuntimeAndInfrastructure() {
        withStartedContext(new Props(), ctx -> {
            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            assertThat(runtime).isNotNull();
            assertThat(ctx.getBean(ProviderRegistry.class)).isNotNull();
            assertThat(ctx.getBean(AgentStore.class)).isInstanceOf(InMemoryAgentStore.class);
            assertThat(ctx.getBean(LiveEventChannel.class)).isInstanceOf(InMemoryLiveEventChannel.class);
            assertThat(ctx.getBean(EventDelivery.class)).isSameAs(runtime.eventDelivery());
            assertThat(ctx.getBean(AgentEventWireCodec.class)).isSameAs(runtime.wireCodec());
            assertThat(ctx.getBean(CredentialResolver.class)).isNotNull();
            assertThat(ctx.getBean(RetryPolicy.class)).isNotNull();
            assertThat(ctx.getBean(HttpTransport.class)).isNotNull();
            assertThat(ctx.getBean(AgentSseBridge.class)).isNotNull();

            JaAgentProperties properties = ctx.getBean(JaAgentProperties.class);
            assertThat(runtime.model().model()).isEqualTo("gpt-4.1-mini");
            assertThat(runtime.model().api()).isEqualTo(ModelApi.OPENAI_COMPLETIONS);
            assertThat(runtime.maxTurns()).isEqualTo(16);
            assertThat(runtime.shutdownTimeout()).isEqualTo(Duration.ofSeconds(15L));
            assertThat(properties.getShutdownTimeout()).isEqualTo(Duration.ofSeconds(15L));
            assertThat(runtime.approvalPolicy().requiredTools()).isEmpty();
            assertThat(runtime.executingClaimLease()).isEqualTo(Duration.ofSeconds(60L));
            assertThat(runtime.autoRecovery()).isFalse();
            assertThat(properties.getAutoRecovery()).isNull();
            assertThat(properties.getModel().getCredentialId()).isNull();
            assertThat(properties.getModel().getProvider()).isNull();
            assertThat(properties.getModel().getName()).isNull();
            assertThat(properties.getModel().getBaseUrl()).isNull();
            assertThat(properties.getModel().getTtftTimeout()).isNull();
            assertThat(properties.toRuntimeSettings().ttftTimeout()).isNull();
            assertThat(runtime.maxCachedSessions()).isEqualTo(AgentRuntime.DEFAULT_MAX_CACHED_SESSIONS);
            assertThat(runtime.contextBudget().contextWindowTokens()).isEqualTo(128_000);
            assertThat(runtime.contextBudget().outputReserveTokens()).isEqualTo(4_096);
            assertThat(runtime.contextBudget().autoCompactThreshold()).isEqualTo(0.80);
            assertThat(runtime.contextBudget().keepRecentTurns()).isEqualTo(4);
            assertThat(properties.getRetry().getInitialDelay().toMillis()).isEqualTo(300L);
            assertThat(properties.getRetry().getMaxDelay().toSeconds()).isEqualTo(10L);
            assertThat(runtime.providerRegistry().providers())
                    .extracting(ModelProvider::api)
                    .contains(
                            ModelApi.OPENAI_COMPLETIONS,
                            ModelApi.OPENAI_RESPONSES,
                            ModelApi.ANTHROPIC_MESSAGES,
                            ModelApi.GOOGLE_GEMINI);
        });
    }

    /** Disabling the plugin backs off completely without registering any starter beans ({@code SP01}). */
    @Test
    void disabledConfigurationBacksOffCompletely() {
        Props props = new Props();
        props.setProperty("ja.agent.enabled", "false");
        withStartedContext(props, ctx -> {
            assertThat(ctx.hasWrap(AgentRuntime.class)).isFalse();
            assertThat(ctx.hasWrap(ProviderRegistry.class)).isFalse();
            assertThat(ctx.hasWrap(AgentStore.class)).isFalse();
            assertThat(ctx.hasWrap(LiveEventChannel.class)).isFalse();
            assertThat(ctx.hasWrap(EventDelivery.class)).isFalse();
            assertThat(ctx.hasWrap(AgentEventWireCodec.class)).isFalse();
            assertThat(ctx.hasWrap(CredentialResolver.class)).isFalse();
            assertThat(ctx.hasWrap(RetryPolicy.class)).isFalse();
            assertThat(ctx.hasWrap(JaAgentProperties.class)).isFalse();
            assertThat(ctx.hasWrap(AgentSseBridge.class)).isFalse();
        });
    }

    /** Binds all 1.0 properties in kebab-case and camelCase into {@link RuntimeSettings} ({@code SP01, SP08}). */
    @Test
    void bindsFullPropertiesInKebabAndCamelCase(@TempDir Path tempDir) {
        Props props = new Props();
        props.setProperty("ja.agent.system-prompt", "Be concise.");
        props.setProperty("ja.agent.maxTurns", "9");
        props.setProperty("ja.agent.shutdown-timeout", "2s");
        props.setProperty("ja.agent.executing-claim-lease", "45s");
        props.setProperty("ja.agent.auto-recovery", "false");
        props.setProperty("ja.agent.recovery-interval", "12s");
        props.setProperty("ja.agent.max-cached-sessions", "256");
        props.setProperty("ja.agent.steeringMode", "all");
        props.setProperty("ja.agent.follow-up-mode", "all");
        props.setProperty("ja.agent.model.provider", "deepseek");
        props.setProperty("ja.agent.model.name", "deepseek-chat");
        props.setProperty("ja.agent.model.api", "openai-completions");
        props.setProperty("ja.agent.model.base-url", "https://api.deepseek.com/v1/chat/completions");
        props.setProperty("ja.agent.model.credential-id", "DEEPSEEK_API_KEY");
        props.setProperty("ja.agent.model.thinking-level", "medium");
        props.setProperty("ja.agent.model.max-tokens", "2048");
        props.setProperty("ja.agent.store.type", "jsonl");
        props.setProperty("ja.agent.store.directory", tempDir.resolve("sessions").toString());
        props.setProperty("ja.agent.budget.max-model-calls", "10");
        props.setProperty("ja.agent.budget.maxToolCalls", "20");
        props.setProperty("ja.agent.budget.max-input-tokens", "50000");
        props.setProperty("ja.agent.budget.max-output-tokens", "8000");
        props.setProperty("ja.agent.budget.max-total-tokens", "55000");
        props.setProperty("ja.agent.budget.max-active-duration", "2m");
        props.setProperty("ja.agent.budget.deadline", "2030-01-01T00:00:00Z");
        props.setProperty("ja.agent.budget.max-cost-amount", "1.50");
        props.setProperty("ja.agent.budget.max-cost-currency", "USD");
        props.setProperty("ja.agent.tool-execution.timeout", "15s");
        props.setProperty("ja.agent.tool-execution.mode", "sequential");
        props.setProperty("ja.agent.toolExecution.max-concurrent", "3");
        props.setProperty("ja.agent.tool-execution.max-replay-attempts", "2");
        props.setProperty("ja.agent.loop-guard.enabled", "true");
        props.setProperty("ja.agent.loop-guard.window-size", "12");
        props.setProperty("ja.agent.loopGuard.repeat-threshold", "4");
        props.setProperty("ja.agent.loop-guard.consecutive-failure-threshold", "5");
        props.setProperty("ja.agent.loop-guard.exempt-tools", "ask_user, poll_status");
        props.setProperty("ja.agent.prompt-cache.mode", "extended");
        props.setProperty("ja.agent.prompt-cache.cache-key", "tenant-cache");
        props.setProperty("ja.agent.promptCache.retention", "1h");
        props.setProperty("ja.agent.prompt-cache.cache-tools", "false");
        props.setProperty("ja.agent.admission.max-global-concurrent-runs", "32");
        props.setProperty("ja.agent.admission.max-tenant-concurrent-runs", "8");
        props.setProperty("ja.agent.admission.max-concurrent-tools-per-run", "2");
        props.setProperty("ja.agent.admission.max-global-concurrent-tools", "16");
        props.setProperty("ja.agent.admission.acquire-timeout", "3s");
        props.setProperty("ja.agent.sse.buffer-size", "512");
        props.setProperty("ja.agent.sse.heartbeat-interval", "7s");
        props.setProperty("ja.agent.sse.max-timeout", "5m");
        props.setProperty("ja.agent.sse.journal-poll-interval", "2s");
        props.setProperty("ja.agent.model.temperature", "0.4");
        props.setProperty("ja.agent.model.ttft-timeout", "15s");
        props.setProperty("ja.agent.budget.cost-policy", "require-pricing");
        props.setProperty("ja.agent.pending-queue.max-items", "16");
        props.setProperty("ja.agent.pendingQueue.max-bytes", "65536");
        props.setProperty("ja.agent.http.connect-timeout", "4s");
        props.setProperty("ja.agent.http.read-timeout", "45s");
        props.setProperty("ja.agent.http.write-timeout", "15s");
        props.setProperty("ja.agent.http.call-timeout", "60s");
        props.setProperty("ja.agent.http.max-requests", "64");
        props.setProperty("ja.agent.http.maxRequestsPerHost", "32");
        props.setProperty("ja.agent.http.max-idle-connections", "8");
        props.setProperty("ja.agent.http.keep-alive-duration", "2m");
        props.setProperty("ja.agent.compaction.context-window-tokens", "64000");
        props.setProperty("ja.agent.compaction.outputReserveTokens", "4096");
        props.setProperty("ja.agent.compaction.auto-compact-threshold", "0.75");
        props.setProperty("ja.agent.compaction.keep-recent-turns", "3");
        props.setProperty("ja.agent.retry.max-attempts", "5");
        props.setProperty("ja.agent.retry.initial-delay", "500ms");
        props.setProperty("ja.agent.retry.maxDelay", "PT8S");
        props.setProperty("ja.agent.approval.timeout", "12h");
        props.setProperty("ja.agent.approval.policy-revision", "v2");
        props.setProperty("ja.agent.approval.required-tools", "refund_order, delete_user");
        props.setProperty("ja.agent.subrun.max-depth", "3");
        props.setProperty("ja.agent.subrun.maxConcurrentChildren", "6");
        props.setProperty("ja.agent.subrun.inherit-attachments", "true");
        props.setProperty("ja.agent.subrun.enable-subtask-tool", "true");
        props.setProperty("ja.agent.subrun.allowed-tools", "read_file, grep_search");
        props.setProperty("ja.agent.attachments.max-file-bytes", "1024");
        props.setProperty("ja.agent.attachments.maxRequestBytes", "2048");
        props.setProperty("ja.agent.attachments.max-attachments-per-message", "2");
        props.setProperty("ja.agent.attachments.max-attachments-per-request", "4");
        props.setProperty("ja.agent.observability.metrics-enabled", "false");
        props.setProperty("ja.agent.observability.tracing-enabled", "true");
        props.setProperty("ja.agent.observability.histogram-enabled", "true");
        props.setProperty("ja.agent.observability.allowed-providers", "deepseek,mock");
        props.setProperty("ja.agent.observability.allowedModels[0]", "deepseek-chat");
        props.setProperty("ja.agent.observability.allowedModels[1]", "gpt-4.1-mini");
        props.setProperty("ja.agent.observability.allowed-tool-names", "current_time");

        withStartedContext(props, ctx -> {
            JaAgentProperties bound = ctx.getBean(JaAgentProperties.class);
            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            RuntimeSettings settings = bound.toRuntimeSettings();

            assertThat(bound.getSystemPrompt()).isEqualTo("Be concise.");
            assertThat(bound.getMaxTurns()).isEqualTo(9);
            assertThat(runtime.shutdownTimeout()).isEqualTo(Duration.ofSeconds(2L));
            assertThat(runtime.executingClaimLease()).isEqualTo(Duration.ofSeconds(45L));
            assertThat(runtime.recoveryInterval()).isEqualTo(Duration.ofSeconds(12L));
            assertThat(runtime.maxCachedSessions()).isEqualTo(256);
            assertThat(runtime.toolExecutionPolicy().mode()).isEqualTo(ToolExecutionMode.SEQUENTIAL);
            assertThat(runtime.toolExecutionPolicy().timeout()).isEqualTo(Duration.ofSeconds(15L));
            assertThat(runtime.toolExecutionPolicy().maxConcurrent()).isEqualTo(3);
            assertThat(runtime.toolExecutionPolicy().maxReplayAttempts()).isEqualTo(2);
            assertThat(runtime.defaultBudget().maxModelCalls()).isEqualTo(10);
            assertThat(runtime.defaultBudget().maxToolCalls()).isEqualTo(20);
            assertThat(runtime.defaultBudget().maxInputTokens()).isEqualTo(50_000L);
            assertThat(runtime.defaultBudget().maxOutputTokens()).isEqualTo(8_000L);
            assertThat(runtime.defaultBudget().maxTotalTokens()).isEqualTo(55_000L);
            assertThat(runtime.defaultBudget().maxActiveDuration()).isEqualTo(Duration.ofMinutes(2L));
            assertThat(runtime.defaultBudget().deadline()).isEqualTo(Instant.parse("2030-01-01T00:00:00Z"));
            assertThat(runtime.defaultBudget().maxCost()).isEqualTo(new MoneyAmount(new BigDecimal("1.50"), "USD"));
            assertThat(runtime.loopGuardPolicy().enabled()).isTrue();
            assertThat(runtime.loopGuardPolicy().windowSize()).isEqualTo(12);
            assertThat(runtime.loopGuardPolicy().repeatThreshold()).isEqualTo(4);
            assertThat(runtime.loopGuardPolicy().consecutiveFailureThreshold()).isEqualTo(5);
            assertThat(runtime.loopGuardPolicy().exemptTools()).containsExactlyInAnyOrder("ask_user", "poll_status");
            assertThat(runtime.promptCachePolicy().mode()).isEqualTo(PromptCachePolicy.Mode.EXTENDED);
            assertThat(runtime.promptCachePolicy().cacheKey()).isEqualTo("tenant-cache");
            assertThat(runtime.promptCachePolicy().retention()).isEqualTo("1h");
            assertThat(runtime.promptCachePolicy().cacheSystemPrompt()).isTrue();
            assertThat(runtime.promptCachePolicy().cacheTools()).isFalse();
            assertThat(runtime.promptCachePolicy().cacheHistoryBreakpoint()).isTrue();
            assertThat(runtime.admissionPolicy().maxGlobalConcurrentRuns()).isEqualTo(32);
            assertThat(runtime.admissionPolicy().maxTenantConcurrentRuns()).isEqualTo(8);
            assertThat(runtime.admissionPolicy().maxConcurrentToolsPerRun()).isEqualTo(2);
            assertThat(runtime.admissionPolicy().maxGlobalConcurrentTools()).isEqualTo(16);
            assertThat(runtime.admissionPolicy().acquireTimeout()).isEqualTo(Duration.ofSeconds(3L));
            assertThat(settings.sseBufferSize()).isEqualTo(512);
            assertThat(settings.sseHeartbeatInterval()).isEqualTo(Duration.ofSeconds(7L));
            assertThat(settings.sseMaxTimeout()).isEqualTo(Duration.ofMinutes(5L));
            assertThat(settings.temperature()).isEqualTo(0.4);
            assertThat(runtime.temperature()).isEqualTo(0.4);
            assertThat(settings.ttftTimeout()).isEqualTo(Duration.ofSeconds(15L));
            assertThat(runtime.settings().ttftTimeout()).isEqualTo(Duration.ofSeconds(15L));
            assertThat(runtime.journalPollInterval()).isEqualTo(Duration.ofSeconds(2L));
            assertThat(runtime.maxSubscriptionLifetime()).isEqualTo(Duration.ofMinutes(5L));
            assertThat(runtime.costPolicy())
                    .isEqualTo(io.github.kongweiguang.ja.agent.governance.CostPolicy.REQUIRE_PRICING);
            assertThat(runtime.pendingQueuePolicy())
                    .isEqualTo(new io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy(16, 65_536L));
            assertThat(runtime.transportOptions())
                    .isEqualTo(new io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions(
                            Duration.ofSeconds(4L),
                            Duration.ofSeconds(45L),
                            Duration.ofSeconds(15L),
                            Duration.ofSeconds(60L),
                            64,
                            32,
                            8,
                            Duration.ofMinutes(2L)));
            assertThat(ctx.getBean(AgentSseBridge.class).heartbeatInterval()).isEqualTo(Duration.ofSeconds(7L));
            assertThat(ctx.getBean(AgentSseBridge.class).maxTimeout()).isEqualTo(Duration.ofMinutes(5L));
            assertThat(bound.getSteeringMode()).isEqualTo(QueueDrainMode.ALL);
            assertThat(bound.getFollowUpMode()).isEqualTo(QueueDrainMode.ALL);
            assertThat(bound.getModel().getProvider()).isEqualTo("deepseek");
            assertThat(bound.getModel().getBaseUrl())
                    .isEqualTo("https://api.deepseek.com/v1/chat/completions");
            assertThat(settings.baseUrl())
                    .isEqualTo("https://api.deepseek.com/v1/chat/completions");
            assertThat(runtime.model().endpoint())
                    .isEqualTo(URI.create("https://api.deepseek.com/v1/chat/completions"));
            assertThat(bound.getModel().getThinkingLevel()).isEqualTo(ThinkingLevel.MEDIUM);
            assertThat(bound.getModel().getMaxTokens()).isEqualTo(2048);
            assertThat(ctx.getBean(AgentStore.class)).isInstanceOf(JsonlAgentStore.class);
            assertThat(tempDir.resolve("sessions")).exists();
            assertThat(runtime.contextBudget().contextWindowTokens()).isEqualTo(64_000);
            assertThat(runtime.contextBudget().outputReserveTokens()).isEqualTo(4_096);
            assertThat(runtime.contextBudget().autoCompactThreshold()).isEqualTo(0.75);
            assertThat(runtime.contextBudget().keepRecentTurns()).isEqualTo(3);
            assertThat(bound.getRetry().getMaxAttempts()).isEqualTo(5);
            assertThat(bound.getRetry().getInitialDelay()).isEqualTo(Duration.ofMillis(500L));
            assertThat(bound.getRetry().getMaxDelay()).isEqualTo(Duration.ofSeconds(8L));
            assertThat(runtime.approvalPolicy().timeout()).isEqualTo(Duration.ofHours(12L));
            assertThat(runtime.approvalPolicy().policyRevision()).isEqualTo("v2");
            assertThat(runtime.approvalPolicy().requiredTools())
                    .containsExactlyInAnyOrder("refund_order", "delete_user");
            assertThat(runtime.approvalPolicy().requiresApproval("refund_order")).isTrue();
            assertThat(runtime.approvalPolicy().requiresApproval("delete_user")).isTrue();
            assertThat(runtime.subRunPolicy().maxDepth()).isEqualTo(3);
            assertThat(runtime.subRunPolicy().maxConcurrentChildren()).isEqualTo(6);
            assertThat(runtime.subRunPolicy().inheritAttachments()).isTrue();
            assertThat(runtime.subRunPolicy().allowedTools())
                    .containsExactlyInAnyOrder("read_file", "grep_search");
            assertThat(bound.getAttachments().getMaxFileBytes()).isEqualTo(1024L);
            assertThat(bound.getAttachments().getMaxRequestBytes()).isEqualTo(2048L);
            assertThat(bound.getAttachments().getMaxAttachmentsPerMessage()).isEqualTo(2);
            assertThat(bound.getAttachments().getMaxAttachmentsPerRequest()).isEqualTo(4);
            assertThat(bound.getObservability().isMetricsEnabled()).isFalse();
            assertThat(bound.getObservability().isTracingEnabled()).isTrue();
            assertThat(bound.getObservability().isHistogramEnabled()).isTrue();
            assertThat(bound.getObservability().getAllowedProviders())
                    .containsExactlyInAnyOrder("deepseek", "mock");
            assertThat(bound.getObservability().getAllowedModels())
                    .containsExactlyInAnyOrder("deepseek-chat", "gpt-4.1-mini");
            assertThat(bound.getObservability().getAllowedToolNames())
                    .containsExactly("current_time");
        });
    }

    /** Host-registered Store, LiveEventChannel, Policy, and Transport beans win ({@code SP01, SP07}). */
    @Test
    void hostBeansTakePrecedenceAndHostTransportIsNotClosed() {
        AgentStore customStore = new InMemoryAgentStore();
        LiveEventChannel customChannel = new InMemoryLiveEventChannel();
        ApprovalPolicy customApproval = new ApprovalPolicy(
                Duration.ofMinutes(30L), DefaultApprovalArgumentProjector.strictDefault(), "custom-v9");
        SubRunPolicy customSubRun = new SubRunPolicy(1, 2, true, Set.of("read_only"));
        AtomicBoolean transportClosed = new AtomicBoolean();
        HttpTransport customTransport = new NoOpTransport(transportClosed);

        AppContext ctx = new AppContext(new Props());
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(AgentStore.class, customStore);
        ctx.wrapAndPut(LiveEventChannel.class, customChannel);
        ctx.wrapAndPut(ApprovalPolicy.class, customApproval);
        ctx.wrapAndPut(SubRunPolicy.class, customSubRun);
        ctx.wrapAndPut(HttpTransport.class, customTransport);
        ctx.start();
        try {
            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            assertThat(ctx.getBean(AgentStore.class)).isSameAs(customStore);
            assertThat(runtime.store()).isSameAs(customStore);
            assertThat(runtime.liveEventChannel()).isSameAs(customChannel);
            assertThat(runtime.approvalPolicy()).isSameAs(customApproval);
            assertThat(runtime.subRunPolicy()).isSameAs(customSubRun);
            assertThat(ctx.getBean(HttpTransport.class)).isSameAs(customTransport);
        } finally {
            ctx.stop();
            plugin.stop();
        }
        assertThat(transportClosed).isFalse();
    }

    /** Discovers every 1.0 extension bean type, honors defaultProfile, and executes tools ({@code SP02, SP08}). */
    @Test
    void customExtensionsAreComposedAndExecutable() throws Exception {
        Props props = new Props();
        props.setProperty("ja.agent.model.provider", "mock");
        props.setProperty("ja.agent.model.name", "test-model");
        props.setProperty("ja.agent.model.api", "mock");
        props.setProperty("ja.agent.model.max-tokens", "123");
        props.setProperty("ja.agent.default-profile", "orders");

        RunProfile ordersProfile = RunProfile.builder("orders", ModelRef.mock("test-model"))
                .displayName("Orders")
                .systemPrompt("Orders profile")
                .build();
        DirectTool directTool = new DirectTool();
        AnnotatedTools annotatedTools = new AnnotatedTools();
        TestExtension extension = new TestExtension();
        RecordingMiddleware middleware = new RecordingMiddleware();
        CountingGuardrail guardrail = new CountingGuardrail();
        ContextContributor contributor = (context, cancellation) -> CompletableFuture.completedFuture(List.of());
        TurnPlanner planner = (context, profile) -> new TurnPlan(
                profile.defaultModel(), Set.of(), null, ThinkingLevel.OFF, PromptCachePolicy.off());
        ModelRouter router = (primary, fallbacks) -> List.of(primary);
        CostEstimator costEstimator = (model, usage) -> Optional.empty();
        ExecutionTraceBridge traceBridge = new NoOpTraceBridge();
        PromptSection section = new PromptSection("direct-section", 10, "Direct section");
        OutputContract<JsonObject> contract = OutputContracts.json(
                "simple_answer_v1", JsonObject.builder().put("type", "object").build());
        Clock fixedClock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        List<String> customizerCalls = new ArrayList<>();
        AgentRuntimeCustomizer second = new AgentRuntimeCustomizer() {
            @Override
            public void customize(AgentRuntime.Builder builder) {
                customizerCalls.add("second");
                builder.systemPrompt("customized-prompt");
            }

            @Override
            public int getOrder() {
                return 20;
            }
        };
        AgentRuntimeCustomizer first = new AgentRuntimeCustomizer() {
            @Override
            public void customize(AgentRuntime.Builder builder) {
                customizerCalls.add("first");
            }

            @Override
            public int getOrder() {
                return 10;
            }
        };
        MockModelProvider mockProvider = new MockModelProvider()
                .enqueueToolCall("c1", "directTool", JsonObject.empty())
                .enqueueToolCall("c2", "annotatedTool", JsonObject.empty())
                .enqueueToolCall("c3", "extensionTool", JsonObject.empty());

        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut("ordersProfile", ordersProfile);
        ctx.wrapAndPut("directTool", directTool);
        ctx.wrapAndPut("annotatedTools", annotatedTools);
        ctx.wrapAndPut("extension", extension);
        ctx.wrapAndPut("middleware", middleware);
        ctx.wrapAndPut("guardrail", guardrail);
        ctx.wrapAndPut("contributor", contributor);
        ctx.wrapAndPut(TurnPlanner.class, planner);
        ctx.wrapAndPut(ModelRouter.class, router);
        ctx.wrapAndPut(CostEstimator.class, costEstimator);
        ctx.wrapAndPut(ExecutionTraceBridge.class, traceBridge);
        ctx.wrapAndPut("section", section);
        ctx.wrapAndPut("contract", contract);
        ctx.wrapAndPut(Clock.class, fixedClock);
        ctx.wrapAndPut("secondCustomizer", second);
        ctx.wrapAndPut("firstCustomizer", first);
        ctx.wrapAndPut("mockProvider", mockProvider);
        ctx.start();
        try {
            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            assertThat(runtime.defaultProfileId()).isEqualTo("orders");
            assertThat(runtime.profiles()).containsKey("orders");
            assertThat(runtime.tools().find("directTool")).isPresent();
            assertThat(runtime.tools().find("annotatedTool")).isPresent();
            assertThat(runtime.tools().find("extensionTool")).isPresent();
            assertThat(runtime.extensions()).contains(extension);
            assertThat(runtime.guardrails()).contains(guardrail);
            assertThat(runtime.middlewares()).contains(middleware);
            assertThat(runtime.contextContributors()).contains(contributor);
            assertThat(runtime.turnPlanner()).containsSame(planner);
            assertThat(runtime.modelRouter()).isSameAs(router);
            assertThat(runtime.costEstimator()).isSameAs(costEstimator);
            assertThat(runtime.traceBridge()).isSameAs(traceBridge);
            assertThat(runtime.clock()).isSameAs(fixedClock);
            assertThat(runtime.maxTokens()).isEqualTo(123);
            assertThat(runtime.promptSections())
                    .extracting(PromptSection::name)
                    .contains("direct-section", "extension-section");
            assertThat(runtime.outputContracts()).containsKey("simple_answer_v1");
            assertThat(runtime.systemPrompt()).isEqualTo("customized-prompt");
            assertThat(runtime.providerRegistry().resolve(runtime.model())).isSameAs(mockProvider);
            assertThat(customizerCalls).containsExactly("first", "second");

            AgentSession session = runtime.openSession();
            AgentResult<String> result = session.prompt("start").result()
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);

            assertThat(result.state()).isEqualTo(RunState.COMPLETED);
            assertThat(directTool.invocations).hasValue(1);
            assertThat(annotatedTools.invocations).hasValue(1);
            assertThat(extension.invocations).hasValue(1);
            assertThat(guardrail.invocations.get()).isEqualTo(3);
            assertThat(middleware.invocations.get()).isGreaterThanOrEqualTo(1);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Falls back to raw target class when a singleton Solon proxy strips method annotations ({@code SP02}). */
    @Test
    void proxiedJaToolBeanIsDiscoveredWithoutDuplication() {
        ProxiedToolImpl target = new ProxiedToolImpl();
        Object proxy = Proxy.newProxyInstance(
                ProxiedToolInterface.class.getClassLoader(),
                new Class<?>[]{ProxiedToolInterface.class},
                (p, method, args) -> method.invoke(target, args));

        AppContext ctx = new AppContext(new Props());
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        BeanWrap wrap = new BeanWrap(ctx, ProxiedToolImpl.class, target, "proxiedToolBean", true);
        wrap.proxySet((bw, raw) -> proxy);
        ctx.putWrap("proxiedToolBean", wrap);
        ctx.putWrap(ProxiedToolImpl.class, wrap);
        ctx.start();
        try {
            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            assertThat(runtime.tools().find("proxiedTool")).isPresent();
            assertThat(runtime.tools().tools())
                    .filteredOn(tool -> tool.definition().name().equals("proxiedTool"))
                    .hasSize(1);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Explicit local API key takes precedence and is always redacted in diagnostics and JSON ({@code SP02, SP04}). */
    @Test
    void explicitApiKeyIsPreferredAndRedacted() {
        Props props = new Props();
        props.setProperty("ja.agent.model.credential-id", "JA_TEST_LOCAL_KEY");
        props.setProperty("ja.agent.model.api-key", "local-test-secret");
        withStartedContext(props, ctx -> {
            CredentialResolver resolver = ctx.getBean(CredentialResolver.class);
            assertThat(resolver.resolve("JA_TEST_LOCAL_KEY")).contains("local-test-secret");
            assertThat(resolver.resolve("JA_TEST_DEFINITELY_MISSING_KEY")).isEmpty();
            JaAgentProperties properties = ctx.getBean(JaAgentProperties.class);
            assertThat(properties.getModel().toString())
                    .doesNotContain("local-test-secret")
                    .contains("<redacted>");
            assertThat(properties.toRuntimeSettings().toString())
                    .doesNotContain("local-test-secret");
            try {
                assertThat(new ObjectMapper().writeValueAsString(properties.getModel()))
                        .doesNotContain("local-test-secret");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    /** Binds {@code approval.requiredTools} in camelCase indexed form into {@link ApprovalPolicy}. */
    @Test
    void approvalRequiredToolsSupportsCamelCaseIndexedBinding() {
        Props props = new Props();
        props.setProperty("ja.agent.approval.requiredTools[0]", "wire_transfer");
        props.setProperty("ja.agent.approval.requiredTools[1]", "drop_table");
        withStartedContext(props, ctx -> {
            JaAgentProperties bound = ctx.getBean(JaAgentProperties.class);
            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            assertThat(bound.getApproval().getRequiredTools())
                    .containsExactlyInAnyOrder("wire_transfer", "drop_table");
            assertThat(runtime.approvalPolicy().requiresApproval("wire_transfer")).isTrue();
            assertThat(runtime.approvalPolicy().requiresApproval("drop_table")).isTrue();
            assertThat(runtime.approvalPolicy().requiresApproval("read_only")).isFalse();
        });
    }

    /** Verifies real Solon SPI auto-discovery via {@code META-INF/solon/*.properties} ({@code SP01, SP07}). */
    @Test
    void solonStartAutoDiscoversPluginViaSpi() {
        try {
            SolonApp app = Solon.start(JaAgentSolonAutoConfigurationTest.class, new String[0], a -> {
                a.enableHttp(false);
                a.enableScanning(false);
            });
            assertThat(app.context().getBean(AgentRuntime.class)).isNotNull();
            assertThat(app.context().getBean(EventDelivery.class)).isNotNull();
            assertThat(app.context().getBean(AgentEventWireCodec.class)).isNotNull();
            assertThat(app.context().getBean(AgentSseBridge.class)).isNotNull();
            assertThat(app.context().getBean(JaAgentProperties.class)).isNotNull();
        } finally {
            Solon.stopBlock();
        }
    }

    /** Runs a started Solon context with the plugin enabled and tears both down cleanly. */
    private static void withStartedContext(Props props, Consumer<AppContext> assertion) {
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.start();
        try {
            assertion.accept(ctx);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    static final class DirectTool implements AgentTool {
        final AtomicInteger invocations = new AtomicInteger();

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("directTool", "Direct tool", JsonObject.empty());
        }

        @Override
        public CompletionStage<ToolResult> execute(
                ToolCallContext context,
                JsonObject arguments,
                CancellationToken cancellationToken,
                ToolUpdateSink updates) {
            invocations.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.text("ok"));
        }
    }

    static final class AnnotatedTools {
        final AtomicInteger invocations = new AtomicInteger();

        @JaTool(name = "annotatedTool", description = "Annotated tool", readOnly = true)
        public String run() {
            invocations.incrementAndGet();
            return "annotated-ok";
        }
    }

    static final class TestExtension implements AgentExtension {
        final AtomicInteger invocations = new AtomicInteger();

        @Override
        public String name() {
            return "test-extension";
        }

        @Override
        public ResourceOwnership ownership() {
            return ResourceOwnership.BORROWED;
        }

        @Override
        public ExtensionSnapshot snapshot() {
            AgentTool tool = Tools.define(
                    "extensionTool",
                    "Extension tool",
                    JsonObject.empty(),
                    (ctx, arguments, cancellationToken, updates) -> {
                        invocations.incrementAndGet();
                        return CompletableFuture.completedFuture(ToolResult.text("ext-ok"));
                    });
            return new ExtensionSnapshot(
                    "test-extension",
                    1L,
                    List.of(tool),
                    List.of(new PromptSection("extension-section", 20, "Extension")));
        }
    }

    static final class RecordingMiddleware implements AgentMiddleware {
        final AtomicInteger invocations = new AtomicInteger();

        @Override
        public List<Message> transformContext(TurnContext context, List<Message> messages) {
            invocations.incrementAndGet();
            return messages;
        }
    }

    static final class CountingGuardrail implements ToolGuardrail {
        final AtomicInteger invocations = new AtomicInteger();

        @Override
        public GuardrailDecision evaluate(
                ToolCallContext context, AgentTool tool, JsonObject arguments) {
            invocations.incrementAndGet();
            return new GuardrailDecision.Allow();
        }
    }

    static final class NoOpTraceBridge implements ExecutionTraceBridge {
        @Override
        public TraceContext capture() {
            return TraceContext.empty();
        }

        @Override
        public TraceScope activate(TraceContext context) {
            return () -> {
            };
        }

        @Override
        public Map<String, String> injectHeaders(TraceContext context) {
            return Map.of();
        }

        @Override
        public TraceContext extractHeaders(Map<String, String> headers) {
            return TraceContext.empty();
        }
    }

    interface ProxiedToolInterface {
        String run();
    }

    static class ProxiedToolImpl implements ProxiedToolInterface {
        @JaTool(name = "proxiedTool", description = "Proxied tool", readOnly = true)
        @Override
        public String run() {
            return "proxied-ok";
        }
    }

    static final class NoOpTransport implements HttpTransport, AutoCloseable {
        private final AtomicBoolean closed;

        NoOpTransport(AtomicBoolean closed) {
            this.closed = closed;
        }

        @Override
        public HttpResponseSpec execute(
                HttpRequestSpec request, CancellationToken cancellationToken) {
            return new HttpResponseSpec(200, Map.of(), "");
        }

        @Override
        public void streamSse(
                HttpRequestSpec request,
                SseEventListener listener,
                CancellationToken cancellationToken) {
            // no-op
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }
}
