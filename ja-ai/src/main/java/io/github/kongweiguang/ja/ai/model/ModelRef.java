/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.net.URI;
import java.util.Objects;

/**
 * Model routing and endpoint reference; credentials are referenced by id and never stored here.
 *
 * <p>Capabilities travel with the reference so model-specific schema and multimodal support is
 * explicit at every call site. The six-argument constructor derives a conservative default from
 * the protocol identifier to keep direct construction safe for unknown third-party endpoints.
 *
 * @author kongweiguang
 * @param provider provider identifier
 * @param model upstream model identifier
 * @param api protocol identifier
 * @param endpoint complete protocol endpoint
 * @param credentialId credential lookup key, not a secret
 * @param compatibility vendor compatibility settings
 * @param capabilities declared model and endpoint capabilities
 */
public record ModelRef(
        String provider,
        String model,
        String api,
        URI endpoint,
        String credentialId,
        CompatibilityProfile compatibility,
        ModelCapabilities capabilities) {
    /** Validates required routing data without accepting plaintext credentials. */
    public ModelRef {
        Objects.requireNonNull(provider, "provider");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(api, "api");
        Objects.requireNonNull(endpoint, "endpoint");
        Objects.requireNonNull(compatibility, "compatibility");
        Objects.requireNonNull(capabilities, "capabilities");
    }

    /**
     * Creates a reference with capabilities derived conservatively from its protocol identifier.
     *
     * <p>This overload preserves compatibility for direct callers while avoiding accidental
     * assumption of JSON Schema or multimodal support for an unknown endpoint.
     */
    public ModelRef(
            String provider,
            String model,
            String api,
            URI endpoint,
            String credentialId,
            CompatibilityProfile compatibility) {
        this(
                provider,
                model,
                api,
                endpoint,
                credentialId,
                compatibility,
                defaultCapabilities(api));
    }

    /** Creates an OpenAI chat-completions reference using the official origin's default key id. */
    public static ModelRef openAi(String model) {
        URI endpoint = URI.create("https://api.openai.com/v1/chat/completions");
        return new ModelRef(
                "openai",
                model,
                ModelApi.OPENAI_COMPLETIONS,
                endpoint,
                ModelRouteSupport.defaultCredentialId(ModelApi.OPENAI_COMPLETIONS, endpoint),
                CompatibilityProfile.standard(),
                ModelCapabilities.openAiOfficialDefaults());
    }

    /** Creates an OpenAI responses reference using the official origin's default key id. */
    public static ModelRef openAiResponses(String model) {
        URI endpoint = URI.create("https://api.openai.com/v1/responses");
        return new ModelRef(
                "openai",
                model,
                ModelApi.OPENAI_RESPONSES,
                endpoint,
                ModelRouteSupport.defaultCredentialId(ModelApi.OPENAI_RESPONSES, endpoint),
                CompatibilityProfile.standard(),
                ModelCapabilities.openAiOfficialDefaults());
    }

    /** Creates an Anthropic messages reference using the official origin's default key id. */
    public static ModelRef anthropic(String model) {
        URI endpoint = URI.create("https://api.anthropic.com/v1/messages");
        return new ModelRef(
                "anthropic",
                model,
                ModelApi.ANTHROPIC_MESSAGES,
                endpoint,
                ModelRouteSupport.defaultCredentialId(ModelApi.ANTHROPIC_MESSAGES, endpoint),
                CompatibilityProfile.standard(),
                ModelCapabilities.anthropicOfficialDefaults());
    }

    /** Creates a Google Gemini native streaming reference using GEMINI_API_KEY. */
    public static ModelRef gemini(String modelId) {
        return gemini(modelId, ModelRouteSupport.DEFAULT_GEMINI_BASE_URL);
    }

    /**
     * Creates a Google Gemini native streaming reference from a custom base URI or template.
     *
     * <p>Delegates to {@link ModelRouteSupport#resolveGeminiEndpoint(String, String)} so bare base
     * URLs expand once to {@code /models/{modelId}:streamGenerateContent?alt=sse} and conflicting
     * explicit model-specific URLs fail fast instead of silently targeting another model. The
     * default {@code GEMINI_API_KEY} credential id is assigned only when the resolved endpoint
     * matches Google's canonical HTTPS origin; custom origins receive {@code null} and must opt in
     * explicitly via {@link #withCredentialId(String)}.
     */
    public static ModelRef gemini(String modelId, URI baseUrl) {
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(baseUrl, "baseUrl");
        String normalizedModel = ModelRouteSupport.normalizeGeminiModelName(modelId);
        URI endpoint = ModelRouteSupport.resolveGeminiEndpoint(normalizedModel, baseUrl.toString());
        return new ModelRef(
                "google",
                normalizedModel,
                ModelApi.GOOGLE_GEMINI,
                endpoint,
                ModelRouteSupport.defaultCredentialId(ModelApi.GOOGLE_GEMINI, endpoint),
                CompatibilityProfile.standard(),
                ModelCapabilities.geminiOfficialDefaults());
    }

    /** Creates an OpenAI-compatible chat-completions reference from a base URL. */
    public static ModelRef openAiCompatible(
            String provider, String model, String baseUrl, String credentialId) {
        return openAiCompatible(provider, model, parseUri(baseUrl), credentialId);
    }

    /** Creates an OpenAI-compatible chat-completions reference from a base URI. */
    public static ModelRef openAiCompatible(
            String provider, String model, URI baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        String value = baseUrl.toString();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        URI endpoint = value.endsWith("/chat/completions")
                ? parseUri(value)
                : parseUri(value + "/chat/completions");
        return new ModelRef(
                provider,
                model,
                ModelApi.OPENAI_COMPLETIONS,
                endpoint,
                credentialId,
                CompatibilityProfile.openAiCompatible(),
                ModelCapabilities.openAiCompatibleConservative());
    }

    /** Creates a local mock reference which requires no credential. */
    public static ModelRef mock(String model) {
        return new ModelRef(
                "mock",
                model,
                ModelApi.MOCK,
                URI.create("http://localhost/mock"),
                null,
                CompatibilityProfile.standard(),
                ModelCapabilities.openAiOfficialDefaults());
    }

    /** Returns a copy with different declared capabilities. */
    public ModelRef withCapabilities(ModelCapabilities capabilities) {
        return new ModelRef(
                provider, model, api, endpoint, credentialId, compatibility, capabilities);
    }

    /**
     * Returns a copy with a different complete endpoint while preserving capabilities.
     *
     * <p>Clears {@code credentialId} whenever the normalized origin or userinfo changes so
     * credentials bound to one origin are never silently carried to another. Callers that
     * intentionally authenticate against the new origin must chain {@link #withCredentialId(String)}
     * explicitly.
     */
    public ModelRef withEndpoint(URI endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        boolean sameOrigin = ModelRouteSupport.sameOrigin(this.endpoint, endpoint)
                && Objects.equals(this.endpoint.getUserInfo(), endpoint.getUserInfo());
        String nextCredentialId = sameOrigin ? credentialId : null;
        return new ModelRef(
                provider, model, api, endpoint, nextCredentialId, compatibility, capabilities);
    }

    /**
     * Returns a copy with an explicit credential lookup key (or {@code null} to clear it).
     *
     * <p>Callers routing an official protocol through a custom origin use this method to declare
     * the intended credential explicitly rather than relying on vendor defaults.
     */
    public ModelRef withCredentialId(String credentialId) {
        return new ModelRef(
                provider, model, api, endpoint, credentialId, compatibility, capabilities);
    }

    /** Returns a copy with different vendor compatibility settings while preserving capabilities. */
    public ModelRef withCompatibility(CompatibilityProfile compatibility) {
        return new ModelRef(
                provider, model, api, endpoint, credentialId, compatibility, capabilities);
    }

    /** Selects the safe default capability preset for direct six-argument construction. */
    private static ModelCapabilities defaultCapabilities(String api) {
        if (api == null) {
            throw new NullPointerException("api");
        }
        return switch (api) {
            case ModelApi.OPENAI_COMPLETIONS -> ModelCapabilities.openAiCompatibleConservative();
            case ModelApi.OPENAI_RESPONSES -> ModelCapabilities.openAiOfficialDefaults();
            case ModelApi.ANTHROPIC_MESSAGES -> ModelCapabilities.anthropicOfficialDefaults();
            case ModelApi.GOOGLE_GEMINI -> ModelCapabilities.geminiOfficialDefaults();
            case ModelApi.MOCK -> ModelCapabilities.openAiOfficialDefaults();
            default -> ModelCapabilities.builderDefaults();
        };
    }

    /** Parses a URI and translates syntax failures into the module's client error. */
    private static URI parseUri(String value) {
        Objects.requireNonNull(value, "baseUrl");
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw JaException.invalidArgument("Invalid model endpoint: " + value);
        }
    }
}
