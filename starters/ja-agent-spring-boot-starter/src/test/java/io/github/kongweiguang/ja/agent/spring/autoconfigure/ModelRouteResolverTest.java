/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ModelRouteSupport;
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
        official.setName("gpt-4.1");
        ModelCapabilities officialCapabilities = ModelRef.openAi("gpt-4.1").capabilities();
        assertThat(officialCapabilities.nativeJsonSchema()).isTrue();
        assertThat(officialCapabilities.supportsModality(MediaModality.IMAGE)).isTrue();
        assertThat(officialCapabilities.supportsMimeType("application/pdf")).isTrue();
        assertThat(ModelRouteResolver.resolvePrimary(official).capabilities())
                .isEqualTo(officialCapabilities);

        JaAgentProperties.ModelProperties explicitOfficial = new JaAgentProperties.ModelProperties();
        explicitOfficial.setApi(ModelApi.OPENAI_COMPLETIONS);
        explicitOfficial.setName("gpt-4.1");
        explicitOfficial.setBaseUrl("https://api.openai.com/v1/chat/completions");
        assertThat(ModelRouteResolver.resolvePrimary(explicitOfficial).capabilities())
                .isEqualTo(officialCapabilities);

        JaAgentProperties.ModelProperties compatible = new JaAgentProperties.ModelProperties();
        compatible.setApi(ModelApi.OPENAI_COMPLETIONS);
        compatible.setName("gpt-4.1");
        compatible.setBaseUrl("http://127.0.0.1:3425/v1/chat/completions");
        assertThat(ModelRouteResolver.resolvePrimary(compatible).capabilities())
                .isEqualTo(ModelCapabilities.conservative());
    }

    /** Expands base URLs, custom prefixes, DeepSeek Anthropic paths, and Gemini templates. */
    @Test
    void expandsBaseUrlsForAllBuiltInProtocols() {
        ModelRef openAi = resolve(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://api.openai.com/v1",
                null);
        assertThat(openAi.provider()).isEqualTo("openai");
        assertThat(openAi.endpoint()).isEqualTo(URI.create(
                "https://api.openai.com/v1/chat/completions"));

        ModelRef openAiPrefix = resolve(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://gateway.example/openai",
                null);
        assertThat(openAiPrefix.endpoint()).isEqualTo(URI.create(
                "https://gateway.example/openai/v1/chat/completions"));

        ModelRef responses = resolve(
                ModelApi.OPENAI_RESPONSES,
                "gpt-4.1",
                "https://gateway.example/api/v2",
                null);
        assertThat(responses.endpoint()).isEqualTo(URI.create(
                "https://gateway.example/api/v2/responses"));

        ModelRef anthropic = resolve(
                ModelApi.ANTHROPIC_MESSAGES,
                "claude-sonnet-4-5",
                "https://api.anthropic.com/v1",
                null);
        assertThat(anthropic.endpoint()).isEqualTo(URI.create(
                "https://api.anthropic.com/v1/messages"));

        ModelRef deepSeekAnthropic = resolve(
                ModelApi.ANTHROPIC_MESSAGES,
                "deepseek-chat",
                "https://api.deepseek.com/anthropic",
                "deepseek");
        assertThat(deepSeekAnthropic.provider()).isEqualTo("deepseek");
        assertThat(deepSeekAnthropic.endpoint()).isEqualTo(URI.create(
                "https://api.deepseek.com/anthropic/v1/messages"));

        ModelRef gemini = resolve(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "https://generativelanguage.googleapis.com/v1beta",
                null);
        assertThat(gemini.endpoint()).isEqualTo(URI.create(
                "https://generativelanguage.googleapis.com/v1beta/models/"
                        + "gemini-2.5-flash:streamGenerateContent?alt=sse"));

        ModelRef geminiTemplate = resolve(
                ModelApi.GOOGLE_GEMINI,
                "models/gemini-2.5-flash",
                "https://gateway.example/gemini/models/{model}:streamGenerateContent?alt=sse",
                null);
        assertThat(geminiTemplate.model()).isEqualTo("gemini-2.5-flash");
        assertThat(geminiTemplate.endpoint()).isEqualTo(URI.create(
                "https://gateway.example/gemini/models/"
                        + "gemini-2.5-flash:streamGenerateContent?alt=sse"));
    }

    /** Infers provider and name only within the safe zero-config OpenAI defaults. */
    @Test
    void infersOptionalProviderAndOnlyDefaultsOpenAiNames() {
        JaAgentProperties.ModelProperties zeroConfig = new JaAgentProperties.ModelProperties();
        ModelRef resolvedZeroConfig = ModelRouteResolver.resolvePrimary(zeroConfig);
        assertThat(resolvedZeroConfig.provider()).isEqualTo("openai");
        assertThat(resolvedZeroConfig.model()).isEqualTo("gpt-4.1-mini");
        assertThat(resolvedZeroConfig.endpoint()).isEqualTo(URI.create(
                "https://api.openai.com/v1/chat/completions"));
        assertThat(resolvedZeroConfig.credentialId())
                .isEqualTo(ModelRouteSupport.OPENAI_CREDENTIAL_ID);
        assertThat(resolvedZeroConfig.compatibility()).isEqualTo(CompatibilityProfile.standard());
        assertThat(resolvedZeroConfig.capabilities())
                .isEqualTo(ModelCapabilities.openAiOfficialDefaults());

        JaAgentProperties.ModelProperties responsesDefault = new JaAgentProperties.ModelProperties();
        responsesDefault.setApi(ModelApi.OPENAI_RESPONSES);
        ModelRef resolvedResponses = ModelRouteResolver.resolvePrimary(responsesDefault);
        assertThat(resolvedResponses.provider()).isEqualTo("openai");
        assertThat(resolvedResponses.model()).isEqualTo("gpt-4.1-mini");

        JaAgentProperties.ModelProperties anthropic = new JaAgentProperties.ModelProperties();
        anthropic.setApi(ModelApi.ANTHROPIC_MESSAGES);
        anthropic.setName("claude-sonnet-4-5");
        assertThat(ModelRouteResolver.resolvePrimary(anthropic).provider()).isEqualTo("anthropic");

        JaAgentProperties.ModelProperties gemini = new JaAgentProperties.ModelProperties();
        gemini.setApi(ModelApi.GOOGLE_GEMINI);
        gemini.setName("gemini-2.5-flash");
        assertThat(ModelRouteResolver.resolvePrimary(gemini).provider()).isEqualTo("google");

        JaAgentProperties.ModelProperties mock = new JaAgentProperties.ModelProperties();
        mock.setApi(ModelApi.MOCK);
        ModelRef resolvedMock = ModelRouteResolver.resolvePrimary(mock);
        assertThat(resolvedMock.provider()).isEqualTo("mock");
        assertThat(resolvedMock.model()).isEqualTo("mock");

        JaAgentProperties.ModelProperties anthropicWithoutName =
                new JaAgentProperties.ModelProperties();
        anthropicWithoutName.setApi(ModelApi.ANTHROPIC_MESSAGES);
        assertThatThrownBy(() -> ModelRouteResolver.resolvePrimary(anthropicWithoutName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ja.agent.model.name must not be blank");

        JaAgentProperties.ModelProperties customBaseWithoutName =
                new JaAgentProperties.ModelProperties();
        customBaseWithoutName.setBaseUrl("https://proxy.internal/v1");
        assertThatThrownBy(() -> ModelRouteResolver.resolvePrimary(customBaseWithoutName))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ja.agent.model.name must not be blank");
    }

    /** Recomputes summary capabilities only when its API or origin departs from the primary route. */
    @Test
    void summaryRouteCapabilitiesFollowEndpointOriginChanges() {
        ModelRef officialPrimary = ModelRef.openAi("gpt-4.1");
        JaAgentProperties.CompactionProperties.SummaryProperties customSummary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        customSummary.setModelBaseUrl("http://127.0.0.1:3425/v1/chat/completions");
        assertThat(ModelRouteResolver.resolveSummary(customSummary, officialPrimary).capabilities())
                .isEqualTo(ModelCapabilities.conservative());

        JaAgentProperties.ModelProperties customPrimaryProperties =
                new JaAgentProperties.ModelProperties();
        customPrimaryProperties.setApi(ModelApi.OPENAI_COMPLETIONS);
        customPrimaryProperties.setName("gpt-4.1");
        customPrimaryProperties.setBaseUrl("http://127.0.0.1:3425/v1/chat/completions");
        ModelRef customPrimary = ModelRouteResolver.resolvePrimary(customPrimaryProperties);
        JaAgentProperties.CompactionProperties.SummaryProperties officialSummary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        officialSummary.setModelBaseUrl("https://api.openai.com/v1/chat/completions");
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
        responses.setName("gpt-4.1");
        responses.setBaseUrl("https://API.OPENAI.COM:443/v1/responses");
        assertThat(ModelRouteResolver.resolvePrimary(responses).credentialId())
                .isEqualTo("OPENAI_API_KEY");

        JaAgentProperties.ModelProperties anthropic = new JaAgentProperties.ModelProperties();
        anthropic.setName("claude-sonnet-4-5");
        anthropic.setApi(ModelApi.ANTHROPIC_MESSAGES);
        assertThat(ModelRouteResolver.resolvePrimary(anthropic).credentialId())
                .isEqualTo("ANTHROPIC_API_KEY");

        JaAgentProperties.ModelProperties gemini = new JaAgentProperties.ModelProperties();
        gemini.setName("gemini-2.5-flash");
        gemini.setApi(ModelApi.GOOGLE_GEMINI);
        assertThat(ModelRouteResolver.resolvePrimary(gemini).credentialId())
                .isEqualTo("GEMINI_API_KEY");

        JaAgentProperties.ModelProperties mock = new JaAgentProperties.ModelProperties();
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
        proxy.setBaseUrl("https://api.deepseek.com/v1/chat/completions");
        assertThat(ModelRouteResolver.resolvePrimary(proxy).credentialId()).isNull();

        JaAgentProperties.ModelProperties httpOpenAi = new JaAgentProperties.ModelProperties();
        httpOpenAi.setName("gpt-4.1");
        httpOpenAi.setBaseUrl("http://api.openai.com/v1/chat/completions");
        assertThat(ModelRouteResolver.resolvePrimary(httpOpenAi).credentialId()).isNull();

        JaAgentProperties.ModelProperties lookalike = new JaAgentProperties.ModelProperties();
        lookalike.setName("gpt-4.1");
        lookalike.setBaseUrl("https://api.openai.com.evil.example/v1/chat/completions");
        assertThat(ModelRouteResolver.resolvePrimary(lookalike).credentialId()).isNull();

        JaAgentProperties.ModelProperties geminiProxy = new JaAgentProperties.ModelProperties();
        geminiProxy.setProvider("google");
        geminiProxy.setName("gemini-2.5-flash");
        geminiProxy.setApi(ModelApi.GOOGLE_GEMINI);
        geminiProxy.setBaseUrl("https://gemini-proxy.internal/v1beta");
        assertThat(ModelRouteResolver.resolvePrimary(geminiProxy).credentialId()).isNull();
    }

    /** Binds explicit inline apiKey to the same concrete id used by primary route resolution. */
    @Test
    void explicitCredentialIdMatchesPrimaryResolution() {
        JaAgentProperties.ModelProperties official = new JaAgentProperties.ModelProperties();
        official.setName("gpt-4.1");
        official.setBaseUrl("https://api.openai.com/v1");
        official.setApiKey("sk-official-secret");
        String officialExplicit = ModelRouteResolver.explicitCredentialId(official);
        assertThat(officialExplicit).isEqualTo(ModelRouteSupport.OPENAI_CREDENTIAL_ID);
        assertThat(ModelRouteResolver.resolvePrimary(official).credentialId())
                .isEqualTo(officialExplicit);

        JaAgentProperties.ModelProperties custom = new JaAgentProperties.ModelProperties();
        custom.setName("gpt-4.1");
        custom.setBaseUrl("https://proxy.internal/v1");
        custom.setApiKey("sk-custom-secret");
        String customExplicit = ModelRouteResolver.explicitCredentialId(custom);
        assertThat(customExplicit).isEqualTo(ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID);
        assertThat(ModelRouteResolver.resolvePrimary(custom).credentialId())
                .isEqualTo(customExplicit);

        JaAgentProperties.ModelProperties geminiWithoutName =
                new JaAgentProperties.ModelProperties();
        geminiWithoutName.setApi(ModelApi.GOOGLE_GEMINI);
        geminiWithoutName.setApiKey("sk-gemini-secret");
        assertThat(ModelRouteResolver.explicitCredentialId(geminiWithoutName))
                .isEqualTo(ModelRouteSupport.GEMINI_CREDENTIAL_ID);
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
        crossOrigin.setModelBaseUrl("https://summary-proxy.internal/v1/chat/completions");
        assertThat(ModelRouteResolver.resolveSummary(crossOrigin, primary).credentialId()).isNull();

        JaAgentProperties.CompactionProperties.SummaryProperties crossProtocolOfficial =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        crossProtocolOfficial.setModelApi(ModelApi.ANTHROPIC_MESSAGES);
        ModelRef resolvedOfficial = ModelRouteResolver.resolveSummary(
                crossProtocolOfficial, primary);
        assertThat(resolvedOfficial.provider()).isEqualTo("anthropic");
        assertThat(resolvedOfficial.credentialId()).isEqualTo("ANTHROPIC_API_KEY");

        JaAgentProperties.CompactionProperties.SummaryProperties crossProtocolCustom =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        crossProtocolCustom.setModelApi(ModelApi.ANTHROPIC_MESSAGES);
        crossProtocolCustom.setModelBaseUrl("https://anthropic-proxy.internal/v1/messages");
        assertThat(ModelRouteResolver.resolveSummary(crossProtocolCustom, primary).credentialId())
                .isNull();

        JaAgentProperties.CompactionProperties.SummaryProperties explicitKey =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        explicitKey.setModelApi(ModelApi.ANTHROPIC_MESSAGES);
        explicitKey.setModelBaseUrl("https://anthropic-proxy.internal/v1/messages");
        explicitKey.setModelCredentialId("SUMMARY_ANTHROPIC_KEY");
        assertThat(ModelRouteResolver.resolveSummary(explicitKey, primary).credentialId())
                .isEqualTo("SUMMARY_ANTHROPIC_KEY");
    }

    /** Prevents provider, credential, compatibility, and capability leakage across protocol switches. */
    @Test
    void summaryProtocolSwitchDoesNotLeakPrimaryRoutingDefaults() {
        JaAgentProperties.ModelProperties primaryProperties =
                new JaAgentProperties.ModelProperties();
        primaryProperties.setProvider("openai-shim");
        primaryProperties.setApi(ModelApi.OPENAI_RESPONSES);
        primaryProperties.setName("gpt-4.1");
        primaryProperties.setBaseUrl("https://gateway.example/v1");
        ModelRef primary = ModelRouteResolver.resolvePrimary(primaryProperties);
        assertThat(primary.provider()).isEqualTo("openai-shim");
        assertThat(primary.credentialId()).isNull();
        assertThat(primary.compatibility()).isEqualTo(CompatibilityProfile.conservative());
        assertThat(primary.capabilities()).isEqualTo(ModelCapabilities.conservative());

        JaAgentProperties.CompactionProperties.SummaryProperties summary =
                new JaAgentProperties.CompactionProperties.SummaryProperties();
        summary.setModelApi(ModelApi.ANTHROPIC_MESSAGES);
        summary.setModelName("claude-sonnet-4-5");
        ModelRef resolved = ModelRouteResolver.resolveSummary(summary, primary);

        assertThat(resolved.provider()).isEqualTo("anthropic");
        assertThat(resolved.credentialId()).isEqualTo("ANTHROPIC_API_KEY");
        assertThat(resolved.compatibility()).isEqualTo(CompatibilityProfile.standard());
        assertThat(resolved.capabilities())
                .isEqualTo(ModelCapabilities.anthropicOfficialDefaults());
        assertThat(resolved.provider()).isNotEqualTo(primary.provider());
        assertThat(resolved.credentialId()).isNotEqualTo(primary.credentialId());
        assertThat(resolved.compatibility()).isNotEqualTo(primary.compatibility());
        assertThat(resolved.capabilities()).isNotEqualTo(primary.capabilities());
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
        primaryProps.setBaseUrl("https://gemini-proxy.internal/v1beta?api-version=2026");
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
        summary.setModelBaseUrl(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse");

        assertThatThrownBy(() -> ModelRouteResolver.resolveSummary(summary, primary))
                .isInstanceOf(JaException.class)
                .satisfies(error -> assertThat(((JaException) error).errorCode())
                        .isEqualTo(JaErrorCode.INVALID_ARGUMENT));
    }

    private static ModelRef resolve(
            String api, String name, String baseUrl, String provider) {
        JaAgentProperties.ModelProperties properties = new JaAgentProperties.ModelProperties();
        properties.setApi(api);
        properties.setName(name);
        properties.setBaseUrl(baseUrl);
        properties.setProvider(provider);
        return ModelRouteResolver.resolvePrimary(properties);
    }
}
