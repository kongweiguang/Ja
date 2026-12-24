/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ModelRouteSupport} origin checks, Gemini endpoint resolution, and base URL
 * extraction.
 *
 * @author kongweiguang
 */
class ModelRouteSupportTest {
    /** Verifies official origins resolve to their canonical credential ids and accept case/port normalization. */
    @Test
    void recognizesCanonicalOfficialOrigins() {
        assertTrue(ModelRouteSupport.isOfficialOrigin(
                ModelApi.OPENAI_COMPLETIONS, URI.create("https://api.openai.com/v1/chat/completions")));
        assertEquals(
                "OPENAI_API_KEY",
                ModelRouteSupport.defaultCredentialId(
                        ModelApi.OPENAI_COMPLETIONS, URI.create("HTTPS://API.OPENAI.COM:443/v1/chat/completions")));
        assertEquals(
                "OPENAI_API_KEY",
                ModelRouteSupport.defaultCredentialId(
                        ModelApi.OPENAI_RESPONSES, URI.create("https://api.openai.com/v1/responses")));
        assertEquals(
                "ANTHROPIC_API_KEY",
                ModelRouteSupport.defaultCredentialId(
                        ModelApi.ANTHROPIC_MESSAGES, URI.create("https://api.anthropic.com:443/v1/messages")));
        assertEquals(
                "GEMINI_API_KEY",
                ModelRouteSupport.defaultCredentialId(
                        ModelApi.GOOGLE_GEMINI,
                        URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse")));
    }

    /**
     * Verifies endpoint-aware OpenAI completion defaults and parity with each protocol factory.
     *
     * <p>Null endpoints remain safe for resolution, while the ModelRef constructor still rejects
     * them as invalid route data.
     */
    @Test
    void resolvesDefaultCapabilitiesByApiAndEndpoint() {
        URI officialOpenAi = URI.create("https://api.openai.com/v1/chat/completions");
        URI customOpenAi = URI.create("http://127.0.0.1:3425/v1/chat/completions");
        CompatibilityProfile compatibility = CompatibilityProfile.standard();

        ModelRef directOpenAi = new ModelRef(
                "openai",
                "gpt-4.1",
                ModelApi.OPENAI_COMPLETIONS,
                officialOpenAi,
                "OPENAI_API_KEY",
                compatibility);
        assertEquals(ModelCapabilities.openAiOfficialDefaults(), directOpenAi.capabilities());
        assertEquals(
                ModelRef.openAi("gpt-4.1").capabilities(),
                directOpenAi.capabilities());
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.OPENAI_COMPLETIONS, officialOpenAi));

        ModelRef customOpenAiRef = new ModelRef(
                "custom", "gpt-4.1", ModelApi.OPENAI_COMPLETIONS,
                customOpenAi, "CUSTOM_KEY", compatibility);
        assertEquals(
                ModelCapabilities.openAiCompatibleConservative(),
                customOpenAiRef.capabilities());
        assertEquals(
                ModelCapabilities.openAiCompatibleConservative(),
                ModelRouteSupport.defaultCapabilities(ModelApi.OPENAI_COMPLETIONS, null));

        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(
                        ModelApi.OPENAI_RESPONSES,
                        URI.create("https://api.openai.com/v1/responses")));
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.OPENAI_RESPONSES, null));
        assertEquals(
                ModelCapabilities.anthropicOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(
                        ModelApi.ANTHROPIC_MESSAGES,
                        URI.create("https://api.anthropic.com/v1/messages")));
        assertEquals(
                ModelCapabilities.anthropicOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.ANTHROPIC_MESSAGES, null));
        assertEquals(
                ModelCapabilities.geminiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(
                        ModelApi.GOOGLE_GEMINI,
                        URI.create("https://generativelanguage.googleapis.com/v1beta")));
        assertEquals(
                ModelCapabilities.geminiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.GOOGLE_GEMINI, null));
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.MOCK, null));
        assertEquals(
                ModelCapabilities.builderDefaults(),
                ModelRouteSupport.defaultCapabilities("unknown-api", null));
        assertThrows(
                NullPointerException.class,
                () -> ModelRouteSupport.defaultCapabilities(null, officialOpenAi));
        assertThrows(
                NullPointerException.class,
                () -> new ModelRef(
                        "openai",
                        "gpt-4.1",
                        ModelApi.OPENAI_COMPLETIONS,
                        null,
                        null,
                        compatibility));
    }

    /** Verifies non-official, downgraded, non-canonical-port, spoofed, and userinfo URLs return null/false. */
    @Test
    void rejectsNonOfficialAndSpoofedOrigins() {
        assertFalse(ModelRouteSupport.isOfficialOrigin(
                ModelApi.OPENAI_COMPLETIONS, URI.create("http://api.openai.com/v1/chat/completions")));
        assertFalse(ModelRouteSupport.isOfficialOrigin(
                ModelApi.OPENAI_COMPLETIONS, URI.create("https://api.openai.com:8443/v1/chat/completions")));
        assertFalse(ModelRouteSupport.isOfficialOrigin(
                ModelApi.OPENAI_COMPLETIONS, URI.create("https://api.openai.com.evil.example/v1/chat/completions")));
        assertFalse(ModelRouteSupport.isOfficialOrigin(
                ModelApi.OPENAI_COMPLETIONS, URI.create("https://user@api.openai.com/v1/chat/completions")));
        assertFalse(ModelRouteSupport.isOfficialOrigin(
                ModelApi.OPENAI_COMPLETIONS, URI.create("https://api.openai.com./v1/chat/completions")));
        assertNull(ModelRouteSupport.defaultCredentialId(
                ModelApi.OPENAI_COMPLETIONS, URI.create("https://proxy.example.com/v1/chat/completions")));
        assertNull(ModelRouteSupport.defaultCredentialId(
                ModelApi.ANTHROPIC_MESSAGES, URI.create("https://api.openai.com/v1/messages")));
        assertNull(ModelRouteSupport.defaultCredentialId(
                ModelApi.GOOGLE_GEMINI, URI.create("https://api.anthropic.com/v1beta")));
        assertNull(ModelRouteSupport.defaultCredentialId(
                ModelApi.MOCK, URI.create("https://api.openai.com/v1/chat/completions")));
        assertNull(ModelRouteSupport.defaultCredentialId(
                null, URI.create("https://api.openai.com/v1/chat/completions")));
        assertNull(ModelRouteSupport.defaultCredentialId(ModelApi.OPENAI_COMPLETIONS, null));
        assertNull(ModelRouteSupport.defaultCredentialId(
                ModelApi.OPENAI_COMPLETIONS, URI.create("/relative/v1/chat/completions")));
    }

    /** Verifies normalized origin comparison treats default ports as equal and missing origins as distinct. */
    @Test
    void normalizesAndComparesOrigins() {
        assertEquals("https://api.openai.com:443", ModelRouteSupport.normalizedOrigin(URI.create("HTTPS://API.OPENAI.COM/v1")));
        assertEquals("http://localhost:80", ModelRouteSupport.normalizedOrigin(URI.create("http://LOCALHOST/mock")));
        assertNull(ModelRouteSupport.normalizedOrigin(null));
        assertNull(ModelRouteSupport.normalizedOrigin(URI.create("/no-scheme")));

        assertTrue(ModelRouteSupport.sameOrigin(
                URI.create("https://api.openai.com/v1/chat/completions"),
                URI.create("https://api.openai.com:443/v1/responses")));
        assertFalse(ModelRouteSupport.sameOrigin(
                URI.create("https://api.openai.com/v1"),
                URI.create("http://api.openai.com/v1")));
        assertFalse(ModelRouteSupport.sameOrigin(URI.create("/a"), URI.create("/a")));
    }

    /** Verifies Gemini endpoint resolution for defaults, bare bases, templates, and matching explicit URLs. */
    @Test
    void resolvesGeminiEndpointsFromBasesTemplatesAndMatchingUrls() {
        assertEquals(
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint("gemini-2.5-pro", null));
        assertEquals(
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint("models/gemini-2.5-flash", "   "));
        assertEquals(
                URI.create("http://localhost:8080/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint("gemini-2.5-flash", "http://localhost:8080/v1beta///"));
        assertEquals(
                URI.create("http://localhost:8080/v1beta/models/gemini-2.5-flash:streamGenerateContent?proxy=1&alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint("gemini-2.5-flash", "http://localhost:8080/v1beta?proxy=1#frag"));
        assertEquals(
                URI.create("https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint(
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1beta/models/{model}:streamGenerateContent"));
        assertEquals(
                URI.create("https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint(
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1beta/models/{modelId}:streamGenerateContent?alt=sse"));
        assertEquals(
                URI.create("http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint(
                        "models/gemini-2.5-flash",
                        "http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertEquals(
                URI.create("http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint(
                        "gemini-2.5-flash",
                        "http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent"));
        assertEquals(
                URI.create("http://localhost:8080/proxy:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint(
                        "gemini-2.5-flash",
                        "http://localhost:8080/proxy:streamGenerateContent"));
    }

    /** Verifies conflicting explicit model-specific URLs and invalid model names fail fast. */
    @Test
    void rejectsConflictingGeminiModelUrlAndInvalidModelNames() {
        JaException conflict = assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveGeminiEndpoint(
                        "gemini-2.5-flash",
                        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, conflict.errorCode());
        assertTrue(conflict.getMessage().contains("gemini-2.5-pro"));
        assertTrue(conflict.getMessage().contains("gemini-2.5-flash"));

        JaException refConflict = assertThrows(
                JaException.class,
                () -> ModelRef.gemini(
                        "gemini-2.5-flash",
                        URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse")));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, refConflict.errorCode());

        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("   "));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("models/"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("a/b"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("gemini?key=x"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("gemini#frag"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("gemini 2.5"));
    }

    /** Verifies base URL extraction strips expanded action paths and composes safely for summary routes. */
    @Test
    void extractsGeminiBaseUrlWithoutReusingExpandedModelAction() {
        assertNull(ModelRouteSupport.extractGeminiBaseUrl(null));
        assertNull(ModelRouteSupport.extractGeminiBaseUrl("   "));
        assertEquals(
                "https://generativelanguage.googleapis.com/v1beta",
                ModelRouteSupport.extractGeminiBaseUrl(
                        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"));
        assertEquals(
                "http://localhost:8080/custom?tenant=t1",
                ModelRouteSupport.extractGeminiBaseUrl(
                        "http://localhost:8080/custom/models/gemini-2.5-pro:streamGenerateContent?alt=sse&tenant=t1#ignored"));
        assertEquals(
                "https://proxy.example.com",
                ModelRouteSupport.extractGeminiBaseUrl(
                        "https://proxy.example.com/models/gemini-2.5-pro:streamGenerateContent?alt=sse"));
        assertEquals(
                "http://localhost:8080/v1beta",
                ModelRouteSupport.extractGeminiBaseUrl("http://localhost:8080/v1beta///"));
        assertEquals(
                "https://generativelanguage.googleapis.com",
                ModelRouteSupport.extractGeminiBaseUrl("https://generativelanguage.googleapis.com/"));

        String extracted = ModelRouteSupport.extractGeminiBaseUrl(
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse");
        assertEquals(
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint("gemini-2.5-flash", extracted));
    }

    /**
     * Verifies P1-W14-01: ModelRef factories assign default vendor credentials only on canonical
     * official HTTPS origins, withEndpoint clears credentialId across origin or userinfo changes,
     * and withCredentialId enables explicit opt-in on custom endpoints.
     */
    @Test
    void modelRefFactoriesAndWithEndpointEnforceOriginScopedCredentials() {
        URI customGeminiBase = URI.create("http://localhost:8080/v1beta");
        URI officialGeminiBase = URI.create("https://generativelanguage.googleapis.com/v1beta");
        URI customOrigin = URI.create("https://proxy.example.com/v1/chat/completions");

        assertNull(ModelRef.gemini("gemini-2.5-pro", customGeminiBase).credentialId());
        assertNull(ModelRef.gemini(
                "gemini-2.5-pro",
                URI.create("https://generativelanguage.googleapis.com:8443/v1beta")).credentialId());
        assertNull(ModelRef.gemini(
                "gemini-2.5-pro",
                URI.create("https://user@generativelanguage.googleapis.com/v1beta")).credentialId());
        assertEquals(
                "GEMINI_API_KEY",
                ModelRef.gemini("gemini-2.5-pro", officialGeminiBase).credentialId());
        assertEquals("GEMINI_API_KEY", ModelRef.gemini("gemini-2.5-pro").credentialId());

        ModelRef openAi = ModelRef.openAi("gpt-4.1");
        ModelRef responses = ModelRef.openAiResponses("gpt-5");
        ModelRef anthropic = ModelRef.anthropic("claude-sonnet-4");
        ModelRef gemini = ModelRef.gemini("gemini-2.5-pro");
        assertEquals("OPENAI_API_KEY", openAi.credentialId());
        assertEquals("OPENAI_API_KEY", responses.credentialId());
        assertEquals("ANTHROPIC_API_KEY", anthropic.credentialId());
        assertEquals("GEMINI_API_KEY", gemini.credentialId());

        assertNull(ModelRef.openAiCompatible("vendor", "model", "http://localhost:8080/v1", null).credentialId());
        assertNull(ModelRef.openAiCompatible("vendor", "model", "https://api.openai.com/v1", null).credentialId());
        assertEquals(
                "CUSTOM_KEY",
                ModelRef.openAiCompatible("vendor", "model", "http://localhost:8080/v1", "CUSTOM_KEY")
                        .credentialId());

        assertNull(openAi.withEndpoint(customOrigin).credentialId());
        assertNull(responses.withEndpoint(URI.create("https://proxy.example.com/v1/responses")).credentialId());
        assertNull(anthropic.withEndpoint(URI.create("https://proxy.example.com/v1/messages")).credentialId());
        assertNull(gemini.withEndpoint(customGeminiBase).credentialId());
        assertNull(openAi.withEndpoint(URI.create("http://api.openai.com/v1/chat/completions")).credentialId());
        assertNull(openAi.withEndpoint(URI.create("https://user@api.openai.com/v1/chat/completions")).credentialId());

        assertEquals(
                "OPENAI_API_KEY",
                openAi.withEndpoint(URI.create("https://api.openai.com:443/v1/chat/completions")).credentialId());
        assertEquals(
                "CUSTOM_KEY",
                openAi.withEndpoint(customOrigin).withCredentialId("CUSTOM_KEY").credentialId());
        assertEquals(
                "CUSTOM_KEY",
                gemini.withEndpoint(customGeminiBase).withCredentialId("CUSTOM_KEY").credentialId());
        assertNull(openAi.withCredentialId(null).credentialId());
        assertThrows(NullPointerException.class, () -> openAi.withEndpoint(null));
    }
}
