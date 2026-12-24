/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.AgentSession;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.middleware.ContextContribution;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.middleware.TurnPlanner;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.TurnPlan;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.JaTool;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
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
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies conditional auto-configuration, shared 1.0 delivery beans, and full Spring SPI
 * composition including {@code @JaTool} scanning and profiles (SP01, SP02, SP07, SP08).
 *
 * @author kongweiguang
 */
class JaAgentAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JaAgentAutoConfiguration.class));

    /** Starts with no application code and checks the useful zero-configuration defaults. */
    @Test
    void defaultConfigurationAssemblesRuntimeAndSharedDeliveryBeans() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AgentRuntime.class);
            assertThat(context).hasSingleBean(ProviderRegistry.class);
            assertThat(context).hasSingleBean(AgentStore.class);
            assertThat(context).hasSingleBean(CredentialResolver.class);
            assertThat(context).hasSingleBean(RetryPolicy.class);
            assertThat(context).hasSingleBean(AgentEventWireCodec.class);
            assertThat(context).hasSingleBean(EventDelivery.class);

            AgentRuntime runtime = context.getBean(AgentRuntime.class);
            JaAgentProperties properties = context.getBean(JaAgentProperties.class);
            assertThat(context.getBean(AgentEventWireCodec.class)).isSameAs(runtime.wireCodec());
            assertThat(context.getBean(EventDelivery.class)).isSameAs(runtime.eventDelivery());
            assertThat(runtime.model().model()).isEqualTo("gpt-4.1-mini");
            assertThat(runtime.model().api()).isEqualTo(ModelApi.OPENAI_COMPLETIONS);
            assertThat(properties.getModel().getProvider()).isNull();
            assertThat(properties.getModel().getName()).isNull();
            assertThat(properties.getModel().getBaseUrl()).isNull();
            assertThat(runtime.maxTurns()).isEqualTo(16);
            assertThat(runtime.maxTokens()).isEqualTo(4_096);
            assertThat(runtime.shutdownTimeout()).isEqualTo(Duration.ofSeconds(15L));
            assertThat(properties.getShutdownTimeout()).isEqualTo(Duration.ofSeconds(15L));
            assertThat(runtime.contextBudget().contextWindowTokens()).isEqualTo(128_000);
            assertThat(runtime.contextBudget().outputReserveTokens()).isEqualTo(8_192);
            assertThat(runtime.contextBudget().autoCompactThreshold()).isEqualTo(0.80);
            assertThat(runtime.contextBudget().keepRecentTurns()).isEqualTo(4);
            assertThat(properties.getRetry().getInitialDelay().toMillis()).isEqualTo(300L);
            assertThat(properties.getRetry().getMaxDelay().toSeconds()).isEqualTo(10L);
            assertThat(runtime.store()).isInstanceOf(InMemoryAgentStore.class);
            assertThat(runtime.providerRegistry().providers())
                    .extracting(ModelProvider::api)
                    .contains(
                            ModelApi.OPENAI_COMPLETIONS,
                            ModelApi.OPENAI_RESPONSES,
                            ModelApi.ANTHROPIC_MESSAGES);
        });
    }

    /** Binds {@code base-url} into both {@link RuntimeSettings} and the resolved primary model. */
    @Test
    void bindsBaseUrlIntoSettingsAndResolvedModelRoute() {
        contextRunner
                .withPropertyValues(
                        "ja.agent.model.name=gpt-4.1",
                        "ja.agent.model.base-url=https://gateway.example/v1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.settings().baseUrl())
                            .isEqualTo("https://gateway.example/v1");
                    assertThat(runtime.model().endpoint()).isEqualTo(URI.create(
                            "https://gateway.example/v1/chat/completions"));
                    assertThat(runtime.model().provider()).isEqualTo("openai");
                });
    }

    /** Binds shutdown deadline, auto-recovery, cache limit, and default profile selection. */
    @Test
    void runtimeLifecyclePropertiesAreBoundFromProperties() {
        contextRunner
                .withUserConfiguration(ProfileConfiguration.class)
                .withPropertyValues(
                        "ja.agent.shutdown-timeout=2s",
                        "ja.agent.executing-claim-lease=45s",
                        "ja.agent.auto-recovery=true",
                        "ja.agent.recovery-interval=10s",
                        "ja.agent.max-cached-sessions=256",
                        "ja.agent.default-profile=orders")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.shutdownTimeout()).isEqualTo(Duration.ofSeconds(2L));
                    assertThat(runtime.executingClaimLease()).isEqualTo(Duration.ofSeconds(45L));
                    assertThat(runtime.autoRecovery()).isTrue();
                    assertThat(runtime.recoveryInterval()).isEqualTo(Duration.ofSeconds(10L));
                    assertThat(runtime.maxCachedSessions()).isEqualTo(256);
                    assertThat(runtime.defaultProfileId()).isEqualTo("orders");
                    assertThat(runtime.findProfile("orders")).isPresent();
                });
    }

    /** Disabling the feature removes the complete auto-configuration, including its properties. */
    @Test
    void disabledConfigurationBacksOffCompletely() {
        contextRunner.withPropertyValues("ja.agent.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(AgentRuntime.class);
            assertThat(context).doesNotHaveBean(ProviderRegistry.class);
            assertThat(context).doesNotHaveBean(AgentStore.class);
            assertThat(context).doesNotHaveBean(CredentialResolver.class);
            assertThat(context).doesNotHaveBean(RetryPolicy.class);
            assertThat(context).doesNotHaveBean(AgentEventWireCodec.class);
            assertThat(context).doesNotHaveBean(EventDelivery.class);
            assertThat(context).doesNotHaveBean(JaAgentProperties.class);
        });
    }

    /** Selects the real JSONL store through relaxed Boot property binding. */
    @Test
    void jsonlStoreIsCreatedAtConfiguredDirectory(@TempDir Path tempDir) {
        contextRunner
                .withPropertyValues(
                        "ja.agent.store.type=jsonl",
                        "ja.agent.store.directory=" + tempDir.resolve("sessions"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AgentStore.class);
                    assertThat(context.getBean(AgentStore.class)).isInstanceOf(JsonlAgentStore.class);
                    assertThat(tempDir.resolve("sessions")).exists();
                });
    }

    /** Host AgentStore and LiveEventChannel beans win over starter defaults. */
    @Test
    void customAgentStoreAndLiveEventChannelTakePrecedence() {
        contextRunner.withUserConfiguration(CustomStoreConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AgentStore.class);
            AgentRuntime runtime = context.getBean(AgentRuntime.class);
            assertThat(runtime.store()).isSameAs(context.getBean("customAgentStore"));
            assertThat(runtime.liveEventChannel())
                    .isSameAs(context.getBean("customLiveEventChannel"));
        });
    }

    /** Wires every 1.0 optional SPI bean and executes direct, annotated, and extension tools. */
    @Test
    void customExtensionsAndSpiBeansAreComposedAndExecutable() throws Exception {
        contextRunner
                .withUserConfiguration(ExtensionConfiguration.class)
                .withPropertyValues(
                        "ja.agent.model.provider=mock",
                        "ja.agent.model.name=test-model",
                        "ja.agent.model.api=mock",
                        "ja.agent.model.max-tokens=123")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    DirectTool directTool = context.getBean(DirectTool.class);
                    AnnotatedTools annotatedTools = context.getBean(AnnotatedTools.class);
                    TestExtension extension = context.getBean(TestExtension.class);
                    RecordingMiddleware middleware = context.getBean(RecordingMiddleware.class);
                    CountingGuardrail guardrail = context.getBean(CountingGuardrail.class);
                    RecordingCustomizer customizer = context.getBean(RecordingCustomizer.class);

                    assertThat(runtime.tools().find("directTool")).isPresent();
                    assertThat(runtime.tools().find("annotatedTool")).isPresent();
                    assertThat(runtime.tools().find("extensionTool")).isPresent();
                    assertThat(runtime.extensions()).contains(extension);
                    assertThat(runtime.guardrails()).contains(guardrail);
                    assertThat(runtime.middlewares()).contains(middleware);
                    assertThat(runtime.contextContributors())
                            .contains(context.getBean(ContextContributor.class));
                    assertThat(runtime.turnPlanner()).contains(context.getBean(TurnPlanner.class));
                    assertThat(runtime.modelRouter()).isSameAs(context.getBean(ModelRouter.class));
                    assertThat(runtime.costEstimator()).isSameAs(context.getBean(CostEstimator.class));
                    assertThat(runtime.traceBridge())
                            .isSameAs(context.getBean(ExecutionTraceBridge.class));
                    assertThat(runtime.promptSections())
                            .extracting(PromptSection::name)
                            .contains("direct-section", "extension-section");
                    assertThat(runtime.systemPrompt()).isEqualTo("customized-prompt");
                    assertThat(runtime.maxTokens()).isEqualTo(123);
                    assertThat(runtime.providerRegistry().resolve(runtime.model()))
                            .isSameAs(context.getBean(ModelProvider.class));
                    assertThat(customizer.invocations).hasValue(1);

                    AgentSession session = runtime.openSession();
                    AgentResult<String> result = session.prompt("start").result()
                            .toCompletableFuture()
                            .get(10L, TimeUnit.SECONDS);

                    assertThat(result.state()).isEqualTo(RunState.COMPLETED);
                    assertThat(directTool.invocations).hasValue(1);
                    assertThat(annotatedTools.invocations).hasValue(1);
                    assertThat(extension.invocations).hasValue(1);
                    assertThat(guardrail.invocations.get()).isEqualTo(3);
                    assertThat(middleware.observedRuns.get()).isGreaterThanOrEqualTo(1);
                });
    }

    /** Finds annotations on the target class of a JDK proxy and avoids duplicate registration. */
    @Test
    void proxiedJaToolBeanIsDiscoveredOnce() {
        contextRunner.withUserConfiguration(ProxyToolConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            AgentRuntime runtime = context.getBean(AgentRuntime.class);
            assertThat(runtime.tools().find("proxiedTool")).isPresent();
            assertThat(runtime.tools().tools())
                    .filteredOn(tool -> tool.definition().name().equals("proxiedTool"))
                    .hasSize(1);
        });
    }

    /** Runs customizers in Ordered order rather than bean declaration order. */
    @Test
    void customizersRunInOrderedSequence() {
        OrderedCustomizerConfiguration.CALLS.clear();
        contextRunner.withUserConfiguration(OrderedCustomizerConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(OrderedCustomizerConfiguration.CALLS).containsExactly("first", "second");
        });
    }

    /** Uses the explicit local credential first without exposing it in diagnostics or JSON. */
    @Test
    void explicitApiKeyIsPreferredAndRedacted() throws Exception {
        contextRunner
                .withPropertyValues(
                        "ja.agent.model.credential-id=JA_TEST_LOCAL_KEY",
                        "ja.agent.model.api-key=local-test-secret")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    CredentialResolver resolver = context.getBean(CredentialResolver.class);
                    assertThat(resolver.resolve("JA_TEST_LOCAL_KEY")).contains("local-test-secret");
                    assertThat(resolver.resolve("JA_TEST_DEFINITELY_MISSING_KEY")).isEmpty();
                    JaAgentProperties properties = context.getBean(JaAgentProperties.class);
                    assertThat(properties.getModel().toString())
                            .doesNotContain("local-test-secret")
                            .contains("<redacted>");
                    assertThat(properties.toRuntimeSettings().toString())
                            .doesNotContain("local-test-secret");
                    assertThat(new ObjectMapper().writeValueAsString(properties.getModel()))
                            .doesNotContain("local-test-secret");
                });
    }

    /** Falls back to Gemini's default credential id when the configured value is blank. */
    @Test
    void geminiModelRefFallsBackToDefaultCredentialIdAndPreservesCapabilities() {
        ModelRef expected = ModelRef.gemini("gemini-2.5-flash");
        contextRunner
                .withPropertyValues(
                        "ja.agent.model.provider=google",
                        "ja.agent.model.name=models/gemini-2.5-flash",
                        "ja.agent.model.api=" + ModelApi.GOOGLE_GEMINI,
                        "ja.agent.model.credential-id=   ")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    ModelRef model = runtime.model();
                    assertThat(model.provider()).isEqualTo("google");
                    assertThat(model.model()).isEqualTo(expected.model());
                    assertThat(model.api()).isEqualTo(ModelApi.GOOGLE_GEMINI);
                    assertThat(model.endpoint()).isEqualTo(expected.endpoint());
                    assertThat(model.credentialId()).isEqualTo(expected.credentialId());
                    assertThat(model.capabilities()).isEqualTo(ModelCapabilities.geminiOfficialDefaults());
                });
    }

    /** Preserves an explicit Gemini credential id instead of overriding it with the default. */
    @Test
    void geminiModelRefHonorsExplicitCredentialId() {
        contextRunner
                .withPropertyValues(
                        "ja.agent.model.provider=google",
                        "ja.agent.model.name=gemini-2.5-flash",
                        "ja.agent.model.api=" + ModelApi.GOOGLE_GEMINI,
                        "ja.agent.model.credential-id=CUSTOM_GEMINI_KEY")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.model().credentialId()).isEqualTo("CUSTOM_GEMINI_KEY");
                });
    }

    /** Marks the runtime instance closed cleanly when the Spring application context closes (SP07). */
    @Test
    void applicationContextCloseShutsDownRuntimeGracefully() {
        String[] instanceId = new String[1];
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            AgentRuntime runtime = context.getBean(AgentRuntime.class);
            instanceId[0] = runtime.instanceId();
            assertThat(AgentRuntime.isInstanceOpen(instanceId[0])).isTrue();
        });
        assertThat(AgentRuntime.isInstanceClosed(instanceId[0])).isTrue();
    }

    /** Supplies a registered profile bean selected by {@code ja.agent.default-profile}. */
    @Configuration(proxyBeanMethods = false)
    static class ProfileConfiguration {
        @Bean
        RunProfile ordersProfile() {
            return RunProfile.builder("orders", ModelRef.mock("orders-model"))
                    .displayName("Orders")
                    .build();
        }
    }

    /** Provides custom store and live-channel beans overriding starter defaults. */
    @Configuration(proxyBeanMethods = false)
    static class CustomStoreConfiguration {
        @Bean
        AgentStore customAgentStore() {
            return new InMemoryAgentStore();
        }

        @Bean
        LiveEventChannel customLiveEventChannel() {
            return new InMemoryLiveEventChannel();
        }
    }

    /** Supplies two customizers in reverse declaration order. */
    @Configuration(proxyBeanMethods = false)
    static class OrderedCustomizerConfiguration {
        private static final CopyOnWriteArrayList<String> CALLS = new CopyOnWriteArrayList<>();

        @Bean
        AgentRuntimeCustomizer secondCustomizer() {
            return new AgentRuntimeCustomizer() {
                @Override
                public int getOrder() {
                    return 20;
                }

                @Override
                public void customize(AgentRuntime.Builder builder) {
                    CALLS.add("second");
                }
            };
        }

        @Bean
        AgentRuntimeCustomizer firstCustomizer() {
            return new AgentRuntimeCustomizer() {
                @Override
                public int getOrder() {
                    return 10;
                }

                @Override
                public void customize(AgentRuntime.Builder builder) {
                    CALLS.add("first");
                }
            };
        }
    }

    /** Supplies all supported 1.0 extension and SPI beans with a deterministic tool script. */
    @Configuration(proxyBeanMethods = false)
    static class ExtensionConfiguration {
        @Bean
        ModelProvider modelProvider() {
            return new MockModelProvider()
                    .enqueueToolCall("call-direct", "directTool", JsonObject.empty())
                    .enqueueToolCall("call-annotated", "annotatedTool", JsonObject.empty())
                    .enqueueToolCall("call-extension", "extensionTool", JsonObject.empty())
                    .enqueueText("done");
        }

        @Bean
        DirectTool directTool() {
            return new DirectTool();
        }

        @Bean
        AnnotatedTools annotatedTools() {
            return new AnnotatedTools();
        }

        @Bean
        TestExtension testExtension() {
            return new TestExtension();
        }

        @Bean
        RecordingMiddleware recordingMiddleware() {
            return new RecordingMiddleware();
        }

        @Bean
        CountingGuardrail countingGuardrail() {
            return new CountingGuardrail();
        }

        @Bean
        ContextContributor contextContributor() {
            return (context, cancellation) -> CompletableFuture.completedFuture(
                    List.of(new ContextContribution("spring", "ctx", 1, 16, null)));
        }

        @Bean
        TurnPlanner turnPlanner() {
            return (context, profile) -> new TurnPlan(
                    profile.defaultModel(),
                    Set.of(),
                    null,
                    profile.thinkingLevel(),
                    profile.cachePolicy());
        }

        @Bean
        ModelRouter modelRouter() {
            return (primary, fallbacks) -> List.of(primary);
        }

        @Bean
        CostEstimator costEstimator() {
            return (model, usage) -> Optional.of(new MoneyAmount(BigDecimal.ONE, "USD"));
        }

        @Bean
        ExecutionTraceBridge traceBridge() {
            return new ExecutionTraceBridge() {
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
            };
        }

        @Bean
        PromptSection directPromptSection() {
            return new PromptSection("direct-section", 20, "direct prompt");
        }

        @Bean
        RecordingCustomizer recordingCustomizer() {
            return new RecordingCustomizer();
        }
    }

    /** Supplies a singleton JDK proxy around an annotated target. */
    @Configuration(proxyBeanMethods = false)
    static class ProxyToolConfiguration {
        @Bean
        ProxyContract proxiedTools() {
            ProxyFactory factory = new ProxyFactory(new ProxiedTools());
            factory.setInterfaces(ProxyContract.class);
            return (ProxyContract) factory.getProxy();
        }
    }

    /** Contract used to ensure the bean is represented by a JDK proxy. */
    interface ProxyContract {
        String proxiedTool();
    }

    /** Target whose method annotation is invisible on the JDK proxy class. */
    public static class ProxiedTools implements ProxyContract {
        @Override
        @JaTool(name = "proxiedTool", description = "Proxy discovery fixture")
        public String proxiedTool() {
            return "proxied";
        }
    }

    /** Functional tool fixture with an invocation counter. */
    public static final class DirectTool implements AgentTool {
        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("directTool", "Direct fixture", JsonObject.empty());
        }

        @Override
        public CompletionStage<ToolResult> execute(
                ToolCallContext context,
                JsonObject arguments,
                CancellationToken cancellation,
                ToolUpdateSink updates) {
            invocations.incrementAndGet();
            return CompletableFuture.completedFuture(ToolResult.text("direct"));
        }
    }

    /** Annotated tool fixture with an invocation counter. */
    public static final class AnnotatedTools {
        private final AtomicInteger invocations = new AtomicInteger();

        @JaTool(name = "annotatedTool", description = "Annotated fixture")
        public String annotatedTool() {
            invocations.incrementAndGet();
            return "annotated";
        }
    }

    /** Extension fixture backed by the 1.0 immutable {@link ExtensionSnapshot} contract. */
    public static final class TestExtension implements AgentExtension {
        private final AtomicInteger invocations = new AtomicInteger();
        private final ExtensionSnapshot snapshot = new ExtensionSnapshot(
                "test-extension",
                1L,
                List.of(Tools.define(
                        "extensionTool",
                        "Extension fixture",
                        JsonObject.empty(),
                        (context, arguments, cancellation, updates) -> {
                            invocations.incrementAndGet();
                            return CompletableFuture.completedFuture(ToolResult.text("extension"));
                        })),
                List.of(new PromptSection("extension-section", 10, "extension prompt")));

        @Override
        public String name() {
            return "test-extension";
        }

        @Override
        public ExtensionSnapshot snapshot() {
            return snapshot;
        }
    }

    /** Middleware fixture recording observed runs through the 1.0 {@link RunKey} hook. */
    public static final class RecordingMiddleware implements AgentMiddleware {
        private final AtomicInteger observedRuns = new AtomicInteger();

        @Override
        public Optional<EventSubscriber<io.github.kongweiguang.ja.agent.event.AgentEvent>>
                observeRun(RunKey runKey) {
            observedRuns.incrementAndGet();
            return Optional.empty();
        }
    }

    /** Guardrail fixture counting every preflight evaluation. */
    public static final class CountingGuardrail implements ToolGuardrail {
        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        public GuardrailDecision evaluate(
                ToolCallContext context, AgentTool tool, JsonObject arguments) {
            invocations.incrementAndGet();
            return new GuardrailDecision.Allow();
        }
    }

    /** Customizer fixture proving that the final builder hook is invoked. */
    public static final class RecordingCustomizer implements AgentRuntimeCustomizer {
        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        public void customize(AgentRuntime.Builder builder) {
            invocations.incrementAndGet();
            builder.systemPrompt("customized-prompt");
        }
    }
}
