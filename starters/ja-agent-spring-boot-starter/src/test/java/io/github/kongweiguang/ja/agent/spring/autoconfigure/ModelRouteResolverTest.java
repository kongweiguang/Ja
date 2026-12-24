/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver.PrimaryRouteSpec;
import io.github.kongweiguang.ja.agent.delivery.RuntimeSettings;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.spi.CredentialResolver;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies the Spring Boot {@link ModelRouteResolver} adapter delegates to core routing and
 * rejects obsolete endpoint properties at startup.
 *
 * @author kongweiguang
 */
class ModelRouteResolverTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JaAgentAutoConfiguration.class));

    /** Delegates primary, summary, and explicit-key credential resolution to core parity. */
    @Test
    void delegatesRoutingToCoreResolver() {
        JaAgentProperties.ModelProperties model = new JaAgentProperties.ModelProperties();
        model.setProvider("custom");
        model.setApi(ModelApi.OPENAI_COMPLETIONS);
        model.setName("gpt-4.1");
        model.setBaseUrl("https://proxy.internal/v1");
        ModelRef resolved = ModelRouteResolver.resolvePrimary(model);

        ModelRef expected = io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver
                .resolvePrimary(new PrimaryRouteSpec(
                        ModelApi.OPENAI_COMPLETIONS,
                        "custom",
                        "gpt-4.1",
                        "https://proxy.internal/v1",
                        null,
                        false,
                        false));
        assertThat(resolved).isEqualTo(expected);
        assertThat(resolved.endpoint())
                .isEqualTo(URI.create("https://proxy.internal/v1/chat/completions"));
        assertThat(resolved.capabilities()).isEqualTo(ModelCapabilities.conservative());

        JaAgentProperties.CompactionProperties.SummaryProperties summary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        summary.setModelName("gpt-4.1-mini");
        ModelRef resolvedSummary = ModelRouteResolver.resolveSummary(summary, resolved);
        assertThat(resolvedSummary.model()).isEqualTo("gpt-4.1-mini");
        assertThat(resolvedSummary.endpoint()).isEqualTo(resolved.endpoint());
        assertThat(resolvedSummary.credentialId()).isEqualTo(resolved.credentialId());

        JaAgentProperties.ModelProperties inlineKey = new JaAgentProperties.ModelProperties();
        inlineKey.setName("gpt-4.1");
        inlineKey.setApiKey("sk-official-secret");
        String explicitId = ModelRouteResolver.explicitCredentialId(inlineKey);
        assertThat(explicitId).isEqualTo(ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID);
        assertThat(ModelRouteResolver.resolvePrimary(inlineKey).credentialId())
                .isEqualTo(explicitId);
    }

    /** Resolves anonymous routes across all four built-in protocols without credentials. */
    @Test
    void resolvesAnonymousRoutesAcrossAllFourProtocols() {
        List<String> apis = List.of(
                ModelApi.OPENAI_COMPLETIONS,
                ModelApi.OPENAI_RESPONSES,
                ModelApi.ANTHROPIC_MESSAGES,
                ModelApi.GOOGLE_GEMINI);
        for (String api : apis) {
            JaAgentProperties.ModelProperties model = new JaAgentProperties.ModelProperties();
            model.setApi(api);
            model.setName(ModelApi.GOOGLE_GEMINI.equals(api) ? "gemini-2.5-flash" : "local-model");
            model.setBaseUrl("http://localhost:8080/v1");
            model.setAnonymous(true);

            ModelRef resolved = ModelRouteResolver.resolvePrimary(model);
            assertThat(resolved.credentialId()).isEqualTo(ModelRef.ANONYMOUS_CREDENTIAL_ID);
            assertThat(ModelRouteResolver.explicitCredentialId(model))
                    .isEqualTo(ModelRef.ANONYMOUS_CREDENTIAL_ID);
        }
    }

    /** Rejects contradictory anonymous plus inline key or explicit credential id combinations. */
    @Test
    void rejectsContradictoryAnonymousCredentialCombinations() {
        JaAgentProperties.ModelProperties withApiKey = new JaAgentProperties.ModelProperties();
        withApiKey.setName("local-model");
        withApiKey.setAnonymous(true);
        withApiKey.setApiKey("sk-should-fail");
        assertThatThrownBy(() -> ModelRouteResolver.resolvePrimary(withApiKey))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ModelRouteResolver.explicitCredentialId(withApiKey))
                .isInstanceOf(IllegalArgumentException.class);

        JaAgentProperties.ModelProperties withCredId = new JaAgentProperties.ModelProperties();
        withCredId.setName("local-model");
        withCredId.setAnonymous(true);
        withCredId.setCredentialId("OPENAI_API_KEY");
        assertThatThrownBy(() -> ModelRouteResolver.resolvePrimary(withCredId))
                .isInstanceOf(IllegalArgumentException.class);

        JaAgentProperties.CompactionProperties.SummaryProperties summaryConflict =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        summaryConflict.setModelAnonymous(true);
        summaryConflict.setModelCredentialId("OTHER_KEY");
        ModelRef primary = ModelRef.mock("primary");
        assertThatThrownBy(() -> ModelRouteResolver.resolveSummary(summaryConflict, primary))
                .isInstanceOf(IllegalArgumentException.class);

        contextRunner
                .withPropertyValues(
                        "ja.agent.model.name=local-model",
                        "ja.agent.model.anonymous=true",
                        "ja.agent.model.api-key=sk-should-fail")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class);
                });
    }

    /** Verifies anonymous auto-config does not bind inline keys onto {@code ja:anonymous}. */
    @Test
    void anonymousAutoConfigDoesNotBindCredential() {
        contextRunner
                .withPropertyValues(
                        "ja.agent.model.provider=local-ollama",
                        "ja.agent.model.name=llama3",
                        "ja.agent.model.base-url=http://localhost:11434/v1",
                        "ja.agent.model.anonymous=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    CredentialResolver resolver = context.getBean(CredentialResolver.class);
                    assertThat(resolver.resolve(ModelRef.ANONYMOUS_CREDENTIAL_ID))
                            .isEqualTo(Optional.empty());
                    JaAgentProperties props = context.getBean(JaAgentProperties.class);
                    assertThat(props.getModel().isAnonymous()).isTrue();
                    RuntimeSettings settings = props.toRuntimeSettings();
                    assertThat(settings.provider()).isEqualTo("local-ollama");
                    assertThat(settings.anonymous()).isTrue();
                    assertThat(settings.credentialId()).isNull();
                });
    }

    /** Verifies explicit credential id wins over inline API key and official origin defaults. */
    @Test
    void inlineKeyPrecedenceMatchesCore() {
        JaAgentProperties.ModelProperties explicit = new JaAgentProperties.ModelProperties();
        explicit.setName("gpt-4.1");
        explicit.setApiKey("sk-inline");
        explicit.setCredentialId("CUSTOM_CRED_ID");
        assertThat(ModelRouteResolver.explicitCredentialId(explicit)).isEqualTo("CUSTOM_CRED_ID");
        assertThat(ModelRouteResolver.resolvePrimary(explicit).credentialId())
                .isEqualTo("CUSTOM_CRED_ID");

        JaAgentProperties.ModelProperties inlineOnly = new JaAgentProperties.ModelProperties();
        inlineOnly.setName("gpt-4.1");
        inlineOnly.setApiKey("sk-inline");
        assertThat(ModelRouteResolver.explicitCredentialId(inlineOnly))
                .isEqualTo(ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID);
        assertThat(ModelRouteResolver.resolvePrimary(inlineOnly).credentialId())
                .isEqualTo(ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID);
    }

    /** Verifies same-origin, cross-origin, cross-protocol, anonymous, and opaque Gemini summary routes. */
    @Test
    void resolvesSummaryRoutesAcrossOriginProtocolAnonymousAndOpaqueGemini() {
        JaAgentProperties.ModelProperties primaryProps = new JaAgentProperties.ModelProperties();
        primaryProps.setApi(ModelApi.OPENAI_COMPLETIONS);
        primaryProps.setName("gpt-4.1");
        primaryProps.setBaseUrl("https://proxy.internal/v1");
        primaryProps.setAnonymous(true);
        ModelRef primaryAnon = ModelRouteResolver.resolvePrimary(primaryProps);

        JaAgentProperties.CompactionProperties.SummaryProperties sameOrigin =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        sameOrigin.setModelName("gpt-4.1-mini");
        assertThat(ModelRouteResolver.resolveSummary(sameOrigin, primaryAnon).credentialId())
                .isEqualTo(ModelRef.ANONYMOUS_CREDENTIAL_ID);

        JaAgentProperties.CompactionProperties.SummaryProperties crossOrigin =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        crossOrigin.setModelName("gpt-4.1-mini");
        crossOrigin.setModelBaseUrl("https://other.internal/v1");
        assertThat(ModelRouteResolver.resolveSummary(crossOrigin, primaryAnon).credentialId())
                .isNull();

        JaAgentProperties.CompactionProperties.SummaryProperties crossProtocol =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        crossProtocol.setModelApi(ModelApi.ANTHROPIC_MESSAGES);
        crossProtocol.setModelName("claude-3-5-haiku");
        assertThat(ModelRouteResolver.resolveSummary(crossProtocol, primaryAnon).credentialId())
                .isEqualTo("ANTHROPIC_API_KEY");

        ModelRef geminiOpaque = ModelRouteResolver.resolvePrimary(geminiOpaqueProps());
        JaAgentProperties.CompactionProperties.SummaryProperties unchangedGemini =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        unchangedGemini.setModelName("gemini-2.5-flash");
        assertThat(ModelRouteResolver.resolveSummary(unchangedGemini, geminiOpaque).endpoint())
                .isEqualTo(geminiOpaque.endpoint());

        JaAgentProperties.CompactionProperties.SummaryProperties changedGemini =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        changedGemini.setModelName("gemini-2.5-pro");
        assertThatThrownBy(() -> ModelRouteResolver.resolveSummary(changedGemini, geminiOpaque))
                .isInstanceOf(io.github.kongweiguang.ja.ai.error.JaException.class)
                .hasMessageContaining("opaque Gemini endpoint");
    }

    /** Fails fast on removed routing properties even when a host supplies a custom AgentRuntime bean. */
    @Test
    void rejectsObsoleteRoutingPropertiesEvenWithCustomAgentRuntimeBean() {
        contextRunner
                .withUserConfiguration(CustomRuntimeConfiguration.class)
                .withPropertyValues("ja.agent.model.endpoint=https://api.deepseek.com/v1")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalArgumentException.class);
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining(
                                    "Property 'ja.agent.model.endpoint' was removed in Ja 1.0; "
                                            + "use 'ja.agent.model.base-url' instead");
                });
    }

    /** Fails fast at startup for every removed endpoint key, including empty or whitespace values. */
    @Test
    void rejectsObsoleteRoutingPropertiesAtStartup() {
        List<String> obsolete = List.of(
                "ja.agent.model.endpoint",
                "ja.agent.compaction.summary.model-endpoint",
                "ja.agent.compaction.summary.modelEndpoint");
        List<String> values = List.of("https://api.deepseek.com/v1", "", "   ");
        for (String key : obsolete) {
            String replacement = key.startsWith("ja.agent.compaction.summary.")
                    ? "ja.agent.compaction.summary.model-base-url"
                    : "ja.agent.model.base-url";
            String expected = "Property '" + key + "' was removed in Ja 1.0; use '"
                    + replacement + "' instead";
            for (String value : values) {
                contextRunner
                        .withPropertyValues(key + "=" + value)
                        .run(context -> {
                            assertThat(context).hasFailed();
                            assertThat(context.getStartupFailure())
                                    .hasRootCauseInstanceOf(IllegalArgumentException.class);
                            assertThat(context.getStartupFailure()).hasStackTraceContaining(expected);
                        });
            }
        }
    }

    private static JaAgentProperties.ModelProperties geminiOpaqueProps() {
        JaAgentProperties.ModelProperties props = new JaAgentProperties.ModelProperties();
        props.setApi(ModelApi.GOOGLE_GEMINI);
        props.setName("gemini-2.5-flash");
        props.setBaseUrl("https://proxy.internal/gemini/opaque-action:streamGenerateContent");
        props.setAnonymous(true);
        return props;
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomRuntimeConfiguration {
        @Bean(destroyMethod = "close")
        AgentRuntime agentRuntime() {
            return AgentRuntime.builder().model(ModelRef.mock("custom-runtime")).build();
        }
    }
}
