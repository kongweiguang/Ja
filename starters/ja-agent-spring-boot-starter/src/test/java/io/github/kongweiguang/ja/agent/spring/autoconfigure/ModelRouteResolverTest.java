/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@link ModelRouteResolver} prevents cross-provider and cross-origin credential leakage
 * while keeping official vendor defaults intact ({@code OPS-01}).
 *
 * @author kongweiguang
 */
class ModelRouteResolverTest {
    /** Assigns standard vendor credential ids only on canonical HTTPS official origins. */
    @Test
    void officialOriginsReceiveStandardVendorCredentialIds() {
        JaAgentProperties.ModelProperties openAi = new JaAgentProperties.ModelProperties();
        assertThat(openAi.getCredentialId()).isNull();
        assertThat(ModelRouteResolver.resolvePrimary(openAi).credentialId())
                .isEqualTo("OPENAI_API_KEY");

        JaAgentProperties.ModelProperties responses = new JaAgentProperties.ModelProperties();
        responses.setApi(ModelApi.OPENAI_RESPONSES);
        responses.setEndpoint(URI.create("https://API.OPENAI.COM:443/v1/responses"));
        assertThat(ModelRouteResolver.resolvePrimary(responses).credentialId())
                .isEqualTo("OPENAI_API_KEY");

        JaAgentProperties.ModelProperties anthropic = new JaAgentProperties.ModelProperties();
        anthropic.setProvider("anthropic");
        anthropic.setName("claude-sonnet-4-5");
        anthropic.setApi(ModelApi.ANTHROPIC_MESSAGES);
        assertThat(ModelRouteResolver.resolvePrimary(anthropic).credentialId())
                .isEqualTo("ANTHROPIC_API_KEY");

        JaAgentProperties.ModelProperties gemini = new JaAgentProperties.ModelProperties();
        gemini.setProvider("google");
        gemini.setName("gemini-2.5-flash");
        gemini.setApi(ModelApi.GOOGLE_GEMINI);
        assertThat(ModelRouteResolver.resolvePrimary(gemini).credentialId())
                .isEqualTo("GEMINI_API_KEY");

        JaAgentProperties.ModelProperties mock = new JaAgentProperties.ModelProperties();
        mock.setProvider("mock");
        mock.setName("test");
        mock.setApi(ModelApi.MOCK);
        assertThat(ModelRouteResolver.resolvePrimary(mock).credentialId()).isNull();
    }

    /** Custom or non-HTTPS OpenAI-compatible endpoints never silently receive OPENAI_API_KEY. */
    @Test
    void customAndNonCanonicalEndpointsDoNotReceiveOpenAiKey() {
        JaAgentProperties.ModelProperties proxy = new JaAgentProperties.ModelProperties();
        proxy.setProvider("deepseek");
        proxy.setName("deepseek-chat");
        proxy.setEndpoint(URI.create("https://api.deepseek.com/v1/chat/completions"));
        assertThat(ModelRouteResolver.resolvePrimary(proxy).credentialId()).isNull();

        JaAgentProperties.ModelProperties httpOpenAi = new JaAgentProperties.ModelProperties();
        httpOpenAi.setEndpoint(URI.create("http://api.openai.com/v1/chat/completions"));
        assertThat(ModelRouteResolver.resolvePrimary(httpOpenAi).credentialId()).isNull();

        JaAgentProperties.ModelProperties lookalike = new JaAgentProperties.ModelProperties();
        lookalike.setEndpoint(URI.create("https://api.openai.com.evil.example/v1/chat/completions"));
        assertThat(ModelRouteResolver.resolvePrimary(lookalike).credentialId()).isNull();

        JaAgentProperties.ModelProperties geminiProxy = new JaAgentProperties.ModelProperties();
        geminiProxy.setProvider("google");
        geminiProxy.setName("gemini-2.5-flash");
        geminiProxy.setApi(ModelApi.GOOGLE_GEMINI);
        geminiProxy.setEndpoint(URI.create("https://gemini-proxy.internal/v1beta"));
        assertThat(ModelRouteResolver.resolvePrimary(geminiProxy).credentialId()).isNull();
    }

    /** Binds explicit inline apiKey to a concrete credential id instead of wildcard matching. */
    @Test
    void explicitApiKeyBindsToConcreteIdForCustomRoutes() {
        JaAgentProperties.ModelProperties proxy = new JaAgentProperties.ModelProperties();
        proxy.setEndpoint(URI.create("https://proxy.internal/v1/chat/completions"));
        proxy.setApiKey("sk-proxy-secret");

        String explicitId = ModelRouteResolver.explicitCredentialId(proxy);
        assertThat(explicitId).isEqualTo(ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID);
        assertThat(ModelRouteResolver.resolvePrimary(proxy).credentialId()).isEqualTo(explicitId);
    }

    /** Blocks summary routes from inheriting primary credentials across protocol or origin changes. */
    @Test
    void summaryRouteNeverInheritsPrimaryCredentialAcrossProtocolOrOrigin() {
        ModelRef primary = ModelRef.openAi("gpt-4.1");

        JaAgentProperties.CompactionProperties.SummaryProperties sameOrigin =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        sameOrigin.setModelName("gpt-4.1-mini");
        assertThat(ModelRouteResolver.resolveSummary(sameOrigin, primary).credentialId())
                .isEqualTo("OPENAI_API_KEY");

        JaAgentProperties.CompactionProperties.SummaryProperties crossOrigin =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        crossOrigin.setModelEndpoint(URI.create("https://summary-proxy.internal/v1/chat/completions"));
        assertThat(ModelRouteResolver.resolveSummary(crossOrigin, primary).credentialId()).isNull();

        JaAgentProperties.CompactionProperties.SummaryProperties crossProtocolOfficial =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        crossProtocolOfficial.setModelApi(ModelApi.ANTHROPIC_MESSAGES);
        assertThat(ModelRouteResolver.resolveSummary(crossProtocolOfficial, primary).credentialId())
                .isEqualTo("ANTHROPIC_API_KEY");

        JaAgentProperties.CompactionProperties.SummaryProperties crossProtocolCustom =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        crossProtocolCustom.setModelApi(ModelApi.ANTHROPIC_MESSAGES);
        crossProtocolCustom.setModelEndpoint(URI.create("https://anthropic-proxy.internal/v1/messages"));
        assertThat(ModelRouteResolver.resolveSummary(crossProtocolCustom, primary).credentialId())
                .isNull();

        JaAgentProperties.CompactionProperties.SummaryProperties explicitKey =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        explicitKey.setModelApi(ModelApi.ANTHROPIC_MESSAGES);
        explicitKey.setModelEndpoint(URI.create("https://anthropic-proxy.internal/v1/messages"));
        explicitKey.setModelCredentialId("SUMMARY_ANTHROPIC_KEY");
        assertThat(ModelRouteResolver.resolveSummary(explicitKey, primary).credentialId())
                .isEqualTo("SUMMARY_ANTHROPIC_KEY");
    }
}
