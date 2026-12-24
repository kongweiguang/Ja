/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.model;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.net.URI;
import java.util.Objects;

/**
 * Model routing and endpoint reference; credentials are referenced by id and never stored here.
 *
 * <p>Capabilities travel with the reference so model-specific schema and multimodal support is
 * explicit at every call site. The six-argument constructor derives origin-aware compatibility,
 * credential, and capability defaults from the protocol and endpoint. All four built-in wire
 * protocols expose the same five symmetric factory overloads: a one-argument official-origin
 * factory, two-argument factories from a string or URI base, and three-argument factories with an
 * explicit credential id. Callers omitting {@code baseUrl} should use the one-argument overload
 * because Java cannot disambiguate an untyped {@code null} between the string and URI overloads.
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
     * Creates a reference with capabilities derived from its protocol and endpoint.
     *
     * <p>Official vendor origins receive protocol-specific presets; custom or missing endpoints
     * stay conservative across every built-in protocol.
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
                ModelRouteSupport.defaultCapabilities(api, endpoint));
    }

    /**
     * Creates an OpenAI chat-completions reference using the official origin's defaults.
     *
     * @param model upstream model identifier
     * @return reference targeting the official OpenAI chat-completions endpoint
     */
    public static ModelRef openAi(String model) {
        return withResolvedEndpoint(ModelApi.OPENAI_COMPLETIONS, model, null, false, null);
    }

    /**
     * Creates an OpenAI chat-completions reference from a base URL without an explicit credential.
     *
     * <p>Use the one-argument overload when omitting the base URL because Java cannot disambiguate
     * an untyped {@code null}.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URL, versioned base, or complete endpoint
     * @return reference with origin-aware credential, compatibility, and capabilities
     */
    public static ModelRef openAi(String model, String baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return withResolvedEndpoint(ModelApi.OPENAI_COMPLETIONS, model, baseUrl, false, null);
    }

    /**
     * Creates an OpenAI chat-completions reference from a base URI without an explicit credential.
     *
     * <p>Use the one-argument overload when omitting the base URI because Java cannot disambiguate
     * an untyped {@code null}.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URI, versioned base, or complete endpoint
     * @return reference with origin-aware credential, compatibility, and capabilities
     */
    public static ModelRef openAi(String model, URI baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return openAi(model, baseUrl.toString());
    }

    /**
     * Creates an OpenAI chat-completions reference from a base URL with an explicit credential id.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URL, versioned base, or complete endpoint
     * @param credentialId explicit credential lookup key, or {@code null} to clear it
     * @return reference honoring the supplied credential id
     */
    public static ModelRef openAi(String model, String baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return withResolvedEndpoint(ModelApi.OPENAI_COMPLETIONS, model, baseUrl, true, credentialId);
    }

    /**
     * Creates an OpenAI chat-completions reference from a base URI with an explicit credential id.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URI, versioned base, or complete endpoint
     * @param credentialId explicit credential lookup key, or {@code null} to clear it
     * @return reference honoring the supplied credential id
     */
    public static ModelRef openAi(String model, URI baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return openAi(model, baseUrl.toString(), credentialId);
    }

    /**
     * Creates an OpenAI responses reference using the official origin's defaults.
     *
     * @param model upstream model identifier
     * @return reference targeting the official OpenAI responses endpoint
     */
    public static ModelRef openAiResponses(String model) {
        return withResolvedEndpoint(ModelApi.OPENAI_RESPONSES, model, null, false, null);
    }

    /**
     * Creates an OpenAI responses reference from a base URL without an explicit credential.
     *
     * <p>Use the one-argument overload when omitting the base URL because Java cannot disambiguate
     * an untyped {@code null}.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URL, versioned base, or complete endpoint
     * @return reference with origin-aware credential, compatibility, and capabilities
     */
    public static ModelRef openAiResponses(String model, String baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return withResolvedEndpoint(ModelApi.OPENAI_RESPONSES, model, baseUrl, false, null);
    }

    /**
     * Creates an OpenAI responses reference from a base URI without an explicit credential.
     *
     * <p>Use the one-argument overload when omitting the base URI because Java cannot disambiguate
     * an untyped {@code null}.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URI, versioned base, or complete endpoint
     * @return reference with origin-aware credential, compatibility, and capabilities
     */
    public static ModelRef openAiResponses(String model, URI baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return openAiResponses(model, baseUrl.toString());
    }

    /**
     * Creates an OpenAI responses reference from a base URL with an explicit credential id.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URL, versioned base, or complete endpoint
     * @param credentialId explicit credential lookup key, or {@code null} to clear it
     * @return reference honoring the supplied credential id
     */
    public static ModelRef openAiResponses(String model, String baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return withResolvedEndpoint(ModelApi.OPENAI_RESPONSES, model, baseUrl, true, credentialId);
    }

    /**
     * Creates an OpenAI responses reference from a base URI with an explicit credential id.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URI, versioned base, or complete endpoint
     * @param credentialId explicit credential lookup key, or {@code null} to clear it
     * @return reference honoring the supplied credential id
     */
    public static ModelRef openAiResponses(String model, URI baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return openAiResponses(model, baseUrl.toString(), credentialId);
    }

    /**
     * Creates an Anthropic messages reference using the official origin's defaults.
     *
     * @param model upstream model identifier
     * @return reference targeting the official Anthropic messages endpoint
     */
    public static ModelRef anthropic(String model) {
        return withResolvedEndpoint(ModelApi.ANTHROPIC_MESSAGES, model, null, false, null);
    }

    /**
     * Creates an Anthropic messages reference from a base URL without an explicit credential.
     *
     * <p>Use the one-argument overload when omitting the base URL because Java cannot disambiguate
     * an untyped {@code null}.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URL, versioned base, or complete endpoint
     * @return reference with origin-aware credential, compatibility, and capabilities
     */
    public static ModelRef anthropic(String model, String baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return withResolvedEndpoint(ModelApi.ANTHROPIC_MESSAGES, model, baseUrl, false, null);
    }

    /**
     * Creates an Anthropic messages reference from a base URI without an explicit credential.
     *
     * <p>Use the one-argument overload when omitting the base URI because Java cannot disambiguate
     * an untyped {@code null}.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URI, versioned base, or complete endpoint
     * @return reference with origin-aware credential, compatibility, and capabilities
     */
    public static ModelRef anthropic(String model, URI baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return anthropic(model, baseUrl.toString());
    }

    /**
     * Creates an Anthropic messages reference from a base URL with an explicit credential id.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URL, versioned base, or complete endpoint
     * @param credentialId explicit credential lookup key, or {@code null} to clear it
     * @return reference honoring the supplied credential id
     */
    public static ModelRef anthropic(String model, String baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return withResolvedEndpoint(ModelApi.ANTHROPIC_MESSAGES, model, baseUrl, true, credentialId);
    }

    /**
     * Creates an Anthropic messages reference from a base URI with an explicit credential id.
     *
     * @param model upstream model identifier
     * @param baseUrl non-null base URI, versioned base, or complete endpoint
     * @param credentialId explicit credential lookup key, or {@code null} to clear it
     * @return reference honoring the supplied credential id
     */
    public static ModelRef anthropic(String model, URI baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return anthropic(model, baseUrl.toString(), credentialId);
    }

    /**
     * Creates a Google Gemini native streaming reference using the official origin's defaults.
     *
     * @param model upstream Gemini model identifier
     * @return reference targeting the official Gemini streaming endpoint
     */
    public static ModelRef gemini(String model) {
        return geminiRoute(model, null, false, null);
    }

    /**
     * Creates a Google Gemini native streaming reference from a base URL without an explicit
     * credential.
     *
     * <p>Use the one-argument overload when omitting the base URL because Java cannot disambiguate
     * an untyped {@code null}.
     *
     * @param model upstream Gemini model identifier
     * @param baseUrl non-null base URL, versioned base, template, or complete endpoint
     * @return reference with origin-aware credential, compatibility, and capabilities
     */
    public static ModelRef gemini(String model, String baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return geminiRoute(model, baseUrl, false, null);
    }

    /**
     * Creates a Google Gemini native streaming reference from a base URI without an explicit
     * credential.
     *
     * <p>Use the one-argument overload when omitting the base URI because Java cannot disambiguate
     * an untyped {@code null}.
     *
     * @param model upstream Gemini model identifier
     * @param baseUrl non-null base URI, versioned base, template, or complete endpoint
     * @return reference with origin-aware credential, compatibility, and capabilities
     */
    public static ModelRef gemini(String model, URI baseUrl) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return gemini(model, baseUrl.toString());
    }

    /**
     * Creates a Google Gemini native streaming reference from a base URL with an explicit
     * credential id.
     *
     * @param model upstream Gemini model identifier
     * @param baseUrl non-null base URL, versioned base, template, or complete endpoint
     * @param credentialId explicit credential lookup key, or {@code null} to clear it
     * @return reference honoring the supplied credential id
     */
    public static ModelRef gemini(String model, String baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return geminiRoute(model, baseUrl, true, credentialId);
    }

    /**
     * Creates a Google Gemini native streaming reference from a base URI with an explicit
     * credential id.
     *
     * @param model upstream Gemini model identifier
     * @param baseUrl non-null base URI, versioned base, template, or complete endpoint
     * @param credentialId explicit credential lookup key, or {@code null} to clear it
     * @return reference honoring the supplied credential id
     */
    public static ModelRef gemini(String model, URI baseUrl, String credentialId) {
        Objects.requireNonNull(baseUrl, "baseUrl");
        return gemini(model, baseUrl.toString(), credentialId);
    }

    /** Resolves a Gemini route after normalizing the requested model identifier. */
    private static ModelRef geminiRoute(
            String model, String baseUrl, boolean explicitCredential, String credentialId) {
        String normalizedModel = ModelRouteSupport.normalizeGeminiModelName(model);
        return withResolvedEndpoint(
                ModelApi.GOOGLE_GEMINI, normalizedModel, baseUrl, explicitCredential, credentialId);
    }

    /** Resolves an endpoint and derives provider, credential, compatibility, and capabilities. */
    private static ModelRef withResolvedEndpoint(
            String api,
            String model,
            String baseUrl,
            boolean explicitCredential,
            String credentialId) {
        URI endpoint = ModelRouteSupport.resolveEndpoint(api, model, baseUrl);
        String resolvedCredentialId = explicitCredential
                ? credentialId
                : ModelRouteSupport.defaultCredentialId(api, endpoint);
        return new ModelRef(
                ModelRouteSupport.defaultProvider(api),
                model,
                api,
                endpoint,
                resolvedCredentialId,
                ModelRouteSupport.defaultCompatibility(api, endpoint),
                ModelRouteSupport.defaultCapabilities(api, endpoint));
    }

    /**
     * Creates a local mock reference which requires no credential.
     *
     * <p>Uses the shared mock protocol preset to match direct construction.
     *
     * @param model upstream model identifier
     * @return local mock reference
     */
    public static ModelRef mock(String model) {
        return new ModelRef(
                "mock",
                model,
                ModelApi.MOCK,
                URI.create("http://localhost/mock"),
                null,
                CompatibilityProfile.standard(),
                ModelRouteSupport.defaultCapabilities(
                        ModelApi.MOCK, URI.create("http://localhost/mock")));
    }

    /** Returns a copy with different declared capabilities. */
    public ModelRef withCapabilities(ModelCapabilities capabilities) {
        return new ModelRef(
                provider, model, api, endpoint, credentialId, compatibility, capabilities);
    }

    /**
     * Returns a copy with a different provider identifier while preserving endpoint, credential,
     * compatibility, and capabilities.
     *
     * @param provider non-blank provider identifier
     * @return copy with only the provider changed
     * @throws NullPointerException when {@code provider} is {@code null}
     * @throws JaException when {@code provider} is blank
     */
    public ModelRef withProvider(String provider) {
        Objects.requireNonNull(provider, "provider");
        if (provider.isBlank()) {
            throw JaException.invalidArgument("provider must not be blank");
        }
        return new ModelRef(
                provider, model, api, endpoint, credentialId, compatibility, capabilities);
    }

    /**
     * Returns a copy with a different complete endpoint.
     *
     * <p>When the normalized origin or embedded userinfo changes, clears {@code credentialId} and
     * recomputes compatibility and capabilities for the new origin. When origin and userinfo stay
     * the same, preserves credential, compatibility, and capabilities unchanged so callers keep
     * explicit route overrides across same-origin endpoint updates.
     *
     * @param endpoint non-null complete endpoint
     * @return copy with origin-recomputed routing defaults when the origin changed
     * @throws NullPointerException when {@code endpoint} is {@code null}
     */
    public ModelRef withEndpoint(URI endpoint) {
        Objects.requireNonNull(endpoint, "endpoint");
        boolean sameOriginAndUserInfo = ModelRouteSupport.sameOrigin(this.endpoint, endpoint)
                && Objects.equals(this.endpoint.getUserInfo(), endpoint.getUserInfo());
        if (sameOriginAndUserInfo) {
            return new ModelRef(
                    provider, model, api, endpoint, credentialId, compatibility, capabilities);
        }
        return new ModelRef(
                provider,
                model,
                api,
                endpoint,
                null,
                ModelRouteSupport.defaultCompatibility(api, endpoint),
                ModelRouteSupport.defaultCapabilities(api, endpoint));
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
}
