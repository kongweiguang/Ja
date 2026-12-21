/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.spi.CredentialResolver;
import io.github.kongweiguang.ja.ai.domain.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.domain.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.domain.spi.RetryPolicy;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.infrastructure.provider.MockModelProvider;
import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.domain.context.PromptSection;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.middleware.GuardrailDecision;
import io.github.kongweiguang.ja.agent.domain.middleware.ToolGuardrail;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.JaTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.domain.tool.Tools;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.store.JsonlSessionStore;
import io.github.kongweiguang.ja.spring.properties.JaAgentProperties;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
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
 * Verifies conditional auto-configuration and the complete Spring extension composition path.
 *
 * @author kongweiguang
 */
class JaAgentAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JaAgentAutoConfiguration.class));

    /** Starts with no application code and checks the useful zero-configuration defaults. */
    @Test
    void defaultConfigurationAssemblesRuntimeAndInfrastructure() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AgentRuntime.class);
            assertThat(context).hasSingleBean(ProviderRegistry.class);
            assertThat(context).hasSingleBean(SessionStore.class);
            assertThat(context).hasSingleBean(CredentialResolver.class);
            assertThat(context).hasSingleBean(RetryPolicy.class);

            AgentRuntime runtime = context.getBean(AgentRuntime.class);
            JaAgentProperties properties = context.getBean(JaAgentProperties.class);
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
            assertThat(runtime.sessionStore()).isInstanceOf(InMemorySessionStore.class);
            assertThat(runtime.providerRegistry().providers())
                    .extracting(ModelProvider::api)
                    .contains(ModelApi.OPENAI_COMPLETIONS,
                            ModelApi.OPENAI_RESPONSES,
                            ModelApi.ANTHROPIC_MESSAGES);
        });
    }

    /** Binds the finite runtime shutdown deadline through relaxed Boot property binding. */
    @Test
    void shutdownTimeoutIsBoundFromProperties() {
        contextRunner.withPropertyValues("ja.agent.shutdown-timeout=2s").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(AgentRuntime.class).shutdownTimeout())
                    .isEqualTo(Duration.ofSeconds(2));
        });
    }

    /** Disabling the feature removes the complete auto-configuration, including its properties. */
    @Test
    void disabledConfigurationBacksOffCompletely() {
        contextRunner.withPropertyValues("ja.agent.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(AgentRuntime.class);
            assertThat(context).doesNotHaveBean(ProviderRegistry.class);
            assertThat(context).doesNotHaveBean(SessionStore.class);
            assertThat(context).doesNotHaveBean(CredentialResolver.class);
            assertThat(context).doesNotHaveBean(RetryPolicy.class);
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
                    assertThat(context).hasSingleBean(SessionStore.class);
                    assertThat(context.getBean(SessionStore.class)).isInstanceOf(JsonlSessionStore.class);
                    assertThat(tempDir.resolve("sessions")).exists();
                });
    }

    /** A host store wins over the default without any starter-specific JDBC dependency. */
    @Test
    void customSessionStoreTakesPrecedence() {
        contextRunner.withUserConfiguration(CustomStoreConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(SessionStore.class);
            assertThat(context.getBean(SessionStore.class))
                    .isSameAs(context.getBean("customSessionStore"));
            assertThat(context.getBean(AgentRuntime.class).sessionStore())
                    .isSameAs(context.getBean(SessionStore.class));
        });
    }

    /** Discovers every extension type and executes direct, annotated, and extension tools end to end. */
    @Test
    void customExtensionsAreComposedAndExecutable() throws Exception {
        contextRunner
                .withUserConfiguration(ExtensionConfiguration.class)
                .withPropertyValues(
                        "ja.agent.model.provider=mock",
                        "ja.agent.model.name=test-model",
                        "ja.agent.model.api=mock",
                        "ja.agent.model.temperature=0.25",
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
                    assertThat(runtime.promptSections())
                            .extracting(PromptSection::name)
                            .contains("direct-section", "extension-section");
                    assertThat(runtime.systemPrompt()).isEqualTo("customized-prompt");
                    assertThat(runtime.providerRegistry().resolve(runtime.model()))
                            .isSameAs(context.getBean(ModelProvider.class));
                    assertThat(customizer.invocations).hasValue(1);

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
                });
    }

    /** Finds annotations on the target class of a JDK proxy and reuses the core reflective adapter. */
    @Test
    void proxiedJaToolBeanIsDiscovered() {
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

    /** Uses the explicit local credential first without exposing it in diagnostics. */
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
                    assertThat(new ObjectMapper().writeValueAsString(properties.getModel()))
                            .doesNotContain("local-test-secret");
                });
    }

    /** Provides a custom store which must suppress the default store bean. */
    @Configuration(proxyBeanMethods = false)
    static class CustomStoreConfiguration {
        /** Creates the host-owned store. */
        @Bean
        SessionStore customSessionStore() {
            return new InMemorySessionStore();
        }
    }

    /** Supplies two customizers in reverse declaration order. */
    @Configuration(proxyBeanMethods = false)
    static class OrderedCustomizerConfiguration {
        private static final CopyOnWriteArrayList<String> CALLS = new CopyOnWriteArrayList<>();

        /** Creates the later customizer first to make the test sensitive to ordering. */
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

        /** Creates the earlier customizer second. */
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

    /** Supplies all supported extension beans and a deterministic three-tool model script. */
    @Configuration(proxyBeanMethods = false)
    static class ExtensionConfiguration {
        /** Creates a local provider whose first response calls all three contributed tools. */
        @Bean
        ModelProvider modelProvider() {
            return new MockModelProvider()
                    .enqueueToolCall("call-direct", "directTool", JsonObject.empty())
                    .enqueueToolCall("call-annotated", "annotatedTool", JsonObject.empty())
                    .enqueueToolCall("call-extension", "extensionTool", JsonObject.empty());
        }

        /** Creates a functional tool bean. */
        @Bean
        DirectTool directTool() {
            return new DirectTool();
        }

        /** Creates an annotated method bean. */
        @Bean
        AnnotatedTools annotatedTools() {
            return new AnnotatedTools();
        }

        /** Creates an extension contributing a tool and a named prompt section. */
        @Bean
        TestExtension testExtension() {
            return new TestExtension();
        }

        /** Creates request observation middleware. */
        @Bean
        RecordingMiddleware recordingMiddleware() {
            return new RecordingMiddleware();
        }

        /** Creates a preflight guardrail bean. */
        @Bean
        CountingGuardrail countingGuardrail() {
            return new CountingGuardrail();
        }

        /** Creates a direct prompt contribution. */
        @Bean
        PromptSection directPromptSection() {
            return new PromptSection("direct-section", 20, "direct prompt");
        }

        /** Creates the final builder customizer. */
        @Bean
        RecordingCustomizer recordingCustomizer() {
            return new RecordingCustomizer();
        }
    }

    /** Supplies a singleton JDK proxy around an annotated target. */
    @Configuration(proxyBeanMethods = false)
    static class ProxyToolConfiguration {
        /** Creates the proxied bean without exposing the target class as the bean type. */
        @Bean
        ProxyContract proxiedTools() {
            ProxyFactory factory = new ProxyFactory(new ProxiedTools());
            factory.setInterfaces(ProxyContract.class);
            return (ProxyContract) factory.getProxy();
        }
    }

    /** Contract used to ensure the bean is represented by a JDK proxy. */
    interface ProxyContract {
        /** Invokes the proxied tool method. */
        String proxiedTool();
    }

    /** Target whose method annotation is invisible on the JDK proxy class. */
    public static class ProxiedTools implements ProxyContract {
        /** Returns a deterministic tool result. */
        @Override
        @JaTool(name = "proxiedTool", description = "Proxy discovery fixture")
        public String proxiedTool() {
            return "proxied";
        }
    }

    /** Functional tool fixture with an invocation counter. */
    public static final class DirectTool implements AgentTool {
        private final AtomicInteger invocations = new AtomicInteger();

        /** Returns the model-facing definition. */
        @Override
        public ToolDefinition definition() {
            return new ToolDefinition("directTool", "Direct fixture", JsonObject.empty());
        }

        /** Executes the local fixture without external resources. */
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

        /** Executes through the core reflective binder. */
        @JaTool(name = "annotatedTool", description = "Annotated fixture")
        public String annotatedTool() {
            invocations.incrementAndGet();
            return "annotated";
        }
    }

    /** Extension fixture contributing a tool and prompt section through the OCP port. */
    public static final class TestExtension implements AgentExtension {
        private final AtomicInteger invocations = new AtomicInteger();

        /** Returns the stable extension identity. */
        @Override
        public String id() {
            return "test-extension";
        }

        /** Contributes one executable tool. */
        @Override
        public List<AgentTool> tools() {
            return List.of(Tools.define(
                    "extensionTool",
                    "Extension fixture",
                    JsonObject.empty(),
                    (context, arguments, cancellation, updates) -> {
                        invocations.incrementAndGet();
                        return CompletableFuture.completedFuture(ToolResult.text("extension"));
                    }));
        }

        /** Contributes one named prompt section. */
        @Override
        public List<PromptSection> promptSections() {
            return List.of(new PromptSection("extension-section", 10, "extension prompt"));
        }
    }

    /** Middleware fixture capturing the effectively assembled request. */
    public static final class RecordingMiddleware implements AgentMiddleware {
        private final AtomicInteger invocations = new AtomicInteger();
        private volatile Double temperature;
        private volatile Integer maxTokens;

        /** Captures sampling values after the starter's defaulting middleware has run. */
        @Override
        public CompletionRequest prepareRequest(RunContext context, CompletionRequest request) {
            invocations.incrementAndGet();
            temperature = request.temperature();
            maxTokens = request.maxTokens();
            return request;
        }
    }

    /** Guardrail fixture counting every preflight evaluation. */
    public static final class CountingGuardrail implements ToolGuardrail {
        private final AtomicInteger invocations = new AtomicInteger();

        /** Allows the local fixture call and records the invocation. */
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

        /** Applies an application-specific prompt after all discovered contributions. */
        @Override
        public void customize(AgentRuntime.Builder builder) {
            invocations.incrementAndGet();
            builder.systemPrompt("customized-prompt");
        }
    }
}
