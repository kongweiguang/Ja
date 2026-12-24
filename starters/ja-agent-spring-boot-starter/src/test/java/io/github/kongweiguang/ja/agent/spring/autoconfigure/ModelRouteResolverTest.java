/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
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
    /** Checks that endpoint origin, not the OpenAI-compatible protocol alone, selects capabilities. */
    @Test
    void resolvesEndpointAwareOpenAiCapabilities() {
        JaAgentProperties.ModelProperties official = new JaAgentProperties.ModelProperties();
        official.setApi(ModelApi.OPENAI_COMPLETIONS);
        ModelCapabilities officialCapabilities = ModelRef.openAi("gpt-4.1").capabilities();
        assertThat(officialCapabilities.nativeJsonSchema()).isTrue();
        assertThat(officialCapabilities.supportsModality(MediaModality.IMAGE)).isTrue();
        assertThat(officialCapabilities.supportsMimeType("application/pdf")).isTrue();
        assertThat(ModelRouteResolver.resolvePrimary(official).capabilities())
                .isEqualTo(officialCapabilities);

        JaAgentProperties.ModelProperties explicitOfficial = new JaAgentProperties.ModelProperties();
        explicitOfficial.setApi(ModelApi.OPENAI_COMPLETIONS);
        explicitOfficial.setEndpoint(URI.create("https://api.openai.com/v1/chat/completions"));
        assertThat(ModelRouteResolver.resolvePrimary(explicitOfficial).capabilities())
                .isEqualTo(officialCapabilities);

        JaAgentProperties.ModelProperties compatible = new JaAgentProperties.ModelProperties();
        compatible.setApi(ModelApi.OPENAI_COMPLETIONS);
        compatible.setEndpoint(URI.create("http://127.0.0.1:3425/v1/chat/completions"));
        assertThat(ModelRouteResolver.resolvePrimary(compatible).capabilities())
                .isEqualTo(ModelCapabilities.openAiCompatibleConservative());
    }

    /** Recomputes summary capabilities only when its API or origin departs from the primary route. */
    @Test
    void summaryRouteCapabilitiesFollowEndpointOriginChanges() {
        ModelRef officialPrimary = ModelRef.openAi("gpt-4.1");
        JaAgentProperties.CompactionProperties.SummaryProperties customSummary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        customSummary.setModelEndpoint(URI.create("http://127.0.0.1:3425/v1/chat/completions"));
        assertThat(ModelRouteResolver.resolveSummary(customSummary, officialPrimary).capabilities())
                .isEqualTo(ModelCapabilities.openAiCompatibleConservative());

        JaAgentProperties.ModelProperties customPrimaryProperties =
                new JaAgentProperties.ModelProperties();
        customPrimaryProperties.setApi(ModelApi.OPENAI_COMPLETIONS);
        customPrimaryProperties.setEndpoint(URI.create("http://127.0.0.1:3425/v1/chat/completions"));
        ModelRef customPrimary = ModelRouteResolver.resolvePrimary(customPrimaryProperties);
        JaAgentProperties.CompactionProperties.SummaryProperties officialSummary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        officialSummary.setModelEndpoint(URI.create("https://api.openai.com/v1/chat/completions"));
        assertThat(ModelRouteResolver.resolveSummary(officialSummary, customPrimary).capabilities())
                .isEqualTo(ModelRef.openAi("gpt-4.1").capabilities());
    }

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

    /**
     * Rewrites the Gemini streaming path when a summary route overrides only {@code modelName} so
     * Flash never targets Pro's expanded {@code :streamGenerateContent} endpoint.
     */
    @Test
    void geminiSummaryNameOnlyOverrideRewritesStreamingEndpointModel() {
        ModelRef primary = ModelRef.gemini("gemini-2.5-pro");
        JaAgentProperties.CompactionProperties.SummaryProperties summary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        summary.setModelName("gemini-2.5-flash");

        ModelRef resolved = ModelRouteResolver.resolveSummary(summary, primary);

        assertThat(resolved.model()).isEqualTo("gemini-2.5-flash");
        assertThat(resolved.endpoint()).isEqualTo(URI.create(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertThat(resolved.credentialId()).isEqualTo("GEMINI_API_KEY");
    }

    /**
     * Preserves a custom Gemini proxy base URL on name-only summary overrides without falling back
     * to the official {@code GEMINI_API_KEY} credential identifier.
     */
    @Test
    void geminiProxySummaryNameOnlyOverridePreservesBaseUrlWithoutDefaultKey() {
        JaAgentProperties.ModelProperties primaryProps = new JaAgentProperties.ModelProperties();
        primaryProps.setProvider("google");
        primaryProps.setName("gemini-2.5-pro");
        primaryProps.setApi(ModelApi.GOOGLE_GEMINI);
        primaryProps.setEndpoint(URI.create("https://gemini-proxy.internal/v1beta?api-version=2026"));
        ModelRef primary = ModelRouteResolver.resolvePrimary(primaryProps);

        JaAgentProperties.CompactionProperties.SummaryProperties summary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        summary.setModelName("gemini-2.5-flash");

        ModelRef resolved = ModelRouteResolver.resolveSummary(summary, primary);

        assertThat(resolved.model()).isEqualTo("gemini-2.5-flash");
        assertThat(resolved.endpoint()).isEqualTo(URI.create(
                "https://gemini-proxy.internal/v1beta/models/gemini-2.5-flash:streamGenerateContent?api-version=2026&alt=sse"));
        assertThat(resolved.credentialId()).isNull();
    }

    /**
     * Fails fast when a summary route supplies an explicit Gemini model-specific endpoint that
     * targets a different model than {@code modelName}.
     */
    @Test
    void geminiSummaryConflictingExplicitEndpointFailsFast() {
        ModelRef primary = ModelRef.gemini("gemini-2.5-pro");
        JaAgentProperties.CompactionProperties.SummaryProperties summary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        summary.setModelName("gemini-2.5-flash");
        summary.setModelEndpoint(URI.create(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"));

        assertThatThrownBy(() -> ModelRouteResolver.resolveSummary(summary, primary))
                .isInstanceOf(JaException.class)
                .satisfies(error -> assertThat(((JaException) error).errorCode())
                        .isEqualTo(JaErrorCode.INVALID_ARGUMENT));
    }
}
