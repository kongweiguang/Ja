/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.solon.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.application.OutputContracts;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.QueueDrainMode;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.JaTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.ai.domain.spi.HttpRequestSpec;
import io.github.kongweiguang.ja.ai.domain.spi.HttpResponseSpec;
import io.github.kongweiguang.ja.ai.domain.spi.SseEventListener;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.HttpTransport;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.solon.JaAgentSolonPlugin;
import io.github.kongweiguang.ja.solon.properties.JaAgentProperties;
import io.github.kongweiguang.ja.solon.web.AgentSseBridge;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * Verifies conditional Solon auto-configuration, property binding, proxy tool discovery, and SPI
 * plugin startup.
 *
 * @author kongweiguang
 */
class JaAgentSolonAutoConfigurationTest {

    /** Starts with no application code and checks zero-configuration defaults. */
    @Test
    void defaultConfigurationAssemblesRuntimeAndInfrastructure() {
        withStartedContext(new Props(), ctx -> {
            assertThat(ctx.getBean(AgentRuntime.class)).isNotNull();
            assertThat(ctx.getBean(ProviderRegistry.class)).isNotNull();
            assertThat(ctx.getBean(SessionStore.class)).isInstanceOf(InMemorySessionStore.class);
            assertThat(ctx.getBean(CredentialResolver.class)).isNotNull();
            assertThat(ctx.getBean(RetryPolicy.class)).isNotNull();
            assertThat(ctx.getBean(HttpTransport.class)).isNotNull();
            assertThat(ctx.getBean(AgentSseBridge.class)).isNotNull();

            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            JaAgentProperties properties = ctx.getBean(JaAgentProperties.class);
            assertThat(runtime.model().model()).isEqualTo("gpt-4.1-mini");
            assertThat(runtime.model().api()).isEqualTo(ModelApi.OPENAI_COMPLETIONS);
            assertThat(runtime.maxTurns()).isEqualTo(16);
            assertThat(runtime.shutdownTimeout()).isEqualTo(Duration.ofSeconds(5));
            assertThat(runtime.contextBudget().contextWindowTokens()).isEqualTo(128_000);
            assertThat(runtime.contextBudget().outputReserveTokens()).isEqualTo(8_192);
            assertThat(runtime.contextBudget().autoCompactThreshold()).isEqualTo(0.80);
            assertThat(runtime.contextBudget().keepRecentTurns()).isEqualTo(4);
            assertThat(properties.getRetry().getInitialDelay().toMillis()).isEqualTo(300);
            assertThat(properties.getRetry().getMaxDelay().toSeconds()).isEqualTo(10);
            assertThat(runtime.providerRegistry().providers())
                    .extracting(ModelProvider::api)
                    .contains(ModelApi.OPENAI_COMPLETIONS,
                            ModelApi.OPENAI_RESPONSES,
                            ModelApi.ANTHROPIC_MESSAGES);
        });
    }

    /** Disabling the plugin backs off completely without registering any starter beans. */
    @Test
    void disabledConfigurationBacksOffCompletely() {
        Props props = new Props();
        props.setProperty("ja.agent.enabled", "false");
        withStartedContext(props, ctx -> {
            assertThat(ctx.hasWrap(AgentRuntime.class)).isFalse();
            assertThat(ctx.hasWrap(ProviderRegistry.class)).isFalse();
            assertThat(ctx.hasWrap(SessionStore.class)).isFalse();
            assertThat(ctx.hasWrap(CredentialResolver.class)).isFalse();
            assertThat(ctx.hasWrap(RetryPolicy.class)).isFalse();
            assertThat(ctx.hasWrap(JaAgentProperties.class)).isFalse();
            assertThat(ctx.hasWrap(AgentSseBridge.class)).isFalse();
        });
    }

