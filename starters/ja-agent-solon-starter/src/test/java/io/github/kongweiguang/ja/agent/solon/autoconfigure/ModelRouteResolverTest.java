/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kongweiguang.ja.agent.delivery.ModelRouteResolver.PrimaryRouteSpec;
import io.github.kongweiguang.ja.agent.solon.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.noear.solon.core.Props;

/**
 * Verifies the Solon {@link ModelRouteResolver} adapter delegates to core routing and rejects
 * obsolete endpoint properties during property binding.
 *
 * @author kongweiguang
 */
class ModelRouteResolverTest {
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

    /** Fails fast during {@link JaAgentProperties#bind(Props)} for removed routing keys. */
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
            Props props = new Props();
            props.setProperty(key, "https://api.deepseek.com/v1");
            assertThatThrownBy(() -> JaAgentProperties.bind(props))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Property '" + key + "' was removed in Ja 1.0; use '"
                            + replacement + "' instead");
        }
    }
}
