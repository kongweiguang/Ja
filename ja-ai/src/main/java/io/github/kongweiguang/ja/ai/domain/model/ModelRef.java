/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.model;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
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

    /** Creates an OpenAI chat-completions reference using OPENAI_API_KEY. */
    public static ModelRef openAi(String model) {
        return new ModelRef(
                "openai",
                model,
                ModelApi.OPENAI_COMPLETIONS,
                URI.create("https://api.openai.com/v1/chat/completions"),
                "OPENAI_API_KEY",
                CompatibilityProfile.standard(),
                ModelCapabilities.openAiOfficialDefaults());
    }

    /** Creates an OpenAI responses reference using OPENAI_API_KEY. */
    public static ModelRef openAiResponses(String model) {
        return new ModelRef(
                "openai",
                model,
                ModelApi.OPENAI_RESPONSES,
                URI.create("https://api.openai.com/v1/responses"),
                "OPENAI_API_KEY",
                CompatibilityProfile.standard(),
                ModelCapabilities.openAiOfficialDefaults());
    }

    private static final URI DEFAULT_GEMINI_BASE_URL =
            URI.create("https://generativelanguage.googleapis.com/v1beta");

    /** Creates an Anthropic messages reference using ANTHROPIC_API_KEY. */
    public static ModelRef anthropic(String model) {
        return new ModelRef(
                "anthropic",
                model,
                ModelApi.ANTHROPIC_MESSAGES,
                URI.create("https://api.anthropic.com/v1/messages"),
                "ANTHROPIC_API_KEY",
                CompatibilityProfile.standard(),
                ModelCapabilities.anthropicOfficialDefaults());
    }

    /** Creates a Google Gemini native streaming reference using GEMINI_API_KEY. */
    public static ModelRef gemini(String modelId) {
        return gemini(modelId, DEFAULT_GEMINI_BASE_URL);
    }

    /**
     * Creates a Google Gemini native streaming reference from a custom base URI.
     *
     * <p>Normalizes bare base URLs to {@code /models/{modelId}:streamGenerateContent?alt=sse} while
     * preserving endpoints that already specify {@code :streamGenerateContent}.
     */
    public static ModelRef gemini(String modelId, URI baseUrl) {
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(baseUrl, "baseUrl");
        String trimmedModel = modelId.strip();
        if (trimmedModel.isEmpty()) {
            throw JaException.invalidArgument("Gemini modelId must not be blank");
        }
        String normalizedModel = trimmedModel.startsWith("models/")
                ? trimmedModel.substring("models/".length())
                : trimmedModel;
        String value = baseUrl.toString();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        URI endpoint = value.contains(":streamGenerateContent")
                ? parseUri(value)
                : parseUri(value + "/models/" + normalizedModel + ":streamGenerateContent?alt=sse");
        return new ModelRef(
                "google",
                normalizedModel,
                ModelApi.GOOGLE_GEMINI,
                endpoint,
                "GEMINI_API_KEY",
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

    /** Returns a copy with a different complete endpoint while preserving capabilities. */
    public ModelRef withEndpoint(URI endpoint) {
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