    /** Binds both kebab-case and camelCase keys explicitly without requiring YAML/JSON binders. */
    @Test
    void bindsFullPropertiesInKebabAndCamelCase(@TempDir Path tempDir) {
        Props props = new Props();
        props.setProperty("ja.agent.system-prompt", "Be concise.");
        props.setProperty("ja.agent.maxTurns", "9");
        props.setProperty("ja.agent.shutdown-timeout", "2s");
        props.setProperty("ja.agent.tool-execution-mode", "sequential");
        props.setProperty("ja.agent.steeringMode", "all");
        props.setProperty("ja.agent.follow-up-mode", "all");
        props.setProperty("ja.agent.model.provider", "deepseek");
        props.setProperty("ja.agent.model.name", "deepseek-chat");
        props.setProperty("ja.agent.model.api", "openai-completions");
        props.setProperty("ja.agent.model.endpoint", "https://api.deepseek.com/v1/chat/completions");
        props.setProperty("ja.agent.model.credential-id", "DEEPSEEK_API_KEY");
        props.setProperty("ja.agent.model.thinking-level", "medium");
        props.setProperty("ja.agent.model.temperature", "0.3");
        props.setProperty("ja.agent.model.max-tokens", "2048");
        props.setProperty("ja.agent.store.type", "jsonl");
        props.setProperty("ja.agent.store.directory", tempDir.resolve("sessions").toString());
        props.setProperty("ja.agent.compaction.context-window-tokens", "64000");
        props.setProperty("ja.agent.compaction.outputReserveTokens", "4096");
        props.setProperty("ja.agent.compaction.auto-compact-threshold", "0.75");
        props.setProperty("ja.agent.compaction.keep-recent-turns", "3");
        props.setProperty("ja.agent.retry.max-attempts", "5");
        props.setProperty("ja.agent.retry.initial-delay", "500ms");
        props.setProperty("ja.agent.retry.maxDelay", "PT8S");
        props.setProperty("ja.agent.approval.timeout", "12h");
        props.setProperty("ja.agent.approval.policy-revision", "v2");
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

            assertThat(bound.getSystemPrompt()).isEqualTo("Be concise.");
            assertThat(bound.getMaxTurns()).isEqualTo(9);
            assertThat(runtime.shutdownTimeout()).isEqualTo(Duration.ofSeconds(2));
            assertThat(bound.getToolExecutionMode()).isEqualTo(ToolExecutionMode.SEQUENTIAL);
            assertThat(bound.getSteeringMode()).isEqualTo(QueueDrainMode.ALL);
            assertThat(bound.getFollowUpMode()).isEqualTo(QueueDrainMode.ALL);
            assertThat(bound.getModel().getProvider()).isEqualTo("deepseek");
            assertThat(bound.getModel().getEndpoint().toString())
                    .isEqualTo("https://api.deepseek.com/v1/chat/completions");
            assertThat(bound.getModel().getThinkingLevel()).isEqualTo(ThinkingLevel.MEDIUM);
            assertThat(bound.getModel().getTemperature()).isEqualTo(0.3);
            assertThat(bound.getModel().getMaxTokens()).isEqualTo(2048);
            assertThat(ctx.getBean(SessionStore.class)).isInstanceOf(JsonlSessionStore.class);
            assertThat(tempDir.resolve("sessions")).exists();
            assertThat(runtime.contextBudget().contextWindowTokens()).isEqualTo(64_000);
            assertThat(runtime.contextBudget().outputReserveTokens()).isEqualTo(4_096);
            assertThat(runtime.contextBudget().autoCompactThreshold()).isEqualTo(0.75);
            assertThat(runtime.contextBudget().keepRecentTurns()).isEqualTo(3);
            assertThat(bound.getRetry().getMaxAttempts()).isEqualTo(5);
            assertThat(bound.getRetry().getInitialDelay()).isEqualTo(Duration.ofMillis(500));
            assertThat(bound.getRetry().getMaxDelay()).isEqualTo(Duration.ofSeconds(8));
            assertThat(runtime.approvalPolicy().timeout()).isEqualTo(Duration.ofHours(12));
            assertThat(runtime.approvalPolicy().policyRevision()).isEqualTo("v2");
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

    /** Host-registered Store, HttpTransport, and Runtime beans win and are not closed by starter. */
    @Test
    void hostBeansTakePrecedenceAndHostTransportIsNotClosed() {
        SessionStore customStore = new InMemorySessionStore();
        AtomicBoolean transportClosed = new AtomicBoolean();
        HttpTransport customTransport = new NoOpTransport(transportClosed);

        AppContext ctx = new AppContext(new Props());
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(SessionStore.class, customStore);
        ctx.wrapAndPut(HttpTransport.class, customTransport);
        ctx.start();
        try {
            assertThat(ctx.getBean(SessionStore.class)).isSameAs(customStore);
            assertThat(ctx.getBean(HttpTransport.class)).isSameAs(customTransport);
            assertThat(ctx.getBean(AgentRuntime.class).sessionStore()).isSameAs(customStore);
        } finally {
            ctx.stop();
            plugin.stop();
        }
        assertThat(transportClosed).isFalse();
    }

    /** Discovers every extension type, runs ordered customizers, and executes tools end to end. */
    @Test
    void customExtensionsAreComposedAndExecutable() throws Exception {
        Props props = new Props();
        props.setProperty("ja.agent.model.provider", "mock");
        props.setProperty("ja.agent.model.name", "test-model");
        props.setProperty("ja.agent.model.api", "mock");
        props.setProperty("ja.agent.model.temperature", "0.25");
        props.setProperty("ja.agent.model.max-tokens", "123");

        DirectTool directTool = new DirectTool();
        AnnotatedTools annotatedTools = new AnnotatedTools();
        TestExtension extension = new TestExtension();
        RecordingMiddleware middleware = new RecordingMiddleware();
        CountingGuardrail guardrail = new CountingGuardrail();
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
        ctx.wrapAndPut("directTool", directTool);
        ctx.wrapAndPut("annotatedTools", annotatedTools);
        ctx.wrapAndPut("extension", extension);
        ctx.wrapAndPut("middleware", middleware);
        ctx.wrapAndPut("guardrail", guardrail);
        ctx.wrapAndPut("section", section);
        ctx.wrapAndPut("contract", contract);
        ctx.wrapAndPut(Clock.class, fixedClock);
        ctx.wrapAndPut("secondCustomizer", second);
        ctx.wrapAndPut("firstCustomizer", first);
        ctx.wrapAndPut("mockProvider", mockProvider);
        ctx.start();
        try {
            AgentRuntime runtime = ctx.getBean(AgentRuntime.class);
            assertThat(runtime.tools().find("directTool")).isPresent();
            assertThat(runtime.tools().find("annotatedTool")).isPresent();
            assertThat(runtime.tools().find("extensionTool")).isPresent();
            assertThat(runtime.extensions()).contains(extension);
            assertThat(runtime.guardrails()).contains(guardrail);
            assertThat(runtime.middlewares()).contains(middleware);
            assertThat(runtime.promptSections())
                    .extracting(PromptSection::name)
                    .contains("direct-section", "extension-section");
            assertThat(runtime.outputContracts()).containsKey("simple_answer_v1");
            assertThat(runtime.systemPrompt()).isEqualTo("customized-prompt");
            assertThat(runtime.providerRegistry().resolve(runtime.model())).isSameAs(mockProvider);
            assertThat(customizerCalls).containsExactly("first", "second");

            AgentSession session = runtime.openSession();
            AgentResult result = session.prompt("start").result()
                    .toCompletableFuture()
                    .get(10, TimeUnit.SECONDS);

            assertThat(result.state()).isEqualTo(RunState.COMPLETED);
            assertThat(directTool.invocations).hasValue(1);
            assertThat(annotatedTools.invocations).hasValue(1);
            assertThat(extension.invocations).hasValue(1);
            assertThat(guardrail.invocations.get()).isEqualTo(3);
            assertThat(middleware.invocations.get()).isGreaterThanOrEqualTo(2);
            assertThat(middleware.temperature).isEqualTo(0.25);
            assertThat(middleware.maxTokens).isEqualTo(123);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Falls back to raw target class when a singleton Solon proxy strips method annotations. */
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

    /** Explicit local API key takes precedence and is always redacted in diagnostics and JSON. */
    @Test
    void explicitApiKeyIsPreferredAndRedacted() throws Exception {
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
            try {
                assertThat(new ObjectMapper().writeValueAsString(properties.getModel()))
                        .doesNotContain("local-test-secret");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
    }

    /** Verifies real Solon SPI auto-discovery via META-INF/solon/*.properties. */
    @Test
    void solonStartAutoDiscoversPluginViaSpi() {
        try {
            SolonApp app = Solon.start(JaAgentSolonAutoConfigurationTest.class, new String[0], a -> {
                a.enableHttp(false);
                a.enableScanning(false);
            });
            assertThat(app.context().getBean(AgentRuntime.class)).isNotNull();
            assertThat(app.context().getBean(AgentSseBridge.class)).isNotNull();
            assertThat(app.context().getBean(JaAgentProperties.class)).isNotNull();
        } finally {
            Solon.stopBlock();
        }
    }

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

    record SimpleAnswer(String value) {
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
        public String id() {
            return "test-extension";
        }

        @Override
        public List<AgentTool> tools() {
            return List.of(Tools.define(
                    "extensionTool",
                    "Extension tool",
                    JsonObject.empty(),
                    (ctx, arguments, cancellationToken, updates) -> {
                        invocations.incrementAndGet();
                        return CompletableFuture.completedFuture(ToolResult.text("ext-ok"));
                    }));
        }

        @Override
        public List<PromptSection> promptSections() {
            return List.of(new PromptSection("extension-section", 20, "Extension"));
        }
    }

    static final class RecordingMiddleware implements AgentMiddleware {
        final AtomicInteger invocations = new AtomicInteger();
        volatile Double temperature;
        volatile Integer maxTokens;

        @Override
        public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
            invocations.incrementAndGet();
            temperature = request.temperature();
            maxTokens = request.maxTokens();
            return request;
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
