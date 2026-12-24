/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.model.CompatibilityProfile;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.ModelRouteSupport;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * Verifies the shared {@link ModelRouteResolver} keeps protocol defaults, origin-aware
 * credentials, anonymous routing, redaction, Gemini retargeting, and inline key isolation
 * consistent across starters.
 *
 * @author kongweiguang
 */
class ModelRouteResolverTest {
    /** Trims api identifiers and binds inline keys to the route-scoped explicit credential id. */
    @Test
    void trimsApiAndBindsInlineKeyToExplicitCredentialId() {
        ModelRouteResolver.PrimaryRouteSpec inlineSpec = new ModelRouteResolver.PrimaryRouteSpec(
                "  openai-completions  ",
                "  ",
                " gpt-4.1 ",
                " https://api.openai.com/v1 ",
                "  ",
                true,
                false);
        ModelRef inlineModel = ModelRouteResolver.resolvePrimary(inlineSpec);

        assertEquals(ModelApi.OPENAI_COMPLETIONS, inlineModel.api());
        assertEquals("openai", inlineModel.provider());
        assertEquals("gpt-4.1", inlineModel.model());
        assertEquals(URI.create("https://api.openai.com/v1/chat/completions"),
                inlineModel.endpoint());
        assertEquals(ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID,
                inlineModel.credentialId());
        assertEquals(ModelRouteResolver.EXPLICIT_API_KEY_CREDENTIAL_ID,
                ModelRouteResolver.explicitCredentialId(inlineSpec));
        assertEquals(CompatibilityProfile.standard(), inlineModel.compatibility());
        assertEquals(ModelCapabilities.openAiOfficialDefaults(), inlineModel.capabilities());

        ModelRouteResolver.PrimaryRouteSpec explicitIdSpec =
                new ModelRouteResolver.PrimaryRouteSpec(
                        ModelApi.OPENAI_COMPLETIONS,
                        null,
                        "gpt-4.1",
                        "https://api.openai.com/v1",
                        " EXPLICIT_ROUTE_KEY ",
                        true,
                        false);
        ModelRef explicitIdModel = ModelRouteResolver.resolvePrimary(explicitIdSpec);
        assertEquals("EXPLICIT_ROUTE_KEY", explicitIdModel.credentialId());
        assertEquals("EXPLICIT_ROUTE_KEY",
                ModelRouteResolver.explicitCredentialId(explicitIdSpec));

        ModelRouteResolver.PrimaryRouteSpec officialWithoutInline =
                new ModelRouteResolver.PrimaryRouteSpec(
                        ModelApi.OPENAI_COMPLETIONS, null, "gpt-4.1", null, null, false, false);
        assertEquals(ModelRouteSupport.OPENAI_CREDENTIAL_ID,
                ModelRouteResolver.resolvePrimary(officialWithoutInline).credentialId());
        assertEquals(ModelRouteSupport.OPENAI_CREDENTIAL_ID,
                ModelRouteResolver.explicitCredentialId(officialWithoutInline));

        ModelRouteResolver.PrimaryRouteSpec anonymousSpec =
                new ModelRouteResolver.PrimaryRouteSpec(
                        ModelApi.OPENAI_COMPLETIONS,
                        "vllm",
                        "qwen3",
                        "http://localhost:8000/v1",
                        null,
                        false,
                        true);
        ModelRef anonymousModel = ModelRouteResolver.resolvePrimary(anonymousSpec);
        assertTrue(anonymousModel.isAnonymous());
        assertEquals(ModelRef.ANONYMOUS_CREDENTIAL_ID, anonymousModel.credentialId());
        assertEquals(ModelRef.ANONYMOUS_CREDENTIAL_ID,
                ModelRouteResolver.explicitCredentialId(anonymousSpec));

        IllegalArgumentException blankApi = assertThrows(
                IllegalArgumentException.class,
                () -> ModelRouteResolver.resolvePrimary(new ModelRouteResolver.PrimaryRouteSpec(
                        "   ", null, "gpt-4.1", null, null, false, false)));
        assertEquals("ja.agent.model.api must not be blank", blankApi.getMessage());
    }

