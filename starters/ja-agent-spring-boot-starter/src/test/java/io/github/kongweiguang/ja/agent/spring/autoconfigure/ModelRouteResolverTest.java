/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver.PrimaryRouteSpec;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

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
                        null));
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

    /** Fails fast at startup for every removed endpoint or summary model-endpoint key. */
    @Test
    void rejectsObsoleteRoutingPropertiesAtStartup() {
        List<String> obsolete = List.of(
                "ja.agent.model.endpoint",
                "ja.agent.compaction.summary.model-endpoint",
                "ja.agent.compaction.summary.modelEndpoint");
        for (String key : obsolete) {
            String replacement = key.startsWith("ja.agent.compaction.summary.")
                    ? "ja.agent.compaction.summary.model-base-url"
                    : "ja.agent.model.base-url";
            String expected = "Property '" + key + "' was removed in Ja 1.0; use '"
                    + replacement + "' instead";
            contextRunner
                    .withPropertyValues(key + "=https://api.deepseek.com/v1")
                    .run(context -> {
                        assertThat(context).hasFailed();
                        assertThat(context.getStartupFailure())
                                .hasRootCauseInstanceOf(IllegalArgumentException.class);
                        assertThat(context.getStartupFailure()).hasStackTraceContaining(expected);
                    });
        }
    }
}
