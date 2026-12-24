/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ModelRouteSupport} origin checks, protocol defaults, unified endpoint
 * resolution, Gemini base URL extraction, and symmetric {@link ModelRef} route factories.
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

    /** Verifies default provider and compatibility selection for built-in and extension protocols. */
    @Test
    void selectsDefaultProvidersAndCompatibilityByOrigin() {
        assertEquals("openai", ModelRouteSupport.defaultProvider(ModelApi.OPENAI_COMPLETIONS));
        assertEquals("openai", ModelRouteSupport.defaultProvider(ModelApi.OPENAI_RESPONSES));
        assertEquals("anthropic", ModelRouteSupport.defaultProvider(ModelApi.ANTHROPIC_MESSAGES));
        assertEquals("google", ModelRouteSupport.defaultProvider(ModelApi.GOOGLE_GEMINI));
        assertEquals("mock", ModelRouteSupport.defaultProvider(ModelApi.MOCK));
        assertEquals("custom", ModelRouteSupport.defaultProvider("unknown-api"));
        assertThrows(NullPointerException.class, () -> ModelRouteSupport.defaultProvider(null));

        URI officialOpenAi = URI.create("https://api.openai.com/v1/chat/completions");
        URI custom = URI.create("https://proxy.example.com/v1/chat/completions");
        assertEquals(
                CompatibilityProfile.standard(),
                ModelRouteSupport.defaultCompatibility(ModelApi.OPENAI_COMPLETIONS, officialOpenAi));
        assertEquals(
                CompatibilityProfile.standard(),
                ModelRouteSupport.defaultCompatibility(ModelApi.OPENAI_RESPONSES, officialOpenAi));
        assertEquals(
                CompatibilityProfile.standard(),
                ModelRouteSupport.defaultCompatibility(
                        ModelApi.ANTHROPIC_MESSAGES, URI.create("https://api.anthropic.com/v1/messages")));
        assertEquals(
                CompatibilityProfile.standard(),
                ModelRouteSupport.defaultCompatibility(
                        ModelApi.GOOGLE_GEMINI,
                        URI.create("https://generativelanguage.googleapis.com/v1beta")));
        assertEquals(
                CompatibilityProfile.standard(),
                ModelRouteSupport.defaultCompatibility(ModelApi.MOCK, null));
        assertEquals(
                CompatibilityProfile.conservative(),
                ModelRouteSupport.defaultCompatibility(ModelApi.OPENAI_COMPLETIONS, custom));
        assertEquals(
                CompatibilityProfile.conservative(),
                ModelRouteSupport.defaultCompatibility(ModelApi.OPENAI_RESPONSES, custom));
        assertEquals(
                CompatibilityProfile.conservative(),
                ModelRouteSupport.defaultCompatibility(ModelApi.ANTHROPIC_MESSAGES, custom));
        assertEquals(
                CompatibilityProfile.conservative(),
                ModelRouteSupport.defaultCompatibility(ModelApi.GOOGLE_GEMINI, custom));
        assertEquals(
                CompatibilityProfile.conservative(),
                ModelRouteSupport.defaultCompatibility("unknown-api", officialOpenAi));
        assertThrows(
                NullPointerException.class,
                () -> ModelRouteSupport.defaultCompatibility(null, officialOpenAi));
    }

    /**
     * Verifies origin-aware capabilities for all four real protocols, the mock route, and unknown
     * extension protocols through direct construction and shared helpers.
     */
    @Test
    void resolvesDefaultCapabilitiesByApiAndEndpoint() {
        URI officialOpenAi = URI.create("https://api.openai.com/v1/chat/completions");
        URI officialResponses = URI.create("https://api.openai.com/v1/responses");
        URI officialAnthropic = URI.create("https://api.anthropic.com/v1/messages");
        URI officialGemini = URI.create("https://generativelanguage.googleapis.com/v1beta");
        URI customOpenAi = URI.create("http://127.0.0.1:3425/v1/chat/completions");
        URI customOrigin = URI.create("https://proxy.example.com/v1");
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
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.OPENAI_RESPONSES, officialResponses));
        assertEquals(
                ModelCapabilities.anthropicOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.ANTHROPIC_MESSAGES, officialAnthropic));
        assertEquals(
                ModelCapabilities.geminiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.GOOGLE_GEMINI, officialGemini));

        ModelRef customOpenAiRef = new ModelRef(
                "custom", "gpt-4.1", ModelApi.OPENAI_COMPLETIONS,
                customOpenAi, "CUSTOM_KEY", compatibility);
        assertEquals(ModelCapabilities.conservative(), customOpenAiRef.capabilities());
        assertEquals(
                ModelCapabilities.conservative(),
                ModelRouteSupport.defaultCapabilities(ModelApi.OPENAI_COMPLETIONS, customOpenAi));
        assertEquals(
                ModelCapabilities.conservative(),
                ModelRouteSupport.defaultCapabilities(ModelApi.OPENAI_RESPONSES, customOrigin));
        assertEquals(
                ModelCapabilities.conservative(),
                ModelRouteSupport.defaultCapabilities(ModelApi.ANTHROPIC_MESSAGES, customOrigin));
        assertEquals(
                ModelCapabilities.conservative(),
                ModelRouteSupport.defaultCapabilities(ModelApi.GOOGLE_GEMINI, customOrigin));

        for (String api : new String[] {
                ModelApi.OPENAI_COMPLETIONS,
                ModelApi.OPENAI_RESPONSES,
                ModelApi.ANTHROPIC_MESSAGES,
                ModelApi.GOOGLE_GEMINI}) {
            assertEquals(
                    ModelCapabilities.conservative(),
                    ModelRouteSupport.defaultCapabilities(api, null));
        }
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.MOCK, null));
        assertEquals(
                ModelCapabilities.openAiOfficialDefaults(),
                ModelRouteSupport.defaultCapabilities(ModelApi.MOCK, officialOpenAi));
        assertEquals(
                ModelCapabilities.builderDefaults(),
                ModelRouteSupport.defaultCapabilities("unknown-api", null));
        assertEquals(
                ModelCapabilities.conservative(),
                ModelRouteSupport.defaultCapabilities("unknown-api", officialOpenAi));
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

    /** Verifies the deterministic endpoint matrix for OpenAI completions, responses, and Anthropic. */
    @Test
    void resolvesStandardProtocolEndpointMatrix() {
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                null,
                URI.create("https://api.openai.com/v1/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "   ",
                URI.create("https://api.openai.com/v1/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://gw.example.com",
                URI.create("https://gw.example.com/v1/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "http://localhost:11434",
                URI.create("http://localhost:11434/v1/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://api.deepseek.com/v1",
                URI.create("https://api.deepseek.com/v1/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://proxy.example.com/v1///",
                URI.create("https://proxy.example.com/v1/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://proxy.example.com/v1beta",
                URI.create("https://proxy.example.com/v1beta/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://gw.example.com/llm/openai",
                URI.create("https://gw.example.com/llm/openai/v1/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://gw.example.com/chat/completions",
                URI.create("https://gw.example.com/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://gw.example.com/v1/chat/completions/",
                URI.create("https://gw.example.com/v1/chat/completions"));
        assertResolves(
                ModelApi.OPENAI_COMPLETIONS,
                "gpt-4.1",
                "https://gw.example.com/v1?api-version=a%2Fb&keep=1#frag",
                URI.create("https://gw.example.com/v1/chat/completions?api-version=a%2Fb&keep=1"));

        assertResolves(
                ModelApi.OPENAI_RESPONSES,
                "gpt-5",
                null,
                URI.create("https://api.openai.com/v1/responses"));
        assertResolves(
                ModelApi.OPENAI_RESPONSES,
                "gpt-5",
                "https://gw.example.com",
                URI.create("https://gw.example.com/v1/responses"));
        assertResolves(
                ModelApi.OPENAI_RESPONSES,
                "gpt-5",
                "https://proxy.example.com/v1/",
                URI.create("https://proxy.example.com/v1/responses"));
        assertResolves(
                ModelApi.OPENAI_RESPONSES,
                "gpt-5",
                "https://proxy.example.com/v1beta",
                URI.create("https://proxy.example.com/v1beta/responses"));
        assertResolves(
                ModelApi.OPENAI_RESPONSES,
                "gpt-5",
                "https://gw.example.com/llm/openai",
                URI.create("https://gw.example.com/llm/openai/v1/responses"));
        assertResolves(
                ModelApi.OPENAI_RESPONSES,
                "gpt-5",
                "https://gw.example.com/responses",
                URI.create("https://gw.example.com/responses"));
        assertResolves(
                ModelApi.OPENAI_RESPONSES,
                "gpt-5",
                "https://gw.example.com/v1/responses?store=false&x=a%2Fb#frag",
                URI.create("https://gw.example.com/v1/responses?store=false&x=a%2Fb"));

        assertResolves(
                ModelApi.ANTHROPIC_MESSAGES,
                "claude-sonnet-4",
                null,
                URI.create("https://api.anthropic.com/v1/messages"));
        assertResolves(
                ModelApi.ANTHROPIC_MESSAGES,
                "claude-sonnet-4",
                "https://proxy.example.com",
                URI.create("https://proxy.example.com/v1/messages"));
        assertResolves(
                ModelApi.ANTHROPIC_MESSAGES,
                "claude-sonnet-4",
                "https://proxy.example.com/v1",
                URI.create("https://proxy.example.com/v1/messages"));
        assertResolves(
                ModelApi.ANTHROPIC_MESSAGES,
                "claude-sonnet-4",
                "https://proxy.example.com/v1beta",
                URI.create("https://proxy.example.com/v1beta/messages"));
        assertResolves(
                ModelApi.ANTHROPIC_MESSAGES,
                "claude-sonnet-4",
                "https://api.deepseek.com/anthropic",
                URI.create("https://api.deepseek.com/anthropic/v1/messages"));
        assertResolves(
                ModelApi.ANTHROPIC_MESSAGES,
                "claude-sonnet-4",
                "https://gw.example.com/messages",
                URI.create("https://gw.example.com/messages"));
        assertResolves(
                ModelApi.ANTHROPIC_MESSAGES,
                "claude-sonnet-4",
                "https://gw.example.com/v1/messages?beta=true&x=a%2Fb#frag",
                URI.create("https://gw.example.com/v1/messages?beta=true&x=a%2Fb"));
    }

    /** Verifies each standard protocol rejects another protocol's terminal suffix or Gemini action. */
    @Test
    void rejectsConflictingTerminalSuffixesForStandardProtocols() {
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.OPENAI_COMPLETIONS, "gpt-4.1", "https://gw.example.com/v1/messages"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.OPENAI_COMPLETIONS, "gpt-4.1", "https://gw.example.com/v1/responses"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.OPENAI_COMPLETIONS,
                        "gpt-4.1",
                        "https://gw.example.com/v1/models/gpt-4.1:streamGenerateContent"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.OPENAI_RESPONSES, "gpt-5", "https://gw.example.com/v1/chat/completions"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.OPENAI_RESPONSES, "gpt-5", "https://gw.example.com/v1/messages"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.OPENAI_RESPONSES, "gpt-5", "https://gw.example.com/logo:streamGenerateContent"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.ANTHROPIC_MESSAGES, "claude", "https://gw.example.com/v1/chat/completions"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.ANTHROPIC_MESSAGES, "claude", "https://gw.example.com/v1/responses"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.ANTHROPIC_MESSAGES, "claude", "https://gw.example.com/logo:streamGenerateContent"));
    }

    /** Verifies Gemini endpoint resolution for bases, templates, matching explicit URLs, and queries. */
    @Test
    void resolvesGeminiEndpointsFromBasesTemplatesAndMatchingUrls() {
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-pro",
                null,
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "models/gemini-2.5-flash",
                "   ",
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "https://proxy.example.com",
                URI.create("https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "http://localhost:8080/custom",
                URI.create("http://localhost:8080/custom/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "https://proxy.example.com/v1",
                URI.create("https://proxy.example.com/v1/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "http://localhost:8080/v1beta///",
                URI.create("http://localhost:8080/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "http://localhost:8080/v1beta?proxy=1#frag",
                URI.create("http://localhost:8080/v1beta/models/gemini-2.5-flash:streamGenerateContent?proxy=1&alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "https://proxy.example.com/v1beta?foo=a%2Fb&alt=sse&alt=sse&bar=x%20y#frag",
                URI.create("https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?foo=a%2Fb&alt=sse&bar=x%20y"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "https://proxy.example.com/v1beta/models/{model}:streamGenerateContent",
                URI.create("https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "https://proxy.example.com/v1beta/models/{modelId}:streamGenerateContent?alt=sse",
                URI.create("https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "models/gemini-2.5-flash",
                "http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                URI.create("http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent",
                URI.create("http://localhost:8080/custom/models/gemini-2.5-flash:streamGenerateContent?alt=sse"));
        assertResolves(
                ModelApi.GOOGLE_GEMINI,
                "gemini-2.5-flash",
                "http://localhost:8080/proxy:streamGenerateContent",
                URI.create("http://localhost:8080/proxy:streamGenerateContent?alt=sse"));
        assertEquals(
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"),
                ModelRouteSupport.resolveGeminiEndpoint("gemini-2.5-pro", null));
    }

    /** Verifies Gemini conflicts, encoded path separators, and alt query violations fail fast. */
    @Test
    void rejectsConflictingGeminiModelUrlAndInvalidInputs() {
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

        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.GOOGLE_GEMINI,
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1beta/models/gemini-2.5-flash%2fpro:streamGenerateContent"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.GOOGLE_GEMINI,
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1beta/models/gemini-2.5-flash%5Cpro:streamGenerateContent"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.GOOGLE_GEMINI,
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=json"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.GOOGLE_GEMINI,
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse&alt=json"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.GOOGLE_GEMINI,
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1/chat/completions"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.GOOGLE_GEMINI,
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1/responses"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.GOOGLE_GEMINI,
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1/messages"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.GOOGLE_GEMINI,
                        "gemini-2.5-flash",
                        "https://proxy.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent"
                                + "/models/gemini-2.5-flash:streamGenerateContent"));

        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("   "));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("models/"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("a/b"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("a%2Fb"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("a%5cb"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("gemini?key=x"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("gemini#frag"));
        assertThrows(JaException.class, () -> ModelRouteSupport.normalizeGeminiModelName("gemini 2.5"));
    }

    /** Verifies mock endpoints default safely and reject non-HTTP or relative overrides. */
    @Test
    void resolvesMockEndpointAndValidatesOverrides() {
        assertResolves(
                ModelApi.MOCK,
                "mock-model",
                null,
                URI.create("http://localhost/mock"));
        assertResolves(
                ModelApi.MOCK,
                "mock-model",
                "  ",
                URI.create("http://localhost/mock"));
        assertResolves(
                ModelApi.MOCK,
                "mock-model",
                "https://mock.example.com:8443/custom?x=a%2Fb",
                URI.create("https://mock.example.com:8443/custom?x=a%2Fb"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.MOCK, "mock-model", "ftp://mock.example.com/custom"));
        assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(
                        ModelApi.MOCK, "mock-model", "/relative/mock"));
    }

    /** Verifies unsupported protocols and relative, non-HTTP(S), or malformed endpoints fail fast. */
    @Test
    void rejectsUnsupportedApisAndInvalidHttpUris() {
        JaException nullApi = assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint(null, "model", null));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, nullApi.errorCode());
        JaException blankApi = assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint("   ", "model", null));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, blankApi.errorCode());
        JaException unknownApi = assertThrows(
                JaException.class,
                () -> ModelRouteSupport.resolveEndpoint("unknown-api", "model", null));
        assertEquals(JaErrorCode.INVALID_ARGUMENT, unknownApi.errorCode());
        assertEquals("Unsupported model api: unknown-api", unknownApi.getMessage());

        for (String api : new String[] {
                ModelApi.OPENAI_COMPLETIONS,
                ModelApi.OPENAI_RESPONSES,
                ModelApi.ANTHROPIC_MESSAGES,
                ModelApi.GOOGLE_GEMINI,
                ModelApi.MOCK}) {
            String model = ModelApi.GOOGLE_GEMINI.equals(api) ? "gemini-2.5-flash" : "model";
            assertThrows(
                    JaException.class,
                    () -> ModelRouteSupport.resolveEndpoint(api, model, "/relative/v1"));
            assertThrows(
                    JaException.class,
                    () -> ModelRouteSupport.resolveEndpoint(api, model, "ftp://proxy.example.com/v1"));
            assertThrows(
                    JaException.class,
                    () -> ModelRouteSupport.resolveEndpoint(api, model, "http://exa mple.com/v1"));
            assertThrows(
                    JaException.class,
                    () -> ModelRouteSupport.resolveEndpoint(api, model, "https:///missing-host/v1"));
            assertThrows(
                    JaException.class,
                    () -> ModelRouteSupport.resolveEndpoint(api, model, "http://[bad-ipv6/v1"));
        }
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
     * Verifies all four protocols expose symmetric 1/2/3-argument factories with origin-scoped
     * credentials, compatibility, and capabilities for both String and URI base overloads.
     */
    @Test
    void modelRefFactoriesScopeCredentialCompatibilityAndCapabilitiesByOrigin() {
        ModelRef openAi = ModelRef.openAi("gpt-4.1");
        ModelRef responses = ModelRef.openAiResponses("gpt-5");
        ModelRef anthropic = ModelRef.anthropic("claude-sonnet-4");
        ModelRef gemini = ModelRef.gemini("gemini-2.5-pro");
        ModelRef mock = ModelRef.mock("mock-test");

        assertEquals("openai", openAi.provider());
        assertEquals(ModelApi.OPENAI_COMPLETIONS, openAi.api());
        assertEquals(URI.create("https://api.openai.com/v1/chat/completions"), openAi.endpoint());
        assertEquals("OPENAI_API_KEY", openAi.credentialId());
        assertEquals(CompatibilityProfile.standard(), openAi.compatibility());
        assertEquals(ModelCapabilities.openAiOfficialDefaults(), openAi.capabilities());

        assertEquals("openai", responses.provider());
        assertEquals(ModelApi.OPENAI_RESPONSES, responses.api());
        assertEquals(URI.create("https://api.openai.com/v1/responses"), responses.endpoint());
        assertEquals("OPENAI_API_KEY", responses.credentialId());
        assertEquals(CompatibilityProfile.standard(), responses.compatibility());
        assertEquals(ModelCapabilities.openAiOfficialDefaults(), responses.capabilities());

        assertEquals("anthropic", anthropic.provider());
        assertEquals(ModelApi.ANTHROPIC_MESSAGES, anthropic.api());
        assertEquals(URI.create("https://api.anthropic.com/v1/messages"), anthropic.endpoint());
        assertEquals("ANTHROPIC_API_KEY", anthropic.credentialId());
        assertEquals(CompatibilityProfile.standard(), anthropic.compatibility());
        assertEquals(ModelCapabilities.anthropicOfficialDefaults(), anthropic.capabilities());

        assertEquals("google", gemini.provider());
        assertEquals(ModelApi.GOOGLE_GEMINI, gemini.api());
        assertEquals("gemini-2.5-pro", gemini.model());
        assertEquals(
                URI.create("https://generativelanguage.googleapis.com/v1beta/models/"
                        + "gemini-2.5-pro:streamGenerateContent?alt=sse"),
                gemini.endpoint());
        assertEquals("GEMINI_API_KEY", gemini.credentialId());
        assertEquals(CompatibilityProfile.standard(), gemini.compatibility());
        assertEquals(ModelCapabilities.geminiOfficialDefaults(), gemini.capabilities());

        assertEquals("mock", mock.provider());
        assertEquals(URI.create("http://localhost/mock"), mock.endpoint());
        assertNull(mock.credentialId());
        assertEquals(CompatibilityProfile.standard(), mock.compatibility());
        assertEquals(ModelCapabilities.openAiOfficialDefaults(), mock.capabilities());

        URI customGeminiBase = URI.create("http://localhost:8080/v1beta");
        URI officialGeminiBase = URI.create("https://generativelanguage.googleapis.com/v1beta");
        URI customOrigin = URI.create("https://proxy.example.com/v1/chat/completions");
        URI customAnthropicBase = URI.create("https://proxy.example.com/v1");
        URI customResponsesBase = URI.create("https://proxy.example.com/v1");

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

        ModelRef customOpenAi = ModelRef.openAi("model", "https://proxy.example.com/v1");
        ModelRef customOpenAiUri = ModelRef.openAi("model", URI.create("https://proxy.example.com/v1"));
        assertEquals(customOpenAi.endpoint(), customOpenAiUri.endpoint());
        assertEquals("openai", customOpenAi.provider());
        assertEquals("https://proxy.example.com/v1/chat/completions", customOpenAi.endpoint().toString());
        assertNull(customOpenAi.credentialId());
        assertEquals(CompatibilityProfile.conservative(), customOpenAi.compatibility());
        assertEquals(ModelCapabilities.conservative(), customOpenAi.capabilities());

        ModelRef customResponses = ModelRef.openAiResponses("model", customResponsesBase);
        assertEquals("openai", customResponses.provider());
        assertEquals("https://proxy.example.com/v1/responses", customResponses.endpoint().toString());
        assertNull(customResponses.credentialId());
        assertEquals(CompatibilityProfile.conservative(), customResponses.compatibility());
        assertEquals(ModelCapabilities.conservative(), customResponses.capabilities());

        ModelRef customAnthropic = ModelRef.anthropic("model", customAnthropicBase);
        assertEquals("anthropic", customAnthropic.provider());
        assertEquals("https://proxy.example.com/v1/messages", customAnthropic.endpoint().toString());
        assertNull(customAnthropic.credentialId());
        assertEquals(CompatibilityProfile.conservative(), customAnthropic.compatibility());
        assertEquals(ModelCapabilities.conservative(), customAnthropic.capabilities());

        ModelRef customGemini = ModelRef.gemini("models/gemini-2.5-flash", customGeminiBase);
        assertEquals("google", customGemini.provider());
        assertEquals("gemini-2.5-flash", customGemini.model());
        assertEquals(
                "http://localhost:8080/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
                customGemini.endpoint().toString());
        assertNull(customGemini.credentialId());
        assertEquals(CompatibilityProfile.conservative(), customGemini.compatibility());
        assertEquals(ModelCapabilities.conservative(), customGemini.capabilities());

        ModelRef officialViaString = ModelRef.openAi("model", "https://api.openai.com/v1");
        assertEquals("OPENAI_API_KEY", officialViaString.credentialId());
        assertEquals(CompatibilityProfile.standard(), officialViaString.compatibility());
        assertEquals(ModelCapabilities.openAiOfficialDefaults(), officialViaString.capabilities());
        ModelRef officialViaUri = ModelRef.anthropic("model", URI.create("https://api.anthropic.com"));
        assertEquals("https://api.anthropic.com/v1/messages", officialViaUri.endpoint().toString());
        assertEquals("ANTHROPIC_API_KEY", officialViaUri.credentialId());
        assertEquals(CompatibilityProfile.standard(), officialViaUri.compatibility());
        assertEquals(ModelCapabilities.anthropicOfficialDefaults(), officialViaUri.capabilities());
        ModelRef officialGeminiViaString = ModelRef.gemini(
                "gemini-2.5-pro", "https://generativelanguage.googleapis.com/v1beta");
        assertEquals("GEMINI_API_KEY", officialGeminiViaString.credentialId());
        assertEquals(CompatibilityProfile.standard(), officialGeminiViaString.compatibility());
        assertEquals(ModelCapabilities.geminiOfficialDefaults(), officialGeminiViaString.capabilities());

        assertNull(ModelRef.openAi("model", "http://localhost:8080/v1", null).credentialId());
        assertNull(ModelRef.openAi("model", "https://api.openai.com/v1", null).credentialId());
        assertEquals(
                "CUSTOM_KEY",
                ModelRef.openAi("model", "https://proxy.example.com/v1", "CUSTOM_KEY")
                        .credentialId());
        assertEquals(
                "CUSTOM_KEY",
                ModelRef.openAi("model", "https://api.openai.com/v1", "CUSTOM_KEY")
                        .credentialId());
        assertEquals(
                "CUSTOM_KEY",
                ModelRef.openAi("model", URI.create("http://localhost:8080/v1"), "CUSTOM_KEY")
                        .credentialId());
        assertEquals(
                "CUSTOM_KEY",
                ModelRef.openAiResponses("model", "https://proxy.example.com/v1", "CUSTOM_KEY")
                        .credentialId());
        assertEquals(
                "CUSTOM_KEY",
                ModelRef.anthropic("model", URI.create("https://proxy.example.com/v1"), "CUSTOM_KEY")
                        .credentialId());
        assertEquals(
                "CUSTOM_KEY",
                ModelRef.gemini("gemini-2.5-flash", customGeminiBase, "CUSTOM_KEY")
                        .credentialId());
        assertNull(ModelRef.gemini("gemini-2.5-flash", officialGeminiBase, null).credentialId());

        assertThrows(NullPointerException.class, () -> ModelRef.openAi("model", (String) null));
        assertThrows(NullPointerException.class, () -> ModelRef.openAi("model", (URI) null));
        assertThrows(NullPointerException.class, () -> ModelRef.openAiResponses("model", (String) null));
        assertThrows(NullPointerException.class, () -> ModelRef.openAiResponses("model", (URI) null));
        assertThrows(NullPointerException.class, () -> ModelRef.anthropic("model", (String) null));
        assertThrows(NullPointerException.class, () -> ModelRef.anthropic("model", (URI) null));
        assertThrows(NullPointerException.class, () -> ModelRef.gemini("model", (String) null));
        assertThrows(NullPointerException.class, () -> ModelRef.gemini("model", (URI) null));
        assertNull(openAi.withEndpoint(customOrigin).credentialId());
        assertNull(responses.withEndpoint(URI.create("https://proxy.example.com/v1/responses")).credentialId());
        assertNull(anthropic.withEndpoint(URI.create("https://proxy.example.com/v1/messages")).credentialId());
        assertNull(gemini.withEndpoint(customGeminiBase).credentialId());
        assertNull(openAi.withEndpoint(URI.create("http://api.openai.com/v1/chat/completions")).credentialId());
        assertNull(openAi.withEndpoint(URI.create("https://user@api.openai.com/v1/chat/completions")).credentialId());
    }

    /** Verifies withProvider changes only provider while validating blank and null inputs. */
    @Test
    void withProviderChangesOnlyProvider() {
        ModelRef source = ModelRef.openAi("model", "https://proxy.example.com/v1", "CUSTOM_KEY");
        CompatibilityProfile profile = CompatibilityProfile.builder()
                .supportsStreamUsage(true)
                .supportsReasoningEffort(true)
                .reasoningContentField("custom_reasoning")
                .extraHeader("X-Test", "1")
                .build();
        ModelCapabilities capabilities = ModelCapabilities.textOnly();
        ModelRef customized = source
                .withCompatibility(profile)
                .withCapabilities(capabilities);
        ModelRef renamed = customized.withProvider("renamed-provider");

        assertEquals("renamed-provider", renamed.provider());
        assertEquals(customized.model(), renamed.model());
        assertEquals(customized.api(), renamed.api());
        assertEquals(customized.endpoint(), renamed.endpoint());
        assertEquals(customized.credentialId(), renamed.credentialId());
        assertEquals(customized.compatibility(), renamed.compatibility());
        assertSame(customized.capabilities(), renamed.capabilities());
        assertThrows(JaException.class, () -> customized.withProvider("   "));
        assertThrows(NullPointerException.class, () -> customized.withProvider(null));
    }

    /**
     * Verifies withEndpoint clears credentials and resets compatibility/capabilities when origin or
     * userinfo changes while preserving all overrides on the same origin and userinfo.
     */
    @Test
    void withEndpointRecomputesOnlyWhenOriginOrUserinfoChanges() {
        ModelRef officialOpenAi = ModelRef.openAi("gpt-4.1");
        ModelRef customMoved = officialOpenAi.withEndpoint(
                URI.create("https://proxy.example.com/v1/chat/completions"));
        assertNull(customMoved.credentialId());
        assertEquals(CompatibilityProfile.conservative(), customMoved.compatibility());
        assertEquals(ModelCapabilities.conservative(), customMoved.capabilities());

        ModelRef downgraded = officialOpenAi.withEndpoint(
                URI.create("http://api.openai.com/v1/chat/completions"));
        assertNull(downgraded.credentialId());
        assertEquals(CompatibilityProfile.conservative(), downgraded.compatibility());
        assertEquals(ModelCapabilities.conservative(), downgraded.capabilities());

        ModelRef userInfoChanged = officialOpenAi.withEndpoint(
                URI.create("https://user@api.openai.com/v1/chat/completions"));
        assertNull(userInfoChanged.credentialId());
        assertEquals(CompatibilityProfile.conservative(), userInfoChanged.compatibility());
        assertEquals(ModelCapabilities.conservative(), userInfoChanged.capabilities());

        ModelRef sameOfficialOrigin = officialOpenAi.withEndpoint(
                URI.create("https://api.openai.com:443/v1/chat/completions"));
        assertEquals("OPENAI_API_KEY", sameOfficialOrigin.credentialId());
        assertEquals(CompatibilityProfile.standard(), sameOfficialOrigin.compatibility());
        assertSame(officialOpenAi.capabilities(), sameOfficialOrigin.capabilities());

        CompatibilityProfile customProfile = CompatibilityProfile.builder()
                .supportsStreamUsage(true)
                .supportsReasoningEffort(false)
                .reasoningContentField("custom_reasoning")
                .build();
        ModelCapabilities customCapabilities = new ModelCapabilities(
                true,
                false,
                false,
                true,
                java.util.Set.of(MediaModality.TEXT),
                java.util.Set.of(),
                AttachmentLimits.none());
        ModelRef customized = customMoved
                .withCredentialId("CUSTOM_KEY")
                .withCompatibility(customProfile)
                .withCapabilities(customCapabilities);
        ModelRef sameCustomOrigin = customized.withEndpoint(
                URI.create("https://proxy.example.com:443/v1/chat/completions?x=1"));
        assertEquals("CUSTOM_KEY", sameCustomOrigin.credentialId());
        assertEquals(customProfile, sameCustomOrigin.compatibility());
        assertSame(customCapabilities, sameCustomOrigin.capabilities());

        ModelRef sameUserInfo = userInfoChanged
                .withCredentialId("CUSTOM_KEY")
                .withCompatibility(customProfile)
                .withCapabilities(customCapabilities)
                .withEndpoint(URI.create("https://user@api.openai.com:443/v1/chat/completions?y=2"));
        assertEquals("CUSTOM_KEY", sameUserInfo.credentialId());
        assertEquals(customProfile, sameUserInfo.compatibility());
        assertSame(customCapabilities, sameUserInfo.capabilities());

        ModelRef originChangedAgain = sameCustomOrigin.withEndpoint(
                URI.create("https://other.example.com/v1/chat/completions"));
        assertNull(originChangedAgain.credentialId());
        assertEquals(CompatibilityProfile.conservative(), originChangedAgain.compatibility());
        assertEquals(ModelCapabilities.conservative(), originChangedAgain.capabilities());

        assertThrows(NullPointerException.class, () -> officialOpenAi.withEndpoint(null));
    }

    /** Resolves through the shared API and confirms the result is idempotent when fed back as input. */
    private static URI assertResolves(String api, String model, String input, URI expected) {
        URI resolved = ModelRouteSupport.resolveEndpoint(api, model, input);
        assertEquals(expected, resolved);
        assertEquals(
                resolved,
                ModelRouteSupport.resolveEndpoint(api, model, resolved.toString()));
        return resolved;
    }
}