    /** Rejects contradictory anonymous and credential combinations fail-fast. */
    @Test
    void rejectsContradictoryAnonymousAuthCombinations() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new ModelRouteResolver.PrimaryRouteSpec(
                        ModelApi.OPENAI_COMPLETIONS,
                        null,
                        "qwen3",
                        "http://localhost:8000/v1",
                        null,
                        true,
                        true));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ModelRouteResolver.PrimaryRouteSpec(
                        ModelApi.OPENAI_COMPLETIONS,
                        null,
                        "qwen3",
                        "http://localhost:8000/v1",
                        "MY_API_KEY",
                        false,
                        true));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ModelRouteResolver.PrimaryRouteSpec(
                        ModelApi.OPENAI_COMPLETIONS,
                        null,
                        "qwen3",
                        "http://localhost:8000/v1",
                        ModelRef.ANONYMOUS_CREDENTIAL_ID,
                        true,
                        false));
        assertThrows(
                IllegalArgumentException.class,
                () -> new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "qwen3", null, "MY_API_KEY", true));
    }

    /** Redacts {@code baseUrl} inside both route specification {@code toString()} outputs. */
    @Test
    void routeSpecToStringRedactsBaseUrl() {
        ModelRouteResolver.PrimaryRouteSpec primarySpec = new ModelRouteResolver.PrimaryRouteSpec(
                "vendor-custom",
                "vendor",
                "custom-model",
                "https://user:top-secret@gateway.example/v1?api_key=abc123",
                null,
                false,
                false);
        String primaryText = primarySpec.toString();
        assertFalse(primaryText.contains("top-secret"));
        assertFalse(primaryText.contains("abc123"));

        ModelRouteResolver.SummaryRouteSpec summarySpec = new ModelRouteResolver.SummaryRouteSpec(
                "vendor-custom",
                "vendor",
                "custom-summary",
                "https://user:top-secret@gateway.example/v1?api_key=abc123",
                null,
                false);
        String summaryText = summarySpec.toString();
        assertFalse(summaryText.contains("top-secret"));
        assertFalse(summaryText.contains("abc123"));
    }

    /** Retargets Gemini summary overrides from a custom prefix without injecting extra versions. */
    @Test
    void geminiSummaryNameOnlyOverridePreservesCustomPrefix() {
        ModelRef primary = ModelRouteResolver.resolvePrimary(
                new ModelRouteResolver.PrimaryRouteSpec(
                        ModelApi.GOOGLE_GEMINI,
                        "google",
                        "gemini-2.5-pro",
                        "https://gateway.example/custom",
                        null,
                        false,
                        false));
        assertEquals(
                URI.create("https://gateway.example/custom/v1beta/models/"
                        + "gemini-2.5-pro:streamGenerateContent?alt=sse"),
                primary.endpoint());
        assertNull(primary.credentialId());

        ModelRef summary = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "models/gemini-2.5-flash", null, null, false),
                primary);

        assertEquals("gemini-2.5-flash", summary.model());
        assertEquals(
                URI.create("https://gateway.example/custom/v1beta/models/"
                        + "gemini-2.5-flash:streamGenerateContent?alt=sse"),
                summary.endpoint());
        assertEquals(primary.credentialId(), summary.credentialId());
        assertEquals(CompatibilityProfile.conservative(), summary.compatibility());
        assertEquals(ModelCapabilities.conservative(), summary.capabilities());
        assertFalse(summary.endpoint().toString().contains("/v1beta/v1beta"));
    }

    /** Reuses unchanged opaque Gemini endpoints while still failing fast on model changes. */
    @Test
    void geminiSummaryOpaqueActionReusesSameModelAndFailsOnModelChange() {
        ModelRef primary = new ModelRef(
                "google",
                "gemini-2.5-pro",
                ModelApi.GOOGLE_GEMINI,
                URI.create("https://gateway.example/gemini/stream"),
                null,
                CompatibilityProfile.conservative(),
                ModelCapabilities.conservative());

        ModelRef unchanged = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "models/gemini-2.5-pro", null, null, false),
                primary);
        assertEquals(primary.endpoint(), unchanged.endpoint());
        assertEquals("gemini-2.5-pro", unchanged.model());

        JaException failure = assertThrows(
                JaException.class,
                () -> ModelRouteResolver.resolveSummary(
                        new ModelRouteResolver.SummaryRouteSpec(
                                null, null, "gemini-2.5-flash", null, null, false),
                        primary));

        assertEquals(JaErrorCode.INVALID_ARGUMENT, failure.errorCode());
        assertTrue(failure.getMessage().contains("Cannot retarget opaque Gemini endpoint"));
    }

    /** Normalizes both primary and summary Gemini model names before checking opaque endpoint reuse. */
    @Test
    void geminiSummaryNormalizedPrimaryMatchesUnprefixedSummaryOnOpaqueEndpoint() {
        ModelRef primary = new ModelRef(
                "google",
                "models/gemini-2.5-pro",
                ModelApi.GOOGLE_GEMINI,
                URI.create("https://gateway.example/v1beta/opaque:streamGenerateContent"),
                null,
                CompatibilityProfile.conservative(),
                ModelCapabilities.conservative());

        ModelRef summary = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "gemini-2.5-pro", null, null, false),
                primary);

        assertEquals(primary.endpoint(), summary.endpoint());
        assertEquals("gemini-2.5-pro", summary.model());
    }

    /** Verifies summary routes do not inherit credentials across origin changes and respect anonymous mode. */
    @Test
    void summaryDoesNotInheritCredentialsAcrossOriginOrProtocolChanges() {
        ModelRef primary = new ModelRef(
                "openai",
                "gpt-4.1",
                ModelApi.OPENAI_COMPLETIONS,
                URI.create("https://proxy.example.com/v1/chat/completions"),
                "USER_SCOPED_KEY",
                CompatibilityProfile.conservative(),
                ModelCapabilities.conservative());

        ModelRef summary = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "gpt-4.1-mini", "https://api.openai.com/v1", null, false),
                primary);

        assertEquals(URI.create("https://api.openai.com/v1/chat/completions"),
                summary.endpoint());
        assertEquals(ModelRouteSupport.OPENAI_CREDENTIAL_ID, summary.credentialId());
        assertEquals(CompatibilityProfile.standard(), summary.compatibility());
        assertEquals(ModelCapabilities.openAiOfficialDefaults(), summary.capabilities());

        ModelRef anonymousSummary = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "gpt-4.1-mini", null, null, true),
                primary);
        assertTrue(anonymousSummary.isAnonymous());
        assertEquals(ModelRef.ANONYMOUS_CREDENTIAL_ID, anonymousSummary.credentialId());

        ModelRef anonPrimary = ModelRef.openAi("qwen3", "http://localhost:8000/v1")
                .withoutCredential();
        ModelRef crossOriginSummary = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "gpt-4.1-mini", "https://api.openai.com/v1", null, false),
                anonPrimary);
        assertEquals(ModelRouteSupport.OPENAI_CREDENTIAL_ID, crossOriginSummary.credentialId());
        assertFalse(crossOriginSummary.isAnonymous());

        ModelRef crossProtocolSummary = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        ModelApi.ANTHROPIC_MESSAGES,
                        null,
                        "claude-sonnet-4-20250514",
                        null,
                        null,
                        false),
                anonPrimary);
        assertEquals(ModelRouteSupport.ANTHROPIC_CREDENTIAL_ID, crossProtocolSummary.credentialId());
        assertFalse(crossProtocolSummary.isAnonymous());
    }

    /** Resolves custom extension protocols while rejecting embedded credentials and malformed URIs without cause. */
    @Test
    void customApiRejectsEmbeddedUserinfoAndMalformedUriWithoutCause() {
        ModelRef local = ModelRouteResolver.resolvePrimary(
                new ModelRouteResolver.PrimaryRouteSpec(
                        "vendor-custom", null, "custom-model", null, null, false, false));
        assertEquals("custom", local.provider());
        assertEquals(URI.create("http://localhost/ja-agent"), local.endpoint());
        assertNull(local.credentialId());
        assertEquals(CompatibilityProfile.conservative(), local.compatibility());
        assertEquals(ModelCapabilities.conservative(), local.capabilities());

        ModelRef customEndpoint = ModelRouteResolver.resolvePrimary(
                new ModelRouteResolver.PrimaryRouteSpec(
                        "vendor-custom",
                        "vendor",
                        "custom-model",
                        "https://gateway.example/custom",
                        "VENDOR_KEY",
                        false,
                        false));
        assertEquals(URI.create("https://gateway.example/custom"), customEndpoint.endpoint());
        assertEquals("VENDOR_KEY", customEndpoint.credentialId());

        IllegalArgumentException malformed = assertThrows(
                IllegalArgumentException.class,
                () -> ModelRouteResolver.resolvePrimary(new ModelRouteResolver.PrimaryRouteSpec(
                        "vendor-custom",
                        null,
                        "custom-model",
                        "https://user:secret-token@bad host/path",
                        null,
                        false,
                        false)));
        assertNull(malformed.getCause());
        assertFalse(malformed.getMessage().contains("secret-token"));

        IllegalArgumentException primaryUserInfo = assertThrows(
                IllegalArgumentException.class,
                () -> ModelRouteResolver.resolvePrimary(new ModelRouteResolver.PrimaryRouteSpec(
                        "vendor-custom",
                        null,
                        "custom-model",
                        "https://user:secret@gateway.example/custom",
                        null,
                        false,
                        false)));
        assertTrue(primaryUserInfo.getMessage().contains("userinfo"));
        assertFalse(primaryUserInfo.getMessage().contains("secret"));

        ModelRef summaryPrimary = ModelRef.openAi("gpt-4.1");
        IllegalArgumentException summaryUserInfo = assertThrows(
                IllegalArgumentException.class,
                () -> ModelRouteResolver.resolveSummary(
                        new ModelRouteResolver.SummaryRouteSpec(
                                "vendor-custom",
                                null,
                                "custom-model",
                                "https://user:secret@gateway.example/custom",
                                null,
                                false),
                        summaryPrimary));
        assertTrue(summaryUserInfo.getMessage().contains("userinfo"));
        assertFalse(summaryUserInfo.getMessage().contains("secret"));
    }
}
