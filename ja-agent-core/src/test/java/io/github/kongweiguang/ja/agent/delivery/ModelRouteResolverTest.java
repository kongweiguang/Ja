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
 * credentials, Gemini retargeting, and inline key isolation consistent across starters.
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
                "sk-route-secret");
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
                        "sk-ignored-inline");
        ModelRef explicitIdModel = ModelRouteResolver.resolvePrimary(explicitIdSpec);
        assertEquals("EXPLICIT_ROUTE_KEY", explicitIdModel.credentialId());
        assertEquals("EXPLICIT_ROUTE_KEY",
                ModelRouteResolver.explicitCredentialId(explicitIdSpec));

        ModelRouteResolver.PrimaryRouteSpec officialWithoutInline =
                new ModelRouteResolver.PrimaryRouteSpec(
                        ModelApi.OPENAI_COMPLETIONS, null, "gpt-4.1", null, null, null);
        assertEquals(ModelRouteSupport.OPENAI_CREDENTIAL_ID,
                ModelRouteResolver.resolvePrimary(officialWithoutInline).credentialId());
        assertEquals(ModelRouteSupport.OPENAI_CREDENTIAL_ID,
                ModelRouteResolver.explicitCredentialId(officialWithoutInline));

        IllegalArgumentException blankApi = assertThrows(
                IllegalArgumentException.class,
                () -> ModelRouteResolver.resolvePrimary(new ModelRouteResolver.PrimaryRouteSpec(
                        "   ", null, "gpt-4.1", null, null, null)));
        assertEquals("ja.agent.model.api must not be blank", blankApi.getMessage());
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
                        null));
        assertEquals(
                URI.create("https://gateway.example/custom/v1beta/models/"
                        + "gemini-2.5-pro:streamGenerateContent?alt=sse"),
                primary.endpoint());
        assertNull(primary.credentialId());

        ModelRef summary = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "models/gemini-2.5-flash", null, null),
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

    /** Fails fast when a Gemini summary retargets an opaque custom action endpoint. */
    @Test
    void geminiSummaryOpaqueActionFailsFastOnModelChange() {
        ModelRef primary = new ModelRef(
                "google",
                "gemini-2.5-pro",
                ModelApi.GOOGLE_GEMINI,
                URI.create("https://gateway.example/gemini/stream"),
                null,
                CompatibilityProfile.conservative(),
                ModelCapabilities.conservative());

        JaException failure = assertThrows(
                JaException.class,
                () -> ModelRouteResolver.resolveSummary(
                        new ModelRouteResolver.SummaryRouteSpec(
                                null, null, "gemini-2.5-flash", null, null),
                        primary));

        assertEquals(JaErrorCode.INVALID_ARGUMENT, failure.errorCode());
        assertTrue(failure.getMessage().contains("Cannot retarget opaque Gemini endpoint"));
    }

    /** Treats raw userinfo differences as trust-origin changes during summary resolution. */
    @Test
    void summarySameOriginWithChangedUserinfoDoesNotInheritCredential() {
        ModelRef primary = new ModelRef(
                "openai",
                "gpt-4.1",
                ModelApi.OPENAI_COMPLETIONS,
                URI.create("https://user@api.openai.com/v1/chat/completions"),
                "USER_SCOPED_KEY",
                CompatibilityProfile.standard(),
                ModelCapabilities.openAiOfficialDefaults());

        ModelRef summary = ModelRouteResolver.resolveSummary(
                new ModelRouteResolver.SummaryRouteSpec(
                        null, null, "gpt-4.1-mini", "https://api.openai.com/v1", null),
                primary);

        assertEquals(URI.create("https://api.openai.com/v1/chat/completions"),
                summary.endpoint());
        assertEquals(ModelRouteSupport.OPENAI_CREDENTIAL_ID, summary.credentialId());
        assertEquals(CompatibilityProfile.standard(), summary.compatibility());
        assertEquals(ModelCapabilities.openAiOfficialDefaults(), summary.capabilities());
    }

    /** Resolves custom extension protocols while rejecting embedded URI credentials. */
    @Test
    void customApiRejectsEmbeddedUserinfoAndDefaultsToLocalEndpoint() {
        ModelRef local = ModelRouteResolver.resolvePrimary(
                new ModelRouteResolver.PrimaryRouteSpec(
                        "vendor-custom", null, "custom-model", null, null, null));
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
                        null));
        assertEquals(URI.create("https://gateway.example/custom"), customEndpoint.endpoint());
        assertEquals("VENDOR_KEY", customEndpoint.credentialId());

        IllegalArgumentException primaryUserInfo = assertThrows(
                IllegalArgumentException.class,
                () -> ModelRouteResolver.resolvePrimary(new ModelRouteResolver.PrimaryRouteSpec(
                        "vendor-custom",
                        null,
                        "custom-model",
                        "https://user:secret@gateway.example/custom",
                        null,
                        null)));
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
                                null),
                        summaryPrimary));
        assertTrue(summaryUserInfo.getMessage().contains("userinfo"));
        assertFalse(summaryUserInfo.getMessage().contains("secret"));
    }
}
